"""End to end: ( at an empty zsh prompt hands the terminal to Clojure for one line."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import ZshSession, form, leftover_servers  # noqa: E402

# Waits that may include starting the process.
FIRST_USE = 40


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


class VisitTests:
    """Run in one shell per prompt style (mode); the first visit starts the process."""
    mode = None

    @classmethod
    def setUpClass(cls):
        cls.z = ZshSession(cls.mode)
        try:
            form(cls.z, "+ 0 0)", "=> ", timeout=FIRST_USE)
            cls.z.wait_for_match(r"(?m)^0$")
            cls.z.wait_for_prompt()
        except BaseException:
            cls.z.close()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.z.close()

    def setUp(self):
        self.z.clear()

    def test_results_stay_on_screen(self):
        z = self.z
        # Each result on a line of its own, which the typed line cannot match.
        results = [r"(?m)^1001000$", r"(?m)^said-hello$", r"(?m)^nil$", r"(?m)^Divide by zero$"]
        form(z, "* 1000 1001)", "=> "); z.wait_for_match(results[0]); z.wait_for_prompt()
        form(z, 'println "said-hello")', "=> "); z.wait_for_match(results[1]); z.wait_for_prompt()
        form(z, "/ 1 0)", "=> "); z.wait_for_match(results[3]); z.wait_for_prompt()
        z.send("echo zsh-still-works\r"); z.wait_for_match(r"(?m)^zsh-still-works$"); z.wait_for_prompt()
        # Still there once later prompts have been drawn.
        for r in results:
            self.assertRegex(z.text(), r)

    def test_paren_elsewhere_is_ordinary(self):
        z = self.z
        z.send("echo 'x(y'\r"); z.wait_for_match(r"(?m)^x\(y$")
        z.send(" (echo in-subshell)\r"); z.wait_for_match(r"(?m)^in-subshell$")
        # "(" at a continuation prompt is an ordinary character.
        z.send("echo \\\r"); z.wait_for_match(r"(?m)^> $|^>$")
        z.send("("); z.wait_for_match(r"(?m)^> ?\($")
        z.send("\x15\x03"); z.wait_for_prompt()
        z.send("echo done-typing\r"); z.wait_for_match(r"(?m)^done-typing$")
        self.assertNotIn("=> (", z.text())

    def test_paren_in_history_search(self):
        z = self.z
        z.send("bindkey '^R' history-incremental-search-backward; echo 'isearch(probe)'\r")
        z.wait_for_match(r"(?m)^isearch\(probe\)$"); z.wait_for_prompt()
        z.clear()
        # ( is part of what is searched for, first in the search or later.
        z.send("\x12(probe)"); z.wait_for_match(r"(?m)^bck-i-search: \(probe\)_$")
        z.send("\r"); z.wait_for_match(r"(?m)^isearch\(probe\)$"); z.wait_for_prompt()
        self.assertNotIn("=> (", z.text())

    def test_paren_in_the_minibuffer_is_ordinary(self):
        z = self.z
        z.send("autoload -Uz read-from-minibuffer; zle -N read-from-minibuffer; "
               "bindkey '^Xm' read-from-minibuffer\r"); z.wait_for_prompt()
        z.send("\x18m(mini"); z.wait_for_match(r"(?m)^\? \(mini$")
        z.send("\r\x15"); z.wait_for_prompt()
        z.send("echo after-''minibuffer\r"); z.wait_for_match(r"(?m)^after-minibuffer$"); z.wait_for_prompt()
        self.assertNotIn("=> (", z.text())

    def test_url_quote_magic_still_quotes(self):
        # oh-my-zsh installs url-quote-magic as self-insert.
        z = self.z
        z.send("autoload -Uz url-quote-magic; zle -N self-insert url-quote-magic\r"); z.wait_for_prompt()
        try:
            z.send("echo http://x.org/a(b)")
            z.wait_for_match(r"(?m)^ZSH> echo http://x\.org/a\\\(b\\\)$")
        finally:
            z.send("\x15zle -A .self-insert self-insert\r"); z.wait_for_prompt()

    def test_paren_works_after_precmd_hooks_are_reset(self):
        # As a framework may do, after the plugin was sourced.
        z = self.z
        z.send("precmd_functions=()\r"); z.wait_for_prompt()
        form(z, "+ 9 9)", "=> "); z.wait_for_match(r"(?m)^18$"); z.wait_for_prompt()

    def test_process_does_not_hold_the_terminal(self):
        # The first visit started the process, with the terminal open.
        z = self.z
        z.send("print -r -- tty-fds=$(lsof -a -p $_cljsh_pid -F n 2>/dev/null | grep -c '^n/dev/tty')\r")
        z.wait_for_match(r"(?m)^tty-fds=0$"); z.wait_for_prompt()

    def test_pasted_form_stays_zsh(self):
        z = self.z
        z.send("\x1b[200~(+ 1 2)\x1b[201~"); z.wait_for("(+ 1 2)")
        self.assertNotIn("=> (", z.text()); z.send("\x15")

    def test_leaving(self):
        z = self.z
        for keys in ["\x03", "\x04", "\x7f"]:
            z.send("("); z.wait_for_editor(); z.send(keys); z.wait_for_prompt()
            lines = [ln for ln in z.screen.lines() if ln.strip()]
            # The editor's line is left alone, and the prompt starts on a line of its own.
            prompt_lines = ["TOPLINE", z.prompt] if self.mode == "bare2" else [z.prompt]
            self.assertEqual(prompt_lines, lines[-len(prompt_lines):])
            self.assertRegex(lines[-len(prompt_lines) - 1], r"^user=> \((\^C)?$")
            z.clear()
        z.send("echo back\r"); z.wait_for_match(r"(?m)^back$")

    def test_cd_shows_in_next_prompt(self):
        z = self.z
        try:
            z.send("PS1='%~ ZSH> '\r"); z.wait_for_prompt()
            form(z, 'cd "/usr/local")', "=> "); z.wait_for_match(r'(?m)^"/usr/local"$')
            z.wait_for("/usr/local ZSH>")
            z.send("pwd\r"); z.wait_for_match(r"(?m)^/usr/local$")
        finally:
            self._restore_prompt()

    def test_cd_result_is_only_the_directory(self):
        # What cd prints (cd -, a chpwd hook) is shown, and is not the result.
        z = self.z
        z.send("e2e_cd_hook() { echo chpwd-said }; chpwd_functions+=(e2e_cd_hook); builtin cd -q /tmp\r")
        z.wait_for_prompt()
        try:
            form(z, 'cd "/usr/local")', "=> "); z.wait_for_match(r'(?m)^"/usr/local"$')
            self.assertRegex(z.text(), r"(?m)^chpwd-said$"); z.wait_for_prompt()
            form(z, 'cd "-")', "=> "); z.wait_for_match(r'(?m)^"/tmp"$'); z.wait_for_prompt()
            z.send("print -r -- now-in=$PWD\r"); z.wait_for_match(r"(?m)^now-in=/tmp$"); z.wait_for_prompt()
        finally:
            z.send("chpwd_functions=(${chpwd_functions:#e2e_cd_hook})\r")
            self._restore_prompt()

    def test_shell_context(self):
        z = self.z
        z.send("alias hello-alias='echo from-alias'\r")
        form(z, "sh hello-alias)", "=> "); z.wait_for_match(r"(?m)^from-alias$"); z.wait_for_prompt()
        form(z, 'setenv "CLJSH_E2E" "yes")', "=> "); z.wait_for_match(r'(?m)^"yes"$'); z.wait_for_prompt()
        z.send("echo var=$CLJSH_E2E\r"); z.wait_for_match(r"(?m)^var=yes$")
        z.send("export FROM_ZSH=é-value\r")
        form(z, 'getenv "FROM_ZSH")', "=> "); z.wait_for_match(r'(?m)^"é-value"$'); z.wait_for_prompt()
        z.send("("); z.wait_for_editor(); z.send('sh "echo ready; read line; echo got:$line")\r')
        # Typed once the command runs: keys typed before then go to Clojure.
        z.wait_for_match(r"(?m)^ready$"); z.send("abc\r"); z.wait_for_match(r"(?m)^got:abc$"); z.wait_for_prompt()
        self.assertRegex(z.text(), r"(?m)^abc$")      # echoed by a cooked terminal

    def test_capture_request_reads_the_terminal(self):
        z = self.z
        z.send("("); z.wait_for_editor()
        z.send('sh-str "echo ready >/dev/tty; read line; echo got:$line")\r')
        z.wait_for_match(r"(?m)^ready$"); z.send("xyz\r")
        z.wait_for_match(r'(?m)^"got:xyz"$'); z.wait_for_prompt()

    def test_context_carries_every_exported_variable(self):
        z = self.z
        z.send("export CLJSH_NL=$'one\\ntwo ✓'\r")
        form(z, 'getenv "CLJSH_NL")', "=> "); z.wait_for_match(r'(?m)^"one\\ntwo ✓"$'); z.wait_for_prompt()

    def test_multibyte_and_spaces(self):
        z = self.z
        form(z, 'str "héllo ✓")', "=> "); z.wait_for_match(r'(?m)^"héllo ✓"$'); z.wait_for_prompt()
        z.send("mkdir -p $TMPDIR/sp\\ ace && cd $TMPDIR/sp\\ ace && echo inside > f.txt\r")
        form(z, 'slurp "f.txt")', "=> "); z.wait_for_match(r'(?m)^"inside\\n"$'); z.wait_for_prompt()

    def test_exit_status_and_terminal_untouched(self):
        z = self.z
        try:
            z.send("PS1='[%?] ZSH> '\r"); z.send("false\r"); z.wait_for("[1] ZSH>")
            form(z, "+ 1 1)", "=> "); z.wait_for_match(r"(?m)^2$"); z.wait_for_prompt()
            self.assertEqual("[1] ZSH>", [ln for ln in z.screen.lines() if ln.strip()][-1])
            z.clear(); z.send("stty -a | head -2\r"); z.wait_for("icanon"); self.assertNotIn("-icanon", z.text())
        finally:
            self._restore_prompt()

    def test_other_precmd_hooks_keep_status(self):
        z = self.z
        # A hook placed ahead of cljsh's, recording the status it sees.
        z.send("e2e_hook() { e2e_saw=$? }; precmd_functions=(e2e_hook $precmd_functions)\r")
        try:
            z.send("false\r"); z.wait_for_prompt()
            form(z, "+ 3 4)", "=> "); z.wait_for_match(r"(?m)^7$"); z.wait_for_prompt()
            z.send("print -r -- saw=$e2e_saw first=$precmd_functions[1]\r")
            z.wait_for("saw=1 first=_cljsh_precmd")
        finally:
            z.send("precmd_functions=(${precmd_functions:#e2e_hook})\r"); z.wait_for_prompt()

    def test_other_hooks_survive_ksh_arrays(self):
        z = self.z
        z.send("e2e_k() { (( e2e_k_runs++ )) }; precmd_functions+=(e2e_k); setopt ksh_arrays\r")
        try:
            z.send("print -r -- before=$e2e_k_runs\r")
            before = int(z.wait_for_match(r"(?m)^before=(\d+)$").group(1)); z.wait_for_prompt()
            form(z, "+ 5 6)", "=> "); z.wait_for_match(r"(?m)^11$"); z.wait_for_prompt()
            z.send("print -r -- after=$e2e_k_runs\r")
            # Once after the print command, once after the visit.
            z.wait_for_match(rf"(?m)^after={before + 2}$")
        finally:
            z.send("setopt no_ksh_arrays; precmd_functions=(${precmd_functions:#e2e_k})\r"); z.wait_for_prompt()

    def test_prompt_after_output_without_newline(self):
        # The server ends what it shows with a newline (the value is printed
        # after the output), so this checks the prompt starts on a line of its own.
        z = self.z
        form(z, 'print "no-newline-xyz")', "=> "); z.wait_for_match(r"(?m)^no-newline-xyznil$"); z.wait_for_prompt()
        lines = [ln for ln in z.screen.lines() if ln.strip()]
        prompt_lines = ["TOPLINE", z.prompt] if self.mode == "bare2" else [z.prompt]
        self.assertEqual(["no-newline-xyznil"] + prompt_lines, lines[-len(prompt_lines) - 1:])

    def test_ctrl_c_ends_the_shell_command_not_the_visit(self):
        z = self.z
        for cmd in ['sh "echo go; sleep 30"', 'sh "echo go; while true; do :; done"', 'sh "echo go; read x"',
                    'do (sh "echo go; while :; do :; done; echo not-reached") (println "not-reached")']:
            z.clear()
            form(z, cmd + ")", "=> "); z.wait_for_match(r"(?m)^go$")
            z.send("\x03"); z.wait_for("Interrupted."); z.wait_for_prompt()
            self.assertNotRegex(z.text(), r"(?m)^not-reached$")
        z.send("stty -a | head -2\r"); z.wait_for("icanon"); self.assertNotIn("-icanon", z.text())

    def test_typing_before_the_process_is_ready(self):
        z = ZshSession(self.mode)
        try:
            z.send("(+ 40 2)\r"); z.wait_for("cljsh: starting Clojure…", timeout=5)
            z.wait_for_match(r"(?m)^42$", timeout=FIRST_USE); z.wait_for_prompt()
            self.assertNotIn("starting Clojure", z.text())
            # The keys typed early were not echoed: the line shows once, in the editor.
            self.assertEqual(1, z.text().count("+ 40 2"))
        finally:
            z.close()

    def test_resize_while_editing(self):
        z = self.z
        try:
            z.send("("); z.wait_for_editor(); z.send("+ 2"); z.resize(40, 120); z.send(" 2)\r")
            z.wait_for_match(r"(?m)^4$"); z.wait_for_prompt()
            z.send("echo size=$LINES,$COLUMNS\r"); z.wait_for_match(r"(?m)^size=40,120$")
            # The editor learns of a resize while it is open: a 114-column line,
            # wider than the old width (100) but not the new one (120), is drawn
            # on one row. Without the W frame its redraw is garbled.
            z.resize(30, 100); z.clear()
            z.send("("); z.wait_for_editor(); z.resize(40, 120)
            z.send('str "' + "a" * 95 + '" "b")')
            z.wait_for_match(r'(?m)^user=> \(str "a{95}" "b"\)$')
            z.send("\r"); z.wait_for_match(r'(?m)^"a{95}b"$'); z.wait_for_prompt()
        finally:
            z.resize(30, 100)

    def _restore_prompt(self):
        z = self.z
        z.send("PS1=$'TOPLINE\\nZSH> '\r" if self.mode == "bare2" else "PS1='ZSH> '\r")
        z.send("builtin cd -q ~\r")
        z.clear()


class VisitTestsBare1(VisitTests, unittest.TestCase):
    mode = "bare1"


class VisitTestsBare2(VisitTests, unittest.TestCase):
    mode = "bare2"


if __name__ == "__main__":
    unittest.main()
