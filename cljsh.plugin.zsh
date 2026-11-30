# cljsh: Clojure at the zsh prompt.
#
# Source this file from .zshrc (it also works as an oh-my-zsh custom plugin).
# Each interactive shell gets its own Clojure process, started on first use
# (or when the shell starts, with CLJSH_PREWARM=1) and stopped when the shell
# exits. The two talk the framed protocol over a Unix socket.

[[ -o interactive ]] || return 0

zmodload zsh/net/socket zsh/zselect zsh/system zsh/datetime || return 1
autoload -Uz add-zsh-hook

typeset -g CLJSH_HOME=${${(%):-%x}:A:h}
typeset -g _cljsh_pid _cljsh_sock

source "$CLJSH_HOME/cljsh-inline.zsh" || return 1

# ---------------------------------------------------------------- messages

# Print a line on the terminal (stderr when there is none), never on stdout.
# Line ends are written as CR LF, so the line also shows right in raw mode.
_cljsh_tell() {
  local nl=$'\n' crlf=$'\r\n'
  { print -rn -- "${1//$nl/$crlf}$crlf" >/dev/tty } 2>/dev/null || print -ru2 -- "$1"
}

# _cljsh_tell, starting on a fresh line if output left the cursor mid-line
# (_cljsh_midline is set by the frame loop).
_cljsh_tell_fresh() {
  if (( ${_cljsh_midline:-0} )); then _cljsh_tell $'\n'"$1"; else _cljsh_tell "$1"; fi
}

_cljsh_lost_contact() {
  _cljsh_tell_fresh 'cljsh: lost contact with the Clojure process. The next ( starts a fresh one.'
}

_cljsh_no_terminal() {
  _cljsh_tell_fresh 'cljsh: cannot use the terminal'
}

_cljsh_killed() {
  _cljsh_tell_fresh 'cljsh: Clojure process killed (it did not respond to Ctrl-C). Definitions in this tab are lost; the next ( starts a fresh one.'
}

# ---------------------------------------------------------------- the process

# Set the runtime paths, which depend only on the main shell's pid ($$ is
# that pid in a subshell too).
_cljsh_paths() {
  typeset -g _cljsh_runtime=${${XDG_RUNTIME_DIR:-${TMPDIR:-/tmp}}%/}/cljsh-$UID
  typeset -g _cljsh_sock=$_cljsh_runtime/$$.sock
  typeset -g _cljsh_pidfile=$_cljsh_runtime/$$.pid
  typeset -g _cljsh_log=$_cljsh_runtime/$$.log
}

_cljsh_alive() {
  [[ $_cljsh_pid == <1-> ]] && kill -0 $_cljsh_pid 2>/dev/null
}

# Whether pid $1 is a cljsh server (and not a process that reused its pid).
_cljsh_is_server() {
  [[ $1 == <1-> && $(ps -o command= -p $1 2>/dev/null) == *cljsh.server* ]]
}

# Whether pid $1 is the cljsh server of a shell with this shell's pid: one
# this shell started before it ran `exec zsh`.
_cljsh_is_own_server() {
  [[ $1 == <1-> && $(ps -o command= -p $1 2>/dev/null) == *cljsh.server*" --shell-pid $$ "* ]]
}

# Make the runtime directory if there is none. Returns 1, after saying so,
# unless it is a directory of this user's and not a symlink: whoever serves
# the socket in it chooses what zsh evaluates.
_cljsh_runtime_ok() {
  [[ -e $_cljsh_runtime || -h $_cljsh_runtime ]] ||
    mkdir -p -m 700 -- $_cljsh_runtime 2>/dev/null
  if [[ -d $_cljsh_runtime && -O $_cljsh_runtime && ! -h $_cljsh_runtime ]]; then
    return 0
  fi
  _cljsh_tell "cljsh: refusing to use $_cljsh_runtime"
  return 1
}

_cljsh_accepts() {
  zsocket $_cljsh_sock 2>/dev/null || return 1
  exec {REPLY}>&-
}

