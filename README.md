# cljsh

Clojure at the zsh prompt: type `(` on an empty prompt and you get a rebel-readline line
(highlighting, completion, inline docs) evaluated in a Clojure process that belongs to the tab.
zsh stays the shell, and the Clojure code can see and change it: its directory, its
environment, and commands run in the real shell with your aliases and functions.

## Install

Needs zsh, the Clojure CLI and Java 22 or later. Add one line to `~/.zshrc`, or, with
oh-my-zsh, link the folder in as a custom plugin and add `cljsh` to `plugins=(…)`:

    source <path to cljsh>/cljsh.plugin.zsh                 # in ~/.zshrc
    ln -s <path to cljsh> "$ZSH_CUSTOM/plugins/cljsh"       # or this, for oh-my-zsh

Each tab's process starts on its first `(` (about 1.5 s), uses about 130 MB after a first
visit and 200 MB after a heavy one, and stops when the tab's shell exits. `exec zsh` (as
`omz reload` does) keeps it, with its definitions.

## Using it

One `(` opens one line; it is evaluated, results print, and zsh's prompt returns. Definitions,
the namespace and `*1`/`*2`/`*3`/`*e` carry over to the next line. These are referred into `user`:

| Form | Does | Returns |
|---|---|---|
| `(sh ls -la)` | runs in the real shell, attached to the terminal; `cd`, `export` and the like persist | exit status |
| `(sh-str git rev-parse HEAD)` | captures standard output | string, trailing newline trimmed |
| `(sh-lines ls)` | captures standard output | vector of lines |
| `(sh-ok test -f deps.edn)` | runs quietly | `true` if exit status is 0 |
| `(cd "src")` | changes the real shell's directory, and the server's | the new directory |
| `(setenv "K" "v")` | exports in the real shell and updates the snapshot | the value |
| `(getenv "K")` / `(getenv)` | reads the snapshot | string / map |

In the `sh` forms, symbols, keywords and numbers are literal text (`ls`, `-la`, `*.txt`); a
string goes through as written (`(sh "ls ~/foo | head -3")`); a list or vector is evaluated
and its value passed as a quoted word, a sequence as several words (`(sh echo (+ 1 2))`).
`sh*`, `sh-str*`, `sh-lines*` and `sh-ok*` take one command string, for use from other code.
`(path "a" "b")` resolves against the shell's directory. At the zsh prompt,
`cljsh-eval '(+ 1 2)'` evaluates in the tab's process without the editor.

- **Leaving a line** without evaluating it: Ctrl-C, Ctrl-D, Enter on a blank line, or
  Backspace when the line holds only the `(`.
- **Ctrl-C** during an evaluation interrupts it; during a shell command it ends the command
  and the evaluation around it. If the evaluation ignores it (a tight loop), a second Ctrl-C
  a second or more later kills the tab's process: its definitions are lost, and the next `(`
  starts a fresh one.

## Settings

- `CLJSH_PREWARM=1` starts the process when the shell starts instead of on the first `(`.
- `CLJSH_JVM_OPTS` replaces the JVM options; the default is
  `-XX:+UseSerialGC -Xmx1g -XX:TieredStopAtLevel=1 -Xms16m -XX:MaxNewSize=32m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30`.
  `-XX:TieredStopAtLevel=1` keeps the footprint small at the cost of speed in long
  computations; leave it out of your own value to trade back.
- `CLJSH_START_TIMEOUT` is how many seconds to wait for the process to start (default 30).
- `CLJSH_RC` names the startup file (default `~/.cljshrc`).

`~/.cljshrc` is Clojure loaded into `user` when the process starts. What it prints, and any
error, shows at the start of the first line; `sh`, `cd` and `setenv` in it throw (no shell is
listening yet). The classpath is cljsh's plus your `~/.clojure/deps.edn`, and
`(add-lib 'hiccup/hiccup)` adds a library to the running process (the first time, it needs
network access to fetch it). History: `${XDG_STATE_HOME:-~/.local/state}/cljsh/history`.

## Known limits

- Only a typed `(` opens a line: pasted text stays zsh. For a literal `(` at the start of a
  zsh line, type a space first, or Ctrl-V `(`. With `hist_ignore_space` (oh-my-zsh sets it)
  the space also keeps that line out of your history; Ctrl-V `(` does not.
- The JVM keeps its startup directory for `File.getAbsolutePath` and `Path.toAbsolutePath`;
  relative reads, writes and child processes do follow the shell. Use `cljsh.core/path`.
- Keys typed during a long evaluation go to Clojure (or, past a limit, are dropped), not to
  the next zsh prompt.
- Ctrl-D leaves the line even when it has text.
- In the `sh` forms Clojure reads numbers before cljsh sees them: `(sh chmod 0644 f)` runs
  `chmod 420 f`, and `1.50` becomes `1.5`. Write such arguments as strings (`"0644"`).
- In the `sh` forms a map or set literal is evaluated and passed as one quoted word (a set as
  one word per element); an unsupported form such as a regex literal is an error.
- `cljsh-eval` is a function of the interactive shell only: scripts cannot use it.
- Window resizes reach the editor within about half a second.

## Tests

    clojure -M:test
    CLJSH_E2E_REAL=1 python3 -m unittest discover -s test/e2e -v

The end-to-end tests drive zsh in a pseudo-terminal. `CLJSH_E2E_REAL=1` adds a run with your
own startup files, which write their usual caches; only your zsh history is kept apart.
