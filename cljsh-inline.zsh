# cljsh-inline.zsh: finds Clojure forms typed as arguments of a zsh command, such as
# `invoice (+ 1234 5555) leg`, and rewrites the line so that each form's value is
# spliced in as arguments. Defines functions only.
#
# What counts as a form is set out in the stage-two design ("What counts as an inline
# form"). The rule that matters most: a valid zsh line must not change meaning, so
# whenever the scan cannot follow the text it leaves the whole text untouched.
#
# The scan works on the array _cljsh_c of the characters of PREFIX+TEXT with the cursor
# _cljsh_i; the helpers below share both (and _cljsh_n, the length) with
# _cljsh_inline_rewrite through zsh's dynamic scoping. Each helper starts at the cursor,
# moves it past what it consumed, and returns 1 when the text cannot be followed.
#
# Whitespace is what zsh's own lexer separates words at: space, tab and newline, the
# class [$' \t\n'] below. A carriage return, a no-break space and the like are word
# characters to zsh (and [[:space:]] to the C library). A backslash-newline is nothing
# to zsh. Every loop moves the cursor on each pass or gives up, so no text can hang the
# prompt; text longer than _cljsh_scan_limit is not scanned at all.

# PREFIX and TEXT together longer than this many characters are left untouched: the
# scan of 1000 characters takes under 0.05 s at worst on an Apple-silicon Mac, and the
# time grows faster than the length.
typeset -gi _cljsh_scan_limit=1000

