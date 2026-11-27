"""End to end against the user's own zsh configuration (oh-my-zsh, a two-line
powerlevel10k prompt, zsh-autosuggestions, zsh-syntax-highlighting). Skipped
unless CLJSH_E2E_REAL=1, since it depends on what this machine's ~/.zshrc loads."""
import itertools
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import ZshSession, form, form_slow, leftover_servers  # noqa: E402

# The cooked terminal's flag, not "-icanon".
COOKED = r"(?<![-\w])icanon\b"
# The prompt's first line for directory d: an optional icon (a lock for a
# directory the user cannot write), d, then maybe the right prompt.
PROMPT_TOP = r"(\S )?{}( {{2,}}\S.*)?"

_marks = itertools.count()


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


def history_state(path):
    """Size and modification time of a file, or None when there is none."""
    try:
        st = os.stat(path)
    except FileNotFoundError:
        return None
    return (st.st_size, st.st_mtime_ns)


def line(text):
    """A regex for text alone on a rendered line."""
    return r"(?m)^" + re.escape(text) + r"$"


@unittest.skipUnless(os.environ.get("CLJSH_E2E_REAL") == "1", "set CLJSH_E2E_REAL=1")
class RealConfigTests(unittest.TestCase):
    """One shell with the real configuration; the first visit starts the process."""

    @classmethod
    def setUpClass(cls):
        # The user's history file, as macOS's /etc/zshrc names it; the session
        # reports the one the user's configuration actually chose, and the two
        # must agree for this check to stand.
        cls.histfile = os.path.join(os.environ.get("ZDOTDIR") or os.path.expanduser("~"), ".zsh_history")
        cls.history_before = history_state(cls.histfile)
        cls.z = ZshSession("real")
        try:
            if cls.z.user_histfile() != cls.histfile:
                raise AssertionError(f"the configuration's HISTFILE is {cls.z.user_histfile()!r}, "
                                     f"not {cls.histfile!r}: update this module's history check")
            form_slow(cls.z, "+ 0 0)", "=> ")
            cls.z.wait_for_match(r"(?m)^0$")
            cls.z.wait_for_prompt()
        except BaseException:
            cls.z.close()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.z.close()
        if history_state(cls.histfile) != cls.history_before:
            raise AssertionError(f"the user's history file {cls.histfile} changed during the tests")

    def setUp(self):
        self.z.clear()

    def shown(self):
        """The rendered non-blank lines."""
        return [ln for ln in self.z.screen.lines() if ln.strip()]

    def echo(self, text):
        """Run echo text in zsh and wait for its output and the next prompt."""
        self.z.send(f"echo {text}\r"); self.z.wait_for_match(line(text)); self.z.wait_for_prompt()

    def test_results_visible_and_prompt_follows_cd(self):
        z = self.z
        try:
            results = [line("1001000"), line("said-hello"), line("Divide by zero")]
            form_slow(z, "* 1000 1001)", "=> "); z.wait_for_match(results[0]); z.wait_for_prompt()
            form(z, 'println "said-hello")', "=> "); z.wait_for_match(results[1]); z.wait_for_prompt()
            form(z, "/ 1 0)", "=> "); z.wait_for_match(results[2]); z.wait_for_prompt()
            form(z, 'cd "/usr/local")', "=> "); z.wait_for_match(line('"/usr/local"')); z.wait_for_prompt()
            # The theme's prompt, drawn after the visit, shows the new directory.
            self.assertRegex(self.shown()[-2], "^" + PROMPT_TOP.format(re.escape("/usr/local")) + "$")
            z.send("pwd\r"); z.wait_for_match(line("/usr/local")); z.wait_for_prompt()
            self.echo("zsh-still-works")
            # Still there once later prompts have been drawn.
            for r in results:
                self.assertRegex(z.text(), r)
        finally:
            z.send("builtin cd -q ~\r"); z.wait_for_prompt()

    def test_ordinary_typing_untouched(self):
        z = self.z
        z.send("echo 'x(y'\r"); z.wait_for_match(r"(?m)^x\(y$"); z.wait_for_prompt()
        # ( typed after a space at the start of a line is ordinary too.
        z.send(" (echo in-subshell)\r"); z.wait_for_match(line("in-subshell")); z.wait_for_prompt()
        self.assertNotIn("=> (", z.text())

    def test_ctrl_c_at_the_editor_returns_to_the_prompt(self):
        z = self.z
        z.send("("); z.wait_for_editor(); z.send("\x03"); z.wait_for_prompt()
        lines = self.shown()
        # The editor's line is left alone, and the two-line prompt follows it.
        self.assertRegex(lines[-3], r"^user=> \((\^C)?$")
        self.assertRegex(lines[-2], "^" + PROMPT_TOP.format("~") + "$")
        self.echo("back-at-zsh")

    def test_terminal_sane_after_visits(self):
        z = self.z
        form(z, "+ 1 1)", "=> "); z.wait_for_match(line("2")); z.wait_for_prompt()
        z.send("("); z.wait_for_editor(); z.send("\x03"); z.wait_for_prompt()
        z.clear()
        z.send("stty -a | head -2\r"); z.wait_for_match(COOKED); z.wait_for_prompt()
        self.assertNotIn("-icanon", z.text())

    def test_autosuggestions_after_a_visit(self):
        z = self.z
        n = next(_marks)
        z.send(f"print -r -- autosuggest-{n}=${{+functions[_zsh_autosuggest_start]}}\r")
        loaded = z.wait_for_match(rf"(?m)^autosuggest-{n}=([01])$").group(1) == "1"
        z.wait_for_prompt()
        if not loaded:
            self.skipTest("zsh-autosuggestions is not loaded by this configuration")
        self.echo("suggested-cmd-1")
        z.clear()
        form(z, "+ 2 3)", "=> "); z.wait_for_match(line("5")); z.wait_for_prompt()
        # Only "echo sugg" is typed: the rest of the line is the suggestion.
        z.send("echo sugg")
        z.wait_for_match(r"(?m)^❯ echo suggested-cmd-1( {2,}\S.*)?$")
        # Ctrl-E accepts it; Enter runs it.
        z.send("\x05\r"); z.wait_for_match(line("suggested-cmd-1")); z.wait_for_prompt()
        # A command typed in full is run as typed.
        self.echo("typed-after-visit")


if __name__ == "__main__":
    unittest.main()