# Start the process in the background, without waiting for it.
_cljsh_launch() {
  emulate -L zsh
  setopt localoptions no_monitor no_notify
  _cljsh_paths
  _cljsh_runtime_ok && chmod 700 $_cljsh_runtime || return 1
  local history=${XDG_STATE_HOME:-$HOME/.local/state}/cljsh/history
  mkdir -p -- ${history:h} 2>/dev/null
  # A small young generation, and a heap that gives memory back: with a large
  # classpath (user-level deps) the young generation otherwise grows to a third
  # of -Xmx and stays resident.
  local -a opts=(${=${CLJSH_JVM_OPTS--XX:+UseSerialGC -Xmx1g -XX:TieredStopAtLevel=1 -Xms16m -XX:MaxNewSize=32m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30}}
                 --enable-native-access=ALL-UNNAMED)
  [[ -e $_cljsh_sock ]] && rm -f -- $_cljsh_sock
  # Started from a visit, the process must not keep the visit's terminal open.
  ( [[ -n $_cljsh_tty ]] && exec {_cljsh_tty}>&-
    builtin cd -q -- $_cljsh_runtime &&
      exec clojure -Sdeps "{:deps {cljsh/cljsh {:local/root \"$CLJSH_HOME\"}}}" -J${^opts} \
        -M -m cljsh.server --socket $_cljsh_sock --shell-pid $$ \
        --history $history --rc ${CLJSH_RC:-$HOME/.cljshrc}
  ) </dev/null >$_cljsh_log 2>&1 &!
  _cljsh_pid=$!
  print -r -- $_cljsh_pid >$_cljsh_pidfile
}

# Make sure the process is up and accepting connections, starting it if need
# be. Returns 1, after saying so, if it does not start.
#
# A visit passes its raw terminal's fd: keys typed while waiting are then read
# and kept, in order, in the caller's _cljsh_early_keys, and a Ctrl-C among them
# returns 130 at once, leaving the process to finish starting.
_cljsh_ensure_server() {
  emulate -L zsh
  local keys_fd=$1 chunk
  local -A ready
  _cljsh_paths
  _cljsh_runtime_ok || return 1
  # A subshell may have started a process since this shell last saw one.
  if ! _cljsh_alive && [[ -r $_cljsh_pidfile ]]; then
    local saved
    read -r saved <$_cljsh_pidfile && _cljsh_pid=$saved
  fi
  _cljsh_alive && _cljsh_accepts && return 0
  _cljsh_alive && ! _cljsh_is_server $_cljsh_pid && _cljsh_pid=
  if _cljsh_alive; then
    # Alive, with a socket that refuses connections: not something to wait for.
    if [[ -S $_cljsh_sock ]]; then
      kill $_cljsh_pid 2>/dev/null
      _cljsh_launch || return 1
    fi
  else
    _cljsh_launch || return 1
  fi
  local tty= notice=0 ok=1
  # The always block also runs when Ctrl-C interrupts the wait (cljsh-eval).
  {
    { exec {tty}>/dev/tty } 2>/dev/null && { print -rn -u $tty -- 'cljsh: starting Clojure…'; notice=1 }
    local -F deadline=$(( EPOCHREALTIME + ${CLJSH_START_TIMEOUT:-30} ))
    while (( EPOCHREALTIME < deadline )); do
      if _cljsh_accepts; then ok=0; break; fi
      _cljsh_alive || break
      if [[ -z $keys_fd ]]; then
        zselect -t 10 2>/dev/null
      elif zselect -t 10 -A ready -r $keys_fd 2>/dev/null; then
        # At end of file or on an error, stop watching the terminal.
        if ! sysread -s 4096 -i $keys_fd chunk; then
          keys_fd=
        elif [[ $chunk == *$'\x03'* ]]; then
          ok=130
          break
        else
          _cljsh_early_keys+=$chunk
        fi
      fi
    done
  } always {
    (( notice )) && print -rn -u $tty -- $'\r\e[K'
    [[ -n $tty ]] && exec {tty}>&-
  }
  if (( ok == 1 )); then
    _cljsh_alive && kill $_cljsh_pid 2>/dev/null
    _cljsh_tell "cljsh: Clojure did not start (see $_cljsh_log)."
  fi
  return $ok
}

# Kill the process, which ignored Ctrl-C, and forget it.
_cljsh_kill_server() {
  _cljsh_is_server $_cljsh_pid && kill -KILL $_cljsh_pid 2>/dev/null
  rm -f -- $_cljsh_sock $_cljsh_pidfile
  _cljsh_pid=
  _cljsh_killed
}

