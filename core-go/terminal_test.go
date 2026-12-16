package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

type terminalHarness struct {
	pid    int
	in     *io.PipeWriter
	events <-chan map[string]any
	done   <-chan error
	text   string
}

func testTerminal(t *testing.T, argv ...string) *terminalHarness {
	t.Helper()
	ir, iw := io.Pipe()
	or, ow := io.Pipe()
	events := make(chan map[string]any, 128)
	done := make(chan error, 1)
	ctx, cancel := context.WithCancel(context.Background())
	go func() { done <- terminalRun(ctx, 24, 80, argv, ir, ow); ow.Close() }()
	go func() {
		defer close(events)
		defer or.Close()
		d := json.NewDecoder(or)
		for {
			var e map[string]any
			if err := d.Decode(&e); err != nil {
				return
			}
			events <- e
		}
	}()
	h := &terminalHarness{in: iw, events: events, done: done}
	t.Cleanup(func() {
		cancel()
		iw.Close()
		select {
		case <-done:
		case <-time.After(4 * time.Second):
			t.Error("PTY cleanup timeout")
		}
	})
	e := h.next(t)
	if e["type"] != "ready" || e["stage"] != "terminal" {
		t.Fatalf("not a real PTY ready: %v", e)
	}
	h.pid = int(e["pid"].(float64))
	return h
}
func (h *terminalHarness) next(t *testing.T) map[string]any {
	t.Helper()
	select {
	case e, ok := <-h.events:
		if !ok {
			t.Fatal("PTY events ended unexpectedly")
		}
		return e
	case <-time.After(5 * time.Second):
		t.Fatalf("real PTY event timeout; terminal transcript=%q", h.text)
	}
	return nil
}
func (h *terminalHarness) send(t *testing.T, f terminalFrame) {
	t.Helper()
	if e := json.NewEncoder(h.in).Encode(f); e != nil {
		t.Fatal(e)
	}
}
func (h *terminalHarness) input(t *testing.T, s string) {
	h.send(t, terminalFrame{Type: "input", DataBase64: base64.StdEncoding.EncodeToString([]byte(s))})
}
func (h *terminalHarness) until(t *testing.T, want string) {
	h.untilSince(t, want, 0)
}
func (h *terminalHarness) untilSince(t *testing.T, want string, since int) {
	t.Helper()
	for !strings.Contains(h.text[since:], want) {
		e := h.next(t)
		if e["type"] != "output" {
			t.Fatalf("expected %q, got %v (output %q)", want, e, h.text)
		}
		b, err := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
		if err != nil {
			t.Fatal(err)
		}
		h.text += string(b)
	}
}
func terminalTestShell(t *testing.T) string {
	t.Helper()
	if s := os.Getenv("PROOTDESK_TEST_SHELL"); s != "" {
		return s
	}
	for _, p := range []string{"/system/bin/sh", "/bin/sh"} {
		if _, e := os.Stat(p); e == nil {
			return p
		}
	}
	t.Fatal("no native test shell")
	return ""
}
func TestTerminalRealTTYInteraction(t *testing.T) {
	h := testTerminal(t, terminalTestShell(t), "-i")
	h.input(t, "[ -t 0 ] && [ -t 1 ] && [ -t 2 ] && printf 'TTY_%s\\n' YES\n")
	h.until(t, "TTY_YES")
	h.input(t, "printf 'CONT_%s\\n' ONE\n")
	h.until(t, "CONT_ONE")
	h.input(t, "printf 'CONT_%s\\n' TWO\n")
	h.until(t, "CONT_TWO")
	h.input(t, "stty size\n")
	h.until(t, "24 80")
	h.send(t, terminalFrame{Type: "resize", Rows: 37, Cols: 111})
	h.input(t, "stty size\n")
	h.until(t, "37 111")
	// Explicit PS1 and foreground-child handshake avoid relying on platform
	// scheduling or the shell's default/ANSI prompt. Splitting literals ensures
	// echoed input cannot masquerade as a successful output marker.
	h.input(t, "PS1='PTY_''READY> '\n")
	h.until(t, "PTY_READY> ")
	start := len(h.text)
	sh := terminalTestShell(t)
	if strings.ContainsAny(sh, "'\n\r") {
		t.Fatal("unsafe test shell path")
	}
	h.input(t, "'"+sh+"' -c \"printf 'CTRL_%s\\\\n' RUNNING; exec sleep 20\" && printf 'CTRL_%s\\n' FAILED\n")
	h.untilSince(t, "CTRL_RUNNING", start)
	start = len(h.text)
	h.input(t, "\x03")
	// mksh/readline can discard input queued during SIGINT recovery. Wait for
	// the shell's next prompt before submitting the subsequent command.
	h.untilSince(t, "PTY_READY> ", start)
	h.input(t, "printf 'CTRL_%s\\n' SURVIVED\n")
	h.until(t, "CTRL_SURVIVED")
	if strings.Contains(h.text, "CTRL_FAILED") {
		t.Fatal("Ctrl-C failed to interrupt foreground process")
	}
	// Android's mksh does not act on the tty EOF character in its line editor
	// (^D is echoed literally and the shell stays alive), so leave the shell the
	// way a user would; the exit frame and status assertions below are unchanged.
	h.input(t, "exit\n")
	for {
		e := h.next(t)
		if e["type"] == "error" {
			t.Fatal(e)
		}
		if e["type"] == "exit" {
			if e["exitCode"] != float64(0) {
				t.Fatal(e)
			}
			break
		}
	}
}
func TestTerminalRealTTYChildOutput(t *testing.T) {
	h := testTerminal(t, terminalTestShell(t), "-c", "printf 'RAW_%s\\n' OUTPUT; exit 7")
	h.until(t, "RAW_OUTPUT")
	for {
		e := h.next(t)
		if e["type"] == "exit" {
			if e["exitCode"] != float64(7) {
				t.Fatal(e)
			}
			break
		}
	}
}
func TestTerminalEOFAndCloseCleanup(t *testing.T) {
	for _, closeFrame := range []bool{false, true} {
		t.Run(fmt.Sprint(closeFrame), func(t *testing.T) {
			h := testTerminal(t, terminalTestShell(t), "-c", "sleep 30")
			start := time.Now()
			if closeFrame {
				h.send(t, terminalFrame{Type: "close"})
			} else {
				h.in.Close()
			}
			for {
				e := h.next(t)
				if e["type"] == "exit" {
					break
				}
			}
			if time.Since(start) > 3*time.Second {
				t.Fatal("unbounded child shutdown")
			}
		})
	}
}
func TestTerminalSlaveEOFCleanup(t *testing.T) {
	for _, tc := range []struct {
		name, script string
		code         int
	}{
		{"live", "exec 0</dev/null 1>/dev/null 2>/dev/null; exec sleep 30", 128 + int(syscall.SIGHUP)},
		{"ignores_termination", "trap '' HUP TERM; exec 0</dev/null 1>/dev/null 2>/dev/null; exec sleep 30", 128 + int(syscall.SIGKILL)},
		{"natural_exit", "exec 0</dev/null 1>/dev/null 2>/dev/null; sleep .05; exit 7", 7},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := testTerminal(t, terminalTestShell(t), "-c", tc.script)
			started := time.Now()
			timeout := time.NewTimer(2 * time.Second)
			defer timeout.Stop()
			for {
				select {
				case e, ok := <-h.events:
					if !ok {
						t.Fatal("PTY events ended before exit")
					}
					if e["type"] == "error" {
						t.Fatalf("PTY EOF reported an error: %v", e)
					}
					if e["type"] != "exit" {
						continue
					}
					if e["exitCode"] != float64(tc.code) {
						t.Fatalf("exit=%v want=%d", e["exitCode"], tc.code)
					}
					if err := syscall.Kill(h.pid, 0); err != syscall.ESRCH {
						t.Fatalf("PTY child %d was not reaped: %v", h.pid, err)
					}
					t.Logf("slave EOF cleaned up in %s with exit=%d", time.Since(started), tc.code)
					return
				case <-timeout.C:
					// testTerminal cancels and joins terminalRun during cleanup, even
					// when this regression fails before the child exits naturally.
					t.Fatal("slave EOF did not trigger bounded PTY cleanup")
				}
			}
		})
	}
}

