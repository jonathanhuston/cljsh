"""End to end: escape hatches. Ctrl-C twice kills a runaway Clojure process, and
every way the process can die or fail to start leaves a sane zsh prompt."""
import itertools
import os
import re
import signal
import subprocess
import sys
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import ZshSession, alive, form, form_slow, leftover_servers, wait_until  # noqa: E402

KILLED = ("cljsh: Clojure process killed (it did not respond to Ctrl-C). "
          "Definitions in this tab are lost; the next ( starts a fresh one.")
LOST = "cljsh: lost contact with the Clojure process. The next ( starts a fresh one."
# The editor echoes each Ctrl-C.
INTERRUPTED = r"(?m)^(\^C)*Interrupted\.$"
# The cooked terminal's flag, not "-icanon".
COOKED = r"(?<![-\w])icanon\b"


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


def line(text):
    """A regex for text alone on a rendered line."""
    return r"(?m)^" + re.escape(text) + r"$"


_marks = itertools.count()


def pid(z):
    """The pid zsh knows for its process. The marker is new each time, so an older
    answer still on the screen (or the typed command) cannot match."""
    n = next(_marks)
    z.send(f"echo pid-{n}=$_cljsh_pid\r")
    p = int(z.wait_for_match(rf"(?m)^pid-{n}=(\d+)$").group(1))
    z.wait_for_prompt()
    return p


def start(z, text):
    """Start evaluating text in a visit. The editor may show its line before it
    takes keys, and a Ctrl-C it reads drops the keys typed before it, so wait
    until the typed line is shown, then give the evaluation time to begin."""
    z.send("("); z.wait_for_editor(); z.send(text + "\r")
    z.wait_for_match(r"(?m)^user=> \(" + re.escape(text) + "$"); time.sleep(0.5)


class EscapeTests(unittest.TestCase):
    """One shell; several tests kill its process on purpose, so each test begins
    by making sure a process is up (starting one may take a while)."""

    @classmethod
    def setUpClass(cls):
        # Wide enough that the killed message is not wrapped.
        cls.z = ZshSession("bare1", cols=200)

    @classmethod
    def tearDownClass(cls):
        cls.z.close()

    def setUp(self):
        z = self.z
        z.clear()
        form_slow(z, "+ 0 1)", "=> "); z.wait_for_match(r"(?m)^1$"); z.wait_for_prompt()
        z.clear()

    def test_polite_interrupt_keeps_the_process(self):
        z = self.z
        form(z, "def keep-me 1)", "=> "); z.wait_for_match(line("#'user/keep-me")); z.wait_for_prompt()
        before = pid(z)
        start(z, "Thread/sleep 60000)")
        z.send("\x03"); z.wait_for_match(INTERRUPTED); z.wait_for_prompt()
        self.assertEqual(before, pid(z))
        form(z, "inc keep-me)", "=> "); z.wait_for_match(r"(?m)^2$"); z.wait_for_prompt()

    def test_interrupting_a_command_stops_the_whole_form(self):
        z = self.z
        before = pid(z)
        start(z, 'doseq [n [1 2 3]] (sh sleep 30) (println "after" n))')
        time.sleep(0.5); z.send("\x03"); z.wait_for_match(INTERRUPTED); z.wait_for_prompt(timeout=5)
        self.assertNotIn("after 1", z.text()); self.assertEqual(before, pid(z))

    def test_second_ctrl_c_kills_a_runaway(self):
        z = self.z
        form(z, "def doomed 1)", "=> "); z.wait_for_match(line("#'user/doomed")); z.wait_for_prompt()
        before = pid(z)
        start(z, "loop [] (recur))")
        z.send("\x03"); time.sleep(1.3); z.send("\x03")
        z.wait_for_match(line(KILLED)); z.wait_for_prompt()
        self.assertRegex(z.text(), r"(?m)^user=> \(loop \[\] \(recur\)\)\n" + re.escape(KILLED) + "$")
        wait_until(lambda: not alive(before), 5)
        self.assertFalse(os.path.exists(os.path.join(z.dir, f"cljsh-{os.getuid()}", f"{z.pid}.sock")))
        z.send("("); z.wait_for_editor(timeout=40); z.send("resolve 'doomed)\r")
        z.wait_for_match(r"(?m)^nil$"); z.wait_for_prompt()
        self.assertNotEqual(before, pid(z))

    def test_double_tap(self):
        # Two Ctrl-Cs at once, during one evaluation: one report, and the
        # process stays.
        z = self.z
        before = pid(z)
        start(z, "Thread/sleep 60000)")
        z.send("\x03"); z.send("\x03")
        z.wait_for_match(INTERRUPTED); z.pump(0.5); z.wait_for_prompt()
        self.assertEqual(1, len(re.findall(INTERRUPTED, z.text())))
        self.assertNotIn("did not respond", z.text()); self.assertEqual(before, pid(z))
        form(z, "+ 8 8)", "=> "); z.wait_for_match(r"(?m)^16$"); z.wait_for_prompt()

    def test_the_second_counts_from_the_first(self):
        # A Ctrl-C under a second after the first is passed on; one a second or
        # more after the first kills, though under a second after the one before.
        z = self.z
        before = pid(z)
        start(z, "loop [] (recur))")
        z.send("\x03"); first = time.monotonic()
        time.sleep(0.7); z.send("\x03")
        z.pump(0.25); self.assertNotIn("did not respond", z.text()); self.assertTrue(alive(before))
        time.sleep(max(0.0, first + 1.3 - time.monotonic())); z.send("\x03")
        z.wait_for_match(line(KILLED)); z.wait_for_prompt()
        wait_until(lambda: not alive(before), 5)

    def test_mashed_ctrl_c_counts(self):
        # Ctrl-Cs read together are one Ctrl-C, for the kill too.
        z = self.z
        before = pid(z)
        start(z, "loop [] (recur))")
        z.send("\x03\x03"); time.sleep(1.3); z.send("\x03\x03\x03")
        z.wait_for_match(line(KILLED)); z.wait_for_prompt()
        wait_until(lambda: not alive(before), 5)

    def test_escape_heavy_output(self):
        # Thousands of escape sequences in one go are relayed promptly.
        z = self.z
        started = time.monotonic()
        form(z, 'print (apply str (repeat 5000 "\\u001b[K")) "x")', "=> ")
        z.wait_for_match(r"(?m)^ ?xnil$", timeout=5); z.wait_for_prompt(timeout=5)
        self.assertLess(time.monotonic() - started, 5)

    def test_process_killed_from_outside(self):
        z = self.z
        # Once it is gone: a ( typed while it is still dying can connect to it
        # just before its socket closes, and then loses contact.
        before = pid(z); os.kill(before, signal.SIGKILL); wait_until(lambda: not alive(before), 5)
        form_slow(z, "+ 5 5)", "=> "); z.wait_for_match(r"(?m)^10$"); z.wait_for_prompt()
        self.assertNotEqual(before, pid(z))

    def test_process_exits_mid_visit(self):
        z = self.z
        z.send("("); z.wait_for_editor(); z.send("System/exit 0)\r")
        z.wait_for_match(line(LOST)); z.wait_for_prompt()
        # On the line after the editor's, not one further down.
        self.assertRegex(z.text(), r"(?m)^user=> \(System/exit 0\)\n" + re.escape(LOST) + "$")
        z.send("stty -a | head -2\r"); z.wait_for_match(COOKED); z.wait_for_prompt()
        self.assertNotIn("-icanon", z.text())
        form_slow(z, "+ 6 6)", "=> "); z.wait_for_match(r"(?m)^12$"); z.wait_for_prompt()

    def test_stale_socket_file(self):
        z = self.z
        before = pid(z); os.kill(before, signal.SIGKILL); wait_until(lambda: not alive(before), 5)
        z.send("touch $_cljsh_sock && echo stale-''sock-left\r")
        z.wait_for_match(r"(?m)^stale-sock-left$"); z.wait_for_prompt()
        form_slow(z, "+ 7 7)", "=> "); z.wait_for_match(r"(?m)^14$"); z.wait_for_prompt()

    def test_memory_is_bounded(self):
        z = self.z
        form(z, "+ 1 1)", "=> "); z.wait_for_match(r"(?m)^2$"); z.wait_for_prompt()
        rss_kb = int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(pid(z))]))
        self.assertLess(rss_kb, 300 * 1024)


