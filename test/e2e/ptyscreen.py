"""Drive a real zsh in a pseudo-terminal and render what a screen would show.

Screen is a small terminal model (text, CR/LF/BS, cursor moves, erase line and
display, scrolling) taken from spike/screen_test.py, including holding back an
escape sequence that a read cut in two. ZshSession runs zsh in a pty with the
plugin sourced and cljsh's files isolated in a temp dir. Standard library only.
"""
import codecs
import fcntl
import os
import pty
import re
import select
import shutil
import signal
import struct
import subprocess
import tempfile
import termios
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
PLUGIN = os.path.join(ROOT, "cljsh.plugin.zsh")
EXTRA_PATH = ["/opt/homebrew/bin", "/opt/homebrew/opt/openjdk/bin"]

# Temp dirs of every session made in this process; a server started by a
# session has its socket path, and so this dir, on its command line.
SESSION_DIRS = []


class Screen:
    """Just enough of a terminal: text, CR/LF/BS, cursor moves, erase line/display, scrolling."""

    def __init__(self, rows=30, cols=100):
        self.rows, self.cols = rows, cols
        self.g = [[" "] * cols for _ in range(rows)]
        self.r = self.c = 0
        self.pending = ""

    def resize(self, rows, cols):
        g = [[" "] * cols for _ in range(rows)]
        for rr in range(min(rows, self.rows)):
            for cc in range(min(cols, self.cols)):
                g[rr][cc] = self.g[rr][cc]
        self.g, self.rows, self.cols = g, rows, cols
        self.r, self.c = min(self.r, rows - 1), min(self.c, cols)

    def _scroll(self):
        self.g.pop(0)
        self.g.append([" "] * self.cols)

    def feed(self, text):
        text = self.pending + text
        self.pending = ""
        # hold back an escape sequence that was cut off by the read boundary
        m = re.search(r"\x1b(\[[0-9;?]*|\][^\x07\x1b]*)?$", text)
        if m:
            self.pending = text[m.start():]
            text = text[:m.start()]
        i, n = 0, len(text)
        while i < n:
            ch = text[i]
            if ch == "\x1b":
                m = re.match(r"\x1b\[([0-9;?]*)([A-Za-z@])", text[i:])
                if m:
                    self._csi(m.group(1), m.group(2))
                    i += m.end()
                    continue
                m = re.match(r"\x1b\][^\x07\x1b]*(\x07|\x1b\\)", text[i:])
                if m:
                    i += m.end()
                    continue
                i += 2
                continue
            if ch == "\r":
                self.c = 0
            elif ch == "\n":
                if self.r == self.rows - 1:
                    self._scroll()
                else:
                    self.r += 1
            elif ch == "\b":
                self.c = max(0, self.c - 1)
            elif ch == "\t":
                self.c = min(self.cols - 1, (self.c // 8 + 1) * 8)
            elif ch >= " ":
                if self.c >= self.cols:
                    self.c = 0
                    if self.r == self.rows - 1:
                        self._scroll()
                    else:
                        self.r += 1
                self.g[self.r][self.c] = ch
                self.c += 1
            i += 1

    def _csi(self, p, cmd):
        rows, cols = self.rows, self.cols
        if p.startswith("?"):
            return
        nums = [int(x) if x else 0 for x in p.split(";")] if p else [0]
        n = nums[0] or 1
        if cmd == "A":
            self.r = max(0, self.r - n)
        elif cmd == "B":
            self.r = min(rows - 1, self.r + n)
        elif cmd == "C":
            self.c = min(cols - 1, self.c + n)
        elif cmd == "D":
            self.c = max(0, self.c - n)
        elif cmd == "G":
            self.c = min(cols - 1, n - 1)
        elif cmd == "H":
            self.r = min(rows - 1, (nums[0] or 1) - 1)
            self.c = min(cols - 1, (nums[1] if len(nums) > 1 and nums[1] else 1) - 1)
        elif cmd == "K":
            k = nums[0]
            if k == 0:
                self.g[self.r][self.c:] = [" "] * (cols - self.c)
            elif k == 1:
                self.g[self.r][: self.c + 1] = [" "] * (self.c + 1)
            else:
                self.g[self.r] = [" "] * cols
        elif cmd == "J":
            k = nums[0]
            if k == 0:
                self.g[self.r][self.c:] = [" "] * (cols - self.c)
                for rr in range(self.r + 1, rows):
                    self.g[rr] = [" "] * cols
            elif k == 2:
                self.g = [[" "] * cols for _ in range(rows)]

    def lines(self):
        return ["".join(row).rstrip() for row in self.g]

    def text(self):
        return "\n".join(self.lines())


def zsh_quote(s):
    """s as one single-quoted zsh word."""
    return "'" + s.replace("'", "'\\''") + "'"


def wait_until(pred, timeout):
    """Poll pred until it returns something truthy (returned); raise after timeout seconds."""
    end = time.monotonic() + timeout
    while True:
        v = pred()
        if v:
            return v
        if time.monotonic() > end:
            raise AssertionError(f"condition not met within {timeout}s")
        time.sleep(0.05)


def alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def server_pids(marker):
    """Pids of cljsh.server processes whose command line contains marker."""
    out = subprocess.run(["pgrep", "-f", "cljsh.server"], capture_output=True, text=True).stdout
    pids = []
    for p in out.split():
        cmd = subprocess.run(["ps", "-o", "command=", "-p", p], capture_output=True, text=True).stdout
        if marker in cmd:
            pids.append(int(p))
    return pids


def leftover_servers(timeout=10):
    """Kill any cljsh.server started by a session of this process that is still alive
    after timeout seconds, and return their pids (empty when none was left)."""
    def left():
        return [p for d in SESSION_DIRS for p in server_pids(d)]
    try:
        wait_until(lambda: not left(), timeout)
        return []
    except AssertionError:
        pids = left()
        for p in pids:
            try:
                os.kill(p, signal.SIGKILL)
            except ProcessLookupError:
                pass
        return pids


class ZshSession:
    """zsh in a pty with the plugin sourced.

    mode "bare1": zsh -f -i with PS1='ZSH> '; "bare2": PS1=$'TOPLINE\\nZSH> ';
    "real": zsh -i with the user's own configuration (a powerlevel10k prompt
    whose second line starts with "❯", maybe with a right prompt after it). Its
    startup files are read through a ZDOTDIR in the temp dir whose .zshenv and
    .zshrc source the user's own and then point HISTFILE into the temp dir, so
    the user's history is left alone; user_histfile() is the HISTFILE the
    user's configuration chose. XDG_STATE_HOME,
    XDG_RUNTIME_DIR, TMPDIR and CLJSH_RC (which does not exist) point into a
    temp dir; env adds or overrides variables.

    load says when the plugin under test is sourced: "prompt", typed at the
    first prompt; or, in real mode only, "zshrc", at the end of the temporary
    .zshrc, after the user's own (as a plugin line in ~/.zshrc would), before
    the first prompt. Either way it is sourced after any cljsh plugin the
    user's configuration loads itself."""

    def __init__(self, mode="bare1", env=None, rows=30, cols=100, load="prompt"):
        if load not in ("prompt", "zshrc") or (load == "zshrc" and mode != "real"):
            raise ValueError(f"load={load!r} with mode={mode!r}")
        self.mode = mode
        self.dir = os.path.realpath(tempfile.mkdtemp(prefix="cz"))
        SESSION_DIRS.append(self.dir)
        child_env = dict(os.environ)
        path = child_env.get("PATH", "/usr/bin:/bin")
        child_env["PATH"] = ":".join(EXTRA_PATH + [path])
        child_env["TERM"] = "xterm-256color"
        if not (child_env.get("LC_ALL") or child_env.get("LC_CTYPE") or child_env.get("LANG")):
            child_env["LANG"] = "en_US.UTF-8"
        child_env["XDG_RUNTIME_DIR"] = self.dir
        child_env["XDG_STATE_HOME"] = os.path.join(self.dir, "state")
        child_env["TMPDIR"] = self.dir
        child_env["CLJSH_RC"] = os.path.join(self.dir, "no-cljshrc")
        if mode == "real":
            zdot = os.path.join(self.dir, "zdot")
            os.mkdir(zdot)
            # The user's startup files are read from where zsh would look for
            # them: their own ZDOTDIR if they had one (or their .zshenv sets
            # one), else $HOME.
            user_zdot = child_env.get("ZDOTDIR")
            with open(os.path.join(zdot, ".zshenv"), "w") as f:
                f.write((f"ZDOTDIR={zsh_quote(user_zdot)}\n" if user_zdot else "unset ZDOTDIR\n")
                        + '[[ -r ${ZDOTDIR:-$HOME}/.zshenv ]] && source ${ZDOTDIR:-$HOME}/.zshenv\n'
                        + 'typeset -g _cljsh_e2e_zdotdir=${ZDOTDIR:-$HOME}\n'
                        + f"ZDOTDIR={zsh_quote(zdot)}\n")
            with open(os.path.join(zdot, ".zshrc"), "w") as f:
                f.write('[[ -r $_cljsh_e2e_zdotdir/.zshrc ]] && source $_cljsh_e2e_zdotdir/.zshrc\n'
                        f"print -rl -- \"$HISTFILE\" $_cljsh_e2e_zdotdir >{zsh_quote(self._user_histfile_record())}\n"
                        f"HISTFILE={zsh_quote(os.path.join(zdot, '.zsh_history'))}\n"
                        "SAVEHIST=1000\n"
                        + (f"source {zsh_quote(PLUGIN)}\n" if load == "zshrc" else ""))
            child_env["ZDOTDIR"] = zdot
        for k in ("CLJSH_PREWARM", "CLJSH_JVM_OPTS", "CLJSH_START_TIMEOUT"):
            child_env.pop(k, None)
        child_env.update(env or {})
        runtime = (child_env.get("XDG_RUNTIME_DIR") or child_env.get("TMPDIR") or "/tmp").rstrip("/")
        sock = f"{runtime}/cljsh-{os.getuid()}/{'9' * 7}.sock"     # the longest pid
        if len(sock.encode()) >= 104:
            shutil.rmtree(self.dir, ignore_errors=True)
            raise AssertionError(f"socket path {sock!r} would be {len(sock.encode())} bytes; "
                                 "Unix socket paths must be under 104 bytes, so use a shorter temp dir")
        self.screen = Screen(rows, cols)
        # A UTF-8 character can be split across two reads.
        self._decoder = codecs.getincrementaldecoder("utf-8")("replace")
        self.prompt = "❯" if mode == "real" else "ZSH>"
        self._sent = False
        self._seen_since_send = False
        self._closed = False
        pid, fd = pty.fork()
        if pid == 0:
            try:
                if mode == "real":
                    os.chdir(os.path.expanduser("~"))
                    os.execve("/bin/zsh", ["zsh", "-i"], child_env)
                os.execve("/bin/zsh", ["zsh", "-f", "-i"], child_env)
            finally:
                os._exit(127)
        self.pid, self.fd = pid, fd
        fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
        try:
            if mode == "bare1":
                self.send("PS1='ZSH> '\r")
            elif mode == "bare2":
                self.send("PS1=$'TOPLINE\\nZSH> '\r")
            # The quotes keep the typed line from matching the marker it prints.
            source = f"source {PLUGIN}; " if load == "prompt" else ""
            self.send(f"{source}print -r -- __cljsh_sess''ion_ready__\r")
            self.wait_for_match(r"(?m)^__cljsh_session_ready__$", timeout=30)
            self.wait_for_prompt()
        except BaseException:
            self.close()
            raise

    def _user_histfile_record(self):
        return os.path.join(self.dir, "user_histfile")

    def user_histfile(self):
        """Real mode: the HISTFILE the user's own shell would use. That is what
        their configuration set, or else /etc/zshrc's default, which is in the
        user's ZDOTDIR or $HOME (here it named the temp ZDOTDIR's file)."""
        with open(self._user_histfile_record()) as f:
            histfile, user_zdot = f.read().split("\n")[:2]
        if histfile == os.path.join(self.dir, "zdot", ".zsh_history"):
            return os.path.join(user_zdot, ".zsh_history")
        return histfile

    # ------------------------------------------------------------ pty I/O

    def _pump(self, secs):
        """Read what the pty has for up to secs seconds and feed the screen."""
        end = time.monotonic() + secs
        while True:
            left = max(0.0, end - time.monotonic())
            r, _, _ = select.select([self.fd], [], [], left)
            if not r:
                return None
            try:
                d = os.read(self.fd, 65536)
            except OSError:
                return None
            if not d:
                return None
            self._seen_since_send = True
            self.screen.feed(self._decoder.decode(d))
            if time.monotonic() >= end:
                return None

    def pump(self, secs):
        """Read and render what zsh writes for secs seconds, as a terminal keeps
        doing while nobody types."""
        self._pump(secs)

    def send(self, text):
        os.write(self.fd, text.encode())
        self._sent = True
        self._seen_since_send = False

    def text(self):
        self._pump(0)
        return self.screen.text()

    def _dump(self):
        return "----- screen -----\n" + "\n".join(
            ln for ln in self.screen.lines() if ln.strip()) + "\n------------------"

    def _wait(self, pred, what, timeout):
        end = time.monotonic() + timeout
        while True:
            v = pred()
            if v:
                return v
            if time.monotonic() > end:
                raise AssertionError(f"timed out after {timeout}s waiting for {what}\n{self._dump()}")
            self._pump(0.05)

    def wait_for(self, substring, timeout=15):
        return self._wait(lambda: substring in self.screen.text(), repr(substring), timeout)

    def wait_for_match(self, regex, timeout=15):
        return self._wait(lambda: re.search(regex, self.screen.text()), f"/{regex}/", timeout)

    def _at_prompt(self):
        lines = [ln for ln in self.screen.lines() if ln.strip()]
        if not lines:
            return False
        if self.mode != "real":
            return lines[-1].rstrip().endswith(self.prompt)
        # "❯", alone or followed by the right prompt (two or more spaces, then
        # text), on the cursor's line with the cursor just after "❯ ": nothing
        # has been typed. A typed command is "❯ cmd", one space then text.
        row = self.screen.lines()[self.screen.r]
        return (row == lines[-1] and re.fullmatch(r"❯( {2,}\S.*)?", row) is not None
                and self.screen.c == 2)

    def wait_for_prompt(self, timeout=15):
        """Wait until output has arrived since the last send and the last non-blank
        line ends with the prompt, with nothing typed after it."""
        return self._wait(lambda: (self._seen_since_send or not self._sent) and self._at_prompt(),
                          "the prompt", timeout)

    def wait_for_editor(self, timeout=15):
        """Wait until output has arrived since the last send and the last non-blank
        line is a new Clojure editor line ending in "=> (" (an older editor line
        higher up the screen does not count)."""
        def ready():
            lines = [ln for ln in self.screen.lines() if ln.strip()]
            return self._seen_since_send and bool(lines) and lines[-1].endswith("=> (")
        return self._wait(ready, "a new editor line", timeout)

    def lines_between(self, a, b):
        """Rendered lines strictly between the last line containing a and the next one containing b."""
        lines = self.screen.lines()
        starts = [i for i, ln in enumerate(lines) if a in ln]
        if not starts:
            raise AssertionError(f"no line contains {a!r}\n{self._dump()}")
        start = starts[-1]
        for j in range(start + 1, len(lines)):
            if b in lines[j]:
                return "\n".join(lines[start + 1:j])
        raise AssertionError(f"no line after {a!r} contains {b!r}\n{self._dump()}")

    def clear(self):
        """Clear the screen and wait for the prompt, so text() shows only what follows."""
        self.send("clear\r")
        # The typed "clear" is on screen until the screen has been cleared.
        self._wait(lambda: self._seen_since_send and self._at_prompt()
                   and not any("clear" in ln for ln in self.screen.lines()),
                   "a cleared screen", 15)

    def resize(self, rows, cols):
        self._pump(0)
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
        self.screen.resize(rows, cols)
        try:
            os.kill(self.pid, signal.SIGWINCH)
        except ProcessLookupError:
            pass

    def close(self, remove_dir=True):
        """Let zsh exit normally (so its zshexit hook runs), then reap it, killing it
        if it does not go. With remove_dir=False the temp dir is left for the caller
        to inspect and remove."""
        if self._closed:
            return
        self._closed = True
        try:
            os.write(self.fd, b"exit\r")
        except OSError:
            pass
        end = time.monotonic() + 10
        status = None
        while status is None and time.monotonic() < end:
            self._pump(0.05)
            p, st = os.waitpid(self.pid, os.WNOHANG)
            if p:
                status = st
        if status is None:
            for sig in (signal.SIGHUP, signal.SIGKILL):
                try:
                    os.kill(self.pid, sig)
                except ProcessLookupError:
                    break
                try:
                    wait_until(lambda: os.waitpid(self.pid, os.WNOHANG)[0], 3)
                    break
                except (AssertionError, ChildProcessError):
                    continue
        try:
            os.close(self.fd)
        except OSError:
            pass
        if remove_dir:
            shutil.rmtree(self.dir, ignore_errors=True)


def form(z, text, expect, timeout=15):
    """Type ( at the prompt, wait for the editor, type text and Enter, wait for expect."""
    z.send("(")
    z.wait_for_editor(timeout=timeout)
    z.send(text + "\r")
    return z.wait_for(expect, timeout=timeout)


def form_slow(z, text, expect):
    """form, with 40-second waits for when the process may be (re)starting."""
    return form(z, text, expect, timeout=40)