func TestTerminalProtocolLimits(t *testing.T) {
	for _, s := range []string{`{"type":"wat"}`, `{"type":"resize","rows":0,"cols":80}`, `{"type":"resize","rows":10,"cols":1001}`, `{"type":"close","dataBase64":"YQ=="}`, `{"type":"input","dataBase64":"*"}`, `{"type":"close","extra":1}`, `{"type":"close"} {}`} {
		if _, _, e := terminalDecode([]byte(s)); e == nil {
			t.Fatalf("accepted %s", s)
		}
	}
	s := `{"type":"input","dataBase64":"` + base64.StdEncoding.EncodeToString(make([]byte, terminalMaxInput+1)) + `"}`
	if _, _, e := terminalDecode([]byte(s)); e == nil {
		t.Fatal("oversized input accepted")
	}
}
func TestTerminalMalformedFrameCleanup(t *testing.T) {
	h := testTerminal(t, terminalTestShell(t), "-c", "sleep 30")
	h.send(t, terminalFrame{Type: "resize", Rows: -1, Cols: 80})
	sawError := false
	for {
		e := h.next(t)
		if e["type"] == "error" {
			sawError = true
		}
		if e["type"] == "exit" {
			break
		}
	}
	if !sawError {
		t.Fatal("missing protocol error")
	}
}

