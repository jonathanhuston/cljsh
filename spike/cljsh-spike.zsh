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

# "(" on an empty line hands over to Clojure; anywhere else it is a normal "(".
cljsh-spike-paren() {
  if [[ -z $BUFFER ]]; then
    # zle -I tells zsh the screen below the prompt is about to be written on; zsh
    # then draws a fresh prompt under our output when this widget returns.
    # Do NOT call "zle reset-prompt" here: it redraws at the OLD prompt position
    # (cursor up + clear), which erased the last lines of Clojure output.
    zle -I
    cljsh-spike-connect
  else
    zle self-insert
  fi
}
zle -N cljsh-spike-paren
bindkey '(' cljsh-spike-paren
