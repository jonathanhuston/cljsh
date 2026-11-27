"""End to end: cljsh-eval and the Clojure process's lifecycle, in a real zsh."""
import os
import subprocess
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import PLUGIN, ZshSession, alive, leftover_servers, wait_until  # noqa: E402


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


class EvalTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.z = ZshSession("bare1")
        try:
            # The first use starts the process, which takes several seconds.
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

    def test_prints_result_and_status(self):
        z = self.z
        z.send("cljsh-eval '(+ 1 2)'; echo status=$?\r"); z.wait_for("status=0")
        self.assertIn("3", z.lines_between("cljsh-eval '(+ 1 2)'", "status=0"))

    def test_exception_status(self):
        z = self.z
        z.send("cljsh-eval '(/ 1 0)'; echo status=$?\r"); z.wait_for("status=1")
        self.assertIn("Divide by zero", z.text())

    def test_state_is_shared(self):
        z = self.z
        z.send("cljsh-eval '(def e2e-x 41)'\r"); z.wait_for("#'user/e2e-x")
        z.send("echo \"got-$(cljsh-eval '(inc e2e-x)')\"\r"); z.wait_for("got-42")

    def test_alias_through_sh_str(self):
        z = self.z
        z.send("alias hello-alias='echo from-alias'\r")
        z.send("cljsh-eval '(sh-str hello-alias)'\r"); z.wait_for('"from-alias"')

    def test_follows_directory(self):
        z = self.z
        z.send("mkdir -p $TMPDIR/cljsh\\ é && cd $TMPDIR/cljsh\\ é && echo here > f.txt\r")
        z.send("cljsh-eval '(slurp \"f.txt\")'\r"); z.wait_for('"here\\n"')

    def test_no_job_noise_and_private_runtime_dir(self):
        z = self.z
        z.send("jobs; echo jobs-done\r"); z.wait_for("jobs-done")
        self.assertNotIn("[1]", z.text())
        z.send("stat -f %Lp ${_cljsh_sock:h}\r"); z.wait_for("700")


class LifecycleTests(unittest.TestCase):
    def test_notice_then_dies_with_shell(self):
        z = ZshSession("bare1")
        try:
            z.send("cljsh-eval '(+ 40 2)'\r")
            z.wait_for("cljsh: starting Clojure…", timeout=5); z.wait_for("42", timeout=40)
            self.assertNotIn("starting Clojure", z.text())
            z.send("echo pid=$_cljsh_pid\r"); pid = int(z.wait_for_match(r"pid=(\d+)").group(1))
        finally:
            z.close()
        wait_until(lambda: not alive(pid), 8)

    def test_prewarm(self):
        z = ZshSession("bare1", env={"CLJSH_PREWARM": "1"})
        try:
            z.send("echo pid=${_cljsh_pid:-none}\r"); z.wait_for_match(r"pid=\d+")
        finally:
            z.close()

    def test_harmless_when_not_interactive_or_sourced_twice(self):
        out = subprocess.run(["zsh", "-f", "-c", f"source {PLUGIN}; source {PLUGIN}; echo ok"],
                             capture_output=True, text=True)
        self.assertEqual(("ok\n", ""), (out.stdout, out.stderr))


if __name__ == "__main__":
    unittest.main()
