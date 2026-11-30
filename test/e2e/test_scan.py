"""The inline-form scanner (cljsh-inline.zsh), without a terminal.

Each case runs `zsh -f` on a small driver script that sources the scanner, defines a
stub `_cljsh_arg` and a `show` function that reports its arguments exactly, calls
`_cljsh_inline_rewrite PREFIX LINE` and, for a rewritten line, evals the result.

A stub `_cljsh_arg` prints what the real one does: the argument encoding, then the marker
`.` when the form succeeded; on failure, nothing more (perhaps part of the encoding).
"""
import os
import shutil
import subprocess
import tempfile
import time
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCANNER = os.path.join(ROOT, "cljsh-inline.zsh")

# Options a user may have set that must not change how the rewritten line splices
# the arguments (no word splitting, no globbing, empty arguments kept).
HOSTILE_OPTS = ("shwordsplit globsubst rcexpandparam nullglob extendedglob kshglob "
                "rcquotes ksharrays cshjunkiequotes ignorebraces nomultibyte "
                "posixidentifiers octalzeroes cbases nounset warncreateglobal")

# Seconds one case may take: a scan that does not end is a hang at the user's Enter.
SCAN_TIMEOUT = 5

# The scanner leaves longer text (PREFIX and TEXT together) untouched.
SCAN_LIMIT = 1000

# Characters that are whitespace to the C library but word characters to zsh, which
# separates words only at space, tab and newline: CR, FF, VT, no-break space.
NOT_ZSH_BLANKS = ["\r", "\f", "\v", "\u00a0"]

DRIVER = r"""
unset HISTFILE
source "$SCAN_SCANNER" || exit 99
case $SCAN_STUB in
  (fixed) _cljsh_arg() { print -rn -- $'xa b\0x\0xc\nd\0x*\0.' } ;;
  (empty) _cljsh_arg() { print -rn -- . } ;;
  (failed) _cljsh_arg() { return 1 } ;;
  (cut) _cljsh_arg() { print -rn -- $'xa\0x.'; return 1 } ;;    # lost contact mid-value
  (unmarked) _cljsh_arg() { print -rn -- $'xa\0' } ;;
  (*) _cljsh_arg() { print -rn -- "x$1"$'\0.' } ;;  # a form evaluates to its own source
esac
alias ng='noglob show'
alias t=time sp='show ' nc=nocorrect sa='show a'
show() { print -rn -- "$#"; printf '\0%s' "$@"; print -rn -- $'\0\n' }
[[ -n $SCAN_SETOPT ]] && setopt ${=SCAN_SETOPT}
_cljsh_inline_rewrite "$SCAN_PREFIX" "$SCAN_LINE"
scan_status=$?
print -rn -- "$scan_status"$'\0'"$REPLY"$'\0'
if (( scan_status == 0 )) && [[ $SCAN_EVAL == 1 ]]; then
  cd "$SCAN_DIR" && eval "$REPLY"
fi
"""


def setUpModule():
    global TMP, DRIVER_PATH, FILES_DIR
    TMP = tempfile.mkdtemp(prefix="cljsh-scan-")
    DRIVER_PATH = os.path.join(TMP, "driver.zsh")
    with open(DRIVER_PATH, "w") as f:
        f.write(DRIVER)
    FILES_DIR = os.path.join(TMP, "files")
    os.mkdir(FILES_DIR)
    for name in ("foo.txt", "bar.txt"):
        open(os.path.join(FILES_DIR, name), "w").close()


def tearDownModule():
    shutil.rmtree(TMP)


