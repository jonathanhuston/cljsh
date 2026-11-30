# Stage two: deferred issues

Minor issues found by the reviews of stage two (forms as command arguments, zsh variables in
Clojure; built 2026-11-29) and deliberately left unfixed. None blocks normal use. Items the
final fix wave resolved are not listed. Saved from the build ledger before it was deleted.
Stage-one items, with a note on which of them stage two touched, are in
`stage-one-deferred.md`.

## Known and accepted

These were weighed and left as they are; the README states each as a limit.

- **Duplicate history entries.** With plain `hist_ignore_dups`, a line with a form typed
  twice in a row gives two history entries. zsh's `print -s` never applies that option, and
  not adding the second entry puts the rewritten line back on the up arrow.
  `hist_ignore_all_dups` gives one entry.
- **Rest of the line under an `INT` trap or `no_monitor`.** After a failed form in a pipeline
  segment or an explicit subshell, a user `INT` trap or `setopt no_monitor` lets the rest of
  the line run. The command with the failed form never runs in any setting.
- **History expansion on a line with a form, without `hist_verify`** (`echo !$ (+ 1 2)`):
  zsh prints the expanded rewritten line, and the stored entry keeps a literal `!$` that
  expands differently on recall.

## zsh side

- `ps` is called by bare name in `_cljsh_arg`'s failure path (`cljsh.plugin.zsh`), so a user
  function or alias named `ps` replaces it. The worst case is that the rest of the line is not
  abandoned; `command ps` would fix it.
- Under the rare pair `null_glob` and `no_bare_glob_qual`, zsh silently drops a parenthesised
  word on a line the scanner leaves untouched (over 1000 characters, or a command whose alias
  ends in a space or `time`), so the command runs without it. With default options the same
  line is an error and nothing runs.
- About 250 nested `$(` or `${` make the scanner's recursive helpers hit zsh's "recursion
  limit exceeded" error. It is an error, not a hang.
- Two inline forms evaluated at the same moment as a tab's first use (`a (f) | b (g)`) can
  each launch a server; one stays until the shell exits. `cljsh-eval` has the same shape.
- A zsh variable literally named `_cljsh_n`, `_cljsh_type` or `_cljsh_v` reads
  `_cljsh_getvar`'s own local.
- The README says the rest of the line is abandoned "wherever" a failed form is. A form
  reached inside a `$(…)` the user typed only ends that substitution.

- The hook order is repaired from `zle-line-init`. If a plugin loaded after cljsh replaces
  the `zle-line-init` widget with a plain `zle -N`, or an earlier line-init hook returns
  non-zero, the repair does not run, and a line-finish hook added later (powerlevel10k's is
  added at the first prompt) redraws the rewritten text again. Calling the same repair at
  the top of `_cljsh_line_finish` would fix the order from the next line on.
- Registering a line-init hook turns `zle-line-init` into `add-zle-hook-widget`'s
  dispatcher, so a plain `zle-line-init` widget defined before cljsh now runs before
  powerlevel10k's line-init logic instead of being wrapped by it.
- No bare-harness test covers powerlevel10k's exact redraw pattern (`zle .reset-prompt`
  followed by `zle -R`); only the real-configuration tests do.

## Clojure side

- In argument style every top-level form's value is encoded, not only the last. A form
  before the last that returns an endless sequence or a string with a NUL character hangs or
  aborts the evaluation. Inline code is one form, so this needs `cljsh-eval`-like use to show.
- `take-typed-ahead!` (keys typed before the editor is ready) reads without a bound, so a
  large paste bypasses the key feeder's 256-chunk limit.
- A Ctrl-C found among typed-ahead keys drops the keys before it, while the path for a Ctrl-C
  during an evaluation keeps them: two rules for the same keystrokes.
- Ctrl-C while the editor is busy now waits as a key until the editor reads keys; the plugin
  still counts a second Ctrl-C a second later as "ignored" and kills the process. In stage
  one the first Ctrl-C reached a busy editor as a signal.
- The `viopp` and `visual` keymaps have no Ctrl-C binding, so Ctrl-C right after a vi
  operator such as `d` does not leave the line.

## Tests

- No test pins that an argument-style reply is written to the connection (not held) when
  earlier output was being held.
- No automated test for the bell count on unbound key sequences in the editor (measured by
  hand: unchanged from stage one).
- `test_inline_history_file` in `test_real_config.py` passes only when the configuration sets
  `share_history` or `inc_append_history`.
- The real-configuration class guards `~/.zsh_history` by size and time and fails spuriously
  if another terminal writes history during the run.

## Not examined

Nobody checked these; the design is silent on them.

- The order of `zle-line-finish` hooks against powerlevel10k, zsh-syntax-highlighting and
  zsh-autosuggestions in load orders other than Jonathan's.
- `setopt correct` / `correct_all`: the spelling prompt would show, and its edit choice would
  return, the rewritten line.
- Two-level aliases to `noglob`, and `setopt noglob; echo (a b)` on one line: both are
  rewritten.
- `REPORTTIME` and `PRINT_EXIT_VALUE` output showing the rewritten command.
- The cost of `$name` in a `(` visit (two `stty` runs per variable read).
- vi-mode editing of inline forms.
- Linux: nothing was run there. One known difference is that U+00A0 is not whitespace in
  glibc's character classes.
