# cljsh stage two: Clojure forms as command arguments, zsh variables in Clojure — design

Date: 2026-11-29
Status: approved by Jonathan on 2026-11-29, including the items marked "my call"
Builds on: `2026-11-26-cljsh-design.md` (stage one, merged)

"Decided" marks what Jonathan chose in conversation. "My call" marks choices I made that
he has not confirmed; he should check those while reading.

## Intent

In closh Jonathan could type `invoice (+ 1234 5555) leg`: an ordinary command line where
one argument is a Clojure form, evaluated and passed to the command. Stage one gave him
Clojure at the prompt only when the whole line is Clojure. Stage two brings back the
mixing he used most, and lets Clojure code read zsh variables, while zsh stays the shell
and keeps doing everything it does today. It must stay lightweight: a small addition to
the stage-one plugin, no shell parser of our own, no cost on lines that don't use it.

## Goals

1. **A Clojure form can be an argument of any zsh command.** `invoice (+ 1234 5555) leg`
   runs `invoice 6789 leg`. The form is evaluated in the tab's Clojure process, so
   definitions made in `(` visits are available. (decided)
2. **Nothing visibly changes when Enter is pressed.** The typed line stays on screen as
   typed, and is what goes into history and comes back with the up arrow. (my call;
   probed, see Approaches)
3. **A form is evaluated when its command runs, not when Enter is pressed.**
   `cd reports && invoice (count (sh-lines ls)) leg` counts files in `reports`;
   `for f in *.txt; do echo (count $f); done` evaluates once per file. (decided, by
   picking approach 1)
4. **Clojure code can read zsh variables as `$name`**, in inline forms, in `(` visits and
   in `cljsh-eval`: `(count $path)`, `(str/upper-case $name)`. Unexported variables and
   arrays work. (decided in general; the rules below are my call)
5. **A failed form never lets its command run.** If a form throws, its error is shown
   and the rest of the command line is abandoned, as if Ctrl-C had been pressed. A
   command must never run with an argument silently missing (think `rm (files-to-delete)`).
   (my call)

## Non-goals

- Piping command output into Clojure (`ls |> (map …)`). A possible stage three. (decided)
- rebel-readline features inside a command line. Inline forms are edited with zsh's own
  editing; highlighting, completion and docs stay with the line-start `(`. (my call)
- A form as the command itself, or after a pipe.
- Forms inside quotes, inside `$(…)` or backticks, or in scripts and sourced files. Only
  lines accepted at the interactive prompt are looked at. (my call)
- Setting zsh variables from Clojure. `(sh …)` in a visit can already run an assignment.
- Teaching zsh-syntax-highlighting about forms. Whatever colour it gives them stays.

## Anti-goals

- A valid zsh line that worked before stage two behaves differently after it. The one
  accepted exception is named under "What counts as an inline form".
- A command runs with wrong or missing arguments because a form failed or was misread.
- Lines without a form become slower, or start the Clojure process.

## What counts as an inline form (my call)

A word of the command line is treated as a Clojure form when all of these hold:

- it is not inside zsh quotes, `$(…)`, backticks, `[[ … ]]` or `(( … ))`, and its `(` is
  not escaped;
- it is in argument position: after the command word of a simple command. Not the command
  word itself, not an assignment's value, and not where zsh's own syntax expects
  parentheses (`for x (a b c)`, `case … in (pat)`, a function definition `f () {…}`);
- it starts with `(`, preceded by whitespace;
- its matching `)`, found by Clojure's rules (strings, character literals such as `\)`,
  nested `[]` `{}` `()`), is the end of the word: followed by whitespace, the end of the
  line, or a shell operator character (`; | & ) < >`);
- it is not `()`, and if it contains no whitespace that zsh would see unquoted (outside
  `'…'`, `"…"` and `$'…'`, and not after a backslash) it also contains none of the glob
  characters `| * ? [ ~ ^ # <` and no quote character or backslash. So `(now)` is a form,
  while `(foo|bar)`, `(*.txt)`, `(foo|"bar baz")` and `("bar baz")` stay zsh patterns.
  Anything followed directly by more text, such as `(foo|bar)*.txt` or `*(.)`, is never a
  form.

Found while building (2026-11-29) and decided in favour of leaving lines alone:

- with `setopt noglob`, and for a command run through `noglob` (directly or by an alias),
  a parenthesised word is already a valid literal argument, so nothing is rewritten;
- a redirection's target is never a form;
- a `#` comment (with `interactivecomments`) hides forms up to the end of its line;
- a line with a here-document, or with `case` or a comment inside `$(…)` or a
  parenthesised group, is left untouched as a whole;
