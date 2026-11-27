"""Type at zsh in a pseudo-terminal and render what a real screen would show, honouring
cursor moves and clears. Fails unless every expected result is visible at the end.
usage: screen_test.py bare1|bare2|real [spike-file] [--show]"""
import os, pty, re, select, sys, time, fcntl, termios, struct

ROWS, COLS = 30, 100
args = [a for a in sys.argv[1:] if not a.startswith("--")]
mode = args[0]
spike = args[1] if len(args) > 1 else "/Users/jonathanhuston/Claude/developer/cljsh/spike/cljsh-spike.zsh"
SHOW = "--show" in sys.argv


class Screen:
    """Just enough of a terminal: text, CR/LF/BS, cursor moves, erase line/display, scrolling."""

    def __init__(self):
        self.g = [[" "] * COLS for _ in range(ROWS)]
        self.r = self.c = 0
        self.pending = ""

    def _scroll(self):
        self.g.pop(0)
        self.g.append([" "] * COLS)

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
                if self.r == ROWS - 1:
                    self._scroll()
                else:
                    self.r += 1
            elif ch == "\b":
                self.c = max(0, self.c - 1)
            elif ch >= " ":
                if self.c >= COLS:
                    self.c = 0
                    if self.r == ROWS - 1:
                        self._scroll()
                    else:
                        self.r += 1
                self.g[self.r][self.c] = ch
                self.c += 1
            i += 1

    def _csi(self, p, cmd):
        if p.startswith("?"):
            return
        nums = [int(x) if x else 0 for x in p.split(";")] if p else [0]
        n = nums[0] or 1
        if cmd == "A":
            self.r = max(0, self.r - n)
        elif cmd == "B":
            self.r = min(ROWS - 1, self.r + n)
        elif cmd == "C":
            self.c = min(COLS - 1, self.c + n)
        elif cmd == "D":
            self.c = max(0, self.c - n)
        elif cmd == "G":
            self.c = min(COLS - 1, n - 1)
        elif cmd == "H":
            self.r = min(ROWS - 1, (nums[0] or 1) - 1)
            self.c = min(COLS - 1, (nums[1] if len(nums) > 1 and nums[1] else 1) - 1)
        elif cmd == "K":
            k = nums[0]
            if k == 0:
                self.g[self.r][self.c:] = [" "] * (COLS - self.c)
            elif k == 1:
                self.g[self.r][: self.c + 1] = [" "] * (self.c + 1)
            else:
                self.g[self.r] = [" "] * COLS
        elif cmd == "J":
            k = nums[0]
            if k == 0:
                self.g[self.r][self.c:] = [" "] * (COLS - self.c)
                for rr in range(self.r + 1, ROWS):
                    self.g[rr] = [" "] * COLS
            elif k == 2:
                self.g = [[" "] * COLS for _ in range(ROWS)]

    def lines(self):
        return ["".join(row).rstrip() for row in self.g]


pid, fd = pty.fork()
if pid == 0:
    os.environ["TERM"] = "xterm-256color"
    if mode == "real":
        os.chdir(os.path.expanduser("~"))
        os.execv("/bin/zsh", ["zsh", "-i"])
    os.execv("/bin/zsh", ["zsh", "-f", "-i"])

fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))
scr = Screen()


def drain(secs):
    end = time.time() + secs
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.05)
        if r:
            try:
                d = os.read(fd, 65536)
            except OSError:
                return
            if not d:
                return
            scr.feed(d.decode("utf-8", "replace"))


def send(s, wait=0.6):
    os.write(fd, s.encode())
    drain(wait)


drain(4.0 if mode == "real" else 1.0)
if mode == "bare1":
    send("PS1='ZSH> '\r")
elif mode == "bare2":
    send("PS1=$'TOPLINE\\nZSH> '\r")
send(f"source {spike}\r", 2.0 if mode == "real" else 1.0)
send("(", 1.2); send("* 1000 1001)", 0.8); send("\r", 2.0)              # one-line result
send("(", 1.2); send("println \"said-hello\")", 0.8); send("\r", 2.0)    # printed output + nil
send("(", 1.2); send("/ 1 0)", 0.8); send("\r", 2.0)                     # error
send("(", 1.2); send("\x03", 1.5)                                        # ctrl-c
send("echo zsh-still-works\r", 1.5)
send("(", 1.2); send("str \"last-\" \"result\")", 0.8); send("\r", 2.0)
final = scr.lines()
send("exit\r", 0.5)

text = "\n".join(final)
expected = ["1001000", "said-hello", "nil", "Divide by zero", "zsh-still-works", '"last-result"']
missing = [e for e in expected if not any(e in ln for ln in final)]
if SHOW or missing:
    print("----- screen -----")
    print("\n".join(ln for ln in final if ln.strip()))
    print("------------------")
print(f"[{mode}] " + ("FAIL, not visible on screen: " + ", ".join(missing) if missing else "PASS, all results visible"))
sys.exit(1 if missing else 0)
