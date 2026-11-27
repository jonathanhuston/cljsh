# cljsh Stage One Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Typing `(` on an empty zsh prompt opens a rebel-readline Clojure line whose code can see and change the shell's state, backed by one warm Clojure process per terminal tab.

**Architecture:** A zsh plugin (`cljsh.plugin.zsh`) binds `(`, starts one JVM per interactive shell, and during a "visit" relays the terminal to that JVM over a Unix socket using a small framed protocol. The JVM (`cljsh.server`) runs rebel-readline on a JLine `ExternalTerminal` fed by those frames, evaluates the line in a persistent session, and sends shell requests (`sh`, `cd`, `setenv`) back to zsh to run in the real shell.

**Tech Stack:** zsh 5.9 (`zsh/net/socket`, `zsh/zselect`, `zsh/system`, `zsh/stat`, `zsh/datetime`), Clojure 1.12.6 on OpenJDK 27, rebel-readline 0.1.11 (JLine 3.30.0), Java foreign-function API for `chdir`, cognitect test-runner, Python 3 standard library for end-to-end tests.

**Spec:** `docs/superpowers/specs/2026-11-26-cljsh-design.md` (read it first; this plan argues from it).

**Reference, not a starting point:** `spike/` (working throwaway of the socket terminal, the precmd handoff, the native `chdir`, and the screen-rendering test harness). `rebel-readline-master/` holds rebel-readline's source for reading its API. Do not import from either.

## Global Constraints

- Project root is `~/Claude/developer/cljsh/`. All paths below are relative to it. No path may be hard-coded to the user's account; derive from `$HOME`, `${0:A:h}` and the XDG variables.
- macOS, zsh 5.9, Java 22 or later assumed. Nothing gratuitously macOS-only.
- The visit runs **outside zle**: the widget sets a flag and calls `zle .accept-line` on the empty buffer; a `precmd` hook does the visit. Never write to the terminal from inside the widget and never call `zle reset-prompt` after output (it erases output; see spec, Lessons from the spike).
- Terminal settings are restored on every exit path of a visit (`always` block).
- End-to-end assertions are made on a **rendered screen** (cursor moves and clears honoured), never on raw bytes with escapes stripped.
- Tests wait on conditions (text appears on screen, file exists, process gone) with a timeout, not on fixed sleeps.
- User-visible text, exact:
  - starting: `cljsh: starting Clojure…`
  - start failed: `cljsh: Clojure did not start (see <log path>).`
  - lost process: `cljsh: lost contact with the Clojure process. The next ( starts a fresh one.`
  - killed: `cljsh: Clojure process killed (it did not respond to Ctrl-C). Definitions in this tab are lost; the next ( starts a fresh one.`
  - interrupted evaluation: `Interrupted.`
  - held output marker line: `;; --- output from earlier ---`
  - shell request with no shell: exception message `No shell is listening: sh, cd and setenv only work during a visit or cljsh-eval.`
  - startup-file error: `Error in ~/.cljshrc: <message>`
