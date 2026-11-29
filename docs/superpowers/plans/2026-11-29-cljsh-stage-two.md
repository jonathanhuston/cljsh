# cljsh Stage Two Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Clojure form can be an argument of any command typed at the zsh prompt (`invoice (+ 1234 5555) leg`), and Clojure code can read zsh variables as `$name`.

**Architecture:** On Enter, a zsh `zle-line-finish` hook scans the line and, if it holds inline forms, swaps in a rewritten line in which each form is a command substitution calling the tab's Clojure process; the screen and history keep the typed line. The server gains an argument-style evaluation (`A` frame) that returns a value encoded as arguments. `$name` symbols are bound, per top-level form, to values fetched from the shell over the stage-one shell-request channel.

**Tech Stack:** zsh 5.9 (zle hooks, `zsh/system`), Clojure 1.12.6 on the stage-one server, Python stdlib pty harness (`test/e2e/ptyscreen.py`), cognitect test-runner.

**Spec:** `docs/superpowers/specs/2026-11-29-cljsh-stage-two-design.md` (binding). Stage one: `docs/superpowers/specs/2026-11-26-cljsh-design.md`.

## Global Constraints

- Work on branch `stage-two`, cut from `main`. End every commit message with `Co-Authored-By: Claude Fable 5.2 <noreply@anthropic.com>`.
- No new dependencies. `deps.edn`, the JVM options and the stage-one wire frames (`V E I W R O X D`) are unchanged; stage two adds exactly one frame type, `A`.
- **`A <len>`**: same payload as `E` (code, NUL, context). The server evaluates every form in the code and answers with `O`/`X` frames and a final `D <status>` as for `E`, except that no value is printed: on success the last form's value is written to fd 1 in the argument encoding, and everything the code prints (`*out*` and `*err*`) goes to fd 2. Like `E`, it does not persist session bindings.
- **Argument encoding**: each argument is the character `x`, the argument's text in UTF-8, then a NUL byte. Zero arguments is the empty string.
- **Value to arguments**: string → itself; `nil` → no argument; any other scalar (number, keyword, symbol, boolean, character, a `File` or `Path`, any other object) → `str`; vector, list, seq, set → one argument per element by these rules (a `nil` element gives none), except that a collection or map element is its `pr-str`; map → one argument, its `pr-str`. A string containing a NUL character is an error.
- **`$name`**: a symbol matching `^\$[A-Za-z_][A-Za-z0-9_]*$` that does not resolve in the current namespace. `(getvar "name")` is the function form and is referred into `user` with the rest of `cljsh.core`.
- **`_cljsh_getvar NAME`** (zsh): status 1 and no output when NAME is unset; otherwise prints the type as zsh's `$parameters[NAME]` gives it (`scalar`, `integer`, `float`, `array`, `association`, with suffixes such as `-export`), a NUL, then each value followed by a NUL: one value for a scalar or number, the elements for an array, alternating key and value for an association.
- **Setting**: `CLJSH_INLINE=0` turns inline forms off; any other value or unset leaves them on. It is read at each Enter.
- **What counts as an inline form** is the list in the spec's section of that name; the scanner tests in Task 3 are its executable form.
- A line with no inline form must not start the Clojure process and must not be changed in any way.
- Tests must never read or write the user's `~/.zsh_history` or start zsh with the user's configuration except through `ZshSession("real")`, which keeps history apart. Scratch files go in a temp dir, not the project.
- Assertions on the rendered screen use whole-line regexes that the typed command line cannot satisfy (stage-one convention, see `test/e2e/test_visit.py`).
- Run the suites with `clojure -M:test` and `python3 -m unittest discover -s test/e2e`; both must pass at the end of every task. `clojure` and `python3` are in `/opt/homebrew/bin`.

## Review Focus

Inputs the spec implies and a person will hit; each is pinned by a test in the task named.

1. A form holding characters zsh would misread: a quoted symbol `'a`, an anonymous function `#(inc %)`, a regex `#"a(b"`, a character literal `\)`. Expected: evaluated as one form. (Task 3 table, Task 4 `test_forms_zsh_would_misread`)
2. Arguments that shells mangle: an empty string, embedded spaces and newlines, `*` and `~`. Expected: the command receives them exactly, as separate arguments. (Task 4 `test_arguments_arrive_exactly`)
3. A valid zsh line with parentheses typed after the plugin loads: a glob `ls (foo|bar)*.txt`, a subshell after `&&`, an array assignment. Expected: behaves exactly as before, and the Clojure process is not started. (Task 3 untouched table, Task 4 `test_zsh_parentheses_untouched`)
4. An unbalanced form, `echo (+ 1 2` then Enter. Expected: nothing is evaluated; zsh does what it does without the plugin. (Task 3 table, Task 4 `test_unbalanced_form`)
5. A variable whose value has spaces, a newline, non-ASCII text or empty array elements. Expected: `$name` gives the exact string or elements. (Task 2 e2e)

