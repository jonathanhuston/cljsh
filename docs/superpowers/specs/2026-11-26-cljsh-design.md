# cljsh: Clojure at the zsh prompt — design (stage one)

Date: 2026-11-26
Status: approved by Jonathan on 2026-11-26, including the items marked "my call"

## Intent

Jonathan used closh, a shell where Clojure could be typed directly at the prompt with
access to the shell's context. closh is defunct, needs an old npm, and lacks
rebel-readline's editing features (syntax highlighting, completion, inline docs).

cljsh brings that back without replacing the shell. zsh stays the shell, with iTerm,
oh-my-zsh, powerlevel10k and plugins untouched. Typing `(` on an empty prompt opens a
rebel-readline line; the Clojure code typed there can see and change the shell's state.

Throughout this doc, "decided" marks what Jonathan chose in conversation. "My call"
marks choices I made that he has not confirmed; he should check those while reading.

## Goals

1. **`(` on an empty zsh prompt opens a Clojure line** edited by rebel-readline, with all
   its usual features. (decided)
2. **One visit per line.** The line is evaluated, results print, and zsh's prompt
   returns. (my call; this is how the spike he tried behaves)
3. **State persists for the life of the tab**: defs, the current namespace, `*1`/`*2`/`*3`/`*e`
   and other REPL-settable vars carry over from visit to visit. (my call)
4. **Shell context is available to Clojure** (decided in general; specifics below are my call):
   - Clojure follows the shell's current directory.
   - Exported environment variables are readable.
   - Shell commands run from Clojure execute in the real zsh, so aliases and functions
     work, and `cd` or `export` from Clojure change the real shell.
5. **Responsive.** After the first use in a tab, the Clojure prompt appears with no
   perceptible delay (the spike measured about 10 ms).
6. **Leaves the door open for stage two** (closh-style mixing, such as
   `ls |> (map str/upper-case)`), which is explicitly later. (decided)

## Non-goals (stage one)

- closh-style mixed lines. Only lines that begin with `(` are Clojure. (decided)
- Replacing zsh, or changing how ordinary commands are typed or run.
- Pasted text. Pasting a form onto an empty prompt inserts it as ordinary zsh text; only
  a typed `(` triggers the handoff. (my call)
- Being a project REPL. The process does not pick up a `deps.edn` from the directory you
  happen to be in. (my call)
- Shells other than zsh, and platforms other than macOS. Nothing should be gratuitously
  macOS-only, but only macOS is tested. (my call)
- Publishing. This is built for Jonathan's own machine: no install documentation for
  others, no support for other prompt themes or the vi keymap beyond not breaking them,
  and Java 22 or later is simply assumed. Paths must not be hard-coded to his account,
  so publishing later stays possible. (my call)
- Making `System/getenv` live. The JVM's own environment is fixed at start; cljsh
  provides its own up-to-date view (see Shell context).

## Anti-goals

These would make it a failure even if it "works":

- **Getting stuck.** There must always be a way back to a working zsh prompt, including
  from a runaway evaluation or a dead Clojure process.
- **Disturbing normal zsh use.** Typing `(` anywhere other than the start of an empty
  prompt must behave exactly as before. Prompt theme, autosuggestions and syntax
  highlighting must keep working.
- **Eating output.** Results, printed output and errors must stay on screen after the
  prompt returns. (The first spike lost them; see Lessons from the spike.)
- **Leaving debris.** No orphaned JVMs after a tab closes, no history or socket files
  scattered in working directories, no entries in `jobs`.
- **A slow first impression every time.** The multi-second JVM start is acceptable once
  per tab, never per form.

## Constraints

- Environment: macOS, zsh 5.9, iTerm, oh-my-zsh with powerlevel10k (two-line prompt),
  `zsh-autosuggestions`, `zsh-syntax-highlighting`. Clojure CLI 1.12.6, OpenJDK 27.
- rebel-readline 0.1.11 (JLine 3.30.0). It needs the JVM, and loading it cold takes about
  4 seconds here. Babashka starts in 0.1 s but does not include JLine, so it cannot run
  rebel-readline.
- rebel-readline's editor cannot run inside zsh's own line editor. The terminal has to be
  handed to the Clojure process for the duration of the edit.
- Java 27: `Thread.stop` no longer works, so an evaluation can only be interrupted
  cooperatively (`Thread.interrupt`). A tight loop cannot be stopped from inside the JVM.
- The JVM caches its startup directory. After a native `chdir`, relative file reads,
  writes and child processes follow the new directory, but `File.getAbsolutePath` and
  `Path.toAbsolutePath` still answer with the startup directory. (measured)