- a command whose alias puts the next word in command position (`alias t=time`) is left
  alone;
- text longer than 1000 characters is not scanned, because scan time grows faster than
  the text.

zsh treats a Clojure quote (`'x`) as the start of a string, so the plugin finds the end
of each form itself and does not rely on zsh's tokenizer for that.

When the scan cannot make sense of a line, it leaves the whole line untouched and zsh
handles it as before.

A parenthesised single name as an argument, such as `ls (README)`, becomes a call of a
Clojure function `README`, so that zero-argument calls such as `invoice (next-number) leg`
work. I first wrote that this changes a valid zsh line. The final review showed it does not:
plain zsh reads a bare parenthesised word as glob qualifiers and reports an error (unless
`bare_glob_qual` is off), so no line that worked before changes. (my call)

To pass a parenthesised word literally, quote it or escape the parentheses, as in plain
zsh. `CLJSH_INLINE=0` turns the whole feature off. (my call)

## From value to arguments (my call)

| The form returns | The command receives |
|---|---|
| a string | that string, as one argument, exactly (spaces, newlines, glob characters and the empty string included; zsh does not expand it again) |
| `nil` | no argument |
| any other single value (a number, keyword, symbol, boolean, character, a file or path, any other object) | one argument: its `str` |
| a vector, list, sequence or set, a Java array or any other `java.util.Collection` | one argument per element, by these rules (a `nil` element gives none); a nested collection, array or map element as its `pr-str` |
| a map (a Clojure map or any `java.util.Map`) | one argument: its `pr-str` |

Lazy sequences are realised in full. Anything the form prints (`println`) goes to the
terminal, not into the argument.

## zsh variables in Clojure (my call)

- `$name`, where `name` is a zsh identifier (letters, digits, underscore, not starting
  with a digit), reads the zsh variable of that name at the moment the code runs. It is
  shorthand for a new function `(getvar "name")`, which sits beside stage one's `getenv`.
- Types: a scalar is a string; an integer or float variable is a number; an array is a
  vector of strings; an associative array is a map of string to string. An unset variable
  is `nil`, so `(or $EDITOR "vi")` works. `$path` is a vector and `$PATH` a string,
  because zsh ties those two.
- The value comes from the shell that is running the code: for an inline form that is the
  command's own context, so loop variables and function locals are seen.
- A `$name` that already means something in Clojure (a var or a local) keeps that meaning.
- Inside the `sh` forms (`sh`, `sh-str`, `sh-lines`, `sh-ok`) `$name` is left for zsh to
  expand, as in stage one.

## How it works

On Enter, a zsh hook looks at the line. A cheap pattern check rules out lines that cannot
contain a form. Otherwise a scan finds the forms; if there is at least one, the line zsh
executes is a rewritten one in which each form is replaced by a call that asks the tab's
Clojure process for the form's value in argument style and splices the result in as
arguments. The screen and the history keep the typed line.

Each call runs when zsh expands that command's arguments, in a subshell, over the
stage-one socket. The process starts on first use, as in stage one.

A consequence of the subshell: `(cd …)` or `(setenv …)` inside an inline form does not
change the shell. Definitions and other state in the Clojure process persist as usual.
Inline forms are for computing values; to change the shell from Clojure, use a `(` visit.

## Limits (my call)

- **Goal 5 as built (2026-11-29).** The command that has the failed form never runs, in
  any position, and without relying on a signal: the argument expansion itself fails. The
  rest of the line is abandoned for every foreground position, including a pipeline
  segment and an explicit subshell, by also interrupting the interactive shell. A
  background job only stops itself, so that what the user is typing is kept. An `INT` trap
  of the user's, or `setopt no_monitor`, can let the rest of the line run after a failure
  in a pipeline segment or subshell; it cannot make the failed command run.

- **Only lines that pass through the editor are rewritten.** The up arrow works, and so
  does `!!` with `hist_verify` set (oh-my-zsh sets it), because the recalled text is in
  the buffer when Enter is pressed. Re-running a line without the editor (`r`, `fc -s`,
  `!!` without `hist_verify`) and a form inside an alias's definition are not seen by the
  scan; zsh then reports its usual pattern error.
- **Forms that run at the same time share the process's one current directory**, as all
  evaluations did in stage one. `a (f) | b (g)` is fine, since both run in the same
  directory. Overlapping forms started from different directories, such as
  `(cd x; cmd (f)) & cmd (g)`, can resolve relative paths against the wrong one.