_cljsh_stop_server() {
  emulate -L zsh
  _cljsh_paths
  local pid saved
  [[ -r $_cljsh_pidfile ]] && read -r saved <$_cljsh_pidfile
  # This shell's process, and one a subshell started that this shell never saw.
  for pid in ${(u)=${:-$_cljsh_pid $saved}}; do
    _cljsh_is_server $pid && kill $pid 2>/dev/null
  done
  # No rm at all (one fork per shell exit) when cljsh was never used.
  local -a files=($_cljsh_sock $_cljsh_pidfile $_cljsh_log)
  files=(${^files}(N))
  (( $#files )) && rm -f -- $files
  _cljsh_pid=
}

_cljsh_zshexit() {
  (( ZSH_SUBSHELL )) && return 0
  # A line with a form whose command was still running (the tab closed during
  # it) or that ended the shell (exit) has its entry pending. zsh has saved
  # its history before this hook, so the entry is appended to the file too.
  if (( ${+_cljsh_history_due} )); then
    _cljsh_add_typed_history
    [[ -n ${HISTFILE-} ]] && (( ${SAVEHIST:-0} > 0 )) && fc -AI 2>/dev/null
  fi
  _cljsh_stop_server
}

# ---------------------------------------------------------------- frames
# These count lengths in bytes: callers run under no_multibyte.

# Send one frame: header fields (without the length), then the payload.
_cljsh_send_frame() {
  print -rn -u $1 -- "$2 ${#3}"$'\n'"$3"
}

# Copy exactly n bytes from fd `from` to fd `to`. Fails at end of input. A
# failed write (the reader went away) still consumes the bytes, so the frames
# stay in step. Sets _cljsh_midline to whether the last byte, not counting
# escape sequences after it, was not a newline.
_cljsh_copy_bytes() {
  setopt localoptions extended_glob
  local from=$1 to=$2 chunk text esc=$'\e'
  local -i left=$3 off n
  while (( left > 0 )); do
    sysread -s $(( left < 65536 ? left : 65536 )) -i $from chunk || return 1
    (( left -= ${#chunk} ))
    # syswrite fails quietly; it writes less than asked only if interrupted.
    for (( off = 0; off < ${#chunk}; off += n )); do
      syswrite -c n -o $to -- "${chunk:$off}" || break
    done
    # An editor ends a line with escapes that only set modes; a chunk of
    # nothing else leaves the cursor where it was. Only the end of the chunk
    # is looked at: the pattern is slow on long runs of escapes.
    text=${chunk[-256,-1]}
    text=${text%%($esc(\[[0-?]#[\ -/]#[@-~]|[=>]))##}
    # That end may start inside an escape sequence; what is left of one is not text.
    (( ${#chunk} > 256 )) && [[ $text == (\[|)[0-?]#[\ -/]#[@-~] ]] && text=
    [[ -n $text ]] || continue
    [[ $text == *$'\n' ]] && _cljsh_midline=0 || _cljsh_midline=1
  done
  return 0
}

# Read exactly n bytes from fd into REPLY. Fails at end of input.
_cljsh_read_bytes() {
  local fd=$1 chunk
  local -i left=$2
  REPLY=
  while (( left > 0 )); do
    sysread -s $left -i $fd chunk || return 1
    REPLY+=$chunk
    (( left -= ${#chunk} ))
  done
  return 0
}

# The context record: cwd, then NAME=value for every exported variable, each
# ended by a NUL. Set in REPLY.
_cljsh_context() {
  local name
  REPLY=$PWD$'\0'
  for name in ${(k)parameters[(R)*export*]}; do
    REPLY+="$name=${(P)name}"$'\0'
  done
}

# The value of the variable NAME for Clojure's getvar: status 1 and nothing
# when it is unset; otherwise its type as $parameters gives it, a NUL, then
# each value and a NUL (one for a scalar or number, the elements of an array,
# alternating keys and values of an association).
_cljsh_getvar() {
  emulate -L zsh
  local _cljsh_n=$1 _cljsh_type _cljsh_v
  _cljsh_type=${parameters[$_cljsh_n]-}
  [[ -n $_cljsh_type && $_cljsh_type != *unset* ]] || return 1
  printf '%s\0' $_cljsh_type
  case $_cljsh_type in
    association*) for _cljsh_v in "${(@Pkv)_cljsh_n}"; do printf '%s\0' $_cljsh_v; done ;;
    array*)       for _cljsh_v in "${(@P)_cljsh_n}"; do printf '%s\0' $_cljsh_v; done ;;
    *)            printf '%s\0' "${(P)_cljsh_n}" ;;
  esac
}

# Run a shell command with the options the user had when cljsh was called.
# Ctrl-C ends the whole command, as at a prompt, and sets _cljsh_interrupted.
# (The caller must leave SIGINT to zsh, with no trap.) Returning from the
# always block keeps the interrupt from also breaking the caller's loops; the
# status it returns is not reliable then, hence the flag.
_cljsh_run_user_command() {
  setopt localoptions
  if (( ${+_cljsh_user_options} )); then
    local _cljsh_o
    for _cljsh_o in ${(k)_cljsh_user_options}; do
      [[ $_cljsh_o == localoptions ||
         $options[$_cljsh_o] == $_cljsh_user_options[$_cljsh_o] ]] ||
        options[$_cljsh_o]=$_cljsh_user_options[$_cljsh_o]
    done 2>/dev/null
  fi
  {
    eval "$1"
  } always {
    if (( TRY_BLOCK_INTERRUPT > 0 )); then
      TRY_BLOCK_INTERRUPT=0
      _cljsh_interrupted=1
      return 130
    fi
  }
}

# Carry out a shell request and send its R frame on $_cljsh_conn.
_cljsh_handle_request() {
  emulate -L zsh
  setopt localoptions no_multibyte
  local _cljsh_id=$1 _cljsh_rmode=$2 _cljsh_command=$3 _cljsh_out= _cljsh_tmp _cljsh_tfd
  local -i _cljsh_status _cljsh_interrupted=0
  # zsh's own SIGINT handling while the command runs, whatever trap the
  # caller set (a visit sets one); local traps put that back on return.
  trap - INT
  case $_cljsh_rmode in
    c)
      _cljsh_tmp=$_cljsh_runtime/$$.$sysparams[pid].out
      _cljsh_run_user_command "$_cljsh_command" >$_cljsh_tmp
      _cljsh_status=$?
      if exec {_cljsh_tfd}<$_cljsh_tmp; then
        local _cljsh_chunk
        while sysread -i $_cljsh_tfd _cljsh_chunk; do _cljsh_out+=$_cljsh_chunk; done
        exec {_cljsh_tfd}<&-
      fi
      rm -f -- $_cljsh_tmp
      ;;
    q)
      _cljsh_run_user_command "$_cljsh_command" >/dev/null 2>&1
      _cljsh_status=$?
      ;;
    *)
      _cljsh_run_user_command "$_cljsh_command"
      _cljsh_status=$?
      ;;
  esac
  (( _cljsh_interrupted )) && _cljsh_status=130
  _cljsh_send_frame $_cljsh_conn "R $_cljsh_id $_cljsh_status" "$_cljsh_out" 2>/dev/null
}

# The frame loop of one connection, in mode `eval` (output to fds 1 and 2, or
# to fd $_cljsh_out_fd instead of 1 when the caller sets it) or `visit` (output
# to the terminal). Returns the D status, or 2 after saying contact was lost.
#
# A visit also relays keys from the raw terminal ($_cljsh_tty, whose normal
# settings are $_cljsh_saved) as I frames and window size changes as W frames,
# and gives shell requests the normal terminal. It leaves the cursor at the
# start of a line.
_cljsh_converse() {
  emulate -L zsh
  setopt localoptions no_multibyte
  local _cljsh_conn=$1 _cljsh_cmode=$2 _cljsh_to _cljsh_midline=0 _cljsh_keys
  local -i _cljsh_failures=0
  local -F _cljsh_waited _cljsh_size_due=0 _cljsh_first_ctrl_c=0 _cljsh_kill_at=0
  # The size the V frame gave.
  local _cljsh_size="$LINES $COLUMNS" _cljsh_new_size
  local -a _cljsh_fields
  local -A _cljsh_ready
  while true; do
    if [[ $_cljsh_cmode == visit ]] && (( _cljsh_kill_at )); then
      # A kill is due, but what the process has already sent is read first,
      # for a moment, so one that has just answered the first Ctrl-C ends the
      # visit itself (with D); one that keeps writing is killed all the same.
      if (( EPOCHREALTIME - _cljsh_kill_at >= 0.25 )) ||
         ! zselect -t 0 -r $_cljsh_conn 2>/dev/null; then
        _cljsh_kill_server
        return 2
      fi
    elif [[ $_cljsh_cmode == visit ]]; then
      # zsh runs no WINCH trap (and does not update $COLUMNS) while a builtin
      # such as zselect waits, so the size is polled, twice a second at most.
      if (( EPOCHREALTIME >= _cljsh_size_due )); then
        _cljsh_size_due=$(( EPOCHREALTIME + 0.5 ))
        _cljsh_new_size=$(stty size <&$_cljsh_tty 2>/dev/null)
        if [[ $_cljsh_new_size == <1->' '<1-> && $_cljsh_new_size != $_cljsh_size ]]; then
          _cljsh_size=$_cljsh_new_size
          print -rn -u $_cljsh_conn -- "W $_cljsh_size"$'\n' 2>/dev/null
        fi
      fi
      # Status 1 is a timeout, or an error when it comes back at once. The
      # terminal at end of file, or errors over and over, would only spin:
      # give up then.
      _cljsh_waited=$EPOCHREALTIME
      if ! zselect -t 50 -A _cljsh_ready -r $_cljsh_tty $_cljsh_conn 2>/dev/null; then
        if (( EPOCHREALTIME - _cljsh_waited < 0.25 )); then
          (( ++_cljsh_failures < 100 )) && continue
          _cljsh_no_terminal
          return 2
        fi
        _cljsh_failures=0
        continue
      fi
      if (( ${+_cljsh_ready[$_cljsh_tty]} )); then
        if sysread -s 4096 -i $_cljsh_tty _cljsh_keys; then
          # One visit has one evaluation, and Ctrl-C while editing ends the
          # visit, so a Ctrl-C a second or more after the first means the
          # evaluation ignored the first: kill the process. A chunk of only
          # Ctrl-Cs (keys mashed while the relay was busy) is one Ctrl-C.
          if [[ -n $_cljsh_keys && -z ${_cljsh_keys//$'\x03'} ]]; then
            if (( _cljsh_first_ctrl_c == 0 )); then
              _cljsh_first_ctrl_c=$EPOCHREALTIME
            elif (( EPOCHREALTIME - _cljsh_first_ctrl_c >= 1.0 )); then
              _cljsh_kill_at=$EPOCHREALTIME
              continue
            fi
          fi
          if ! _cljsh_send_frame $_cljsh_conn I "$_cljsh_keys" 2>/dev/null; then
            _cljsh_lost_contact
            return 2
          fi
          _cljsh_failures=0
        elif (( $? == 5 || ++_cljsh_failures >= 100 )); then
          _cljsh_no_terminal
          return 2
        fi
      else
        _cljsh_failures=0
      fi
      (( ${+_cljsh_ready[$_cljsh_conn]} )) || continue
    fi
    if ! IFS=' ' read -r -u $_cljsh_conn -A _cljsh_fields; then
      _cljsh_lost_contact
      return 2
    fi
    case $_cljsh_fields[1] in
      O)
        if [[ $_cljsh_cmode == eval ]]; then
          [[ $_cljsh_fields[2] == 2 ]] && _cljsh_to=2 || _cljsh_to=${_cljsh_out_fd:-1}
        else
          _cljsh_to=$_cljsh_tty
        fi
        _cljsh_copy_bytes $_cljsh_conn $_cljsh_to $_cljsh_fields[3] || { _cljsh_lost_contact; return 2 }
        ;;
      X)
        _cljsh_read_bytes $_cljsh_conn $_cljsh_fields[4] || { _cljsh_lost_contact; return 2 }
        if [[ $_cljsh_cmode == visit ]]; then
          # The command gets the terminal as it was before the visit.
          stty $_cljsh_saved <&$_cljsh_tty 2>/dev/null
          {
            _cljsh_handle_request $_cljsh_fields[2] $_cljsh_fields[3] "$REPLY" <&$_cljsh_tty
          } always {
            stty raw -echo <&$_cljsh_tty 2>/dev/null
          }
        else
          _cljsh_handle_request $_cljsh_fields[2] $_cljsh_fields[3] "$REPLY"
        fi
        ;;
      D)
        [[ $_cljsh_cmode == visit ]] && (( _cljsh_midline )) && print -rn -u $_cljsh_tty -- $'\r\n'
        return $_cljsh_fields[2]
        ;;
      *)
        _cljsh_lost_contact
        return 2
        ;;
    esac
  done
}

# ---------------------------------------------------------------- the ( key

# ( on an empty top-level prompt starts a visit; anywhere else it is a (,
# inserted by whatever self-insert is (oh-my-zsh's url-quote-magic, say).
# The visit itself happens outside the line editor: this accepts the empty
# line and _cljsh_precmd does the rest before the next prompt is drawn. Not in
# a recursive edit (read-from-minibuffer), whose buffer starts empty too.
_cljsh_paren() {
  if [[ -z $BUFFER && -z $PREBUFFER && $CONTEXT == start ]] && (( ! ZLE_RECURSIVE )); then
    typeset -g _cljsh_pending=1
    # In case something has reset precmd_functions since the plugin was loaded.
    _cljsh_put_hook_first
    zle .accept-line
  else
    zle self-insert
  fi
}

# First in precmd_functions, so the hooks after it (a prompt theme's) see the
# directory and environment the visit left. Keeps $? for them and the prompt.
_cljsh_precmd() {
  local -i _cljsh_status=$?
  _cljsh_put_hook_first
  _cljsh_add_typed_history
  _cljsh_forget_typed
  if (( ${_cljsh_pending:-0} )); then
    _cljsh_pending=0
    _cljsh_visit
  fi
  return _cljsh_status
}

# Whatever the user's options (ksh_arrays, say).
_cljsh_put_hook_first() {
  emulate -L zsh
  [[ $precmd_functions[1] == _cljsh_precmd ]] ||
    precmd_functions=(_cljsh_precmd ${precmd_functions:#_cljsh_precmd})
}

# One line of Clojure on this terminal: relay keys and output in raw mode until
# the server says it is done, then put the terminal back as it was.
_cljsh_visit() {
  local -A _cljsh_user_options
  _cljsh_user_options=("${(@kv)options[@]}")
  emulate -L zsh
  setopt localoptions no_multibyte
  local _cljsh_tty _cljsh_saved _cljsh_conn _cljsh_early_keys= REPLY
  if ! { exec {_cljsh_tty}<>/dev/tty } 2>/dev/null; then
    _cljsh_no_terminal
    return 1
  fi
  # A handler, not ignore, which commands would inherit: Ctrl-C while a shell
  # request runs ends that command (see _cljsh_handle_request), never the visit.
  trap ':' INT
  {
    if ! _cljsh_saved=$(stty -g <&$_cljsh_tty 2>/dev/null); then
      _cljsh_no_terminal
      return 1
    fi
    # Raw before any wait for the process, so keys typed meanwhile are not
    # echoed; they go to the editor once it is there, and a Ctrl-C among them
    # ends the visit.
    stty raw -echo <&$_cljsh_tty 2>/dev/null
    _cljsh_ensure_server $_cljsh_tty || return 1
    if ! zsocket $_cljsh_sock 2>/dev/null; then
      _cljsh_lost_contact
      return 2
    fi
    _cljsh_conn=$REPLY
    _cljsh_context
    if ! _cljsh_send_frame $_cljsh_conn "V $LINES $COLUMNS" "$REPLY" 2>/dev/null ||
       { [[ -n $_cljsh_early_keys ]] &&
           ! _cljsh_send_frame $_cljsh_conn I "$_cljsh_early_keys" 2>/dev/null }; then
      _cljsh_lost_contact
      return 2
    fi
    _cljsh_converse $_cljsh_conn visit
  } always {
    [[ -n $_cljsh_conn ]] && exec {_cljsh_conn}>&-
    [[ -n $_cljsh_saved ]] && stty $_cljsh_saved <&$_cljsh_tty 2>/dev/null
    exec {_cljsh_tty}>&-
  }
}

# ---------------------------------------------------------------- cljsh-eval

# Evaluate the arguments, joined with spaces, as Clojure in this shell's
# process. Results go to stdout, errors to stderr; status 1 on an exception.
cljsh-eval() {
  _cljsh_evaluate E "${(j: :)@}"
}

# _cljsh_evaluate TYPE CODE: evaluate CODE in this shell's process with a frame
# of type TYPE, E (cljsh-eval) or A (_cljsh_arg), relaying its output. Status
# 0, 1 on an exception, 130 when interrupted, 2 without contact. For A only the
# arguments go to stdout; everything else goes to stderr.
_cljsh_evaluate() {
  local -A _cljsh_user_options
  _cljsh_user_options=("${(@kv)options[@]}")
  emulate -L zsh
  setopt localoptions no_multibyte
  local _cljsh_type=$1 _cljsh_code=$2 _cljsh_conn= _cljsh_out_fd=1 REPLY
  {
    _cljsh_ensure_server || return 2
    # Not before: a process started here would hold this copy of a command
    # substitution's pipe open, and the substitution would never end.
    [[ $_cljsh_type == A ]] && exec {_cljsh_out_fd}>&1
    if ! zsocket $_cljsh_sock 2>/dev/null; then
      _cljsh_lost_contact
      return 2
    fi
    _cljsh_conn=$REPLY
    _cljsh_context
    if ! _cljsh_send_frame $_cljsh_conn $_cljsh_type "$_cljsh_code"$'\0'"$REPLY" 2>/dev/null; then
      _cljsh_lost_contact
      return 2
    fi
    # Shell requests (sh) write to fd 1 too: for A that is stderr.
    if [[ $_cljsh_type == A ]]; then
      _cljsh_converse $_cljsh_conn eval >&2
    else
      _cljsh_converse $_cljsh_conn eval
    fi
  } always {
    [[ -n $_cljsh_conn ]] && exec {_cljsh_conn}>&-
    (( _cljsh_out_fd != 1 )) && exec {_cljsh_out_fd}>&-
  }
}

# ---------------------------------------------------------------- inline forms

# _cljsh_arg CODE: the value of CODE as arguments (`x`, text, NUL each) on
# stdout, then the marker `.`, for the command substitutions of a line
# rewritten by _cljsh_inline_rewrite. When CODE fails there is no marker, and
# the expansion of the command's arguments fails, so the command never runs
# (no signal involved, so no trap can change that). zsh then abandons the rest
# of the line when the interactive shell is the one expanding; a pipeline
# segment or a subshell only ends, so when it is the terminal's foreground
# job (its own process group, the terminal's, not the shell's) the interactive
# shell is sent SIGINT to abandon the line too, as Ctrl-C would. A background
# job only ends: an interrupt would throw away what the user is typing at the
# prompt. (Without job control nothing tells the two apart, so only the
# failed part ends.)
_cljsh_arg() {
  if _cljsh_evaluate A "$1"; then
    print -rn -- .
    return 0
  fi
  local -i _cljsh_status=$?
  emulate -L zsh
  if [[ $sysparams[ppid] != $$ ]]; then
    # pid, process group and terminal's foreground group of this process and
    # of the interactive shell. (Inside $(…), sysparams[pid] would be ps's own
    # subshell.)
    local _cljsh_me=$sysparams[pid]
    local -a _cljsh_ps
    _cljsh_ps=(${=$(ps -o pid= -o pgid= -o tpgid= -p $_cljsh_me -p $$ 2>/dev/null)})
    local -A _cljsh_pgid _cljsh_tpgid
    local -i _cljsh_k
    for (( _cljsh_k = 1; _cljsh_k + 2 <= $#_cljsh_ps; _cljsh_k += 3 )); do
      _cljsh_pgid[$_cljsh_ps[_cljsh_k]]=$_cljsh_ps[_cljsh_k+1]
      _cljsh_tpgid[$_cljsh_ps[_cljsh_k]]=$_cljsh_ps[_cljsh_k+2]
    done
    local _cljsh_mine=${_cljsh_pgid[$_cljsh_me]-}
    if [[ $_cljsh_mine == <1-> && $_cljsh_mine == ${_cljsh_tpgid[$_cljsh_me]-} &&
          $_cljsh_mine != ${_cljsh_pgid[$$]-} ]]; then
      kill -INT $$ 2>/dev/null
    fi
  fi
  return _cljsh_status
}

# The lines typed for the command being entered (one per accepted line of an
# unfinished command), and whether any of them was rewritten.
typeset -ga _cljsh_typed
typeset -gi _cljsh_rewritten

_cljsh_forget_typed() {
  _cljsh_typed=()
  _cljsh_rewritten=0
}

# zle-line-finish: when the accepted line has inline forms, zsh runs the
# rewritten line while the screen keeps the typed one. Records what was typed
# for _cljsh_addhistory. Not for vared, select and the like. Runs with the
# user's options, which the scanner reads; leaves the user's variables ($REPLY
# included) as they were.
# The screen is left alone only if nothing redraws the line after the swap:
# zle -R first draws what an earlier hook left pending (a reset-prompt, such as
# a transient prompt's), zle -I then ends drawing for this line, and
# _cljsh_put_line_finish_last keeps this the last line-finish hook.
_cljsh_line_finish() {
  [[ $CONTEXT == start || $CONTEXT == cont ]] || return 0
  local REPLY _cljsh_prefix=
  if [[ $CONTEXT == start ]]; then
    # An empty line (the ( key's) is nothing to look at.
    [[ -n $BUFFER ]] || return 0
    _cljsh_forget_typed
  fi
  # The lines typed so far for this command, never the rewritten ones zsh holds.
  if (( ${#_cljsh_typed[@]} )); then _cljsh_prefix=${(F)_cljsh_typed[@]}$'\n'; fi
  _cljsh_typed+=("$BUFFER")
  if [[ ${CLJSH_INLINE-} != 0 && $BUFFER == *[$' \t\n']\(* ]] &&
     _cljsh_inline_rewrite "$_cljsh_prefix" "$BUFFER"; then
    _cljsh_rewritten=1
    zle -R
    zle -I
    BUFFER=$REPLY
  fi
  return 0
}

# zle-line-init, and at load: makes _cljsh_line_finish the last zle-line-finish
# hook again if one was added after it (powerlevel10k adds its own at the
# first prompt, after a plugin line in .zshrc). The other hooks keep their
# numbers and order; only cljsh's entry gets the highest number. Nothing is
# done if cljsh's hook was removed. Always status 0: a failing hook would stop
# the line-init hooks after it.
_cljsh_put_line_finish_last() {
  emulate -L zsh
  local -a _cljsh_hooks _cljsh_others
  zstyle -a zle-line-finish widgets _cljsh_hooks || return 0
  [[ ${${(@on)_cljsh_hooks}[-1]} == <->:_cljsh_line_finish ]] && return 0
  _cljsh_others=(${_cljsh_hooks:#<->:_cljsh_line_finish})
  (( $#_cljsh_others < $#_cljsh_hooks )) || return 0
  local -i _cljsh_last=${${(@On)${(@M)_cljsh_others#<->:}%:}[1]:-0}
  zstyle zle-line-finish widgets $_cljsh_others $(( _cljsh_last + 1 )):_cljsh_line_finish
  return 0
}

# zshaddhistory: a command with a rewritten line goes into history as typed.
# The rewritten line is kept out (status 1), but zsh keeps it as the newest
# entry until the next history entry is made, so the typed text is added by
# _cljsh_precmd, after the command: that also drops the rewritten line.
# The entry must be added even when it repeats the one before: print -s also
# drops the rewritten line, which would otherwise be the newest entry, on the
# up arrow. print -s applies hist_ignore_all_dups but not hist_ignore_dups,
# and zsh 5.9 offers no way to remove the earlier copy.
_cljsh_addhistory() {
  local -i _cljsh_ignore_space=0 _cljsh_was_rewritten=$_cljsh_rewritten
  [[ -o hist_ignore_space ]] && _cljsh_ignore_space=1
  emulate -L zsh
  local _cljsh_text=${(F)_cljsh_typed}
  _cljsh_forget_typed
  (( _cljsh_was_rewritten )) || return 0
  if [[ $_cljsh_text != ' '* ]] || (( ! _cljsh_ignore_space )); then
    typeset -g _cljsh_history_due=$_cljsh_text
  fi
  return 1
}

# Add the typed text _cljsh_addhistory left, if any, to history.
_cljsh_add_typed_history() {
  (( ${+_cljsh_history_due} )) || return 0
  print -sr -- "$_cljsh_history_due"
  unset _cljsh_history_due
}

add-zsh-hook zshexit _cljsh_zshexit
add-zsh-hook zshaddhistory _cljsh_addhistory
autoload -Uz add-zle-hook-widget
add-zle-hook-widget line-finish _cljsh_line_finish
add-zle-hook-widget line-init _cljsh_put_line_finish_last
_cljsh_put_line_finish_last
_cljsh_put_hook_first
zle -N cljsh-paren _cljsh_paren
bindkey -M emacs '(' cljsh-paren
bindkey -M viins '(' cljsh-paren
# During Ctrl-R, ( is part of what is searched for.
bindkey -M isearch '(' self-insert
if (( ! ${+_cljsh_loaded} )); then
  # First load in this shell. A pid file for this shell's pid is a former
  # shell's: one this process ran before `exec zsh` (omz reload), whose server
  # is then adopted with its definitions, or one long gone.
  typeset -g _cljsh_loaded=1
  _cljsh_paths
  if [[ -r $_cljsh_pidfile ]]; then
    read -r _cljsh_pid <$_cljsh_pidfile
    if ! _cljsh_is_own_server $_cljsh_pid; then
      _cljsh_pid=
      rm -f -- $_cljsh_pidfile
    fi
  fi
fi
if [[ $CLJSH_PREWARM == 1 ]] && ! _cljsh_alive; then
  _cljsh_launch
fi
