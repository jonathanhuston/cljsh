"""End to end: $name and getvar read zsh variables, in a real zsh."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ptyscreen import ZshSession, form, leftover_servers  # noqa: E402


def tearDownModule():
    left = leftover_servers()
    if left:
        raise AssertionError(f"cljsh.server processes still alive at teardown (killed): {left}")


class VarsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.z = ZshSession("bare1")
        try:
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

    def check(self, setup, code, expected):  # expected: a regex for the whole line
        z = self.z
        if setup:
            z.send(setup + "\r"); z.wait_for_prompt()
        z.send(f"cljsh-eval '{code}'\r")
        z.wait_for_match(r"(?m)^" + expected + "$")
        z.wait_for_prompt()

    def test_scalar(self):
        self.check("v1='jon doe'", '(.toUpperCase $v1)', '"JON DOE"')

    def test_unexported_and_exported(self):
        self.check("export v2=ex", '[$v2 (getenv "v2")]', r'\["ex" "ex"\]')

    def test_awkward_value(self):
        self.check("v3=$'é b\\n*'", "[(count $v3) $v3]", r'\[5 "é b\\n\*"\]')

    def test_array_with_empty_element(self):
        self.check("v4=(a '' 'b c')", "$v4", r'\["a" "" "b c"\]')

    def test_association(self):
        self.check("typeset -A v5=(k1 v1)", "$v5", r'\{"k1" "v1"\}')

    def test_numbers(self):
        self.check("typeset -i v6=41; typeset -F v7=1.5", "[(inc $v6) $v7]", r"\[42 1\.5\]")

    def test_unset_is_nil(self):
        self.check(None, '(or $v_nope "dflt")', '"dflt"')

    def test_tied_path(self):
        self.check(None, "[(vector? $path) (string? $PATH)]", r"\[true true\]")

    def test_under_ksh_arrays(self):
        self.check("v4=(a '' 'b c'); setopt ksh_arrays", "$v4", r'\["a" "" "b c"\]')
        self.z.send("unsetopt ksh_arrays\r"); self.z.wait_for_prompt()

    def test_in_a_visit(self):
        z = self.z
        z.send("v1='jon doe'\r"); z.wait_for_prompt()
        form(z, "count $v1)", "=> ")
        z.wait_for_match(r"(?m)^7$"); z.wait_for_prompt()

    def test_sh_forms_expand_in_zsh(self):
        self.check("v1='jon doe'", "(sh-str echo $v1)", '"jon doe"')


if __name__ == "__main__":
    unittest.main()
