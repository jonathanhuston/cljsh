"""End to end: cljsh-eval and the Clojure process's lifecycle, in a real zsh."""
import os
import re
import shutil
import subprocess
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import (PLUGIN, ZshSession, alive, form, leftover_servers,  # noqa: E402
                       server_pids, wait_until)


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
        z.send("jobs; echo jobs-done\r"); z.wait_for_match(r"(?m)^jobs-done$")
        self.assertNotIn("[1]", z.text())
        z.send("stat -f %Lp ${_cljsh_sock:h}\r"); z.wait_for_match(r"(?m)^700$")


class LifecycleTests(unittest.TestCase):
    def test_notice_then_dies_with_shell(self):
        z = ZshSession("bare1")
        log = os.path.join(z.dir, f"cljsh-{os.getuid()}", f"{z.pid}.log")
        try:
            z.send("cljsh-eval '(+ 40 2)'\r")
            z.wait_for("cljsh: starting Clojure…", timeout=5); z.wait_for("42", timeout=40)
            self.assertNotIn("starting Clojure", z.text())
            z.send("echo pid=$_cljsh_pid\r"); pid = int(z.wait_for_match(r"pid=(\d+)").group(1))
            self.assertTrue(os.path.exists(log))
            z.close(remove_dir=False)
            self.assertFalse(os.path.exists(log), "the server log outlived the shell")
        finally:
            z.close()
            shutil.rmtree(z.dir, ignore_errors=True)
        wait_until(lambda: not alive(pid), 8)

    def test_subshell_start_after_lost_process_leaves_one_server(self):
        z = ZshSession("bare1")
        try:
            z.send("cljsh-eval '(+ 1 1)'\r"); z.wait_for_match(r"(?m)^2$", timeout=40)
            z.send("cljsh-eval '(System/exit 0)'\r"); z.wait_for("lost contact")
            z.send("echo \"sub-$(cljsh-eval '(+ 2 3)')\"\r"); z.wait_for("sub-5", timeout=40)
            z.send("cljsh-eval '(+ 3 4)'; echo st=$?\r"); z.wait_for("st=0", timeout=40)
            self.assertIn("7", z.lines_between("cljsh-eval '(+ 3 4)'", "st=0"))
            wait_until(lambda: len(server_pids(z.dir)) == 1, 10)
        finally:
            z.close()
        wait_until(lambda: not server_pids(z.dir), 8)

    def test_exec_zsh_keeps_the_process(self):
        # As omz reload and p10k configure do: the same pid, a new zsh, the plugin again.
        z = ZshSession("bare1")
        try:
            z.send("cljsh-eval '(def kept-across-exec 7)'\r")
            z.wait_for_match(r"(?m)^#'user/kept-across-exec$", timeout=40); z.wait_for_prompt()
            before = server_pids(z.dir)
            self.assertEqual(1, len(before))
            z.send("exec zsh -f -i\r"); z.send("PS1='ZSH> '\r")
            z.send(f"source {PLUGIN}; print -r -- __re''sourced__\r")
            z.wait_for_match(r"(?m)^__resourced__$"); z.wait_for_prompt()
            form(z, "inc kept-across-exec)", "=> ", timeout=40); z.wait_for_match(r"(?m)^8$"); z.wait_for_prompt()
            self.assertEqual(before, server_pids(z.dir))
        finally:
            z.close()
        wait_until(lambda: not server_pids(z.dir), 8)

    def test_refuses_a_runtime_dir_that_is_a_symlink(self):
        z = ZshSession("bare1", cols=250)
        try:
            elsewhere = os.path.join(z.dir, "elsewhere")
            os.mkdir(elsewhere, 0o700)
            runtime = os.path.join(z.dir, f"cljsh-{os.getuid()}")
            os.symlink(elsewhere, runtime)
            z.send("cljsh-eval '(+ 1 2)'; echo st=$?\r"); z.wait_for_match(r"(?m)^st=2$")
            self.assertRegex(z.text(), r"(?m)^" + re.escape(f"cljsh: refusing to use {runtime}") + "$")
            self.assertEqual([], os.listdir(elsewhere))
            self.assertEqual([], server_pids(z.dir))
        finally:
            z.close()

    def test_ctrl_c_while_cljsh_eval_waits_for_the_start(self):
        z = ZshSession("bare1")
        try:
            count = "e2e_fds=(/dev/fd/*(N)); print -r -- fds-{}=$#e2e_fds\r"
            z.send(count.format("a")); fds = z.wait_for_match(r"(?m)^fds-a=(\d+)$").group(1); z.wait_for_prompt()
            z.send("cljsh-eval '(+ 1 2)'\r"); z.wait_for("cljsh: starting Clojure…", timeout=5)
            z.send("\x03"); z.wait_for_prompt(timeout=5)
            self.assertNotIn("starting Clojure", z.text())
            z.send(count.format("b")); z.wait_for_match(rf"(?m)^fds-b={fds}$"); z.wait_for_prompt()
        finally:
            z.close()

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