## Approaches

1. **Rewrite at Enter, evaluate when the command runs** (picked by Jonathan). Described
   above. Timing is right for `&&` chains and loops; lines without a form cost one
   pattern check. Costs: forms run in a subshell, and the zsh side needs a small scanner.
2. **Send the whole line to Clojure at Enter**, which reads the forms with Clojure's own
   reader, evaluates them at once and returns the line with values filled in. Less zsh
   code, but every form is evaluated before the line starts, so `cd x && cmd (f)` and
   loops over `$f` give wrong answers. Not chosen.
3. **An explicit prefix command** (`c invoice (+ 1234 5555) leg`) that receives its words
   raw. About twenty lines and no editor hooks, but not the closh feel; zsh would expand
   `$name` before Clojure saw it, and a Clojure quote would confuse zsh's parsing. Not
   chosen.

Probes run on 2026-11-29 (throwaway, not in the repo) showed, for approach 1:

- zsh's tokenizer already keeps `(+ 1234 5555)` together as one argument word and
  separates it from a subshell and from `x=(1 2 3)`; unaided, zsh then fails trying it
  as a filename pattern.
- Replacing the buffer from a `zle-line-finish` hook after `zle -I` runs the rewritten
  line while the typed line stays on screen, and a `zshaddhistory` hook keeps the typed
  line in history. This held in a bare zsh and under Jonathan's real configuration
  (powerlevel10k with transient prompt, autosuggestions, syntax highlighting).
- A helper inside `$(…)` that prints an error and sends the shell an interrupt stops the
  whole line: nothing after it runs.
- A NUL-separated result can be spliced in as exact separate arguments.

## Left to the builder

- The scanner's implementation, the exact rewritten text, and the helper's name and wire
  format. Whether argument-style output is a new frame type or a flag on the existing
  `E` frame.
- How `$name` is turned into `(getvar "name")` (for example a pass over the read form
  that skips the `sh` forms), and the zsh code that reports a variable's type and value
  through the stage-one shell-request channel.
- Stopping the command on a failed form in every position, not only the foreground case
  probed: a pipeline segment, a background command (`cmd (f) &`), inside a loop or a
  function typed at the prompt. The requirement is goal 5; the mechanism is open.
- Multi-line input: a form on a continuation line (after an unfinished `for … do`), and
  keeping the complete typed text as the one history entry.
- Coexisting with other users of the same zsh hooks, registered the standard way
  (`add-zle-hook-widget`, `add-zsh-hook`), and with the stage-one `(` widget.
- The first use in a tab being an inline form: the process must start cleanly from that
  subshell, with the stage-one "starting" notice, and leave exactly one process.
- Ctrl-C while an inline form is evaluating must interrupt it and abandon the line.
- What other hooks see as "the command" (for example the iTerm tab title set by
  oh-my-zsh): keep it the typed text if that is cheap; otherwise list it as a limit in
  the README.

## Testing

- Clojure tests: value-to-arguments for every row of the table; `$name` for each variable
  type, unset, shadowed by a Clojure binding, and untouched inside `sh` forms.
- Scanner tests that need no terminal: a table of lines with the expected rewrite or
  "untouched". The untouched list must include at least: `foo && (cd x; make)`,
  `x=(1 2 3)`, `ls (foo|bar)*.txt`, `ls (foo|bar)`, `ls *(.)`, `f () { echo hi }`,
  `for x (a b c) echo $x`, `[[ $a == (x|y) ]]`, `case $x in (a) echo;; esac`,
  `echo "(+ 1 2)"`, `echo '(+ 1 2)'`, `echo \(+ 1 2\)`, `echo $(date)`,
  `diff <(sort a) <(sort b)`, `print $((1+2))`. The rewritten list must include a form
  containing a string with `)`, a character literal `\)`, a quoted symbol, two forms on
  one line, a form before `;`, `|` and `>`, and a form after a prefix assignment
  (`FOO=1 cmd (f)`).
- End-to-end tests in the pty harness, bare and with the real configuration: the typed
  line stays on screen and in history; arguments arrive exactly (checked with a function
  that prints its argument count and each argument); a failing form stops the line; a
  loop variable is seen; Ctrl-C during a slow form; first use in a fresh tab; a line
  without a form does not start the process; `CLJSH_INLINE=0`.
- The stage-one suites keep passing unchanged.

## Documentation

The README gains a section on inline forms and `$name`, with the rules for what counts as
a form, the value table, and the limits (subshell, no editor features mid-line, quoting
to pass parentheses literally).