def scan(line, prefix="", run=True, stub="form", setopt=""):
    """Returns (status, REPLY, [arguments of each `show` call])."""
    env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": TMP,
           "LANG": "en_US.UTF-8", "LC_ALL": "en_US.UTF-8",
           "SCAN_SCANNER": SCANNER, "SCAN_LINE": line, "SCAN_PREFIX": prefix,
           "SCAN_EVAL": "1" if run else "0", "SCAN_STUB": stub,
           "SCAN_SETOPT": setopt, "SCAN_DIR": FILES_DIR}
    try:
        p = subprocess.run(["zsh", "-f", DRIVER_PATH], env=env, cwd=TMP,
                           capture_output=True, timeout=SCAN_TIMEOUT)
    except subprocess.TimeoutExpired:
        raise AssertionError(f"the scan of {line!r} (prefix {prefix!r}) did not end "
                             f"within {SCAN_TIMEOUT}s") from None
    out = p.stdout.decode("utf-8")
    if out.count("\0") < 2:
        raise AssertionError(f"driver failed (exit {p.returncode}): {p.stderr.decode()!r}")
    status, reply, rest = out.split("\0", 2)
    # Each `show` call wrote: count, then NUL + argument for each argument (printf writes
    # a lone NUL when there are none), then NUL + newline.
    calls = []
    while rest:
        count, rest = rest.split("\0", 1)
        args = []
        for _ in range(int(count)):
            arg, rest = rest.split("\0", 1)
            args.append(arg)
        if count == "0":
            rest = rest[1:]
        assert rest.startswith("\n"), f"malformed show output: {out!r} stderr={p.stderr!r}"
        rest = rest[1:]
        calls.append(args)
    return int(status), reply, calls, p.stderr.decode("utf-8")


# Line -> the arguments each `show` call receives.
REWRITTEN = [
    ('show a (+ 1234 5555) leg', [['a', '(+ 1234 5555)', 'leg']]),
    ('show (str "a)b" x) y', [['(str "a)b" x)', 'y']]),
    ('show (str \\) 1)', [['(str \\) 1)']]),
    ("show (get m 'a) z", [["(get m 'a)", 'z']]),
    ('show (map #(inc %) [1 2])', [['(map #(inc %) [1 2])']]),
    ('show (re-find #"a(b" s)', [['(re-find #"a(b" s)']]),
    ('show (f {:a [1 (g)]})', [['(f {:a [1 (g)]})']]),
    ('show (now)', [['(now)']]),
    ('show (f 1) (g 2)', [['(f 1)', '(g 2)']]),
    ('show (f 1); show (g 2)', [['(f 1)'], ['(g 2)']]),
    ('show (f 1) | cat', [['(f 1)']]),
    ('show (f 1) > /dev/stdout', [['(f 1)']]),
    ('FOO=1 show (f 1)', [['(f 1)']]),
    ('true && show (f 1)', [['(f 1)']]),
    ('if true; then show (f 1); fi', [['(f 1)']]),
    ('for v in a b; do show (count $v); done', [['(count $v)'], ['(count $v)']]),
    ('show \'q\' "d (x y)" (f 1)', [['q', 'd (x y)', '(f 1)']]),
    ('show $(echo hi) (f 1)', [['hi', '(f 1)']]),
    ('show x (f 1)\nshow (g 2)', [['x', '(f 1)'], ['(g 2)']]),
    ('true; (show (f 1))', [['(f 1)']]),
    # Beyond the brief's floor.
    ("show (str \"it's\" 'x)", [["(str \"it's\" 'x)"]]),
    ("show (str ''a'' \"''\")", [["(str ''a'' \"''\")"]]),
    ('show (str "a\nb")', [['(str "a\nb")']]),
    ('show (str "é") ü', [['(str "é")', 'ü']]),
    ('show (swap! a inc)', [['(swap! a inc)']]),
    ('2>/dev/null show (f 1)', [['(f 1)']]),
    ('show $[1 + 2] (f 1)', [['3', '(f 1)']]),
    ('show ${x:-)} (f 1)', [[')', '(f 1)']]),
    ('{ show (f 1); }', [['(f 1)']]),
    ('show (f 1)>/dev/stdout', [['(f 1)']]),
    ('a=(1 2) show (f 1)', [['(f 1)']]),
    ('show (str "a b")', [['(str "a b")']]),
    ('show (f "x y" \'q)', [['(f "x y" \'q)']]),
    # A backslash-newline is nothing to zsh.
    ('show a \\\n  (f 1)', [['a', '(f 1)']]),
    ('show \\\n(f 1) b', [['(f 1)', 'b']]),
    # An alias that is an ordinary command with arguments.
    ('sa (f 1)', [['a', '(f 1)']]),
] + [(f'show a{c}b (f 1)', [[f'a{c}b', '(f 1)']]) for c in NOT_ZSH_BLANKS]