- An untuned process with rebel-readline loaded uses about 480 MB of memory. (measured)
  With Jonathan's `~/.clojure/deps.edn` on the classpath (ClojureScript and figwheel are
  top-level deps there) even a lightly tuned process reached about 470 MB; capping the
  young generation brings it to 130–200 MB. (measured during the build, 2026-11-27)

## Approaches

**1. Background Clojure process per tab, connected over a local socket (chosen).**
zsh relays the terminal's bytes to a JVM that runs rebel-readline on a JLine terminal
built over the socket. Shell commands requested by Clojure are sent back to zsh to run.
Gives real shell context (aliases, functions, real `cd`), keeps the JVM out of the
shell's job table, and the same channel serves stage two. More moving parts.
Jonathan picked this, and a throwaway spike confirmed it works in his real terminal.

**2. Suspended job.** The JVM is a stopped job of the shell, foregrounded on `(`, and
suspends itself after each form. Less to build and rebel-readline gets the real
terminal, but it shows up in `jobs`, the prompt's job indicator and exit warnings;
commands run from Clojure would see no aliases or functions; `cd` needs separate
syncing; stage two would need a second channel anyway. Not chosen.

**Dropped early:** a fresh process per form (4 s each time, or no rebel-readline with
babashka), and highlighting Clojure inside zsh's own editor (not rebel-readline).

**Per tab versus shared (decided: per tab).** One process shared by all tabs would save
memory and make every tab instant, but a process has a single current directory, so
directory-following would be unreliable, and defs and crashes would leak between tabs.

## Design

### Parts

1. **zsh plugin** — one file sourced from `.zshrc`. Owns the `(` key binding, starts and
   stops this tab's Clojure process, relays the terminal during a visit, and carries out
   shell requests from Clojure.
2. **Clojure server** — a JVM process, one per interactive zsh. Owns the rebel-readline
   line reader, the evaluator and its persistent state, and the `cljsh.core` functions
   that Clojure code uses to reach the shell.

They talk over a Unix domain socket that only the user can reach.

### What a visit looks like

```
~/projects/foo                         main
❯ (                                    <- pressing ( on the empty prompt
user=> (count (sh-lines ls))           <- rebel-readline line, pre-filled with "("
12
~/projects/foo                         main
❯
```

The empty zsh prompt left above the Clojure line is acceptable. With Jonathan's
powerlevel10k settings it collapses to a single `❯`. Erasing it is optional polish.

### The handoff (zsh side)

- A zle widget is bound to `(` in the main keymap. If the buffer is empty and zsh is at
  a top-level prompt, it starts a visit. Otherwise it inserts `(` as normal.
- **The visit runs outside the line editor.** The widget sets a flag and accepts the
  empty line; a `precmd` hook, placed ahead of the theme's own hook, sees the flag and
  performs the visit as ordinary shell code. This is what makes the prompt refresh
  correctly afterwards (new directory, git status), and it gives commands a normal
  terminal. The spike verified this variant with the real powerlevel10k config,
  including a `cd` during the visit. Running the visit inside the widget and then
  calling `zle reset-prompt` must not be used: it erases output.
- During the edit the terminal is in raw mode and zsh copies bytes both ways between the
  terminal and the socket. On leaving, the terminal settings are always restored, on
  every exit path.
- zsh sends, at the start of each visit: terminal rows and columns, `$TERM`, the current
  directory, and the exported environment. It sends window-size changes during a visit.
- The last exit status (`$?`) seen by the prompt theme must not be disturbed by a visit.

### The Clojure line (server side)

- rebel-readline runs on a JLine `ExternalTerminal` whose input and output are the
  socket. The spike verified colours, the signature hint, TAB completion, inline docs
  (Ctrl-X Ctrl-D), multi-line forms and Ctrl-C over this arrangement.
- The line starts pre-filled with `(`.
- rebel-readline's own user config (`~/.clojure/rebel_readline.edn`: key map, colour
  theme and so on) is honoured.
- History is kept in one file under the user's home (not rebel-readline's default of the
  current directory, which would litter every folder visited).
- Leaving without evaluating: Ctrl-C, Ctrl-D, Enter on a blank line, or Backspace when
  the line holds only the pre-filled `(`. (my call)
- A line may hold several forms; each is evaluated in order and each result printed.
- Results print syntax-highlighted, as rebel-readline's REPL does. Output and errors go
  to the terminal. Errors use Clojure's usual short REPL format and set `*e`.
- `*in*` is connected to the terminal during evaluation, so `(read-line)` works.

### Shell context