- Files and settings:
  - runtime dir: `${XDG_RUNTIME_DIR:-${TMPDIR:-/tmp}}/cljsh-$UID` (mode 700); socket `<runtime>/<shell pid>.sock`; server log `<runtime>/<shell pid>.log`
  - history: `${XDG_STATE_HOME:-$HOME/.local/state}/cljsh/history`
  - startup file: `${CLJSH_RC:-$HOME/.cljshrc}`
  - `CLJSH_JVM_OPTS` default `-XX:+UseSerialGC -Xmx1g -XX:TieredStopAtLevel=1 -Xms16m -XX:MaxNewSize=32m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30` (amended 2026-11-27 during Task 9: measured with the user's real `~/.clojure/deps.edn`, 132 MB after a first visit and 196 MB after a heavy one, 1.3–1.5 s start; the earlier three-option default measured 468 MB with that config); `--enable-native-access=ALL-UNNAMED` is always added
  - `CLJSH_PREWARM=1` starts the process when the shell starts; `CLJSH_START_TIMEOUT` default `30` seconds
- Launch command, run with the runtime dir as working directory and detached (`&!`, output to the log, stdin from `/dev/null`):
  `clojure -Sdeps "{:deps {cljsh/cljsh {:local/root \"$CLJSH_HOME\"}}}" -J<each opt> -M -m cljsh.server --socket <sock> --shell-pid $$ --history <history> --rc <rc>`
- Commit after every task. Commit messages end with the attribution line required by the session.

### Wire protocol (both sides implement exactly this)

A frame is an ASCII header line (fields separated by one space, ended by `\n`), followed for some types by a payload of exactly `<len>` **bytes**, where `<len>` is the last header field.

| Direction | Header | Payload | Meaning |
|---|---|---|---|
| zsh → server | `V <rows> <cols> <len>` | context | start a visit (first frame of the connection) |
| zsh → server | `E <len>` | code `\0` context | evaluate without the editor (first frame) |
| zsh → server | `I <len>` | terminal input bytes | keys typed |
| zsh → server | `W <rows> <cols>` | none | window size changed |
| zsh → server | `R <id> <status> <len>` | captured stdout (empty unless mode `c`) | result of a shell request |
| server → zsh | `O <fd> <len>` | bytes for fd `1` or `2` | output (in a visit both go to the terminal) |
| server → zsh | `X <id> <mode> <len>` | zsh command text | shell request; mode `t` terminal-attached, `c` capture stdout, `q` quiet |
| server → zsh | `D <status>` | none | finished: `0` ok, `1` an exception was reported |

- context = `cwd \0 NAME=value \0 NAME=value \0 …` (cwd first; every record ends with `\0`; all exported variables).
- One connection per visit or `cljsh-eval` call; the server closes it after `D`.
- A shell request whose command ended with status `130` is treated as interrupted.

## Review Focus

1. **Multibyte text** (typing `(str "héllo ✓")`, a directory or variable value containing `é`): lengths are bytes on both sides and the text arrives intact. Tests: Task 1 step 1, Task 8 step 1.
2. **Output that is large or looks like protocol** (a 1 MB string; output containing `D 0\n` or `\0`): shown intact, never parsed as frames. Tests: Task 1 step 1, Task 6 step 1.
3. **A shell directory the server cannot enter** (deleted, or name with spaces): a space-containing directory works; a missing one gives a one-line warning and the evaluation still runs. Tests: Task 5 step 1, Task 8 step 1.
4. **The process goes away by itself** (`(System/exit 0)` typed by the user; a stale socket file left by a crashed process): zsh says it lost contact, returns to a sane prompt, and the next `(` starts fresh. Tests: Task 9 step 1.
5. **A shell command that reads the terminal** (`(sh "read line; echo got:$line")`): the command gets a normal cooked terminal and the typed line. Test: Task 8 step 1.

---

### Task 1: Repository, build files and `cljsh.protocol`

**Files:**
- Create: `.gitignore`, `deps.edn`, `src/cljsh/protocol.clj`
- Test: `test/cljsh/protocol_test.clj`

**Interfaces:**
- Produces:
  - `(protocol/write-frame! ^OutputStream out ^String type fields payload)` → nil. `fields` is a vector of strings or integers **excluding** the length; `payload` is a byte array or nil. Appends the length field itself for payload types. Writes header and payload atomically (locks `out`) and flushes.
  - `(protocol/read-frame! ^InputStream in)` → `{:type "I" :fields ["…"] :payload bytes-or-nil}` (`:fields` excludes the length), or `nil` on EOF at a frame boundary. Throws `ex-info` with `{:cljsh/protocol-error true}` on a malformed header or EOF inside a frame.
  - `protocol/payload-types` = `#{"V" "E" "I" "R" "O" "X"}`
  - `(protocol/encode-context cwd env-map)` → bytes; `(protocol/decode-context bytes)` → `{:cwd "…" :env {"NAME" "value"}}`
  - `(protocol/encode-eval-payload code cwd env-map)` → bytes; `(protocol/decode-eval-payload bytes)` → `{:code "…" :cwd "…" :env {…}}`

- [ ] **Step 1: Set up the repository and write the failing tests**

`git init` in the project root. `.gitignore`: `closh-master/`, `rebel-readline-master/`, `.cpcache/`, `.DS_Store`, `.rebel_readline_history`, `*.sock`, `__pycache__/`.

`deps.edn`: `:paths ["src"]`; deps `org.clojure/clojure "1.12.6"`, `com.bhauman/rebel-readline "0.1.11"`; alias `:test` with `:extra-paths ["test"]`, the cognitect test-runner (`io.github.cognitect-labs/test-runner`, latest tag), `:main-opts ["-m" "cognitect.test-runner"]`, and `:jvm-opts ["--enable-native-access=ALL-UNNAMED"]`.

```clojure
(deftest round-trips
  (doseq [[type fields payload]
          [["I" [] (.getBytes "héllo ✓" "UTF-8")]
           ["W" [24 80] nil]
           ["R" [7 130] (byte-array 0)]
           ["O" [1] (.getBytes "D 0\nX 1 t 2\n\u0000" "UTF-8")]
           ["O" [2] (byte-array (repeat 1048576 (byte 65)))]]]
    (let [bos (java.io.ByteArrayOutputStream.)]
      (p/write-frame! bos type fields payload)
      (let [f (p/read-frame! (java.io.ByteArrayInputStream. (.toByteArray bos)))]
        (is (= type (:type f)))
        (is (= (mapv str fields) (:fields f)))
        (is (= (some-> payload seq) (some-> (:payload f) seq)))))))

(deftest header-length-is-bytes
  (let [bos (java.io.ByteArrayOutputStream.)]
    (p/write-frame! bos "I" [] (.getBytes "é" "UTF-8"))
    (is (= "I 2\n" (String. (.toByteArray bos) 0 4 "UTF-8")))))

(deftest eof-and-errors
  (is (nil? (p/read-frame! (java.io.ByteArrayInputStream. (byte-array 0)))))
  (is (thrown? clojure.lang.ExceptionInfo
               (p/read-frame! (java.io.ByteArrayInputStream. (.getBytes "I 5\nab")))))
  (is (thrown? clojure.lang.ExceptionInfo
               (p/read-frame! (java.io.ByteArrayInputStream. (.getBytes "Z nope\n"))))))

(deftest context
  (let [env {"HOME" "/Users/x" "MULTI" "a\nb" "U" "é" "EQ" "a=b"}]
    (is (= {:cwd "/tmp/my dir" :env env}
           (p/decode-context (p/encode-context "/tmp/my dir" env))))
    (is (= {:code "(+ 1 2)" :cwd "/" :env env}
           (p/decode-eval-payload (p/encode-eval-payload "(+ 1 2)" "/" env))))))
```

- [ ] **Step 2: Run to verify failure**

Run: `clojure -M:test`
Expected: FAIL, namespace `cljsh.protocol` not found.

- [ ] **Step 3: Implement `cljsh.protocol`** with the signatures above. Read headers one byte at a time up to `\n` (cap 256 bytes); a header whose type is unknown or whose numeric fields do not parse is a protocol error.

- [ ] **Step 4: Run to verify pass**

Run: `clojure -M:test`
Expected: all tests pass.

- [ ] **Step 5: Commit**

```bash
git add .gitignore deps.edn src test docs spike
git commit -m "feat: project skeleton and wire protocol framing"
```

---

### Task 2: `cljsh.shwords` — the `sh` argument rules

**Files:**
- Create: `src/cljsh/shwords.clj`
- Test: `test/cljsh/shwords_test.clj`

**Interfaces:**
- Produces:
  - `(shwords/quote-word ^String s)` → the string in single quotes, embedded `'` written as `'\''`
  - `(shwords/quote-value v)` → `""` for nil; for a sequential or set value, each element through `quote-word` joined by spaces; otherwise `(quote-word (str v))`
  - `(shwords/command-form args)` → a Clojure form that evaluates to the command string. Symbols, keywords and numbers are literal text; a string is passed through as written; a list or vector is evaluated and passed through `quote-value`. Parts are joined by single spaces.

- [ ] **Step 1: Write the failing tests**

```clojure
(defn cmd [args] (eval (sw/command-form args)))

(deftest rules
  (is (= "ls -la *.txt" (cmd '(ls -la *.txt))))
  (is (= "git log :foo 42" (cmd '(git log :foo 42))))
  (is (= "ls ~/foo | head -3" (cmd '("ls ~/foo | head -3"))))
  (is (= "echo '3'" (cmd '(echo (+ 1 2)))))
  (is (= "echo 'a b' 'c'\\''d'" (cmd '(echo ["a b" "c'd"]))))
  (is (= "echo ''" (cmd '(echo (str)))))
  (is (= "echo " (cmd '(echo (seq []))))))

(deftest quoting
  (is (= "'it'\\''s'" (sw/quote-word "it's")))
  (is (= "''" (sw/quote-word "")))
  (is (= "" (sw/quote-value nil)))
  (is (= "'1' '2'" (sw/quote-value [1 2]))))
```

- [ ] **Step 2: Run to verify failure** — `clojure -M:test -n cljsh.shwords-test`; expected FAIL, namespace not found.
- [ ] **Step 3: Implement `cljsh.shwords`.**
- [ ] **Step 4: Run to verify pass** — same command; expected PASS.
- [ ] **Step 5: Commit** — `git add src/cljsh/shwords.clj test/cljsh/shwords_test.clj && git commit -m "feat: sh argument rules"`

---

### Task 3: `cljsh.output` and `cljsh.session`

**Files:**
- Create: `src/cljsh/output.clj`, `src/cljsh/session.clj`
- Test: `test/cljsh/output_test.clj`, `test/cljsh/session_test.clj`

**Interfaces:**
- Produces:
  - `(output/held-buffer)` / `(output/held-buffer limit-chars)` (default 65536) → buffer; `(output/hold! buf s)`; `(output/drain! buf)` → held text (oldest dropped past the limit), `""` when empty, and clears it
  - `(output/sink buf write-fn)` → `{:writer java.io.Writer :set-live! (fn [live?])}`. While live, text goes to `(write-fn string)`; otherwise to `hold!`. Starts not live. The writer never throws after the connection is gone.
  - `(session/create)` → session
  - `(session/current-ns session)` → Namespace
  - `(session/eval-string! session code {:keys [out err print-value persist?]})` → `:ok`, `:error` or `:interrupted`. Reads every form in `code` (`:read-cond :allow`) and evaluates in order with `*out*`/`*err*` bound to `out`/`err`, `*repl*` true, and the session's bindings. Calls `(print-value v)` per result. On an exception: prints Clojure's short REPL message (`clojure.main/ex-triage` + `ex-str`) to `err`, sets `*e`, skips remaining forms, returns `:error`. If the thread was interrupted (or the exception carries `:cljsh/interrupted`): prints `Interrupted.` to `err`, clears the interrupt flag, returns `:interrupted`. With `persist?` true, writes back `*ns*`, `*1`, `*2`, `*3`, `*e` and the REPL-settable vars that `clojure.main/with-bindings` establishes.

- [ ] **Step 1: Write the failing tests**

```clojure
;; output_test
(deftest held
  (let [b (o/held-buffer 10)]
    (is (= "" (o/drain! b)))
    (o/hold! b "abcdef") (o/hold! b "ghijkl")
    (is (= "cdefghijkl" (o/drain! b)))
    (is (= "" (o/drain! b)))))

(deftest sink-routes
  (let [b (o/held-buffer) seen (atom "")
        {:keys [writer set-live!]} (o/sink b #(swap! seen str %))]
    (binding [*out* writer] (print "early") (flush))
    (set-live! true)
    (binding [*out* writer] (print "live") (flush))
    (set-live! false)
    (binding [*out* writer] (print "late") (flush))
    (is (= "live" @seen))
    (is (= "earlylate" (o/drain! b)))))

;; session_test
(defn run [s code & {:as opts}]
  (let [out (java.io.StringWriter.) err (java.io.StringWriter.) vals (atom [])]
    {:status (s/eval-string! s code (merge {:out out :err err :persist? true
                                            :print-value #(swap! vals conj %)} opts))
     :out (str out) :err (str err) :vals @vals}))

(deftest persists
  (let [s (s/create)]
    (is (= {:status :ok :vals [3 4]} (select-keys (run s "(+ 1 2) (+ 2 2)") [:status :vals])))
    (run s "(def sess-x 41)")
    (is (= [42] (:vals (run s "(inc sess-x)"))))
    (is (= [42] (:vals (run s "*1"))))
    (run s "(in-ns 'sess.other)")
    (is (= "sess.other" (str (s/current-ns s))))
    (run s "(clojure.core/in-ns 'user) (set! *print-length* 3)")
    (is (= [3] (:vals (run s "*print-length*"))))))

(deftest no-persist
  (let [s (s/create)]
    (run s "(in-ns 'sess.temp) 7" :persist? false)
    (is (= "user" (str (s/current-ns s))))
    (is (not= [7] (:vals (run s "*1"))))))

(deftest errors
  (let [s (s/create) r (run s "(/ 1 0) (def never-defined 1)")]
    (is (= :error (:status r)))
    (is (re-find #"Divide by zero" (:err r)))
    (is (= :error (:status (run s "never-defined"))))
    (is (= [ArithmeticException] (:vals (run s "(class *e)"))))
    (is (= :error (:status (run s "(+ 1"))))))

(deftest printed-output
  (is (= "hi\n" (:out (run (s/create) "(println \"hi\")")))))

(deftest interrupted
  (let [s (s/create) t (Thread/currentThread)]
    (future (Thread/sleep 200) (.interrupt t))
    (let [r (run s "(Thread/sleep 30000)")]
      (is (= :interrupted (:status r)))
      (is (re-find #"Interrupted\." (:err r)))
      (is (false? (Thread/interrupted))))))
```

- [ ] **Step 2: Run to verify failure** — `clojure -M:test -n cljsh.output-test -n cljsh.session-test`; expected FAIL, namespaces not found.
- [ ] **Step 3: Implement `cljsh.output` and `cljsh.session`.** `session/create` starts in `user` with `clojure.main/repl-requires` applied there.
- [ ] **Step 4: Run to verify pass** — same command; expected PASS.
- [ ] **Step 5: Commit** — `git add src/cljsh/output.clj src/cljsh/session.clj test/cljsh/output_test.clj test/cljsh/session_test.clj && git commit -m "feat: held output and persistent evaluation session"`

---

### Task 4: `cljsh.native`, `cljsh.shell` and `cljsh.core` — reaching the shell

**Files:**
- Create: `src/cljsh/native.clj`, `src/cljsh/shell.clj`, `src/cljsh/core.clj`
- Test: `test/cljsh/native_test.clj`, `test/cljsh/core_test.clj`

**Interfaces:**
- Consumes: `shwords/command-form`, `shwords/quote-word` (Task 2).
- Produces:
  - `(native/chdir! path)` → nil; throws `ex-info` if the directory cannot be entered (libc `chdir` through `java.lang.foreign`; see `spike/chdir_test.clj`)
  - `(shell/make-channel send-request!)` → channel, where `(send-request! id mode-letter command-string)` writes the `X` frame; `(shell/deliver-result! channel id status ^bytes out)`; `(shell/close-channel! channel)` (wakes any waiting request with the no-shell exception)
  - `shell/*channel*` — dynamic, nil outside a connection
  - `(shell/request! mode cmd)` with mode `:tty`, `:capture` or `:quiet` → `{:status long :out bytes}`. One request at a time per channel. Throws `ex-info` (message from Global Constraints, data `{:cljsh/no-shell true}`) when there is no open channel; throws `ex-info` `{:cljsh/interrupted true}` when status is 130.
  - `(shell/set-context! {:cwd … :env …})` → nil: stores both, then `chdir!`; if that fails prints `cljsh: cannot enter <cwd>; staying in <previous>` to `*err*` and keeps the previous directory. `(shell/cwd)` → string, `(shell/env)` → map.
  - `cljsh.core`: macros `sh`, `sh-str`, `sh-lines`, `sh-ok`; functions `sh*`, `sh-str*`, `sh-lines*`, `sh-ok*` (one command string), `cd`, `setenv`, `getenv`, `path`

- [ ] **Step 1: Write the failing tests**

```clojure
;; native_test — restores the original directory in a fixture
(deftest chdir-follows
  (let [d (str (java.nio.file.Files/createTempDirectory "cljsh" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (spit (str d "/f.txt") "here")
    (n/chdir! d)
    (is (= "here" (slurp "f.txt")))
    (is (thrown? clojure.lang.ExceptionInfo (n/chdir! (str d "/missing"))))
    (is (= "here" (slurp "f.txt")))))

;; core_test — a fake shell answers requests
(defn with-shell* [answer f]
  (let [sent (atom []) ch (atom nil)]
    (reset! ch (shell/make-channel
                (fn [id mode cmd]
                  (swap! sent conj [mode cmd])
                  (let [{:keys [status out] :or {status 0 out ""}} (answer mode cmd)]
                    (future (shell/deliver-result! @ch id status (.getBytes ^String out "UTF-8")))))))
    (binding [shell/*channel* @ch] [(f) @sent])))

(deftest capture-forms
  (is (= ["hi" [["c" "echo hi"]]] (with-shell* (fn [_ _] {:out "hi\n\n"}) #(c/sh-str echo hi))))
  (is (= ["hi"] (take 1 (with-shell* (fn [_ _] {:out "hi\n"}) #(c/sh-str* "echo hi")))))
  (is (= [["a" "b"]] (take 1 (with-shell* (fn [_ _] {:out "a\nb\n"}) #(c/sh-lines ls)))))
  (is (= [[]] (take 1 (with-shell* (fn [_ _] {:out ""}) #(c/sh-lines ls))))))

(deftest status-forms
  (is (= [3 [["t" "false"]]] (with-shell* (fn [_ _] {:status 3}) #(c/sh false))))
  (is (= [true [["q" "test -f deps.edn"]]] (with-shell* (fn [_ _] {}) #(c/sh-ok test -f deps.edn))))
  (is (= [false] (take 1 (with-shell* (fn [_ _] {:status 1}) #(c/sh-ok false))))))

(deftest interrupted-command
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Interrupted"
        (with-shell* (fn [_ _] {:status 130}) #(c/sh sleep 30)))))

(deftest no-shell
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No shell is listening" (c/sh* "ls"))))

(deftest cd-and-env
  (let [d (str (.getCanonicalPath (java.io.File. (System/getProperty "java.io.tmpdir"))))]
    (shell/set-context! {:cwd (System/getProperty "user.dir") :env {"A" "1"}})
    (let [[r sent] (with-shell* (fn [_ _] {:out d}) #(c/cd d))]
      (is (= d r))
      (is (= [["c" (str "builtin cd -- '" d "' && print -rn -- \"$PWD\"")]] sent))
      (is (= d (shell/cwd)))
      (is (= (str d "/x.txt") (str (c/path "x.txt"))))
      (is (= "/abs/y" (str (c/path "/abs/y")))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (with-shell* (fn [_ _] {:status 1}) #(c/cd "/nope"))))
    (is (= "1" (c/getenv "A")))
    (let [[r sent] (with-shell* (fn [_ _] {}) #(c/setenv "K" "it's"))]
      (is (= "it's" r))
      (is (= [["t" "export K='it'\\''s'"]] sent))
      (is (= "it's" (c/getenv "K")))
      (is (= {"A" "1" "K" "it's"} (c/getenv))))))
```

- [ ] **Step 2: Run to verify failure** — `clojure -M:test -n cljsh.native-test -n cljsh.core-test`; expected FAIL, namespaces not found.
- [ ] **Step 3: Implement the three namespaces.** `sh-str` decodes UTF-8 and strips all trailing `\n`. `(cd)` with no argument goes to `$HOME`. `cd` calls `native/chdir!` with the directory zsh reports and updates the stored cwd. The capture and quiet forms ignore a non-zero status (other than 130).
- [ ] **Step 4: Run to verify pass** — same command; expected PASS.
- [ ] **Step 5: Commit** — `git add src/cljsh/native.clj src/cljsh/shell.clj src/cljsh/core.clj test/cljsh/native_test.clj test/cljsh/core_test.clj && git commit -m "feat: shell requests, directory following and cljsh.core API"`

---

### Task 5: `cljsh.server` — socket server, no-editor evaluation, lifecycle

**Files:**
- Create: `src/cljsh/server.clj`, `test/cljsh/test_client.clj`
- Test: `test/cljsh/server_eval_test.clj`

**Interfaces:**
- Consumes: everything from Tasks 1–4.
- Produces:
  - `(server/start! {:keys [socket shell-pid history rc exit-fn]})` → `{:stop! (fn [])}`. Loads `rc` (if the file exists) into `user` first, with its output and any error (`Error in ~/.cljshrc: …`) going to the held buffer; then binds the socket and accepts on a daemon thread, one thread per connection. `exit-fn` (default `#(System/exit %)`) is called with 0 when the process `shell-pid` no longer exists (checked every 2 seconds). Deletes the socket file on stop and on JVM shutdown. `cljsh.core` is referred into `user`.
  - `(server/-main & args)` parsing `--socket --shell-pid --history --rc`
  - An `E` connection: `set-context!`, evaluate with `persist? false`, values printed with `prn` to fd 1, errors to fd 2, `shell/*channel*` bound to this connection, then `D 0` or `D 1`. After `D`, the channel is closed and the connection's sink stops being live.
  - Test client:
    - `(tc/with-server [sock opts] & body)` — starts a server on a temp socket (short path), binds `sock` to its path and `tc/*server*` to `{:exits atom-of-vector :history path :rc path}`. `opts` may hold `:rc-content` (written to the rc file before start) and `:shell-pid` (default: this JVM's pid). The server's `exit-fn` appends its argument to `:exits` instead of exiting.
    - `(tc/run-eval sock code {:keys [cwd env on-request]})` → `{:out "…" :err "…" :status n :requests [[mode cmd] …]}` where `(on-request mode cmd)` returns `{:status n :out "…"}` (default: status 0, no output)
    - `(tc/temp-dir-with {"name" "content"})` → path of a new temp dir holding those files; `(tc/wait-until pred timeout-ms)` → truthy or throws

- [ ] **Step 1: Write the failing tests**

```clojure
(deftest evaluates
  (tc/with-server [sock {}]
    (is (= {:out "3\n" :err "" :status 0} (select-keys (tc/run-eval sock "(+ 1 2)" {}) [:out :err :status])))
    (let [r (tc/run-eval sock "(/ 1 0)" {})]
      (is (= 1 (:status r))) (is (re-find #"Divide by zero" (:err r))))
    (tc/run-eval sock "(def srv-x 41)" {})
    (is (= "42\n" (:out (tc/run-eval sock "(inc srv-x)" {}))))
    (tc/run-eval sock "(in-ns 'srv.other)" {})
    (is (= "\"user\"\n" (:out (tc/run-eval sock "(str *ns*)" {}))))))

(deftest context-and-requests
  (tc/with-server [sock {}]
    (let [d (tc/temp-dir-with {"f.txt" "from-file"})]
      (is (= "\"from-file\"\n" (:out (tc/run-eval sock "(slurp \"f.txt\")" {:cwd d}))))
      (is (= "\"é\"\n" (:out (tc/run-eval sock "(getenv \"U\")" {:cwd d :env {"U" "é"}})))))
    (let [r (tc/run-eval sock "(sh-str echo hi)" {:on-request (fn [m c] {:out "hi\n"})})]
      (is (= "\"hi\"\n" (:out r))) (is (= [["c" "echo hi"]] (:requests r))))
    (let [r (tc/run-eval sock "(+ 1 1)" {:cwd "/definitely/missing"})]
      (is (= "2\n" (:out r))) (is (re-find #"cannot enter /definitely/missing" (:err r))))))

(deftest shell-request-after-connection-ends
  (tc/with-server [sock {}]
    (tc/run-eval sock "(def late (future (Thread/sleep 300) (try (sh* \"ls\") (catch Exception e (ex-message e)))))" {})
    (Thread/sleep 600)
    (is (re-find #"No shell is listening" (:out (tc/run-eval sock "@late" {}))))))

(deftest startup-file
  (tc/with-server [sock {:rc-content "(def from-rc 5) (println \"rc-said\")"}]
    (is (= "5\n" (:out (tc/run-eval sock "from-rc" {})))))
  (tc/with-server [sock {:rc-content "(/ 1 0)"}]
    (is (= "2\n" (:out (tc/run-eval sock "(+ 1 1)" {}))))))

(deftest exits-with-its-shell
  (let [p (.start (ProcessBuilder. ["sleep" "1"]))]
    (tc/with-server [sock {:shell-pid (.pid p)}]
      (tc/wait-until #(= [0] @(:exits tc/*server*)) 6000)
      (is (= [0] @(:exits tc/*server*))))))
```

- [ ] **Step 2: Run to verify failure** — `clojure -M:test -n cljsh.server-eval-test`; expected FAIL, namespaces not found.
- [ ] **Step 3: Implement `cljsh.server` (eval path and lifecycle) and `test/cljsh/test_client.clj`.** Use `ServerSocketChannel`/`SocketChannel` with `StandardProtocolFamily/UNIX` and plain blocking streams made directly on the channel, one per direction (see `spike/src/spike/server.clj` for why). A reader thread per connection dispatches incoming frames (`R` → `shell/deliver-result!`); a client EOF closes the channel and interrupts the evaluating thread. A `V` first frame may be rejected with `D 1` until Task 6.
- [ ] **Step 4: Run to verify pass** — `clojure -M:test`; expected all PASS.
- [ ] **Step 5: Commit** — `git add src/cljsh/server.clj test/cljsh/test_client.clj test/cljsh/server_eval_test.clj && git commit -m "feat: socket server with no-editor evaluation and lifecycle"`

---

### Task 6: Visits — rebel-readline over the socket

**Files:**
- Create: `src/cljsh/terminal.clj`
- Modify: `src/cljsh/server.clj`, `test/cljsh/test_client.clj`
- Test: `test/cljsh/server_visit_test.clj`

**Interfaces:**
- Consumes: Task 5's server and test client; `output/sink`, `session/eval-string!`.
- Produces:
  - `(terminal/make-terminal ^InputStream in ^OutputStream out rows cols term-type)` → JLine `ExternalTerminal`, UTF-8, sized
  - `(terminal/resize! term rows cols)` → sets the size and raises `WINCH`
  - `(terminal/read-form-line! term {:keys [ns history-file]})` → the accepted line, or nil when the user left without evaluating (Ctrl-C, Ctrl-D, blank line, or Backspace while the buffer is exactly `(`). The line is pre-filled with `(`. The prompt and completion use `ns`. rebel-readline's user config (`~/.clojure/rebel_readline.edn`) is merged the way `rebel-readline.clojure.main/repl*` does it, with `:redirect-output false`. History goes to `history-file`.
  - A `V` connection: `set-context!` (TERM from the context's env, default `xterm-256color`); print held output if any, preceded by the marker line; `read-form-line!`; print held output again if any arrived during the edit; evaluate with `persist? true`, values printed with rebel-readline's `syntax-highlight-prn`, `*in*` reading from the terminal; `D 0` or `D 1`. The connection's sink is live only while evaluating. `I` frames feed the terminal's input; `W` frames call `resize!`. A terminal `INT` signal during evaluation interrupts the evaluating thread.
  - Test client: `(tc/run-visit sock steps {:keys [rows cols cwd env on-request]})` → `{:text "…" :status n}`. `steps` is a vector of `[input wait]` pairs; `input` is a string sent as an `I` frame, `wait` is a regex to wait for in the ANSI-stripped output (or nil). The client starts by waiting for the `=> (` prompt. `:text` is all `O` payloads with ANSI sequences stripped.

- [ ] **Step 1: Write the failing tests**

```clojure
(def enter "\r") (def ctrl-c "\u0003") (def ctrl-d "\u0004") (def backspace "\u007f") (def tab "\t")

(deftest evaluates-and-keeps-state
  (tc/with-server [sock {}]
    (let [r (tc/run-visit sock [["* 1000 1001)" nil] [enter nil]] {})]
      (is (= 0 (:status r))) (is (re-find #"1001000" (:text r))))
    (tc/run-visit sock [["def vis-x 41)" nil] [enter nil]] {})
    (is (re-find #"42" (:text (tc/run-visit sock [["inc vis-x) (println \"said\")" nil] [enter nil]] {}))))
    (tc/run-visit sock [["in-ns 'vis.other)" nil] [enter nil]] {})
    (is (re-find #"vis\.other=> \(" (:text (tc/run-visit sock [[ctrl-c nil]] {}))))
    ;; the no-editor path starts in the session's namespace
    (is (= "\"vis.other\"\n" (:out (tc/run-eval sock "(str *ns*)" {}))))))

(deftest editor-features
  (tc/with-server [sock {}]
    (is (re-find #"map-indexed" (:text (tc/run-visit sock [["map-in" nil] [tab #"map-indexed"] [ctrl-c nil]] {}))))
    (is (re-find #"\b3\b" (:text (tc/run-visit sock [["let [a 1" nil] [enter nil] ["b 2]" nil] [enter nil] ["(+ a b))" nil] [enter nil]] {}))))
    (let [r (tc/run-visit sock [["/ 1 0)" nil] [enter nil]] {})]
      (is (= 1 (:status r))) (is (re-find #"Divide by zero" (:text r))))))

(deftest leaving-without-evaluating
  (tc/with-server [sock {}]
    (doseq [keys [ctrl-c ctrl-d (str backspace enter) backspace]]
      (is (= 0 (:status (tc/run-visit sock [[keys nil]] {}))) (pr-str keys)))
    ;; backspace over text other than the first "(" is ordinary editing
    (is (re-find #"\b7\b" (:text (tc/run-visit sock [["+ 3 44" nil] [backspace nil] [")" nil] [enter nil]] {}))))))

(deftest output-between-visits-is-held
  (tc/with-server [sock {}]
    (let [r (tc/run-visit sock [["future (Thread/sleep 500) (println \"from-the-future\"))" nil] [enter nil]] {})]
      (is (not (re-find #"from-the-future" (:text r)))))
    (Thread/sleep 900)
    (is (re-find #"(?s);; --- output from earlier ---.*from-the-future.*=> \("
                 (:text (tc/run-visit sock [[ctrl-c nil]] {}))))))

(deftest startup-file-output-is-shown-at-first-visit
  (tc/with-server [sock {:rc-content "(println \"rc-said\") (/ 1 0)"}]
    (is (re-find #"(?s)rc-said.*Error in ~/\.cljshrc: Divide by zero" (:text (tc/run-visit sock [[ctrl-c nil]] {}))))))

(deftest interrupt-and-input
  (tc/with-server [sock {}]
    (let [t0 (System/currentTimeMillis)
          r (tc/run-visit sock [["Thread/sleep 60000)" nil] [enter nil] [ctrl-c #"Interrupted\."]] {})]
      (is (< (- (System/currentTimeMillis) t0) 5000))
      (is (re-find #"Interrupted\." (:text r))))
    (is (re-find #"\"typed line\"" (:text (tc/run-visit sock [["read-line)" nil] [enter nil] ["typed line\r" nil]] {}))))))

(deftest history-size-resize-and-big-output
  (tc/with-server [sock {}]
    (tc/run-visit sock [["+ 20 22)" nil] [enter nil]] {:cwd (tc/temp-dir-with {})})
    (is (re-find #"\(\+ 20 22\)" (slurp (:history tc/*server*))))
    (let [d (tc/temp-dir-with {})]
      (tc/run-visit sock [["+ 1 1)" nil] [enter nil]] {:cwd d})
      (is (not (.exists (java.io.File. d ".rebel_readline_history")))))
    (is (re-find #"\b4\b" (:text (tc/run-visit sock [["+ 2" nil] [{:resize [40 120]} nil] [" 2)" nil] [enter nil]] {}))))
    (is (re-find #"x{1000}\nD 0\n" (:text (tc/run-visit sock [["print (str (apply str (repeat 1048576 \\x)) \"\\nD 0\\n\"))" nil] [enter nil]] {}))))
    (is (re-find #"héllo ✓" (:text (tc/run-visit sock [["str \"héllo ✓\")" nil] [enter nil]] {}))))))
```

- [ ] **Step 2: Run to verify failure** — `clojure -M:test -n cljsh.server-visit-test`; expected FAIL.
- [ ] **Step 3: Implement `cljsh.terminal`, the `V` path in `cljsh.server`, and `tc/run-visit`** (a step whose input is `{:resize [rows cols]}` sends a `W` frame). Create a fresh line reader per visit, as the spike does. Buffer terminal output so it is framed in chunks of up to 8 KB rather than per character, and flush before every `X` and `D` frame.
- [ ] **Step 4: Run to verify pass** — `clojure -M:test`; expected all PASS.
- [ ] **Step 5: Commit** — `git add src/cljsh/terminal.clj src/cljsh/server.clj test/cljsh && git commit -m "feat: visits with rebel-readline over the socket"`

---

### Task 7: zsh plugin — process lifecycle, `cljsh-eval`, and the end-to-end harness

**Files:**
- Create: `cljsh.plugin.zsh`, `test/e2e/ptyscreen.py`
- Test: `test/e2e/test_eval.py`

**Interfaces:**
- Consumes: the launch command, paths, settings, messages and wire protocol from Global Constraints; the server from Tasks 5–6.
- Produces (zsh):
  - `CLJSH_HOME` — the plugin's own directory (`${0:A:h}` at source time)
  - `_cljsh_ensure_server` → returns 0 with `_cljsh_sock` (path) and `_cljsh_pid` set, starting the process if `_cljsh_pid` is not alive or the socket does not accept a connection (a stale socket file is removed first). Shows the starting notice on the terminal while waiting and erases it when ready. Returns 1 after printing the start-failed message.
  - `_cljsh_converse <sock fd> <visit|eval>` → the frame loop: `O` → copy payload to the terminal (visit) or to fd 1 / fd 2 (eval); `X` → `_cljsh_handle_request`; `D <status>` → return that status; EOF → print the lost-contact message, return 2. In `visit` mode it also relays terminal input and window-size changes (Task 8).
  - `_cljsh_handle_request <id> <mode> <command>` → runs `eval "$command"` in the current shell and sends the `R` frame. Mode `t`: stdio untouched. Mode `c`: stdout to a temp file whose bytes become the payload. Mode `q`: stdout and stderr to `/dev/null`.
  - `cljsh-eval <code…>` → joins its arguments with spaces, runs an `E` conversation, returns its status
  - `_cljsh_stop_server` (kills `_cljsh_pid`, removes the socket) and a `zshexit` hook that calls it
  - Sourcing is a no-op in a non-interactive shell and idempotent in an interactive one.
- Produces (Python, standard library only):
  - `ptyscreen.Screen(rows=30, cols=100)` with `.feed(text)`, `.lines()`, `.text()` — taken from `spike/screen_test.py`, including the held-back partial escape sequence
  - `ptyscreen.ZshSession(mode="bare1", env=None)` — forks `zsh -f -i` in a pty (`mode` `"bare1"`: `PS1='ZSH> '`; `"bare2"`: `PS1=$'TOPLINE\nZSH> '`; `"real"`: `zsh -i` with the user's configuration), sources the plugin, isolates `XDG_STATE_HOME`, `XDG_RUNTIME_DIR` and `CLJSH_RC` in a temp dir. Methods: `.send(text)`, `.wait_for(substring, timeout=15)` (raises with a screen dump), `.wait_for_match(regex, timeout=15)` → match object, `.wait_for_prompt(timeout=15)` (the last non-blank screen line ends with the prompt and nothing after it), `.text()` (rendered screen as one string), `.lines_between(a, b)` → rendered text between the last line containing `a` and the next containing `b`, `.clear()` (runs `clear` and waits for the prompt, so `.text()` then shows only what follows), `.resize(rows, cols)` (sets the pty size and signals `WINCH`), `.close()`
  - module functions `wait_until(pred, timeout)`, `alive(pid)`, `form(z, text, expect)` (types `(`, waits for `=> (`, types `text` and Enter, waits for `expect`), `form_slow` (the same with 40-second waits, for when the process may be restarting)
  - In the test listings below, `z` is the class's shared session (`cls.z`) unless a test makes its own.

Mechanisms that the tests do not determine (decided; follow them):
- Functions that touch frames start with `emulate -L zsh; setopt localoptions no_multibyte` so `${#var}` counts bytes.
- Read a header with `IFS=' ' read -r -u $fd -A fields`; copy a payload with `sysread -c count -s <n> -i <from> -o <to>` in a loop until `<n>` bytes are moved. Never mix in buffered readers.
- Start the process with `&!` under `setopt localoptions no_monitor no_notify`; `_cljsh_pid=$!` (the `clojure` script `exec`s `java`, so this is the JVM).
- Create the runtime dir with `mkdir -p -m 700`.

- [ ] **Step 1: Write `ptyscreen.py` and the failing tests** (`unittest`; one `ZshSession("bare1")` per class in `setUpClass`)

```python
class EvalTests(unittest.TestCase):
    def test_prints_result_and_status(self):
        z.send("cljsh-eval '(+ 1 2)'; echo status=$?\r"); z.wait_for("status=0")
        self.assertIn("3", z.lines_between("cljsh-eval '(+ 1 2)'", "status=0"))
    def test_exception_status(self):
        z.send("cljsh-eval '(/ 1 0)'; echo status=$?\r"); z.wait_for("status=1")
        self.assertIn("Divide by zero", z.text())
    def test_state_is_shared(self):
        z.send("cljsh-eval '(def e2e-x 41)'\r"); z.wait_for("#'user/e2e-x")
        z.send("echo \"got-$(cljsh-eval '(inc e2e-x)')\"\r"); z.wait_for("got-42")
    def test_alias_through_sh_str(self):
        z.send("alias hello-alias='echo from-alias'\r")
        z.send("cljsh-eval '(sh-str hello-alias)'\r"); z.wait_for('"from-alias"')
    def test_follows_directory(self):
        z.send("mkdir -p $TMPDIR/cljsh\\ é && cd $TMPDIR/cljsh\\ é && echo here > f.txt\r")
        z.send("cljsh-eval '(slurp \"f.txt\")'\r"); z.wait_for('"here\\n"')
    def test_no_job_noise_and_private_runtime_dir(self):
        z.send("jobs; echo jobs-done\r"); z.wait_for("jobs-done")
        self.assertNotIn("[1]", z.text())
        z.send("stat -f %Lp ${_cljsh_sock:h}\r"); z.wait_for("700")

class LifecycleTests(unittest.TestCase):
    def test_notice_then_dies_with_shell(self):
        z = ZshSession("bare1"); z.send("cljsh-eval '(+ 40 2)'\r")
        z.wait_for("cljsh: starting Clojure…", timeout=5); z.wait_for("42", timeout=40)
        self.assertNotIn("starting Clojure", z.text())
        z.send("echo pid=$_cljsh_pid\r"); pid = int(z.wait_for_match(r"pid=(\d+)").group(1))
        z.close(); wait_until(lambda: not alive(pid), 8)
    def test_prewarm(self):
        z = ZshSession("bare1", env={"CLJSH_PREWARM": "1"})
        z.send("echo pid=${_cljsh_pid:-none}\r"); z.wait_for_match(r"pid=\d+")
    def test_harmless_when_not_interactive_or_sourced_twice(self):
        out = subprocess.run(["zsh", "-f", "-c", f"source {PLUGIN}; source {PLUGIN}; echo ok"], capture_output=True, text=True)
        self.assertEqual(("ok\n", ""), (out.stdout, out.stderr))
```

- [ ] **Step 2: Run to verify failure** — `python3 -m unittest discover -s test/e2e -v`; expected FAIL (`cljsh-eval: command not found`).
- [ ] **Step 3: Implement `cljsh.plugin.zsh`** as specified (no key binding yet).
- [ ] **Step 4: Run to verify pass** — same command; expected PASS. Also `clojure -M:test` still passes.
- [ ] **Step 5: Commit** — `git add cljsh.plugin.zsh test/e2e && git commit -m "feat: zsh plugin with process lifecycle and cljsh-eval"`

---

### Task 8: The `(` handoff

**Files:**
- Modify: `cljsh.plugin.zsh`
- Test: `test/e2e/test_visit.py`

**Interfaces:**
- Consumes: `_cljsh_ensure_server`, `_cljsh_converse`, `_cljsh_handle_request` (Task 7); `ptyscreen` (Task 7).
- Produces:
  - widget `cljsh-paren`, bound to `(` in the `emacs` and `viins` keymaps: when `$BUFFER` and `$PREBUFFER` are empty and `$CONTEXT` is `start`, it sets `_cljsh_pending=1` and calls `zle .accept-line`; otherwise `zle .self-insert`
  - hook `_cljsh_precmd`, kept first in `precmd_functions` (it re-asserts its position each time it runs): if `_cljsh_pending` is set, clears it and runs `_cljsh_visit`; always preserves `$?` for the hooks after it
  - `_cljsh_visit` → ensures the server, puts the terminal in raw mode (`stty raw -echo` on a `/dev/tty` fd, **before** waiting for a starting process so early keys queue up), sends `V`, runs `_cljsh_converse <fd> visit`, and restores the saved `stty` settings in an `always` block
  - visit mode of `_cljsh_converse`: `zselect` on the terminal fd and the socket; terminal bytes go out as `I` frames; before running an `X` request the saved terminal settings are restored, and raw mode is re-entered after; a `WINCH` trap (local to the function) sets a flag and the loop sends `W $LINES $COLUMNS`
  - an `INT` trap local to the visit (a handler, not ignore) so Ctrl-C during a mode-`t` command ends the command, not the visit function

- [ ] **Step 1: Write the failing tests** (run each class for `bare1` and `bare2` via a small subclass loop)

```python
class VisitTests:
    def test_results_stay_on_screen(self):
        form(z, "* 1000 1001)", "1001000"); z.wait_for_prompt()
        form(z, 'println "said-hello")', "said-hello"); z.wait_for_prompt()
        form(z, "/ 1 0)", "Divide by zero"); z.wait_for_prompt()
        z.send("echo zsh-still-works\r"); z.wait_for("zsh-still-works")
        for s in ["1001000", "said-hello", "nil", "Divide by zero"]:
            self.assertIn(s, z.text())
    def test_paren_elsewhere_is_ordinary(self):
        z.clear(); z.send("echo 'x(y'\r"); z.wait_for("x(y")
        z.send(" (echo in-subshell)\r"); z.wait_for("in-subshell")
        z.send("echo \\\r"); z.send("(\x15\x03")          # "(" at a continuation prompt
        z.send("echo done-typing\r"); z.wait_for("done-typing")
        self.assertNotIn("=> (", z.text())
    def test_pasted_form_stays_zsh(self):
        z.clear(); z.send("\x1b[200~(+ 1 2)\x1b[201~"); z.wait_for("(+ 1 2)")
        self.assertNotIn("=> (", z.text()); z.send("\x15")
    def test_leaving(self):
        for keys in ["\x03", "\x04", "\x7f"]:
            z.send("("); z.wait_for("=> ("); z.send(keys); z.wait_for_prompt()
        z.send("echo back\r"); z.wait_for("back")
    def test_cd_shows_in_next_prompt(self):
        z.send("PS1='%~ ZSH> '\r")
        form(z, 'cd "/usr/local")', '"/usr/local"'); z.wait_for("/usr/local ZSH> ")
        z.send("pwd\r"); z.wait_for("/usr/local")
    def test_shell_context(self):
        z.send("alias hello-alias='echo from-alias'\r")
        form(z, "sh hello-alias)", "from-alias")
        form(z, 'setenv "CLJSH_E2E" "yes")', '"yes"'); z.send("echo var=$CLJSH_E2E\r"); z.wait_for("var=yes")
        z.send("export FROM_ZSH=é-value\r"); form(z, 'getenv "FROM_ZSH")', '"é-value"')
        z.send("("); z.wait_for("=> ("); z.send('sh "read line; echo got:$line")\r')
        z.send("abc\r"); z.wait_for("got:abc")
    def test_multibyte_and_spaces(self):
        form(z, 'str "héllo ✓")', '"héllo ✓"')
        z.send("mkdir -p $TMPDIR/sp\\ ace && cd $TMPDIR/sp\\ ace && echo inside > f.txt\r")
        form(z, 'slurp "f.txt")', '"inside\\n"')
    def test_exit_status_and_terminal_untouched(self):
        z.send("PS1='[%?] ZSH> '\r"); z.send("false\r"); z.wait_for("[1] ZSH> ")
        form(z, "+ 1 1)", "2"); z.wait_for("[1] ZSH> ")
        z.clear(); z.send("stty -a | head -2\r"); z.wait_for("icanon"); self.assertNotIn("-icanon", z.text())
    def test_typing_before_the_process_is_ready(self):
        z = ZshSession(self.mode); z.send("(+ 40 2)\r"); z.wait_for("42", timeout=40)
    def test_resize_while_editing(self):
        z.send("("); z.wait_for("=> ("); z.send("+ 2"); z.resize(40, 120); z.send(" 2)\r"); z.wait_for("4")
```

- [ ] **Step 2: Run to verify failure** — `python3 -m unittest discover -s test/e2e -p 'test_visit.py' -v`; expected FAIL (`=> (` never appears).
- [ ] **Step 3: Implement the widget, the hook, `_cljsh_visit` and visit mode of `_cljsh_converse`.**
- [ ] **Step 4: Run to verify pass** — `python3 -m unittest discover -s test/e2e -v`; expected all PASS.
- [ ] **Step 5: Commit** — `git add cljsh.plugin.zsh test/e2e && git commit -m "feat: ( at an empty prompt hands over to Clojure"`

---

### Task 9: Never getting stuck

**Files:**
- Modify: `cljsh.plugin.zsh`
- Test: `test/e2e/test_escape.py`

**Interfaces:**
- Consumes: visit mode of `_cljsh_converse` (Task 8).
- Produces: in visit mode, the relay notes the time (`$EPOCHREALTIME`) of each input chunk that is exactly the single byte `0x03`. The first is forwarded as usual. A later one arriving 1.0 seconds or more after the first in the same visit is not forwarded: zsh sends `SIGKILL` to `_cljsh_pid`, removes the socket, prints the killed message and ends the visit. (One visit has one evaluation, and Ctrl-C while editing ends the visit, so a second Ctrl-C can only mean the evaluation ignored the first.)

- [ ] **Step 1: Write the failing tests**

```python
class EscapeTests(unittest.TestCase):
    def pid(self): z.send("echo pid=$_cljsh_pid\r"); return int(z.wait_for_match(r"pid=(\d+)").group(1))
    def test_polite_interrupt_keeps_the_process(self):
        form(z, "def keep-me 1)", "#'user/keep-me"); before = self.pid()
        z.send("("); z.wait_for("=> ("); z.send("Thread/sleep 60000)\r"); time.sleep(0.5)
        z.send("\x03"); z.wait_for("Interrupted."); z.wait_for_prompt()
        self.assertEqual(before, self.pid()); form(z, "inc keep-me)", "2")
    def test_interrupting_a_command_stops_the_whole_form(self):
        before = self.pid()
        z.send("("); z.wait_for("=> ("); z.send('doseq [n [1 2 3]] (sh sleep 30) (println "after" n))\r')
        time.sleep(1.0); z.send("\x03"); z.wait_for("Interrupted."); z.wait_for_prompt(timeout=5)
        self.assertNotIn("after 1", z.text()); self.assertEqual(before, self.pid())
    def test_second_ctrl_c_kills_a_runaway(self):
        form(z, "def doomed 1)", "#'user/doomed"); before = self.pid()
        z.send("("); z.wait_for("=> ("); z.send("loop [] (recur))\r"); time.sleep(0.5)
        z.send("\x03"); time.sleep(1.3); z.send("\x03")
        z.wait_for("did not respond to Ctrl-C"); z.wait_for_prompt()
        wait_until(lambda: not alive(before), 5)
        z.send("("); z.wait_for("=> (", timeout=40); z.send("resolve 'doomed)\r"); z.wait_for("nil")
    def test_process_killed_from_outside(self):
        before = self.pid(); os.kill(before, signal.SIGKILL)
        form_slow(z, "+ 5 5)", "10"); self.assertNotEqual(before, self.pid())
    def test_process_exits_mid_visit(self):
        z.send("("); z.wait_for("=> ("); z.send("System/exit 0)\r")
        z.wait_for("lost contact with the Clojure process"); z.wait_for_prompt()
        z.send("stty -a | head -2\r"); z.wait_for("icanon"); form_slow(z, "+ 6 6)", "12")
    def test_stale_socket_file(self):
        before = self.pid(); os.kill(before, signal.SIGKILL); wait_until(lambda: not alive(before), 5)
        z.send("touch $_cljsh_sock\r"); form_slow(z, "+ 7 7)", "14")
    def test_start_failure_message(self):
        z2 = ZshSession("bare1", env={"CLJSH_JVM_OPTS": "-XX:NoSuchOption", "CLJSH_START_TIMEOUT": "10"})
        z2.send("("); z2.wait_for("cljsh: Clojure did not start (see ", timeout=20); z2.wait_for_prompt()
        z2.send("echo alive\r"); z2.wait_for("alive")
    def test_memory_is_bounded(self):
        form(z, "+ 1 1)", "2"); rss_kb = int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(self.pid())]))
        self.assertLess(rss_kb, 300 * 1024)
```

- [ ] **Step 2: Run to verify failure** — `python3 -m unittest discover -s test/e2e -p 'test_escape.py' -v`; expected: `test_second_ctrl_c_kills_a_runaway` FAILS (times out waiting for the killed message); fix any other failure this exposes in Tasks 7–8 code.
- [ ] **Step 3: Implement the second-Ctrl-C rule** and whatever the other tests show is missing in start-failure and lost-contact handling.
- [ ] **Step 4: Run to verify pass** — `python3 -m unittest discover -s test/e2e -v && clojure -M:test`; expected all PASS.
- [ ] **Step 5: Commit** — `git add cljsh.plugin.zsh test/e2e && git commit -m "feat: escape hatches for runaway and dead Clojure processes"`

---

### Task 10: Real configuration, README, and hand check

**Files:**
- Create: `README.md`, `test/e2e/test_real_config.py`

**Interfaces:**
- Consumes: everything.

- [ ] **Step 1: Write the real-configuration test** (skipped unless `CLJSH_E2E_REAL=1`; uses `ZshSession("real")`, which runs the user's own `~/.zshrc` and then sources the plugin)

```python
@unittest.skipUnless(os.environ.get("CLJSH_E2E_REAL") == "1", "set CLJSH_E2E_REAL=1")
class RealConfigTests(unittest.TestCase):
    def test_results_visible_and_prompt_follows_cd(self):
        form_slow(z, "* 1000 1001)", "1001000")
        form(z, 'println "said-hello")', "said-hello"); form(z, "/ 1 0)", "Divide by zero")
        form(z, 'cd "/usr/local")', '"/usr/local"'); z.wait_for("/usr/local")   # in the theme's prompt
        z.send("echo zsh-still-works\r"); z.wait_for("zsh-still-works")
        for s in ["1001000", "said-hello", "Divide by zero"]:
            self.assertIn(s, z.text())
    def test_ordinary_typing_untouched(self):
        z.send("echo 'x(y'\r"); z.wait_for("x(y")
```

- [ ] **Step 2: Run it** — `CLJSH_E2E_REAL=1 python3 -m unittest discover -s test/e2e -v`; expected all PASS. A failure here that the bare prompts do not show is a real bug: fix it in the plugin, add a bare-prompt test that reproduces it if possible, and re-run everything.

- [ ] **Step 3: Write `README.md`**, under 80 lines, covering: what it is (two sentences); install (`source <path>/cljsh.plugin.zsh` in `~/.zshrc`, or as an oh-my-zsh custom plugin by linking the folder into `$ZSH_CUSTOM/plugins/cljsh` and adding `cljsh` to `plugins`); the `cljsh.core` table from the spec; leaving a line; Ctrl-C and the second Ctrl-C; settings (`CLJSH_PREWARM`, `CLJSH_JVM_OPTS`, `CLJSH_START_TIMEOUT`, `CLJSH_RC`); `~/.cljshrc`; known limits from the spec (pasted text stays zsh, `getAbsolutePath` wart and `cljsh.core/path`, a literal `(` needs a space or Ctrl-V first, typing during a long evaluation goes to Clojure); how to run both test suites.

- [ ] **Step 4: Full verification**

Run: `clojure -M:test && CLJSH_E2E_REAL=1 python3 -m unittest discover -s test/e2e -v`
Expected: all PASS, no skipped tests.

- [ ] **Step 5: Commit** — `git add README.md test/e2e/test_real_config.py && git commit -m "docs: README and real-configuration end-to-end test"`

- [ ] **Step 6: Hand check with Jonathan in iTerm** (cannot be automated; do not report the project finished before it). He sources the plugin in a fresh tab and confirms: highlighting, TAB completion menu and Ctrl-X Ctrl-D docs look right; the prompt theme, autosuggestions and syntax highlighting behave as before; `(add-lib 'hiccup/hiccup)` loads a library mid-session; his `~/.clojure/rebel_readline.edn` settings, if any, are honoured; closing the tab leaves no `java` process behind. The source line goes into his `~/.zshrc` only on his say-so.

---

## Not in this plan (deliberately)

- Erasing the leftover empty prompt line above the Clojure line (spec: optional polish).
- Class-data sharing to shorten the start further; the chosen JVM options already bring it to about 1.5 s.
- Everything listed under the spec's Non-goals, including stage two.