# Function bodies are ordinary commands; each row defines the function and calls it.
FUNCTION_ROWS = [
    ('f() { show (f 1) }; f', [['(f 1)']]),
    ('f () { show a (g 2) b; }; f', [['a', '(g 2)', 'b']]),
    ('function f { show (f 1) }; f', [['(f 1)']]),
    ('function f () { show (f 1) }; f', [['(f 1)']]),
    ('function f() { show (f 1) }; f', [['(f 1)']]),
    ('f() {\nshow (f 1)\n}\nf', [['(f 1)']]),
    ('f ()\n{ show (f 1) }; f', [['(f 1)']]),
    ('f g () { show (f 1) }; g', [['(f 1)']]),
    ('() { show (f 1) $1 } a', [['(f 1)', 'a']]),
    ('function { show (f 1) }', [['(f 1)']]),
    ('f() { { show (f 1) } }; f', [['(f 1)']]),
]

UNTOUCHED = [
    'foo && (cd x; make)', '(cd /tmp; ls)', '{ (cd x) }', 'x=(1 2 3)', 'x+=(4 5)',
    'typeset -a x=(a b)', 'ls (foo|bar)*.txt', 'ls (foo|bar)', 'ls (*.txt)', 'ls *(.)',
    'print (#i)foo*', 'show (a b)c', 'show a(b c)', 'f () { echo hi }',
    'function f () { echo hi }', 'for x (a b c) echo $x', 'case $x in (a b) echo;; esac',
    '[[ $a == (x|y) ]]', '[[ -n (x y) ]]', '(( (1 + 2) * 3 ))', 'echo $(( (1 + 2) * 3 ))',
    'echo ${x:-(a b)}', 'echo "(+ 1 2)"', "echo '(+ 1 2)'", 'echo \\(+ 1 2\\)',
    'echo $(date)', 'x=$(show (f 1))', 'echo `show (f 1)`', 'diff <(sort a) <(sort b)',
    'print $((1+2))', 'show ()', 'show (+ 1 2', 'show (str "abc)',
    'cat <<EOF\nx (a b)\nEOF', 'echo plain',
    # Beyond the brief's floor.
    # Function definitions whose body is not a `{ … }` block.
    'f () ( show (f 1) )', 'f() (show (f 1))', 'f () show (f 1)', 'f() show (f 1)',
    'function f () ( show (f 1) )', 'function f show (f 1)', 'f ()\nshow (f 1)',
    'function f\n{ show (f 1) }', 'f() {show (f 1) }', '() ( show (f 1) )',
    'case $x in a) echo (b c);; esac',
    'case $x in\n(a b) echo (c d);;\nesac', 'echo $(case $x in a) echo (f 1);; esac)',
    'echo a\\ (b c)', 'echo hi | (cat)', 'time (sleep 0)', '! (true)', 'coproc (cat)',
    '2>/dev/null (cd x)', '{fd}>/dev/null (cd x)', 'echo $[ (1 + 2) * 3 ]',
    'echo hi > (a b)', 'echo >(show (f 1))', 'cat <<< (f 1)', 'x= (cd y)',
    'echo $(echo # (f 1)\n)', 'show $\'(a b)\'', 'show "$(echo ")")" (a b)c',
    'while (( 1 + (2) )); do :; done', 'select x (a b) show $x', 'repeat 2 show (f 1)',
    'noglob show (a b)', 'ng (a b)', 'echo (a)(b c)', 'echo ((f 1)', 'echo (f 1]', 'echo (f 1}',
    # Quoted or escaped whitespace is not whitespace to zsh: these are glob groups.
    'ls -d (foo.txt|"bar baz")', 'ls -d (foo.txt|bar\\ baz)', "ls (foo.txt|'bar baz')",
    'ls ("bar baz")', "ls (foo|$'a b')", "ls ('bar')", 'ls ("bar")', 'ls (\\x)',
    "ls ($'bar')", 'ls (bar" "baz)', 'ls (bar\\ baz)', "ls (bar' 'baz)",
    # A backslash-newline at command position: the next word is still a command word.
    'make && \\\n  (cd build && ctest)', 'true && \\\n  for x (a b c) echo $x',
    'true && \\\n  [[ $x == (a b) ]]', 'show a\\\n(f 1)', 'echo > \\\n (a b)',
    # An alias that puts the next word in command position, or ends in a space.
    't (echo sub shell)', 't (show (f 1))', 'nc (f 1)', 'sp (f 1)',
] + [line for c in NOT_ZSH_BLANKS for line in (
    f'if (( 1 )); then echo ok{c}; fi', f'show x{c}(a b)', f'show (f 1){c}',
    f'true && {c}(cd x)', f'show {c}(f 1)', f'[[ x == (a{c}b) ]] && show (f 1)x',
    f'f() {{{c}show (f 1) }}')]


