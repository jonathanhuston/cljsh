"""End to end against the user's own zsh configuration (oh-my-zsh, a two-line
powerlevel10k prompt, zsh-autosuggestions, zsh-syntax-highlighting). Skipped
unless CLJSH_E2E_REAL=1, since it depends on what this machine's ~/.zshrc loads."""
import itertools
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import PLUGIN, ZshSession, form, form_slow, leftover_servers  # noqa: E402

# The cooked terminal's flag, not "-icanon".
COOKED = r"(?<![-\w])icanon\b"
# The prompt's first line for directory d: an optional icon (a lock for a
# directory the user cannot write), d, then maybe the right prompt.
PROMPT_TOP = r"(\S )?{}( {{2,}}\S.*)?"

_marks = itertools.count()

# Prints its argument count, then each argument double-quoted, joined by |.
ARGSHOW = "argshow() { print -r -- \"n=$# ${(j:|:)${(@qqq)@}}\" }\r"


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


class RealConfigBase(unittest.TestCase):
    """One shell with the real configuration, the plugin under test sourced as
    load says (see ZshSession); the first visit starts the process."""

    load = "prompt"

    @classmethod
    def setUpClass(cls):
        # The user's history file, as macOS's /etc/zshrc names it; the session
        # reports the one the user's configuration actually chose, and the two
        # must agree for this check to stand.
        cls.histfile = os.path.join(os.environ.get("ZDOTDIR") or os.path.expanduser("~"), ".zsh_history")
        cls.history_before = history_state(cls.histfile)
        cls.z = ZshSession("real", load=cls.load)
        try:
            if cls.z.user_histfile() != cls.histfile:
                raise AssertionError(f"the configuration's HISTFILE is {cls.z.user_histfile()!r}, "
                                     f"not {cls.histfile!r}: update this module's history check")
            # The plugin under test, not a cljsh plugin the configuration loads itself.
            cls.z.send("print -r -- plugin-from=${functions_source[_cljsh_line_finish]}\r")
            cls.z.wait_for_match(r"(?m)^plugin-from=" + re.escape(PLUGIN) + "$")
            cls.z.wait_for_prompt()
            form_slow(cls.z, "+ 0 0)", "=> ")
            cls.z.wait_for_match(r"(?m)^0$")
            cls.z.wait_for_prompt()
            cls.z.send(ARGSHOW); cls.z.wait_for_prompt()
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

    def run_line(self, typed, expected):
        """Type a line and Enter, wait for each expected whole line, then the prompt."""
        self.z.send(typed + "\r")
        for e in expected:
            self.z.wait_for_match(line(e))
        self.z.wait_for_prompt()


class InlineFormTests:
    """Inline forms in the real configuration: mixed into a RealConfigBase per load order."""

    def test_inline_form_runs_and_line_stays(self):
        z = self.z
        typed = "argshow a (+ 1234 5555) leg"
        self.run_line(typed, ['n=3 "a"|"6789"|"leg"'])
        # The transient prompt leaves "❯ " before the typed line, unchanged.
        self.assertEqual(1, sum(ln.endswith(typed) for ln in z.screen.lines()), z._dump())
        self.assertRegex(z.text(), r"(?m)^❯ " + re.escape(typed) + "$")
        self.assertNotIn("_cljsh_arg", z.text())

    def test_inline_history_is_the_typed_line(self):
        z = self.z
        self.run_line("argshow f (+ 2 2)", ['n=2 "f"|"4"'])
        self.run_line("fc -ln -1", ["argshow f (+ 2 2)"])
        self.assertNotIn("_cljsh_arg", z.text())

    def test_inline_history_file(self):
        z = self.z
        histfile = os.path.join(z.dir, "zdot", ".zsh_history")
        self.run_line("argshow h (+ 1 2)", ['n=2 "h"|"3"'])
        # The typed line is added to history after its command; under share_history
        # it reaches the file with the next entry (or when the shell exits).
        self.echo("after-inline-history")
        with open(histfile, "rb") as f:
            text = f.read().decode("utf-8", "replace")
        # An entry is the text after ": <start>:<elapsed>;" with extended_history.
        entries = [re.sub(r"^: \d+:\d+;", "", ln) for ln in text.split("\n")]
        self.assertIn("argshow h (+ 1 2)", entries, text)
        self.assertNotIn("_cljsh_arg", text)

    def test_inline_failure_stops_the_line(self):
        z = self.z
        z.send("argshow x (/ 1 0); echo also-not-run\r")
        z.wait_for_match(line("Divide by zero")); z.wait_for_prompt()
        self.assertIsNone(re.search(r"(?m)^n=", z.text()), z._dump())
        self.assertIsNone(re.search(r"(?m)^also-not-run$", z.text()), z._dump())
        lines = self.shown()
        self.assertRegex(lines[-2], "^" + PROMPT_TOP.format("~") + "$")
        self.assertRegex(lines[-1], r"^❯( {2,}\S.*)?$")

    def test_plain_line_unchanged(self):
        z = self.z
        self.run_line("echo plain-after-inline", ["plain-after-inline"])
        self.assertEqual(1, len(re.findall(line("plain-after-inline"), z.text())), z._dump())


@unittest.skipUnless(os.environ.get("CLJSH_E2E_REAL") == "1", "set CLJSH_E2E_REAL=1")
class RealConfigTests(InlineFormTests, RealConfigBase):
    """The plugin typed at the first prompt, after the configuration's own prompt has
    been drawn."""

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

    def test_glob_still_works(self):
        z = self.z
        d = os.path.join(z.dir, "globs")
        os.mkdir(d)
        open(os.path.join(d, "foo.txt"), "w").close()
        try:
            self.run_line(f"builtin cd -q {d}", [])
            self.run_line("print -l (foo|bar)*.txt", ["foo.txt"])
        finally:
            self.run_line("builtin cd -q ~", [])


@unittest.skipUnless(os.environ.get("CLJSH_E2E_REAL") == "1", "set CLJSH_E2E_REAL=1")
class RealConfigZshrcLoadTests(InlineFormTests, RealConfigBase):
    """The plugin sourced at the end of .zshrc, before the first prompt, as the user's
    own setup does."""

    load = "zshrc"


if __name__ == "__main__":
    unittest.main()
