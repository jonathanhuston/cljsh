# THROWAWAY SPIKE: zsh side. Source this in an interactive zsh:
#   source ~/Claude/developer/cljsh/spike/cljsh-spike.zsh
# then type "(" on an empty prompt (the server must be running: spike/run-server).
# Undo with:  bindkey '(' self-insert

zmodload zsh/net/socket zsh/zselect zsh/system

typeset -g CLJSH_SPIKE_SOCK=${CLJSH_SPIKE_SOCK:-${${(%):-%x}:A:h}/cljsh.sock}

# Connect the real terminal to the Clojure server until the server hangs up.
cljsh-spike-connect() {
  emulate -L zsh
  local sock tty saved
  local -A ready
  if ! zsocket $CLJSH_SPIKE_SOCK 2>/dev/null; then
    print -u2 "cljsh spike: server not running (start spike/run-server)"
    return 1
  fi
  sock=$REPLY
  exec {tty}<>/dev/tty
  saved=$(stty -g <&$tty)
  stty raw -echo <&$tty
  print -rn -u $sock -- "$LINES $COLUMNS ${TERM:-xterm-256color}"$'\t'"$PWD"$'\n'
  while true; do
    zselect -A ready -r $tty $sock || continue
    if (( ${+ready[$sock]} )); then
      sysread -i $sock -o $tty || break      # server -> screen; EOF ends the visit
    fi
    if (( ${+ready[$tty]} )); then
      sysread -i $tty -o $sock || break      # keys -> server
    fi
  done
  stty $saved <&$tty
  exec {tty}>&- {sock}>&-
}

# VARIANT: run the visit outside the line editor. The widget only sets a flag and
# accepts the empty line; a precmd hook then does the visit as ordinary shell code.
cljsh-spike-paren() {
  if [[ -z $BUFFER ]]; then
    typeset -g _cljsh_pending=1
    zle .accept-line
  else
    zle self-insert
  fi
}
_cljsh_precmd() {
  (( _cljsh_pending )) || return 0
  _cljsh_pending=0
  cljsh-spike-connect
  [[ -n $CLJSH_TEST_CD ]] && cd $CLJSH_TEST_CD
  return 0
}
zle -N cljsh-spike-paren
bindkey '(' cljsh-spike-paren
precmd_functions=(_cljsh_precmd $precmd_functions)