class RewriteTests(unittest.TestCase):
    def check_rewritten(self, setopt, rows=REWRITTEN):
        for line, expected in rows:
            with self.subTest(line=line, setopt=setopt):
                status, reply, calls, err = scan(line, setopt=setopt)
                self.assertEqual(status, 0, f"REPLY={reply!r} stderr={err!r}")
                self.assertIn("_cljsh_arg", reply)
                self.assertEqual(calls, expected, f"REPLY={reply!r} stderr={err!r}")
                self.assertEqual(err, "")

    def test_rewritten_lines(self):
        self.check_rewritten("")

    def test_rewritten_lines_under_hostile_options(self):
        self.check_rewritten(HOSTILE_OPTS)

    def test_function_bodies(self):
        # Under ignorebraces a `}` closes a body only after a separator (zsh's rule, not
        # the scanner's), so the hostile run of these rows leaves that option out.
        for setopt in ("", HOSTILE_OPTS.replace("ignorebraces ", "")):
            self.check_rewritten(setopt, FUNCTION_ROWS)

    def test_untouched_lines(self):
        for line in UNTOUCHED:
            with self.subTest(line=line):
                status, reply, calls, err = scan(line, run=False)
                self.assertEqual((status, reply), (1, line))
                self.assertEqual(err, "")

    def test_untouched_under_hostile_options(self):
        for line in UNTOUCHED:
            with self.subTest(line=line):
                status, reply, calls, err = scan(line, run=False, setopt=HOSTILE_OPTS)
                self.assertEqual((status, reply), (1, line))
                self.assertEqual(err, "")

    def test_comment_with_interactivecomments(self):
        status, reply, calls, err = scan("echo hi # (f 1)", run=False,
                                         setopt="interactivecomments")
        self.assertEqual((status, reply), (1, "echo hi # (f 1)"))

    def test_comment_ends_at_newline(self):
        status, reply, calls, err = scan("show a # (f 1)\nshow (g 2)",
                                         setopt="interactivecomments")
        self.assertEqual(status, 0, reply)
        self.assertEqual(calls, [["a"], ["(g 2)"]])

    def test_no_forms_when_globbing_is_off(self):
        self.assertEqual(scan("show (a b)", run=False, setopt="noglob")[:2], (1, "show (a b)"))

    def test_empty_line(self):
        self.assertEqual(scan("", run=False)[:2], (1, ""))

    def test_prefix_from_an_unfinished_command(self):
        text = "show (count $v)"
        status, reply, calls, err = scan(text, prefix="for v in a b; do\n", run=False)
        self.assertEqual(status, 0)
        self.assertNotEqual(reply, text)
        self.assertIn("_cljsh_arg", reply)

    def test_prefix_quote_state_carries_over(self):
        # The `(a b)` inside the PREFIX's open string is not a form; `(f 1)` is.
        status, reply, calls, err = scan('c" (f 1)', prefix='echo "(a b)\n', run=False)
        self.assertEqual(status, 0)
        self.assertTrue(reply.startswith('c" '), reply)
        self.assertIn("_cljsh_arg", reply)

    def test_prefix_does_not_make_text_a_form(self):
        status, reply, calls, err = scan('(a b)"', prefix='echo "\n', run=False)
        self.assertEqual((status, reply), (1, '(a b)"'))

    def test_long_line_is_fast(self):
        line = "show" + "".join(f" (+ {i} {i} {i} {i})" for i in range(40))
        line += " " + "x" * (SCAN_LIMIT - len(line) - 1)
        self.assertEqual(len(line), SCAN_LIMIT)
        start = time.monotonic()
        status, reply, calls, err = scan(line, run=False)
        elapsed = time.monotonic() - start
        self.assertEqual(status, 0)
        self.assertEqual(reply.count("_cljsh_arg"), 40)
        self.assertLess(elapsed, 1.0)

    def test_longer_text_is_untouched(self):
        line = "show (f 1) " + "x" * (SCAN_LIMIT - 11)
        self.assertEqual(len(line), SCAN_LIMIT)
        self.assertEqual(scan(line, run=False)[0], 0)
        self.assertEqual(scan(line + "y", run=False)[:2], (1, line + "y"))
        # PREFIX counts: it is scanned too.
        self.assertEqual(scan("show (f 1)", prefix="x" * (SCAN_LIMIT - 10) + "\n",
                              run=False)[:2], (1, "show (f 1)"))