class StartTests(unittest.TestCase):
    """Each in a fresh shell of its own."""

    def test_start_failure_message(self):
        # Wide enough that the message, with its log path, is not wrapped.
        z = ZshSession("bare1", env={"CLJSH_JVM_OPTS": "-XX:NoSuchOption", "CLJSH_START_TIMEOUT": "10"},
                       cols=250)
        try:
            z.send("(")
            m = z.wait_for_match(r"(?m)^cljsh: Clojure did not start \(see (/\S+\.log)\)\.$", timeout=20)
            self.assertEqual(os.path.join(z.dir, f"cljsh-{os.getuid()}", f"{z.pid}.log"), m.group(1))
            z.wait_for_prompt()
            z.send("echo still-''alive\r"); z.wait_for_match(r"(?m)^still-alive$")
        finally:
            z.close()

    def test_ctrl_c_while_starting(self):
        z = ZshSession("bare1")
        try:
            z.send("("); z.wait_for("cljsh: starting Clojure…", timeout=5)
            # Well under the time the process takes to start (1.3 s or more).
            sent = time.monotonic(); z.send("\x03")
            z.wait_for_prompt(timeout=0.7)
            self.assertLess(time.monotonic() - sent, 0.7)
            self.assertNotIn("starting Clojure", z.text())
            self.assertNotIn("=> (", z.text())     # the editor was never drawn
            starting = pid(z)
            self.assertTrue(alive(starting))       # left alone to finish starting
            z.send("echo zsh-''works\r"); z.wait_for_match(r"(?m)^zsh-works$"); z.wait_for_prompt()
            form_slow(z, "+ 20 22)", "=> "); z.wait_for_match(r"(?m)^42$"); z.wait_for_prompt()
            self.assertEqual(starting, pid(z))
        finally:
            z.close()


if __name__ == "__main__":
    unittest.main()
