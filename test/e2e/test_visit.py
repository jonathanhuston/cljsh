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
            form(cls.z, "+ 0 0)", "0", timeout=FIRST_USE)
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
        form(z, "* 1000 1001)", "1001000"); z.wait_for_prompt()
        form(z, 'println "said-hello")', "said-hello"); z.wait_for_prompt()
        form(z, "/ 1 0)", "Divide by zero"); z.wait_for_prompt()
        z.send("echo zsh-still-works\r"); z.wait_for("zsh-still-works")
        for s in ["1001000", "said-hello", "nil", "Divide by zero"]:
            self.assertIn(s, z.text())

    def test_paren_elsewhere_is_ordinary(self):
        z = self.z
        z.send("echo 'x(y'\r"); z.wait_for("x(y")
        z.send(" (echo in-subshell)\r"); z.wait_for("in-subshell")
        z.send("echo \\\r"); z.send("(\x15\x03")          # "(" at a continuation prompt
        z.send("echo done-typing\r"); z.wait_for("done-typing")
        self.assertNotIn("=> (", z.text())

    def test_pasted_form_stays_zsh(self):
        z = self.z
        z.send("\x1b[200~(+ 1 2)\x1b[201~"); z.wait_for("(+ 1 2)")
        self.assertNotIn("=> (", z.text()); z.send("\x15")

    def test_leaving(self):
        z = self.z
        for keys in ["\x03", "\x04", "\x7f"]:
            z.send("("); z.wait_for("=> ("); z.send(keys); z.wait_for_prompt()
            lines = [ln for ln in z.screen.lines() if ln.strip()]
            # The editor's line is left alone, and the prompt starts on a line of its own.
            prompt_lines = ["TOPLINE", z.prompt] if self.mode == "bare2" else [z.prompt]
            self.assertEqual(prompt_lines, lines[-len(prompt_lines):])
            self.assertRegex(lines[-len(prompt_lines) - 1], r"^user=> \((\^C)?$")
            z.clear()
        z.send("echo back\r"); z.wait_for("back")

    def test_cd_shows_in_next_prompt(self):
        z = self.z
        try:
            z.send("PS1='%~ ZSH> '\r"); z.wait_for_prompt()
            form(z, 'cd "/usr/local")', "=> "); z.wait_for_match(r'(?m)^"/usr/local"$')
            z.wait_for("/usr/local ZSH>")
            z.send("pwd\r"); z.wait_for_match(r"(?m)^/usr/local$")
        finally:
            self._restore_prompt()

    def test_shell_context(self):
        z = self.z
        z.send("alias hello-alias='echo from-alias'\r")
        form(z, "sh hello-alias)", "from-alias"); z.wait_for_prompt()
        form(z, 'setenv "CLJSH_E2E" "yes")', "=> "); z.wait_for_match(r'(?m)^"yes"$'); z.wait_for_prompt()
        z.send("echo var=$CLJSH_E2E\r"); z.wait_for("var=yes")
        z.send("export FROM_ZSH=é-value\r"); form(z, 'getenv "FROM_ZSH")', '"é-value"'); z.wait_for_prompt()
        z.send("("); z.wait_for("=> ("); z.send('sh "echo ready; read line; echo got:$line")\r')
        # Typed once the command runs: keys typed before then go to Clojure.
        z.wait_for_match(r"(?m)^ready$"); z.send("abc\r"); z.wait_for("got:abc"); z.wait_for_prompt()
        self.assertRegex(z.text(), r"(?m)^abc$")      # echoed by a cooked terminal

    def test_context_carries_every_exported_variable(self):
        z = self.z
        z.send("export CLJSH_NL=$'one\\ntwo ✓'\r")
        form(z, 'getenv "CLJSH_NL")', '"one\\ntwo ✓"'); z.wait_for_prompt()

    def test_multibyte_and_spaces(self):
        z = self.z
        form(z, 'str "héllo ✓")', "=> "); z.wait_for_match(r'(?m)^"héllo ✓"$'); z.wait_for_prompt()
        z.send("mkdir -p $TMPDIR/sp\\ ace && cd $TMPDIR/sp\\ ace && echo inside > f.txt\r")
        form(z, 'slurp "f.txt")', '"inside\\n"')

    def test_exit_status_and_terminal_untouched(self):
        z = self.z
        try:
            z.send("PS1='[%?] ZSH> '\r"); z.send("false\r"); z.wait_for("[1] ZSH>")
            form(z, "+ 1 1)", "2"); z.wait_for_prompt()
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
            form(z, "+ 3 4)", "7"); z.wait_for_prompt()
            z.send("print -r -- saw=$e2e_saw first=$precmd_functions[1]\r")
            z.wait_for("saw=1 first=_cljsh_precmd")
        finally:
            z.send("precmd_functions=(${precmd_functions:#e2e_hook})\r"); z.wait_for_prompt()

    def test_prompt_after_output_without_newline(self):
        z = self.z
        form(z, 'print "no-newline")', "no-newline"); z.wait_for_prompt()
        last = [ln for ln in z.screen.lines() if ln.strip()][-1]
        self.assertEqual(z.prompt, last.strip())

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
            z.wait_for("42", timeout=FIRST_USE); z.wait_for_prompt()
            self.assertNotIn("starting Clojure", z.text())
            # The keys typed early were not echoed: the line shows once, in the editor.
            self.assertEqual(1, z.text().count("+ 40 2"))
        finally:
            z.close()

    def test_resize_while_editing(self):
        z = self.z
        try:
            z.send("("); z.wait_for("=> ("); z.send("+ 2"); z.resize(40, 120); z.send(" 2)\r"); z.wait_for("4")
            z.wait_for_prompt()
            z.send("echo size=$LINES,$COLUMNS\r"); z.wait_for("size=40,120")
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