- **Directory.** At the start of each visit the server changes its own working directory
  to the shell's (a native `chdir` through Java's foreign-function API). Relative paths
  in `slurp`, `spit`, `io/file` reads and child processes then follow the shell. The
  `getAbsolutePath` wart from Constraints is documented, and `cljsh.core` offers a
  helper that resolves a path against the shell's directory correctly.
- **Environment.** `cljsh.core/getenv` answers from the snapshot sent at the start of
  the visit: one variable, or the whole map with no argument.
- **Shell commands run in zsh.** The server sends a request to the zsh side, which
  leaves raw mode, runs the command with `eval` in the real interactive shell, and
  reports back. Because it is the real shell, aliases, functions, globs and pipes work.

`cljsh.core` (referred into `user` at start):

| Form | Does | Returns |
|---|---|---|
| `(sh ls -la)` | runs in the real shell, attached to the terminal; `cd`, `export` and the like persist | exit status |
| `(sh-str git rev-parse HEAD)` | captures standard output | string, trailing newline trimmed |
| `(sh-lines ls)` | captures standard output | vector of lines |
| `(sh-ok test -f deps.edn)` | runs quietly | `true` if exit status is 0 |
| `(cd "src")` | changes the real shell's directory, and the server's | the new directory |
| `(setenv "K" "v")` | exports in the real shell and updates the snapshot | the value |
| `(getenv "K")` / `(getenv)` | reads the snapshot | string / map |

The `sh` family are macros with closh-like arguments (my call):
- symbols, keywords and numbers are literal text (`ls`, `-la`, `*.txt`);
- a string is passed through as written, so anything the Clojure reader cannot read as a
  symbol goes in a string: `(sh "ls ~/foo | head -3")`;
- a list or vector is evaluated as Clojure and its value inserted as a quoted word (a
  sequence becomes several words): `(sh echo (+ 1 2))`.

Each macro has a function form taking one command string (`sh*`, `sh-str*`, …) for use
from other code.

### Interrupts and never getting stuck

- Ctrl-C while editing cancels the line and returns to zsh.
- Ctrl-C during evaluation interrupts the evaluating thread.
- If the evaluation has not stopped shortly after, a second Ctrl-C makes zsh abandon the
  visit, kill this tab's Clojure process and say so. State is lost; the next `(` starts
  a fresh process. This is the escape hatch for code that cannot be interrupted.
- If the process dies or the socket breaks at any point, zsh restores the terminal,
  prints one line saying what happened, and returns to the prompt.
- While a shell command requested by Clojure is running, the terminal is in its normal
  mode, so Ctrl-C reaches that command in the usual way. **If the command was ended by
  that interrupt, the surrounding evaluation is interrupted too**, as a zsh loop would
  be: `(doseq [f files] (sh slow f))` stops at the first Ctrl-C instead of moving on to
  the next file. Otherwise `sh` returns the exit status as the table says. (my call)

### Input during an evaluation (my call)

- Stage one keeps the spike's simple relay: for the whole visit, everything typed goes
  to the Clojure process. Keys typed during a long evaluation are therefore read by
  Clojure's `*in*` or discarded when the visit ends; they are not saved up for the next
  zsh prompt. Preserving typeahead would need a different relay and is not worth it yet.
- `(read-line)` must echo what is typed and return on Enter. Backspace editing within
  that line is wanted if JLine's terminal gives it cheaply, and is not required.

### Code that runs between visits (my call)

A `future` or other thread may still be running after the prompt has returned to zsh.

- **Output** from such code is never written over the zsh prompt. It is held, up to a
  sensible size limit, and shown at the start of the next visit, marked as earlier output.
- **Shell requests** (`sh`, `cd`, `setenv`) need a zsh that is listening. Outside a
  visit or a `cljsh-eval` call they throw an exception that says so. `getenv` still
  answers from the last snapshot.
- **`~/.cljshrc`** loads when the process starts, before any visit, so the same rule
  applies: it can define things and read the environment the process was started with,
  but shell requests in it throw. Anything it prints, and any error, is shown at the
  start of the first visit.

### Process lifecycle

- **Lazy start (my call).** The process starts on the first `(` in a tab. While it
  starts, zsh shows a short "starting Clojure…" notice; keys typed meanwhile are not
  lost. A setting pre-starts it in the background when the shell starts, for those who
  prefer memory use over the wait.
- It is started detached, so it never appears in `jobs`.
- It ends when its shell ends: zsh kills it on exit, and the server also exits by itself
  if its shell disappears.
- One per interactive zsh, including nested shells.
- The socket lives in a per-user directory with owner-only permissions, since anything
  that can connect can run code as the user.