---

### Task 1: Argument-style evaluation in the server

**Files:**
- Create: `src/cljsh/args.clj`, `test/cljsh/args_test.clj`, `test/cljsh/server_args_test.clj`
- Modify: `src/cljsh/protocol.clj` (`payload-types`, `shapes`), `src/cljsh/server.clj` (`eval-connection!`, `handle-connection`), `test/cljsh/test_client.clj` (`run-eval`)

**Interfaces:**
- Produces: `(cljsh.args/encode v) -> String` (the argument encoding; throws `IllegalArgumentException` for a string containing NUL). The server accepts an `A` frame. `(tc/run-eval sock code {:frame "A"})` sends an `A` frame instead of `E` (default `"E"`).

- [ ] **Step 1: Write the failing tests**

`test/cljsh/args_test.clj`:

```clojure
(ns cljsh.args-test
  (:require [clojure.test :refer [deftest is are]]
            [cljsh.args :as args]))

(deftest encode-rules
  (are [v s] (= s (args/encode v))
    "a b"            "xa b\u0000"
    ""               "x\u0000"
    "c\nd\n"         "xc\nd\n\u0000"
    nil              ""
    42               "x42\u0000"
    1.5              "x1.5\u0000"
    :k               "x:k\u0000"
    'sym             "xsym\u0000"
    true             "xtrue\u0000"
    \c               "xc\u0000"
    (java.io.File. "a/b") "xa/b\u0000"
    ["a" 2 nil ""]   "xa\u0000x2\u0000x\u0000"
    '("a" "b")       "xa\u0000xb\u0000"
    (map inc [1 2])  "x2\u0000x3\u0000"
    #{:only}         "x:only\u0000"
    []               ""
    [[1 2] {:a 1}]   "x[1 2]\u0000x{:a 1}\u0000"
    {:a 1}           "x{:a 1}\u0000"))

(deftest nul-is-an-error
  (is (thrown? IllegalArgumentException (args/encode "a\u0000b")))
  (is (thrown? IllegalArgumentException (args/encode ["ok" "a\u0000b"]))))
```

`test/cljsh/server_args_test.clj` (same fixture as `server_eval_test.clj`):

```clojure
(deftest argument-style
  (tc/with-server [sock {}]
    (let [run #(select-keys (tc/run-eval sock % {:frame "A"}) [:out :err :status])]
      (is (= {:out "x6789\u0000" :err "" :status 0} (run "(+ 1234 5555)")))
      (is (= {:out "xa b\u0000x\u0000" :err "" :status 0} (run "[\"a b\" \"\"]")))
      (is (= {:out "" :err "" :status 0} (run "nil")))
      (is (= {:out "x2\u0000" :err "" :status 0} (run "1 2")))            ; last form's value
      (is (= {:out "x5\u0000" :err "said\n" :status 0} (run "(do (println \"said\") 5)")))
      (let [r (run "(/ 1 0)")]
        (is (= 1 (:status r))) (is (= "" (:out r))) (is (re-find #"Divide by zero" (:err r))))
      (let [r (run "(str \"a\" (char 0))")]
        (is (= 1 (:status r))) (is (= "" (:out r))) (is (re-find #"NUL" (:err r)))))
    ;; definitions are shared with E; session bindings are not persisted
    (tc/run-eval sock "(def arg-x 41)" {})
    (is (= "x42\u0000" (:out (tc/run-eval sock "(inc arg-x)" {:frame "A"}))))
    (tc/run-eval sock "(in-ns 'arg.other)" {:frame "A"})
    (is (= "\"user\"\n" (:out (tc/run-eval sock "(str *ns*)" {}))))))

(deftest shell-requests-work-in-argument-style
  (tc/with-server [sock {}]
    (let [r (tc/run-eval sock "(sh-str echo hi)" {:frame "A" :on-request (fn [_ _] {:status 0 :out "hi\n"})})]
      (is (= "xhi\u0000" (:out r)))
      (is (= [["c" "echo hi"]] (:requests r))))))
```

- [ ] **Step 2: Run them and see them fail**

Run: `clojure -M:test -n cljsh.args-test -n cljsh.server-args-test`
Expected: FAIL, `cljsh.args` not found.

- [ ] **Step 3: Implement `cljsh.args/encode`** in `src/cljsh/args.clj` by the Global Constraints' rules. The NUL error's message contains the word `NUL`.