class SpliceTests(unittest.TestCase):
    """The splice turns the argument encoding into exact separate arguments."""

    def check(self, setopt):
        cases = [("fixed", ["a", "a b", "", "c\nd", "*", "b"]),
                 ("empty", ["a", "b"])]
        for stub, expected in cases:
            with self.subTest(stub=stub, setopt=setopt):
                status, reply, calls, err = scan("show a (f 1) b", stub=stub, setopt=setopt)
                self.assertEqual(status, 0)
                self.assertEqual(calls, [expected], f"REPLY={reply!r} stderr={err!r}")
        with self.subTest(stub="empty alone", setopt=setopt):
            status, reply, calls, err = scan("show (f 1)", stub="empty", setopt=setopt)
            self.assertEqual(calls, [[]], f"REPLY={reply!r} stderr={err!r}")

    def test_splice(self):
        self.check("")

    def test_splice_under_hostile_options(self):
        self.check(HOSTILE_OPTS)

    def check_failed(self, setopt):
        # Without the marker the expansion fails: the command does not run, and zsh's own
        # line names cljsh, not the rewritten text. A variable named cljsh changes nothing.
        for stub in ("failed", "cut", "unmarked"):
            for pre in ("", "cljsh=set; "):
                with self.subTest(stub=stub, setopt=setopt, pre=pre):
                    status, reply, calls, err = scan(pre + "show a (f 1) b; show after",
                                                     stub=stub, setopt=setopt)
                    self.assertEqual(status, 0)
                    self.assertEqual(calls, [], f"REPLY={reply!r} stderr={err!r}")
                    self.assertIn("cljsh: form failed", err)
                    self.assertNotIn("_cljsh_arg", err)

    def test_failed_form(self):
        self.check_failed("")

    def test_failed_form_under_hostile_options(self):
        self.check_failed(HOSTILE_OPTS)


if __name__ == "__main__":
    unittest.main()
