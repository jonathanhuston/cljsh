"""End to end: Clojure forms as arguments of zsh commands typed at the prompt."""
import os
import re
import signal
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import ZshSession, form, leftover_servers, server_pids, wait_until  # noqa: E402

# Prints its argument count, then each argument double-quoted, joined by |.
ARGSHOW = "argshow() { print -r -- \"n=$# ${(j:|:)${(@qqq)@}}\" }\r"
UP = "\x1b[A"


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


def line(text):
    """A regex for a whole screen line equal to text."""
    return r"(?m)^" + re.escape(text) + r"$"


class InlineTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.z = ZshSession("bare1")
        try:
            cls.z.send(ARGSHOW); cls.z.wait_for_prompt()
            cls.z.send("cljsh-eval nil; echo warm=$?\r")
            cls.z.wait_for("warm=0", timeout=40)
            cls.z.wait_for_prompt()
        except BaseException:
            cls.z.close()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.z.close()

    def setUp(self):
        self.z.clear()

    def run_line(self, typed, expected):
        """Type a line and Enter, wait for each expected whole line, then the prompt."""
        z = self.z
        z.send(typed + "\r")
        for e in expected:
            z.wait_for_match(line(e))
        z.wait_for_prompt()

    def assert_no_line(self, regex):
        self.assertIsNone(re.search(regex, self.z.text()), self.z._dump())

    def test_form_as_argument(self):
        self.run_line("argshow a (+ 1234 5555) leg", ['n=3 "a"|"6789"|"leg"'])

    def test_typed_line_stays(self):
        z = self.z
        self.run_line("argshow a (+ 1234 5555) leg", ['n=3 "a"|"6789"|"leg"'])
        lines = z.screen.lines()
        self.assertEqual(1, sum(ln.endswith("argshow a (+ 1234 5555) leg") for ln in lines), z._dump())
        self.assertNotIn("_cljsh_arg", z.text())

    def test_history_keeps_typed_line(self):
        z = self.z
        self.run_line("argshow a (+ 1234 5555) leg", ['n=3 "a"|"6789"|"leg"'])
        z.send(UP)
        z.wait_for_match(r"(?m)^ZSH> argshow a \(\+ 1234 5555\) leg$")
        z.send("\r")
        z.wait_for_match(r'(?ms)^n=3 "a"\|"6789"\|"leg"$.*^n=3 "a"\|"6789"\|"leg"$')
        z.wait_for_prompt()
        self.run_line("fc -ln -1", ["argshow a (+ 1234 5555) leg"])
        self.assertNotIn("_cljsh_arg", z.text())

    def test_arguments_arrive_exactly(self):
        z = self.z
        z.send('argshow (identity ["a b" "" "*" "~" "c\\nd"])\r')
        z.wait_for_match(r'(?m)^n=5 "a b"\|""\|"\*"\|"~"\|"c\nd"$')
        z.wait_for_prompt()

    def test_nil_is_no_argument(self):
        self.run_line("argshow a (do nil) b", ['n=2 "a"|"b"'])

    def test_collection_spreads(self):
        self.run_line("argshow (range 3) (keys {:k 1})", ['n=4 "0"|"1"|"2"|":k"'])

    def test_forms_zsh_would_misread(self):
        self.run_line(r"""argshow (name 'a) (map #(inc %) [1]) (re-find #"a\(b" "a(b") (str \))""",
                      ['n=4 "a"|"2"|"a(b"|")"'])

    def test_printed_output_is_not_an_argument(self):
        self.run_line('argshow (do (println "said-aloud") 5)', ["said-aloud", 'n=1 "5"'])

    def test_shell_command_output_is_not_an_argument(self):
        self.run_line("argshow (do (sh echo said-by-sh) 7)", ["said-by-sh", 'n=1 "7"'])

    def test_shares_state_with_visits(self):
        z = self.z
        form(z, "def inl-x 41)", "=> "); z.wait_for_match(r"(?m)^#'user/inl-x$"); z.wait_for_prompt()
        self.run_line("argshow (inc inl-x)", ['n=1 "42"'])

    def assert_failure_shown(self):
        """The form's error and zsh's short line for the failed expansion are on screen,
        and nothing shows the rewritten text or a signal notice."""
        text = self.z.text()
        self.assertIn("Divide by zero", text)
        self.assertRegex(text, r"(?m)^zsh: cljsh: form failed$")
        for leak in ("_cljsh_arg", "terminated", "interrupt"):
            self.assertNotIn(leak, text)

    def test_failed_form_stops_the_line(self):
        z = self.z
        z.send("argshow NOT-RUN (/ 1 0); echo also-not-run\r")
        z.wait_for("Divide by zero"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        self.assert_no_line(r"(?m)^n=")
        self.assert_no_line(r"(?m)^also-not-run$")
        self.assert_failure_shown()

    def test_failed_form_of_an_external_command(self):
        z = self.z
        z.send("/bin/echo NOT-RUN (/ 1 0); echo also-not-run\r")
        z.wait_for("Divide by zero"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        self.assert_no_line(r"(?m)^NOT-RUN")
        self.assert_no_line(r"(?m)^also-not-run$")

    def test_failed_form_in_a_loop_and_a_function(self):
        z = self.z
        z.send("for i in 1 2; do argshow $i (/ 1 0); echo loop-body; done; echo after-loop\r")
        z.wait_for("Divide by zero"); z.wait_for_prompt()
        self.run_line("inlfail() { argshow (/ 1 0); echo in-fn }", [])
        z.send("inlfail; echo after-fn\r"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        for no in ("n=", "loop-body$", "after-loop$", "in-fn$", "after-fn$"):
            self.assert_no_line(r"(?m)^" + no)

    def test_failed_form_in_a_pipeline(self):
        z = self.z
        z.send("argshow p (/ 1 0) | cat && echo chained-ran\r")
        z.wait_for("Divide by zero"); z.wait_for_prompt()
        z.send("argshow p (/ 1 0) | cat; echo after-pipe\r")
        z.wait_for_match(r"(?s)Divide by zero.*Divide by zero"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        for no in ("n=", "chained-ran$", "after-pipe$"):
            self.assert_no_line(r"(?m)^" + no)
        self.assert_failure_shown()

    def test_failed_form_in_a_subshell(self):
        z = self.z
        z.send("true; ( argshow (/ 1 0); echo in ); echo after-subshell\r")
        z.wait_for("Divide by zero"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        for no in ("n=", "in$", "after-subshell$"):
            self.assert_no_line(r"(?m)^" + no)
        self.assert_failure_shown()

    def test_failed_form_in_the_background(self):
        # Only the job stops: what is being typed at the prompt meanwhile is kept, also
        # without job control, where the job is in the shell's own process group.
        z = self.z
        for setup, undo in (("", ""), ("setopt no_monitor", "setopt monitor")):
            with self.subTest(setup=setup):
                z.clear()
                try:
                    if setup:
                        self.run_line(setup, [])
                    z.send("argshow b (do (Thread/sleep 1500) (/ 1 0)) &\r"); z.wait_for_prompt()
                    z.send("echo typed-meanwhile")
                    z.wait_for("Divide by zero", timeout=10)
                    z.pump(1)
                    z.send("\r")
                    z.wait_for_match(line("typed-meanwhile")); z.wait_for_prompt()
                    self.assert_no_line(r"(?m)^n=")
                    self.assertNotIn("_cljsh_arg", z.text())
                finally:
                    if undo:
                        self.run_line(undo, [])

    def test_failed_form_under_int_traps(self):
        # No INT trap lets the command run: its expansion fails without a signal.
        z = self.z
        for setup, undo in (("TRAPINT() { return 0 }", "unfunction TRAPINT"),
                            ("trap '' INT", "trap - INT"),
                            ("trap 'echo trapped' INT", "trap - INT")):
            with self.subTest(trap=setup):
                z.clear()
                try:
                    self.run_line(setup, [])
                    z.send("argshow before (/ 1 0) after; echo next-ran\r")
                    z.wait_for("Divide by zero"); z.wait_for_prompt()
                    z.send("argshow p (/ 1 0) | cat\r")
                    z.wait_for_match(r"(?s)Divide by zero.*Divide by zero"); z.wait_for_prompt()
                    self.run_line("echo alive", ["alive"])
                    self.assert_no_line(r"(?m)^n=")
                    self.assert_no_line(r"(?m)^next-ran$")
                finally:
                    self.run_line(undo, [])

    def test_reply_is_kept(self):
        self.run_line("REPLY=keep", [])
        self.run_line("true && (true)", [])               # scanned, not rewritten
        self.run_line("argshow (+ 1 2)", ['n=1 "3"'])     # rewritten
        self.run_line("cljsh-eval nil", ["nil"])
        self.run_line('print -r -- "R=$REPLY"', ["R=keep"])

    def test_form_after_a_line_with_a_case_word(self):
        # The scanner is given the typed earlier lines, not the rewritten ones (in which
        # the source of `upper-case` would read as a zsh `case`).
        z = self.z
        z.send("for f in a b; do\r"); z.wait_for_match(r"(?m)^for> $|^for>$")
        z.send("  argshow (clojure.string/upper-case $f)\r"); z.wait_for_match(r"(?m)^for> $|^for>$")
        z.send("  argshow (count $f)\r"); z.wait_for_match(r"(?m)^for> $|^for>$")
        self.run_line("done", ['n=1 "A"', 'n=1 "B"'])
        self.assertEqual(2, len(re.findall(r'(?m)^n=1 "1"$', z.text())), z._dump())
        self.assertNotIn("number expected", z.text())

    def test_evaluated_when_the_command_runs(self):
        self.run_line("mkdir -p $TMPDIR/inl && touch $TMPDIR/inl/{a,b,c}", [])
        self.run_line("cd $TMPDIR/inl && argshow (count (sh-lines ls))", ['n=1 "3"'])

    def test_loop_variable(self):
        self.run_line("for w in aa bbb; do argshow (count $w); done", ['n=1 "2"', 'n=1 "3"'])

    def test_continuation_lines(self):
        z = self.z
        z.send("for w in aa bbb; do\r"); z.wait_for_match(r"(?m)^for> $|^for>$")
        z.send("argshow (count $w)\r"); z.wait_for_match(r"(?m)^for> $|^for>$")
        self.run_line("done", ['n=1 "2"', 'n=1 "3"'])
        self.run_line("fc -ln -1", [])
        self.assertRegex(z.text(), r"(?m)^for w in aa bbb; do(\n|\\n)argshow \(count \$w\)(\n|\\n)done$")
        self.assertNotIn("_cljsh_arg", z.text())

    def test_function_defined_on_one_line(self):
        self.run_line("inlfn1() { argshow (inc 41) }", [])
        self.run_line("inlfn1", ['n=1 "42"'])

    def test_function_defined_at_prompt(self):
        # The body typed on continuation lines.
        z = self.z
        z.send("inlfn() {\r"); z.wait_for_match(r"(?m)^[a-z ]*> $|^[a-z ]*>$")
        z.send("argshow (inc 41)\r"); z.wait_for_match(r"(?m)^[a-z ]*> $|^[a-z ]*>$")
        z.send("}\r"); z.wait_for_prompt()
        self.run_line("inlfn", ['n=1 "42"'])

    def test_ctrl_c_during_a_slow_form(self):
        z = self.z
        marker = os.path.join(z.dir, "inl-interrupted")
        # The evaluation leaves a file behind when it is interrupted.
        z.send('argshow (let [f (str $TMPDIR "/inl-interrupted")] '
               '(try (Thread/sleep 60000) (catch InterruptedException _ (spit f "y")))) x\r')
        z.pump(1.5)
        z.send("\x03"); z.wait_for_prompt(timeout=5)
        wait_until(lambda: os.path.exists(marker), 5)
        self.run_line("argshow (+ 1 1)", ['n=1 "2"'])
        self.assert_no_line(r'(?m)^n=(?!1 "2"$)')
        self.assertNotIn("lost contact", z.text())

    def test_zsh_parentheses_untouched(self):
        self.run_line("mkdir -p $TMPDIR/inlp && cd $TMPDIR/inlp && touch foo.txt bar.txt", [])
        self.run_line("print -l (foo|bar)*.txt", ["bar.txt", "foo.txt"])
        self.run_line("true && (echo in-subshell)", ["in-subshell"])
        self.run_line("arr=(x y); echo $#arr", ["2"])

    def test_unbalanced_form(self):
        z = self.z
        z.send("echo (+ 1 2\r"); z.wait_for_match(r"(?m)^[a-z ]*> $|^[a-z ]*>$")
        z.send("\x03"); z.wait_for_prompt()
        self.run_line("echo alive", ["alive"])
        self.assert_no_line(r"(?m)^3$")

    def test_quoted_parentheses_are_literal(self):
        self.run_line(r"argshow '(+ 1 2)' \(x\)", ['n=2 "(+ 1 2)"|"(x)"'])

    def test_inline_off(self):
        z = self.z
        try:
            self.run_line("CLJSH_INLINE=0", [])
            z.send("argshow (+ 1 2)\r"); z.wait_for_prompt()
            self.run_line("echo after-off", ["after-off"])
            self.assert_no_line(r'(?m)^n=1 "3"$')
        finally:
            self.run_line("unset CLJSH_INLINE", [])

    def test_under_ksh_arrays(self):
        z = self.z
        try:
            self.run_line("setopt ksh_arrays", [])
            self.run_line("argshow a (+ 1 2)", ['n=2 "a"|"3"'])
            z.send("argshow (/ 1 0); echo ksh-not-run\r"); z.wait_for("Divide by zero"); z.wait_for_prompt()
            self.run_line("echo ksh-alive", ["ksh-alive"])
            self.assert_no_line(r"(?m)^ksh-not-run$")
        finally:
            self.run_line("unsetopt ksh_arrays", [])

    def test_under_nounset(self):
        z = self.z
        try:
            self.run_line("setopt nounset; unset CLJSH_INLINE", [])
            z.clear()
            self.run_line("argshow (+ 1 2)", ['n=1 "3"'])
            self.run_line("fc -ln -1", ["argshow (+ 1 2)"])
            z.send("argshow (/ 1 0); echo nounset-not-run\r"); z.wait_for("Divide by zero"); z.wait_for_prompt()
            self.run_line("echo nounset-alive", ["nounset-alive"])
            self.assert_no_line(r"(?m)^nounset-not-run$")
            self.assertNotIn("parameter not set", z.text())
            self.assertNotIn("_cljsh_arg", z.text())
        finally:
            self.run_line("unsetopt nounset", [])

    def test_hist_ignore_space(self):
        z = self.z
        try:
            self.run_line("setopt hist_ignore_space", [])
            self.run_line(" argshow (+ 1 2)", ['n=1 "3"'])
            self.run_line("fc -ln -1", ["setopt hist_ignore_space"])
            self.assertNotIn("_cljsh_arg", z.text())
        finally:
            self.run_line("unsetopt hist_ignore_space", [])

    def test_repeated_line_with_hist_ignore_all_dups(self):
        # The repeat replaces the earlier entry, and the up arrow brings back the typed
        # line, not the rewritten one. (hist_ignore_dups alone does not apply: see the
        # README.)
        z = self.z
        try:
            self.run_line("setopt hist_ignore_all_dups", [])
            self.run_line("argshow (+ 1 2)", ['n=1 "3"'])
            self.run_line("argshow (+ 1 2)", ['n=1 "3"'])
            z.send(UP)
            z._wait(lambda: z.screen.lines()[z.screen.r] == "ZSH> argshow (+ 1 2)",
                    "the typed line recalled", 5)
            z.send("\x03"); z.wait_for_prompt()
            self.run_line("fc -ln -3", ["setopt hist_ignore_all_dups", "argshow (+ 1 2)"])
            self.assertEqual(1, len(re.findall(r"(?m)^argshow \(\+ 1 2\)$", z.text())), z._dump())
        finally:
            self.run_line("unsetopt hist_ignore_all_dups", [])


class OtherLineFinishHookTests(unittest.TestCase):
    """Another zle-line-finish hook that redraws the prompt, registered the standard
    way after the plugin (as powerlevel10k's is, lazily, at the first prompt): the
    redraw must not show the rewritten line."""

    def check_typed_line_stays(self, mode, hook):
        z = ZshSession(mode)
        try:
            z.send(hook + "\r"); z.wait_for_prompt()
            z.send("add-zle-hook-widget line-finish _e2e_redraw\r"); z.wait_for_prompt()
            z.send(ARGSHOW); z.wait_for_prompt()
            z.send("cljsh-eval nil; echo warm=$?\r"); z.wait_for("warm=0", timeout=40); z.wait_for_prompt()
            z.clear()
            typed = "argshow a (+ 1234 5555) leg"
            z.send(typed + "\r")
            z.wait_for_match(line('n=3 "a"|"6789"|"leg"')); z.wait_for_prompt()
            self.assertEqual(1, sum(ln.endswith(typed) for ln in z.screen.lines()), z._dump())
            self.assertNotIn("_cljsh_arg", z.text())
        finally:
            z.close()

    def test_reset_prompt(self):
        self.check_typed_line_stays("bare1", "_e2e_redraw() { zle .reset-prompt }")

    def test_transient_prompt(self):
        # As powerlevel10k's transient prompt: the two-line prompt of an accepted
        # line is redrawn as one line, and the next prompt has two lines again.
        self.check_typed_line_stays(
            "bare2",
            "_e2e_redraw() { PS1='ZSH> '; zle .reset-prompt }; "
            "_e2e_two_lines() { PS1=$'TOPLINE\\nZSH> ' }; precmd_functions+=(_e2e_two_lines)")


class InlineLifecycleTests(unittest.TestCase):
    def test_first_use_is_an_inline_form(self):
        z = ZshSession("bare1")
        try:
            z.send(ARGSHOW); z.wait_for_prompt()
            z.send("argshow (+ 1 2)\r")
            z.wait_for("cljsh: starting Clojure…", timeout=5)
            z.wait_for_match(line('n=1 "3"'), timeout=40); z.wait_for_prompt()
            self.assertNotIn("starting Clojure", z.text())
            self.assertEqual(1, len(server_pids(z.dir)))
            form(z, "+ 2 2)", "=> "); z.wait_for_match(r"(?m)^4$"); z.wait_for_prompt()
            self.assertEqual(1, len(server_pids(z.dir)))
        finally:
            z.close()
        wait_until(lambda: not server_pids(z.dir), 8)

    def check_history_kept_at_exit(self, line, end):
        """Type line (its command still running, or ending the shell), end the shell
        with end(z), and wait for line to be in the history file."""
        z = ZshSession("bare1")
        hist = os.path.join(z.dir, "hist")
        try:
            z.send(ARGSHOW); z.wait_for_prompt()
            z.send(f"HISTFILE={hist} SAVEHIST=100\r"); z.wait_for_prompt()
            z.send(line + "\r")
            z.wait_for_match(r'(?m)^n=1 "3"$', timeout=40)
            end(z)

            def written():
                try:
                    with open(hist) as f:
                        return line in f.read().splitlines()
                except FileNotFoundError:
                    return False
            wait_until(written, 10)
        finally:
            z.close()
            wait_until(lambda: not server_pids(z.dir), 8)

    def test_history_kept_when_the_tab_closes_during_the_command(self):
        def hang_up(z):
            z.pump(0.5)
            os.kill(z.pid, signal.SIGHUP)
        self.check_history_kept_at_exit("argshow (+ 1 2); sleep 30", hang_up)

    def test_history_kept_when_the_line_exits(self):
        self.check_history_kept_at_exit("argshow (+ 1 2); exit", lambda z: None)

    def test_plain_lines_do_not_start_clojure(self):
        z = ZshSession("bare1")
        try:
            z.send("echo plain; ls (nope|none)* 2>/dev/null; echo done\r")
            z.wait_for_match(r"(?m)^done$"); z.wait_for_prompt()
            z.pump(1)
            self.assertEqual([], server_pids(z.dir))
        finally:
            z.close()


if __name__ == "__main__":
    unittest.main()