- [ ] **Step 4: Add the `A` frame.** In `protocol.clj` add `"A"` to `payload-types` and to `shapes` with `E`'s shape. In `server.clj` give `eval-connection!` a style (`:repl` for `E`, `:args` for `A`) and dispatch `"A"` in `handle-connection`. In `:args` style: `*out*` is the fd-2 writer; no value is printed; when `eval-string!` returns `:ok`, the last value's encoding is written to fd 1 before `D 0`; if encoding throws, its message goes to fd 2 and the status is 1. Add the `:frame` option to `tc/run-eval`.

- [ ] **Step 5: Run the whole Clojure suite**

Run: `clojure -M:test`
Expected: 0 failures, 0 errors, the stage-one tests included.

- [ ] **Step 6: Commit** (`feat: argument-style evaluation (A frame)`)

---

### Task 2: zsh variables in Clojure (`getvar`, `$name`)

**Files:**
- Create: `src/cljsh/vars.clj`, `test/cljsh/vars_test.clj`, `test/e2e/test_vars.py`
- Modify: `src/cljsh/core.clj` (add `getvar`), `src/cljsh/session.clj` (`run-forms`), `cljsh.plugin.zsh` (add `_cljsh_getvar`), `test/cljsh/core_test.clj` or `server_eval_test.clj` (getvar through a connection)

**Interfaces:**
- Consumes: `shell/request!` in `:capture` mode (returns `{:status :out bytes}`); the plugin's `_cljsh_handle_request`, which `eval`s a request's command string in the shell that owns the connection.
- Produces: `(cljsh.core/getvar name) -> String | Long | Double | vector | map | nil`, sending the request `_cljsh_getvar <name>`; throws `IllegalArgumentException` (no request sent) when `name` is not a zsh identifier. `(cljsh.vars/wrap form) -> form`. zsh function `_cljsh_getvar NAME` per the Global Constraints.

- [ ] **Step 1: Write the failing Clojure tests**