- **Classpath (my call).** cljsh's own dependencies plus the user's `~/.clojure/deps.edn`,
  as for any Clojure REPL, launched from a neutral directory. Clojure 1.12's `add-lib`
  should work for pulling in a library mid-session; the builder verifies this.
- **Memory.** JVM options are chosen to bring the footprint well below the untuned
  480 MB, and are overridable by an environment variable.
- **Startup file (my call).** `~/.cljshrc`, Clojure code loaded in `user` when the
  process starts, the counterpart of `~/.closhrc`. An error in it is reported and does
  not stop the process.

### Without the editor

A zsh function evaluates a string of Clojure in this tab's process and prints the
results to standard output, with a non-zero exit status on an exception:

```
cljsh-eval '(+ 1 2)'      # prints 3
```

Stage one keeps this deliberately small (all my call):

- It is a function of the interactive shell: usable at the prompt and from the user's
  aliases and functions. It is not an executable, and separate scripts cannot use it.
  Nothing about the socket is exported to child processes.
- It starts the tab's process if it is not running, with the same notice as a visit.
- It sees the tab's defs and starts in the session's current namespace, but does not
  change the session's namespace or `*1`/`*2`/`*3`/`*e`. Results print plainly, without colour.
- Shell requests (`sh`, `cd`, `setenv`) are carried out by whichever zsh process called
  it. Called at the prompt, that is the real shell. Called inside `$(…)` or a pipeline,
  it is that subshell, so a `cd` does not outlive it, exactly as in ordinary zsh.
- The server evaluates each connection on its own thread, so a `cljsh-eval` left running
  in the background does not block a visit.
- Passing standard input through to the form is stage two.

It is the hook stage two will build on.

### Installing

One line in `.zshrc` that sources the plugin file, laid out so it also works as an
oh-my-zsh custom plugin. Sourcing it twice, or in a non-interactive shell, is harmless.
A literal `(` at the start of a line is still available by typing a space first or with
Ctrl-V `(`.

## Lessons from the spike

The throwaway spike is in `cljsh/spike/` and stays throwaway: it is reference, not a
starting point.

- **Calling `zle reset-prompt` after writing to the terminal erased output.** zsh
  redraws at the old prompt's position: cursor up by the prompt's height, then clear.
  With a two-line prompt the last two lines of output vanished.
- **A text-only check missed that bug.** Tests that look only at the bytes sent to the
  terminal count erased text as displayed. End-to-end tests must render the screen,
  honouring cursor movement and clears. `spike/screen_test.py` does this (a zsh in a
  pseudo-terminal plus a small screen model) and can run against the user's real zsh
  configuration as well as a bare one.
- Streams made directly on the socket channel, one for each direction, avoid a blocked
  read holding up writes.
- `spike/chdir_test.clj` shows the native `chdir` call and what does and does not follow it.

## Testing

- Unit tests for the server's pure parts: the `sh` argument rules, message encoding,
  evaluation of multi-form lines, session state.
- Server tests over a socket with scripted keystrokes: completion, multi-line, errors,
  interrupts.
- End-to-end tests through a pseudo-terminal with a rendered screen, against a one-line
  prompt, a two-line prompt, and Jonathan's real configuration. They cover: results stay
  visible; `(` mid-line is ordinary; Ctrl-C returns; a `cd` from Clojure shows in the next
  prompt; an alias works through `sh`; the runaway-loop escape hatch; a killed server.
- A final check by hand in iTerm, since no simulation fully stands in for it.

## Left to the builder

- The wire format between zsh and the server, and whether terminal bytes and control
  messages share one connection or use two. Requirement: control messages can never be
  mistaken for terminal output, and partial reads are handled.
- Exactly how captured output travels back for `sh-str` and `sh-lines` (it may contain
  any bytes).
- File names and locations for the socket, history and any cache, following the usual
  macOS and XDG conventions.
- The specific JVM options, and whether class-data sharing is worth adding to shorten
  the 4-second start.
- How the launch is done (through the `clojure` command each time, or a cached classpath
  and `java` directly).
- Names of settings (environment variables) and their defaults.
- Whether to erase the leftover empty prompt line, if it can be done robustly.
- Language and layout of the test harness.

## Project housekeeping

- Code lives in `~/Claude/developer/cljsh/`. The `closh-master/` and
  `rebel-readline-master/` folders there are reference copies and are not part of it.
- That folder is not yet its own git repository (the only repository above it is an
  empty one rooted at the home folder). Giving cljsh its own repository is the first
  step of the build, unless Jonathan prefers otherwise.