// Regression for Android's inherited-ignored signals: app processes start with
// SIGHUP/SIGINT/SIGQUIT as SIG_IGN, execve keeps SIG_IGN, and a shell cannot
// restore an ignored signal -- so the PTY child used to inherit a dead Ctrl-C.
// The helper process reproduces that inherited state instead of ignoring
// signals inside the main test binary.
func TestTerminalChildSignalDefaultsFromIgnoredParent(t *testing.T) {
	if os.Getenv("PROOTDESK_SIGIGN_HELPER") != "1" {
		exe, err := os.Executable()
		if err != nil {
			t.Fatal(err)
		}
		c := exec.Command(exe, "-test.run=^TestTerminalChildSignalDefaultsFromIgnoredParent$", "-test.v")
		c.Env = append(os.Environ(), "PROOTDESK_SIGIGN_HELPER=1")
		out, err := c.CombinedOutput()
		if err != nil {
			t.Fatalf("helper process failed: %v\n%s", err, out)
		}
		if !strings.Contains(string(out), "--- PASS: TestTerminalChildSignalDefaultsFromIgnoredParent") {
			t.Fatalf("helper process did not pass:\n%s", out)
		}
		return
	}
	signal.Ignore(syscall.SIGHUP, syscall.SIGINT, syscall.SIGQUIT)
	h := testTerminal(t, terminalTestShell(t), "-c", "grep ^SigIgn /proc/$$/status; printf 'SIGQUERY_%s\\n' DONE")
	h.until(t, "SIGQUERY_DONE")
	line := ""
	for _, l := range strings.Split(h.text, "\n") {
		l = strings.TrimSpace(l)
		if strings.HasPrefix(l, "SigIgn:") {
			line = strings.TrimSpace(strings.TrimPrefix(l, "SigIgn:"))
		}
	}
	if line == "" {
		t.Fatalf("no SigIgn line in PTY child output: %q", h.text)
	}
	mask, err := strconv.ParseUint(line, 16, 64)
	if err != nil {
		t.Fatalf("parse SigIgn %q: %v", line, err)
	}
	const ignoreHupIntQuit = 1<<0 /* SIGHUP */ | 1<<1 /* SIGINT */ | 1<<2 /* SIGQUIT */
	if mask&ignoreHupIntQuit != 0 {
		t.Fatalf("PTY child still inherits ignored HUP/INT/QUIT: SigIgn=%s", line)
	}
}