# _cljsh_inline_rewrite PREFIX TEXT
#   PREFIX is what zsh has already accepted of an unfinished command, or empty. Sets
#   REPLY to TEXT with each inline form that starts inside TEXT replaced by a splice of
#   the output of `_cljsh_arg FORM`: the argument encoding (`x`, text, NUL per argument),
#   then the marker `.` if the form succeeded. Without the marker the expansion fails,
#   so the command does not run. Returns 0 if at least one form was replaced; otherwise
#   1 with REPLY equal to TEXT.
_cljsh_inline_rewrite() {
  local _cljsh_ic=0 _cljsh_glob=1
  [[ -o interactivecomments ]] && _cljsh_ic=1
  [[ -o glob ]] || _cljsh_glob=0
  emulate -L zsh
  setopt extendedglob unset noerrexit noerrreturn

  typeset -g REPLY=$2
  # Without globbing, a parenthesised argument such as `(a b)` is valid literal text.
  [[ -n $2 ]] && (( _cljsh_glob && $#1 + $#2 <= _cljsh_scan_limit )) || return 1
  local _cljsh_s=$1$2 _cljsh_state=cmd _cljsh_w _cljsh_f _cljsh_out _cljsh_q
  local -a _cljsh_c _cljsh_forms
  _cljsh_c=("${(@s::)_cljsh_s}")
  local -i _cljsh_n=$#_cljsh_c _cljsh_i=1 _cljsh_p=$#1 _cljsh_depth=0 _cljsh_e _cljsh_k
  local -i _cljsh_last=0
  # _cljsh_state: cmd (a command word comes next), arg (in argument position),
  # none (no forms until the next separator), fnkw (after `function`: names, `()` or
  # the body's `{` come next) or fnhead (after a function head's `()`: `{` comes next).

  while (( _cljsh_i <= _cljsh_n )); do
    # Each pass consumes something; one that did not would repeat for ever.
    (( _cljsh_i > _cljsh_last )) || return 1
    _cljsh_last=_cljsh_i
    if [[ $_cljsh_state == fn* ]]; then
      _cljsh_fnhead || return 1
      continue
    fi
    case $_cljsh_c[_cljsh_i] in
      ([$' \t'])
        (( _cljsh_i++ )) ;;
      ('\')
        if [[ $_cljsh_c[_cljsh_i+1] == $'\n' ]]; then
          (( _cljsh_i += 2 ))                # a backslash-newline: nothing
        else
          _cljsh_word || return 1
          _cljsh_command_word || return 1
        fi ;;
      ($'\n'|';'|'|')
        _cljsh_state=cmd; (( _cljsh_i++ )) ;;
      ('&')
        if [[ $_cljsh_c[_cljsh_i+1] == '>' ]]; then
          (( _cljsh_i++ ))
          _cljsh_redirect || return 1
        else
          _cljsh_state=cmd; (( _cljsh_i++ ))
        fi ;;
      ('<'|'>')
        if [[ $_cljsh_c[_cljsh_i+1] == '(' ]]; then
          _cljsh_word || return 1          # a process substitution
          [[ $_cljsh_state == cmd ]] && _cljsh_state=none
        else
          _cljsh_redirect || return 1
        fi ;;
      (')')
        (( --_cljsh_depth >= 0 )) || return 1
        _cljsh_state=none; (( _cljsh_i++ )) ;;
      ('(')
        if [[ $_cljsh_state == cmd ]]; then
          if [[ $_cljsh_c[_cljsh_i+1] == ')' ]]; then
            (( _cljsh_i += 2 ))              # an anonymous function's `()`
            _cljsh_state=fnhead
          elif [[ $_cljsh_c[_cljsh_i+1] == '(' ]]; then
            (( _cljsh_i++ ))                 # (( arithmetic ))
            _cljsh_group '(' ')' || return 1
            _cljsh_state=none
          else
            (( _cljsh_depth++, _cljsh_i++ )) # a subshell
          fi
          continue
        fi
        if [[ $_cljsh_state == arg && $_cljsh_c[_cljsh_i-1] == [$' \t\n'] ]]; then
          _cljsh_clj || return 1
          _cljsh_f=${(j::)_cljsh_c[_cljsh_i,_cljsh_e]}
          # Without whitespace that zsh sees unquoted, it may be a zsh pattern: it is a
          # form only if it holds no glob character and no zsh quoting (`("a b")`,
          # `(x|'a b')`, `(a\ b)` and `('x')` are patterns for files).
          if [[ $_cljsh_c[_cljsh_e+1] == (|[$' \t\n']|[\;\|\&\)\<\>]) && $_cljsh_f != '()' ]] &&
             { _cljsh_bare_space || [[ $_cljsh_f != *[\|\*\?\[\~\^\#\<\'\"\\]* ]] }; then
            (( _cljsh_i > _cljsh_p )) && _cljsh_forms+=($_cljsh_i $_cljsh_e)
            _cljsh_i=_cljsh_e+1
            continue
          fi
        fi
        _cljsh_word || return 1
        if [[ $_cljsh_w == '()' ]]; then     # `f ()`, `f g ()`: a function head
          [[ $_cljsh_state == arg ]] && _cljsh_state=fnhead || _cljsh_state=none
        fi ;;
      ('#')
        if (( _cljsh_ic )); then             # a comment, to the end of the line
          while (( _cljsh_i <= _cljsh_n )) && [[ $_cljsh_c[_cljsh_i] != $'\n' ]]; do
            (( _cljsh_i++ ))
          done
        else
          _cljsh_word || return 1
          [[ $_cljsh_state == cmd ]] && _cljsh_state=arg
        fi ;;
      (*)
        _cljsh_word || return 1
        _cljsh_command_word || return 1 ;;
    esac
  done

  (( $#_cljsh_forms )) || return 1
  _cljsh_i=_cljsh_p+1
  for (( _cljsh_k = 1; _cljsh_k < $#_cljsh_forms; _cljsh_k += 2 )); do
    _cljsh_out+=${(j::)_cljsh_c[_cljsh_i,_cljsh_forms[_cljsh_k]-1]}
    _cljsh_quote "${(j::)_cljsh_c[_cljsh_forms[_cljsh_k],_cljsh_forms[_cljsh_k+1]]}"
    # From the inside out: a NUL, then the output. (M):# keeps that only if it ends in a
    # NUL and the marker (a value cut short cannot: each argument starts with x), else
    # it is empty, and :? then fails the expansion, with zsh's message `cljsh: form
    # failed` (taken from the unset variable cljsh; one set by the user cannot make the
    # value non-empty, :+ empties it). %. drops the marker; the leading NUL makes the
    # split an array even with zero arguments; :# drops the empty elements, and #x
    # strips each argument's x.
    _cljsh_out+='"${(@)${(@)${(@0)${${${${(M)${:-${(#):-0}$(_cljsh_arg '$_cljsh_q')}:#*${(#):-0}.}:-${${cljsh:?form failed}:+}}:?cljsh: form failed}%.}}:#}#x}"'
    _cljsh_i=_cljsh_forms[_cljsh_k+1]+1
  done
  _cljsh_out+=${(j::)_cljsh_c[_cljsh_i,_cljsh_n]}
  typeset -g REPLY=$_cljsh_out
  return 0
}

# After a word _cljsh_word has just read into _cljsh_w: if it is the command word (state
# cmd), sets the state for what follows it.
_cljsh_command_word() {
  [[ $_cljsh_state == cmd ]] || return 0
  case $_cljsh_w in
    ([[:alpha:]_][[:alnum:]_]#(|\[*\])(|+)=*) ;;      # a prefix assignment
    (if|then|else|elif|while|until|do|time|\!|coproc|\{|nocorrect) ;;
    (for|foreach|select|case|repeat|fi|done|esac|\}|noglob)
      _cljsh_state=none ;;
    (function)
      _cljsh_state=fnkw ;;
    (*\(\))                                         # f() {
      _cljsh_state=fnhead ;;
    (\[\[)
      _cljsh_cond || return 1
      _cljsh_state=none ;;
    (<->|\{[[:alpha:]_][[:alnum:]_]#\})                # 2>file, {fd}>file
      [[ $_cljsh_c[_cljsh_i] == [\<\>] ]] || _cljsh_state=arg ;;
    (*)
      # An alias such as `find='noglob find'` makes parentheses literal too, and one
      # that ends in a reserved word or precommand modifier (`t=time`), or in a space,
      # puts the next word in command position or expands it as an alias: such a
      # command is left alone.
      local -a _cljsh_alias
      _cljsh_alias=(${(z)aliases[$_cljsh_w]})
      if (( ${_cljsh_alias[(Ie)noglob]} )) || [[ $aliases[$_cljsh_w] == *[$' \t\n'] ||
           $_cljsh_alias[-1] == (if|then|else|elif|while|until|do|time|\!|coproc|\{|nocorrect|builtin|command|exec|-) ]]; then
        _cljsh_state=none
      else
        _cljsh_state=arg
      fi ;;
  esac
  return 0
}

# Sets _cljsh_q to $1 quoted for zsh whatever the options: single-quoted runs, \' for a
# quote and $'\n' for a newline (no rcquotes or cshjunkiequotes surprises).
_cljsh_quote() {
  local ch
  local -i run=0
  _cljsh_q=
  for ch in "${(@s::)1}"; do
    if [[ $ch == "'" || $ch == $'\n' ]]; then
      if (( run )); then _cljsh_q+="'"; fi
      run=0
      if [[ $ch == "'" ]]; then _cljsh_q+="\\'"; else _cljsh_q+="\$'\\n'"; fi
    else
      if (( ! run )); then _cljsh_q+="'"; fi
      run=1
      _cljsh_q+=$ch
    fi
  done
  if (( run )); then _cljsh_q+="'"; fi
  return 0
}

# At a `(`: finds the matching `)` by Clojure's rules (strings and regexes with
# backslash escapes, a backslash taking the next character, nested () [] {}) and sets
# _cljsh_e to its index. Does not move the cursor. Fails if unmatched or mismatched.
_cljsh_clj() {
  local -i j=_cljsh_i
  local stack= ch
  while (( j <= _cljsh_n )); do
    ch=$_cljsh_c[j]
    case $ch in
      ([\(\[\{])
        stack+=$ch ;;
      ([\)\]\}])
        case $stack[-1]$ch in
          ('()'|'[]'|'{}') ;;
          (*) return 1 ;;
        esac
        stack=$stack[1,-2]
        if [[ -z $stack ]]; then
          _cljsh_e=j
          return 0
        fi ;;
      ('\')
        (( j++ )) ;;
      ('"')
        (( j++ ))
        while (( j <= _cljsh_n )) && [[ $_cljsh_c[j] != '"' ]]; do
          [[ $_cljsh_c[j] == '\' ]] && (( j++ ))
          (( j++ ))
        done
        (( j <= _cljsh_n )) || return 1 ;;
    esac
    (( j++ ))
  done
  return 1
}

# Succeeds if the candidate form _cljsh_c[_cljsh_i,_cljsh_e] holds whitespace that zsh
# would see unquoted: not inside '…', "…" or $'…', and not after a backslash.
_cljsh_bare_space() {
  local -i j=_cljsh_i
  local quote=
  while (( j <= _cljsh_e )); do
    case $quote$_cljsh_c[j] in
      ([$' \t\n']) return 0 ;;
      ('\'|'"\'|"\$'\\") (( j++ )) ;;            # an escape, outside or in "…", $'…'
      ("'"|'"') quote=$_cljsh_c[j] ;;
      ('$')
        if [[ $_cljsh_c[j+1] == "'" ]]; then quote="\$'"; (( j++ )); fi ;;
      ("''"|'""'|"\$''") quote= ;;
    esac
    (( j++ ))
  done
  return 1
}

# Reads one shell word into _cljsh_w: up to unquoted whitespace or an operator, taking
# quotes, substitutions and parenthesised groups (zsh patterns, x=(…)) whole.
_cljsh_word() {
  local -i start=_cljsh_i
  local -i st
  while (( _cljsh_i <= _cljsh_n )); do
    case $_cljsh_c[_cljsh_i] in
      ([$' \t\n']|[\;\&\|\)])
        break ;;
      ([\<\>])
        [[ $_cljsh_c[_cljsh_i+1] == '(' ]] || break
        (( _cljsh_i += 2 ))
        _cljsh_group '(' ')' || return 1 ;;
      ('(')
        (( _cljsh_i++ ))
        _cljsh_group '(' ')' || return 1 ;;
      (*)
        _cljsh_skip
        st=$?
        if (( st == 1 )); then return 1; fi
        if (( st == 2 )); then (( _cljsh_i++ )); fi ;;
    esac
  done
  _cljsh_w=${(j::)_cljsh_c[start,_cljsh_i-1]}
  return 0
}

# At the cursor, consumes a backslash escape, a quoted string or a $-substitution.
# Returns 2, consuming nothing, if none starts here.
_cljsh_skip() {
  case $_cljsh_c[_cljsh_i] in
    ('\')
      (( _cljsh_i += 2 )) ;;
    ("'")
      (( _cljsh_i++ ))
      while (( _cljsh_i <= _cljsh_n )) && [[ $_cljsh_c[_cljsh_i] != "'" ]]; do
        (( _cljsh_i++ ))
      done
      (( _cljsh_i++ <= _cljsh_n )) ;;
    ('"')
      (( _cljsh_i++ ))
      _cljsh_dquote ;;
    ('`')
      (( _cljsh_i++ ))
      _cljsh_escaped '`' ;;
    ('$')
      case $_cljsh_c[_cljsh_i+1] in
        ("'") (( _cljsh_i += 2 )); _cljsh_escaped "'" ;;
        ('(') (( _cljsh_i += 2 )); _cljsh_group '(' ')' ;;
        ('{') (( _cljsh_i += 2 )); _cljsh_group '{' '}' ;;
        ('[') (( _cljsh_i += 2 )); _cljsh_group '[' ']' ;;
        (*) (( _cljsh_i++ )) ;;
      esac ;;
    (*)
      return 2 ;;
  esac
}

# Consumes up to and including the closing $1, a backslash taking the next character
# (backticks, $'…').
_cljsh_escaped() {
  while (( _cljsh_i <= _cljsh_n )); do
    case $_cljsh_c[_cljsh_i] in
      ('\') (( _cljsh_i += 2 )) ;;
      ("$1") (( _cljsh_i++ )); return 0 ;;
      (*) (( _cljsh_i++ )) ;;
    esac
  done
  return 1
}

# Consumes the rest of a double-quoted string, including its substitutions.
_cljsh_dquote() {
  while (( _cljsh_i <= _cljsh_n )); do
    case $_cljsh_c[_cljsh_i] in
      ('"') (( _cljsh_i++ )); return 0 ;;
      ('\') (( _cljsh_i += 2 )) ;;
      ('$'|'`')
        if [[ $_cljsh_c[_cljsh_i] == '$' && $_cljsh_c[_cljsh_i+1] == "'" ]]; then
          (( _cljsh_i++ ))
        else
          _cljsh_skip || return 1
        fi ;;
      (*) (( _cljsh_i++ )) ;;
    esac
  done
  return 1
}

# Consumes the rest of a group opened by $1 (just consumed) up to its matching $2,
# by zsh's quoting rules. Gives up on what the count cannot follow: a here-document,
# a comment, or a `case` (whose patterns have unbalanced parentheses).
_cljsh_group() {
  local -i start=_cljsh_i depth=1 st
  while (( _cljsh_i <= _cljsh_n )); do
    case $_cljsh_c[_cljsh_i] in
      ("$2")
        (( _cljsh_i++ ))
        (( --depth == 0 )) && break ;;
      ("$1")
        (( depth++, _cljsh_i++ )) ;;
      ('<')
        [[ $_cljsh_c[_cljsh_i+1] == '<' ]] && return 1
        (( _cljsh_i++ )) ;;
      ('#')
        [[ $_cljsh_c[_cljsh_i-1] == [$' \t\n'] ]] && return 1
        (( _cljsh_i++ )) ;;
      (*)
        _cljsh_skip
        st=$?
        if (( st == 1 )); then return 1; fi
        if (( st == 2 )); then (( _cljsh_i++ )); fi ;;
    esac
  done
  (( depth == 0 )) || return 1
  [[ $1 == '(' && ${(j::)_cljsh_c[start,_cljsh_i-1]} == (|*[^[:alnum:]_])case(|[^[:alnum:]_]*) ]] &&
    return 1
  return 0
}

# In a function definition's head (state fnkw or fnhead, see _cljsh_inline_rewrite):
# consumes the next name, `()` or the `{` that opens the body, after which the body is
# scanned as ordinary commands. Fails on anything else (a parenthesised body
# `f () ( … )`, a body without braces `f () cmd`), so the text stays untouched.
_cljsh_fnhead() {
  while [[ $_cljsh_c[_cljsh_i] == [$' \t\n'] ]]; do
    [[ $_cljsh_state == fnkw && $_cljsh_c[_cljsh_i] == $'\n' ]] && return 1
    (( _cljsh_i++ ))
  done
  (( _cljsh_i <= _cljsh_n )) || return 0
  if [[ $_cljsh_c[_cljsh_i] == '{' && $_cljsh_c[_cljsh_i+1] == ([$' \t\n']|) ]]; then
    (( _cljsh_i++ ))
    _cljsh_state=cmd
    return 0
  fi
  [[ $_cljsh_state == fnkw ]] || return 1
  _cljsh_word || return 1
  case $_cljsh_w in
    (*\(\)) _cljsh_state=fnhead ;;
    (|*[\(\)]*) return 1 ;;
  esac
  return 0
}

# At a redirection operator: consumes it and its target word, which is never a form.
_cljsh_redirect() {
  while [[ $_cljsh_c[_cljsh_i] == [\<\>\&\|\!-] ]]; do
    [[ $_cljsh_c[_cljsh_i] == '<' && $_cljsh_c[_cljsh_i+1] == '<' ]] && return 1  # <<, <<<
    (( _cljsh_i++ ))
  done
  while true; do
    if [[ $_cljsh_c[_cljsh_i] == [$' \t'] ]]; then
      (( _cljsh_i++ ))
    elif [[ $_cljsh_c[_cljsh_i] == '\' && $_cljsh_c[_cljsh_i+1] == $'\n' ]]; then
      (( _cljsh_i += 2 ))
    else
      break
    fi
  done
  _cljsh_word
}

# After `[[`: consumes the condition up to and including its `]]`.
_cljsh_cond() {
  while (( _cljsh_i <= _cljsh_n )); do
    case $_cljsh_c[_cljsh_i] in
      ([$' \t\n']|[\(\)\|\&\;\<\>])
        (( _cljsh_i++ )) ;;
      (*)
        _cljsh_word || return 1
        [[ -n $_cljsh_w ]] || return 1
        [[ $_cljsh_w == ']]' ]] && return 0 ;;
    esac
  done
  return 1
}