`test/cljsh/vars_test.clj` (the test namespace refers `cljsh.core`'s `sh` family, and defines `(def $defined 1)`; evaluate `wrap` with `*ns*` bound to the test namespace):

```clojure
(deftest wrap-binds-unresolved-dollar-symbols
  (in-test-ns
    (is (= '(let [$a (cljsh.core/getvar "a")] (count $a)) (vars/wrap '(count $a))))
    (is (= '(let [$a (cljsh.core/getvar "a")] $a) (vars/wrap '$a)))
    (is (= '(let [$a (cljsh.core/getvar "a") $b_2 (cljsh.core/getvar "b_2")] [$b_2 {$a #{$a}}])
           (vars/wrap '[$b_2 {$a #{$a}}])))))                    ; sorted by name, each once

(deftest wrap-leaves-everything-else
  (in-test-ns
    (are [form] (identical? form (vars/wrap form))
      '(+ 1 2)
      '(quote $a)
      '(sh echo $a)  '(sh-str echo $a)  '(sh-lines ls $a)  '(sh-ok test -n $a)
      '$defined
      '(f $1 $ $a-b a$b $a.b))))

(deftest wrap-skips-sh-forms-but-not-their-neighbours
  (in-test-ns
    (is (= '(let [$a (cljsh.core/getvar "a")] (do (sh echo $b) $a))
           (vars/wrap '(do (sh echo $b) $a))))))
```

Through a connection (add to `server_eval_test.clj`), with a fake shell:

```clojure
(defn- shell-vars [vars]
  (fn [_mode cmd]
    (if-let [[_ n] (re-matches #"_cljsh_getvar (\w+)" cmd)]
      (if-let [o (vars n)] {:status 0 :out o} {:status 1})
      {:status 0 :out ""})))

(deftest dollar-names-read-shell-variables
  (tc/with-server [sock {}]
    (let [vars {"s" "scalar\u0000hello world\u0000"     "e" "scalar-export\u0000\u0000"
                "i" "integer\u000042\u0000"              "f" "float\u00001.5\u0000"
                "a" "array\u0000a\u0000\u0000b c\u0000"  "none" "array\u0000"
                "m" "association\u0000k1\u0000v1\u0000k2\u0000v2\u0000"}
          out #(:out (tc/run-eval sock % {:on-request (shell-vars vars)}))]
      (is (= "\"hello world\"\n" (out "$s")))
      (is (= "\"\"\n" (out "$e")))
      (is (= "43\n" (out "(inc $i)")))
      (is (= "1.5\n" (out "$f")))
      (is (= "[\"a\" \"\" \"b c\"]\n" (out "$a")))
      (is (= "[]\n" (out "$none")))
      (is (= "{\"k1\" \"v1\", \"k2\" \"v2\"}\n" (out "$m")))
      (is (= "\"vi\"\n" (out "(or $unset \"vi\")")))
      (is (= "[\"hello world\" \"hello world\"]\n" (out "[(getvar \"s\") (getvar 's)]"))))
    (let [r (tc/run-eval sock "(+ (count $s) (count $s))" {:on-request (shell-vars {"s" "scalar\u0000ab\u0000"})})]
      (is (= "4\n" (:out r)))
      (is (= [["c" "_cljsh_getvar s"]] (:requests r))))                           ; read once per top-level form
    (let [r (tc/run-eval sock "(sh-str echo $s)" {:on-request (shell-vars {})})]
      (is (= [["c" "echo $s"]] (:requests r))))                                    ; left for zsh
    (let [r (tc/run-eval sock "(getvar \"a;b\")" {:on-request (shell-vars {})})]
      (is (= 1 (:status r))) (is (= [] (:requests r))))))
```

- [ ] **Step 2: Run and see them fail** (`clojure -M:test -n cljsh.vars-test -n cljsh.server-eval-test`; FAIL: `cljsh.vars` not found, `getvar` unresolved).

- [ ] **Step 3: Implement `cljsh.core/getvar`.** Validate the name against `[A-Za-z_][A-Za-z0-9_]*` (a keyword or symbol is accepted through `name`), request `(str "_cljsh_getvar " name)` in `:capture` mode, return `nil` on a non-zero status, otherwise decode: the type is the text before the first NUL, cut at its first `-`; the values are the NUL-terminated strings after it.

- [ ] **Step 4: Implement `cljsh.vars/wrap`** and call it on each form in `session/run-forms` before `eval`. Collect, outside `(quote …)` and outside lists whose head resolves to one of `cljsh.core`'s `sh`, `sh-str`, `sh-lines`, `sh-ok`, the symbols matching the `$name` pattern for which `(resolve sym)` is nil. None: return the form itself. Otherwise `(let [$a (cljsh.core/getvar "a") …] form)`, names sorted.

  This reads each variable once, when its top-level form starts. A function defined with `$name` in its body keeps the value from definition time; `(getvar "name")` reads at call time. The README says so (Task 5).

- [ ] **Step 5: Run the Clojure suite** (`clojure -M:test`; 0 failures).

- [ ] **Step 6: Write the failing end-to-end tests** in `test/e2e/test_vars.py`, one warmed `ZshSession("bare1")` as in `test_eval.py`. Each case sets variables and checks `cljsh-eval` output by whole line:

| Test | zsh setup | Code | Expected line |
|---|---|---|---|
| `test_scalar` | `v1='jon doe'` | `(.toUpperCase $v1)` | `"JON DOE"` |
| `test_unexported_and_exported` | `export v2=ex` | `[$v2 (getenv "v2")]` | `["ex" "ex"]` |
| `test_awkward_value` | `v3=$'é b\n*'` | `[(count $v3) $v3]` | `[5 "é b\n*"]` |
| `test_array_with_empty_element` | `v4=(a '' 'b c')` | `$v4` | `["a" "" "b c"]` |
| `test_association` | `typeset -A v5=(k1 v1)` | `$v5` | `{"k1" "v1"}` |
| `test_numbers` | `typeset -i v6=41; typeset -F v7=1.5` | `[(inc $v6) $v7]` | `[42 1.5]` |
| `test_unset_is_nil` | none | `(or $v_nope "dflt")` | `"dflt"` |
| `test_tied_path` | none | `[(vector? $path) (string? $PATH)]` | `[true true]` |
| `test_under_ksh_arrays` | `setopt ksh_arrays` (unset after) | `$v4` | `["a" "" "b c"]` |
| `test_in_a_visit` | `v1='jon doe'` | visit: `count $v1)` via `form()` | `7` |
| `test_sh_forms_expand_in_zsh` | `v1='jon doe'` | `(sh-str echo $v1)` | `"jon doe"` |

- [ ] **Step 7: Run and see them fail** (`python3 -m unittest discover -s test/e2e -p test_vars.py`; FAIL: `_cljsh_getvar` not found, shown as an unset variable or an error).

- [ ] **Step 8: Implement `_cljsh_getvar`** in `cljsh.plugin.zsh` beside `_cljsh_context`, under `emulate -L zsh`, with every local prefixed `_cljsh_`. It runs through `_cljsh_run_user_command`, so the caller's variables (loop variables, function locals) are in scope.

- [ ] **Step 9: Run both suites** (`clojure -M:test`; `python3 -m unittest discover -s test/e2e`; all pass).

- [ ] **Step 10: Commit** (`feat: read zsh variables from Clojure with $name and getvar`)

---

### Task 3: The inline-form scanner

**Files:**
- Create: `cljsh-inline.zsh` (project root), `test/e2e/test_scan.py`

**Interfaces:**
- Produces, usable in a non-interactive `zsh -f` (the file has no interactive guard and defines functions only):
  - `_cljsh_inline_rewrite PREFIX TEXT`: scans `PREFIX` followed by `TEXT` (PREFIX is what zsh has already accepted of an unfinished command, or empty) and sets `REPLY` to TEXT with each inline form that starts inside TEXT replaced. Returns 0 if at least one form was replaced; otherwise returns 1 with `REPLY` equal to TEXT.
  - Each form is replaced by an expression that calls `_cljsh_arg` with the form's source text as its one argument, inside a command substitution, and splices that function's output (the argument encoding) in as exact separate arguments. Suggested, to be verified by the tests: `"${(@)${(@)${(@0)$(_cljsh_arg QUOTED)}:#}#x}"`, with QUOTED the form single-quoted for zsh.
- Consumes: nothing. `_cljsh_arg` is defined in Task 4; the tests here define a stub.

- [ ] **Step 1: Write the failing tests** in `test/e2e/test_scan.py`. No pty: each case runs `zsh -f` through `subprocess` with the line passed in an environment variable, sources `cljsh-inline.zsh`, defines

  ```zsh
  _cljsh_arg() { print -rn -- "x$1"$'\0' }                        # a form evaluates to its own source
  show() { print -rn -- "$#"; printf '\0%s' "$@"; print -rn -- $'\0\n' }
  ```

  calls `_cljsh_inline_rewrite "$PREFIX" "$LINE"`, prints the status, and for rewritten lines `eval`s `$REPLY` in a temp directory holding the files `foo.txt` and `bar.txt`. The test compares what each `show` received.

  Rewritten (line → arguments each `show` receives):

  | Line | `show` receives |
  |---|---|
  | `show a (+ 1234 5555) leg` | `a`, `(+ 1234 5555)`, `leg` |
  | `show (str "a)b" x) y` | `(str "a)b" x)`, `y` |
  | `show (str \) 1)` | `(str \) 1)` |
  | `show (get m 'a) z` | `(get m 'a)`, `z` |
  | `show (map #(inc %) [1 2])` | `(map #(inc %) [1 2])` |
  | `show (re-find #"a(b" s)` | `(re-find #"a(b" s)` |
  | `show (f {:a [1 (g)]})` | `(f {:a [1 (g)]})` |
  | `show (now)` | `(now)` |
  | `show (f 1) (g 2)` | `(f 1)`, `(g 2)` |
  | `show (f 1); show (g 2)` | first `(f 1)`, second `(g 2)` |
  | `show (f 1) \| cat` | `(f 1)` |
  | `show (f 1) > /dev/stdout` | `(f 1)` |
  | `FOO=1 show (f 1)` | `(f 1)` |
  | `true && show (f 1)` | `(f 1)` |
  | `if true; then show (f 1); fi` | `(f 1)` |
  | `for v in a b; do show (count $v); done` | twice `(count $v)` (zsh has not expanded `$v`) |
  | `show 'q' "d (x y)" (f 1)` | `q`, `d (x y)`, `(f 1)` |
  | `show $(echo hi) (f 1)` | `hi`, `(f 1)` |
  | `show x (f 1)` + newline + `show (g 2)` | first `x`, `(f 1)`; second `(g 2)` |
  | `true; (show (f 1))` | `(f 1)` |
  | PREFIX `for v in a b; do` + newline, TEXT `show (count $v)` | status 0; `REPLY` differs from TEXT and contains `_cljsh_arg` (not executed) |

  Untouched (status 1, `REPLY` equal to the line):

  `foo && (cd x; make)` · `(cd /tmp; ls)` · `{ (cd x) }` · `x=(1 2 3)` · `x+=(4 5)` · `typeset -a x=(a b)` · `ls (foo|bar)*.txt` · `ls (foo|bar)` · `ls (*.txt)` · `ls *(.)` · `print (#i)foo*` · `show (a b)c` · `show a(b c)` · `f () { echo hi }` · `function f () { echo hi }` · `for x (a b c) echo $x` · `case $x in (a b) echo;; esac` · `[[ $a == (x|y) ]]` · `[[ -n (x y) ]]` · `(( (1 + 2) * 3 ))` · `echo $(( (1 + 2) * 3 ))` · `echo ${x:-(a b)}` · `echo "(+ 1 2)"` · `echo '(+ 1 2)'` · `echo \(+ 1 2\)` · `echo $(date)` · `x=$(show (f 1))` · `` echo `show (f 1)` `` · `diff <(sort a) <(sort b)` · `print $((1+2))` · `show ()` · `show (+ 1 2` · `show (str "abc)` · `echo hi # (f 1)` (with `interactivecomments` set) · a here-document: `cat <<EOF` + newline + `x (a b)` + newline + `EOF` · `echo plain`.

  Also one test that a 2000-character line with forty forms is rewritten in under one second.

- [ ] **Step 2: Run and see them fail** (`python3 -m unittest discover -s test/e2e -p test_scan.py`; FAIL: `cljsh-inline.zsh` not found).

- [ ] **Step 3: Implement the scanner** in `cljsh-inline.zsh`: one pass over the characters under `emulate -L zsh`, tracking

  - zsh quoting and nesting, inside which nothing is a form: `'…'`, `"…"`, `$'…'`, a backslash escape, `$(…)`, backticks, `${…}`, `[[ … ]]`, `(( … ))`, `$(( … ))`;
  - command position: the start, and after `;` `&` `|` `&&` `||` `|&` a newline `(` `{` and the reserved words `if then else elif while until do time ! coproc`; prefix assignments (`NAME=…`) do not end it; the first other word is the command word, and the words after it are in argument position;
  - a command word of `for`, `foreach`, `select`, `case`, `function` or `repeat`: no forms until the next separator;
  - `#` at the start of a word when `interactivecomments` is set: stop;
  - `<<` anywhere outside quotes: leave the whole text untouched.

  At a `(` preceded by whitespace in argument position, find the matching `)` by Clojure's rules (strings with backslash escapes, including `#"…"`; a backslash takes the next character literally; nested `()` `[]` `{}`). It is a form when the character after that `)` is whitespace, the end, or one of `; | & ) < >`, it is not `()`, and, if it holds no whitespace, it holds none of `| * ? [ ~ ^ # <`. An unmatched `(` or anything else the scan cannot follow leaves the whole text untouched.

- [ ] **Step 4: Run the scanner tests and both suites** (all pass).

- [ ] **Step 5: Commit** (`feat: scanner for Clojure forms in command arguments`)

---

### Task 4: Inline forms at the prompt

**Files:**
- Create: `test/e2e/test_inline.py`
- Modify: `cljsh.plugin.zsh` (source `cljsh-inline.zsh`; `_cljsh_arg`; share `cljsh-eval`'s body; `_cljsh_line_finish`; `_cljsh_addhistory`; reset in `_cljsh_precmd`)

**Interfaces:**
- Consumes: `_cljsh_inline_rewrite PREFIX TEXT` (Task 3); the `A` frame (Task 1); `cljsh-eval`'s connection code (`_cljsh_ensure_server`, `_cljsh_context`, `_cljsh_send_frame`, `_cljsh_converse … eval`).
- Produces:
  - `_cljsh_arg CODE`: sends CODE in an `A` frame, relaying fd 1 and fd 2 as `cljsh-eval` does. On any non-zero result (error, interrupt, no contact) it stops the command it is an argument of: if the process expanding the arguments is the interactive shell (`$sysparams[ppid] == $$`) it sends that shell SIGINT, which abandons the rest of the line; otherwise it sends SIGTERM to `$sysparams[ppid]`, which ends that pipeline segment, subshell or background job before its command runs.
  - `_cljsh_line_finish`: a zle widget registered with `add-zle-hook-widget line-finish`. When `CLJSH_INLINE` is not `0`, `$CONTEXT` is `start` or `cont`, and the buffer matches the cheap pattern (whitespace followed by `(`), it calls `_cljsh_inline_rewrite "$PREBUFFER" "$BUFFER"`; on status 0 it calls `zle -I` and then sets `BUFFER=$REPLY`. It records the typed buffer of every accepted line of the command.
  - `_cljsh_addhistory`: a `zshaddhistory` hook. If any line of the command was rewritten, it adds the typed text (the recorded lines joined by newlines) with `print -sr` and returns 1, unless the typed text starts with a space and `hist_ignore_space` is set, in which case it only returns 1. Otherwise it returns 0. It clears the record; `_cljsh_precmd` clears it too.

- [ ] **Step 1: Write the failing tests** in `test/e2e/test_inline.py`. One warmed `ZshSession("bare1")`, which first defines

  ```zsh
  argshow() { print -r -- "n=$# ${(j:|:)${(@qqq)@}}" }
  ```

  In the tables of this plan, `\|` stands for a literal `|`.

  | Test | Typed | Expected |
  |---|---|---|
  | `test_form_as_argument` | `argshow a (+ 1234 5555) leg` | line `n=3 "a"\|"6789"\|"leg"` |
  | `test_typed_line_stays` | same | after the next prompt, one screen line ends with `argshow a (+ 1234 5555) leg` and no line contains `_cljsh_arg` |
  | `test_history_keeps_typed_line` | same, then up arrow and Enter, then `fc -ln -1` | the `n=3` line appears a second time; the history line is `argshow a (+ 1234 5555) leg` |
  | `test_arguments_arrive_exactly` | `argshow (identity ["a b" "" "*" "~" "c\nd"])` | line `n=5 "a b"\|""\|"*"\|"~"\|"c` followed by line `d"` |
  | `test_nil_is_no_argument` | `argshow a (do nil) b` | `n=2 "a"\|"b"` |
  | `test_collection_spreads` | `argshow (range 3) (keys {:k 1})` | `n=4 "0"\|"1"\|"2"\|":k"` |
  | `test_forms_zsh_would_misread` | `argshow (name 'a) (map #(inc %) [1]) (re-find #"a\(b" "a(b") (str \))` | `n=4 "a"\|"2"\|"a(b"\|")"` |
  | `test_printed_output_is_not_an_argument` | `argshow (do (println "said-aloud") 5)` | lines `said-aloud` and `n=1 "5"` |
  | `test_shares_state_with_visits` | visit `def inl-x 41)`, then `argshow (inc inl-x)` | `n=1 "42"` |
  | `test_failed_form_stops_the_line` | `argshow NOT-RUN (/ 1 0); echo also-not-run` | a line containing `Divide by zero`; no line matching `^n=` or `^also-not-run$`; then `echo alive` works |
  | `test_failed_form_in_pipeline_and_background` | `argshow p (/ 1 0) \| cat; echo after-pipe` then `argshow b (/ 1 0) &` | no line matching `^n=`; line `after-pipe` |
  | `test_evaluated_when_the_command_runs` | `mkdir -p $TMPDIR/inl && touch $TMPDIR/inl/{a,b,c}` then `cd $TMPDIR/inl && argshow (count (sh-lines ls))` | `n=1 "3"` |
  | `test_loop_variable` | `for w in aa bbb; do argshow (count $w); done` | lines `n=1 "2"` and `n=1 "3"` |
  | `test_continuation_lines` | `for w in aa bbb; do` Enter, `argshow (count $w)` Enter, `done` Enter; then `fc -ln -1` | the two `n=1` lines; history shows the three typed lines and no `_cljsh_arg` |
  | `test_function_defined_at_prompt` | `inlfn() { argshow (inc 41) }` then `inlfn` | `n=1 "42"` |
  | `test_ctrl_c_during_a_slow_form` | `argshow (Thread/sleep 60000)`, then Ctrl-C | prompt returns within 5 s; no line matching `^n=`; `argshow (+ 1 1)` then gives `n=1 "2"` |
  | `test_zsh_parentheses_untouched` | in a temp dir with `foo.txt` `bar.txt`: `print -l (foo\|bar)*.txt`; `true && (echo in-subshell)`; `arr=(x y); echo $#arr` | lines `bar.txt`, `foo.txt`, `in-subshell`, `2` |
  | `test_unbalanced_form` | `echo (+ 1 2` Enter, then Ctrl-C | no line matching `^3$`; the prompt returns and `echo alive` works |
  | `test_quoted_parentheses_are_literal` | `argshow '(+ 1 2)' \(x\)` | `n=2 "(+ 1 2)"\|"(x)"` |
  | `test_inline_off` | `CLJSH_INLINE=0` then `argshow (+ 1 2)` (then unset) | no line matching `^n=1 "3"$` |
  | `test_hist_ignore_space` | `setopt hist_ignore_space`, ` argshow (+ 1 2)` (leading space), `fc -ln -1` | the `n=1 "3"` line; the history line is not the `argshow` line and does not contain `_cljsh_arg` |

  In its own sessions (as `LifecycleTests` in `test_eval.py`):

  | Test | Steps | Expected |
  |---|---|---|
  | `test_first_use_is_an_inline_form` | fresh session; `argshow (+ 1 2)` | `n=1 "3"` within 40 s; exactly one server pid for the session; a following visit works |
  | `test_plain_lines_do_not_start_clojure` | fresh session; `echo plain; ls (nope\|none)* 2>/dev/null; echo done` | line `done`; no server pid |

- [ ] **Step 2: Run and see them fail** (`python3 -m unittest discover -s test/e2e -p test_inline.py`; FAIL: zsh's own pattern errors instead of `n=` lines).

- [ ] **Step 3: Implement** the pieces under Interfaces in `cljsh.plugin.zsh`. `cljsh-eval` and `_cljsh_arg` share one function that takes the frame type. `add-zle-hook-widget` is autoloaded (`autoload -Uz add-zle-hook-widget`). Keep `_cljsh_put_hook_first` and the `(` widget as they are.

- [ ] **Step 4: Run both suites** (`clojure -M:test`; `python3 -m unittest discover -s test/e2e`; all pass, stage-one tests included).

- [ ] **Step 5: Commit** (`feat: Clojure forms as command arguments at the prompt`)

---

### Task 5: Real configuration, README, limits

**Files:**
- Modify: `test/e2e/test_real_config.py`, `README.md`, `docs/stage-one-deferred.md`

**Interfaces:**
- Consumes: everything above. `ZshSession("real")` and the helpers in `test_real_config.py` (`line`, `shown`, `PROMPT_TOP`).

- [ ] **Step 1: Write the real-configuration tests** in `RealConfigTests` (they run only with `CLJSH_E2E_REAL=1`; the user's `~/.zshrc` now sources the plugin itself, and the harness sources it again):

  - `test_inline_form_runs_and_line_stays`: define `argshow` as in Task 4; type `argshow a (+ 1234 5555) leg`; expect line `n=3 "a"|"6789"|"leg"`, a screen line ending with the typed text (the transient prompt leaves `❯ ` before it), and no line containing `_cljsh_arg`.
  - `test_inline_history_is_the_typed_line`: `fc -ln -1` shows the typed line.
  - `test_inline_failure_stops_the_line`: `argshow x (/ 1 0); echo also-not-run`; `Divide by zero` shown, no `^n=` line, no `^also-not-run$` line, and the prompt's two lines come back.
  - `test_glob_still_works`: in a temp dir with `foo.txt`, `print -l (foo|bar)*.txt` prints `foo.txt`.
  - `test_plain_line_unchanged`: `echo plain-after-inline` prints once and the prompt returns.

- [ ] **Step 2: Run them** (`CLJSH_E2E_REAL=1 python3 -m unittest discover -s test/e2e -p test_real_config.py`). They are expected to pass with Tasks 1 to 4 in place; a failure is a real incompatibility with powerlevel10k, autosuggestions or syntax highlighting, to be fixed in `cljsh.plugin.zsh` with the failing test kept.

- [ ] **Step 3: Check what other hooks see.** In the real session, after an inline-form line, read what `preexec` hooks received (add a `preexec` function in the test that records `$1`, `$2`). If `$1` is the typed text, add an assertion. If it is the rewritten text and that cannot be changed cheaply, leave the assertion out and list "the terminal tab title and other `preexec` hooks may show the rewritten command" under the README's limits.

- [ ] **Step 4: Update `README.md`.** A section "Forms as arguments" after "Using it": the `invoice` example; what counts as a form (whole word in parentheses, in argument position; `(foo|bar)` and `(*.txt)` stay patterns; quote or escape to pass parentheses literally; `ls (README)` is now a call); the value table; evaluation when the command runs, in a subshell, so `(cd …)` and `(setenv …)` inside one do not change the shell; a failed form abandons the line. A section "zsh variables": `$name` and `(getvar "name")`, the types, unset is `nil`, read once per top-level form, left alone inside the `sh` forms, `$REPLY` is not reliable because the plugin uses it. Settings: `CLJSH_INLINE=0`. Limits: only lines that pass through the editor are rewritten (`r`, `fc -s`, aliases); no forms inside `$(…)`, quotes or here-documents; overlapping forms share one current directory; background-job notices show the rewritten command.

- [ ] **Step 5: Update `docs/stage-one-deferred.md`**: under "Worth picking up with stage two", mark which items stage two addressed and which remain, in one line each.

- [ ] **Step 6: Run everything**

Run: `clojure -M:test` and `CLJSH_E2E_REAL=1 python3 -m unittest discover -s test/e2e`
Expected: all pass; the user's `~/.zsh_history` size and modification time are unchanged apart from the user's own activity; `pgrep -fl cljsh.server` shows no process left by the tests.

- [ ] **Step 7: Commit** (`docs: README for inline forms and zsh variables; real-config tests`)

- [ ] **Step 8: Hand check with Jonathan in iTerm** (the controller's step, after the final review): `invoice (+ 1234 5555) leg` with his real tool; the typed line's colours under zsh-syntax-highlighting; the up arrow; `echo (count $path)`; a failing form; `ls (foo|bar)*`-style globs he uses; the iTerm tab title.
