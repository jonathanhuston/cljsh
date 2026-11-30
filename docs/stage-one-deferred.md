# Stage one: deferred issues

Minor issues found by the reviews of stage one (merged at `df1488c`, 2026-11-27) and
deliberately left unfixed. None blocks normal use. Items the final fix wave resolved are
not listed. Saved from the build ledger before it was deleted.

## Worth picking up with stage two

- **Shared connection setup.** `eval-connection!` and `visit-connection!` in
  `src/cljsh/server.clj` duplicate the channel, writer, reader and guard setup. Extract it
  when stage two first touches the `E` path. `server.clj` is over 400 lines; the connection
  plumbing could move to its own namespace at the same time.
  Stage two: remains; the `A` frame shares `eval-connection!` with `E`, the visit path is apart.
- **Process-global shell context.** `cljsh.shell/context` is one per process, so two
  simultaneous connections (a visit plus a background `cljsh-eval`) race on cwd and
  environment. Inherent to one process per tab; matters more once mixing makes concurrent
  use likelier.
  Stage two: remains, now listed in the README's limits (overlapping inline forms).
- **Session write-back.** With the session lock removed, two evaluations that persist
  bindings at the same instant could interleave their write-backs.
  Stage two: remains; inline forms (`A`) do not persist bindings, so they add no writer.
- **The JVM stays in the last visit's directory** (`src/cljsh/shell.clj`). This can block
  ejecting a volume until the next visit elsewhere.
  Stage two: remains; an inline form also moves it, to the directory of its command.
- **Watchdog and `exec`.** The server watches its shell's pid. After `exec ssh` or
  `exec tmux` that pid is alive but no longer zsh, so the server lives until that program
  exits.
  Stage two: remains.

## Protocol (`src/cljsh/protocol.clj`)

- `decode-context` and `decode-eval-payload` throw a raw `StringIndexOutOfBoundsException`
  on a malformed payload instead of a protocol error. The server catches it generically.
- No cap on a peer-supplied payload length.
- `write-frame!` does not validate the frame type or field count.

## Clojure side

- `output/hold!` re-concatenates up to 64K chars per write and may split a surrogate pair
  when trimming.
- `print-value` runs before `*1`/`*2`/`*3` shift; `clojure.main` shifts first.
- `sh-lines*` uses `str/blank?`, so whitespace-only output returns `[]`.
- `shell/request!` lets an `IOException` from the send escape instead of the "no shell"
  exception.
- `setenv` ignores a non-zero `export` status and does not validate the variable name.
- `set-cwd!` can still throw after zsh has changed directory, leaving the two apart. The
  realistic trigger (stdout pollution of `(cd …)`) was fixed; an unreadable target remains.
- The value printer re-reads the rebel-readline config and builds a second `LineReader` on
  every evaluating visit.
- Typed-ahead Ctrl-C: fixed in stage two (Ctrl-C is a key while editing, so it is read in
  order with the keys around it). A Ctrl-C after Enter that is seen before the evaluation
  starts (as a key among the keys taken after the line, or as INT, also while they are
  being taken) skips the evaluation with one "Interrupted.". Left:
  - The terminal's input pump reads the `ISIG` flag and then stores the byte. A Ctrl-C it
    classed as a key just before `ISIG` came back on, but stored only after the server had
    taken the keys typed after the line, is read by the evaluation as `\u0003` and does not
    interrupt it. The window is a few instructions on the pump thread.
  - A Ctrl-C that arrives after that check, before `eval-string!` begins, counts as being
    during the evaluation: it interrupts the evaluating thread, so a form that never blocks
    or checks for interrupts still runs to the end, as for any Ctrl-C during a quick
    evaluation.
- The typed-ahead queue is bounded by chunk count (256, roughly 1 MB), not by bytes.
- Keys typed during an evaluation are echoed by the cooked terminal as they arrive, so the
  echo can interleave character by character with the evaluation's output (seen as
  `Ianterraupteda.` for `Interrupted.`; the test was fixed in `56458ec`, the behaviour
  remains).
- Leaving a line without evaluating it leaves the edited text on screen.

## zsh plugin (`cljsh.plugin.zsh`)

- Resize is detected by polling `stty size` every 0.5 s while an editor is open, which
  forks `stty` twice a second. zsh offers no event-driven alternative during `zselect`.
- `_cljsh_midline` tracks the last byte sent to the destination fd, not the terminal, so a
  needless blank line precedes "lost contact" when `cljsh-eval` output is redirected.
- A just-launched server can be misjudged by `_cljsh_is_server` in the fork-to-exec
  window (theoretical).
- A small window between zle exiting and `stty raw` where typed keys are echoed by the
  terminal and then shown again by the editor.
- The bounded escape-strip window can discard one real character when a chunk ends in
  exactly 255 bytes of escape sequences (cosmetic).
- A shell request arriving in the 0.25 s kill window after a second Ctrl-C runs before the
  kill.
- A second Ctrl-C that lands at the zsh prompt, after the visit has ended, flushes the
  terminal's output queue and could drop unread output in a slow terminal. The same holds for
  a Ctrl-C during a shell request (`(sh …)`), which runs with the terminal in its normal
  mode: output not yet read by the terminal, such as the editor's line end, is discarded.
- `_cljsh_stop_server` and first load read the pid file without the runtime-directory
  ownership check (only matters for a root shell with `TMPDIR` unset).

## README

- Could say that Ctrl-C on a `cljsh-eval` stuck in non-interruptible I/O for more than 5 s
  ends the tab's Clojure process.

## Tests

- `test_real_config.py`: prompt detection hard-codes the powerlevel10k `❯` two-line layout.
  Its guard that the user's `~/.zsh_history` is unchanged fails spuriously if another
  terminal writes history during the run (seen once on 2026-11-27).
- `line()`, `COOKED`, the pid helper and `tearDownModule` are duplicated across the e2e
  modules; they belong in `ptyscreen.py`.
- A fixed `(Thread/sleep 900)` remains in `server_visit_test.clj` (output between visits),
  and a sleep-based wait in the closed-channel test in `core_test.clj`.
- No automated test for: `add-lib` (checked by hand with a local library and by Jonathan
  over the network), the busy-loop guards, the "cannot use the terminal" message, the
  kill/`D` ordering fix, a malformed first frame leaving the server usable, `stop!` deleting
  the socket file, the `set-context!` failure path, `(cd)` with no argument.
- The abandoned-evaluation test cannot tell which of two evaluations triggered the exit; the
  `tty-fds=0` test does not first assert a live pid; the protocol EOF test does not check
  `ex-data`, a header over 256 bytes or a bad field count; the `sh` set test has one element.

## Not examined

Outside the stage-one design, so nobody checked them: tmux, ssh, screen and terminals other
than iTerm; the vi keymap beyond the binding existing; other prompt themes; `sudo -s` shells
sourcing the plugin; iTerm shell-integration marks around visits; a first start that must
download Maven dependencies and may exceed the 30-second timeout; two subshells starting the
server at the same instant; NUL bytes in exported variables or in `cljsh-eval` code.

## From stage two

- Two inline forms evaluated at the same moment as a tab's first use (`a (f) | b (g)`) can
  each launch a server (`_cljsh_ensure_server` takes no lock); one stays until the shell
  exits. `cljsh-eval` has the same shape.
- Ctrl-C while the editor is busy (before it reads keys) now waits as a key until it does;
  the plugin still counts a second Ctrl-C a second later as "ignored" and kills the process. In
  stage one the first Ctrl-C reached a busy editor as a signal.
