package main

import (
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func TestTerminalCLIProcess(t *testing.T) {
	if os.Getenv("PROOTDESK_TERMINAL_CLI_HELPER") != "1" {
		return
	}
	args := []string{"24", "80", "--", os.Getenv("PROOTDESK_TERMINAL_CLI_SHELL"), "-c", os.Getenv("PROOTDESK_TERMINAL_CLI_COMMAND")}
	if terminalCLI(args) != nil {
		os.Exit(1)
	}
	os.Exit(0)
}
func terminalCLIProcess(t *testing.T, command string) (*exec.Cmd, *os.File, *os.File, *json.Decoder) {
	t.Helper()
	exe, e := filepath.Abs(os.Args[0])
	if e != nil {
		t.Fatal(e)
	}
	c := exec.Command(exe, "-test.run=^TestTerminalCLIProcess$")
	c.Env = append(os.Environ(), "PROOTDESK_TERMINAL_CLI_HELPER=1", "PROOTDESK_TERMINAL_CLI_SHELL="+terminalTestShell(t), "PROOTDESK_TERMINAL_CLI_COMMAND="+command)
	inRead, inWrite, e := os.Pipe()
	if e != nil {
		t.Fatal(e)
	}
	outRead, outWrite, e := os.Pipe()
	if e != nil {
		t.Fatal(e)
	}
	c.Stdin = inRead
	c.Stdout = outWrite
	c.Stderr = outWrite
	if e = c.Start(); e != nil {
		t.Fatal(e)
	}
	inRead.Close()
	outWrite.Close()
	t.Cleanup(func() {
		inWrite.Close()
		outRead.Close()
		if c.ProcessState == nil {
			_ = c.Process.Kill()
			_ = c.Wait()
		}
	})
	return c, inWrite, outRead, json.NewDecoder(outRead)
}

// Shell startup messages can already be queued when the supervisor sees SIGTERM.
// Drain only output events. Protocol errors and EOF without an exit must fail.
func readTerminalCLIExit(d *json.Decoder) error {
	for {
		var event struct {
			Type       string `json:"type"`
			DataBase64 []byte `json:"dataBase64"`
			ExitCode   *int   `json:"exitCode"`
		}
		if err := d.Decode(&event); err != nil {
			return err
		}
		switch {
		case event.Type == "output" && len(event.DataBase64) > 0:
			continue
		case event.Type == "exit" && event.ExitCode != nil:
			return nil
		default:
			return fmt.Errorf("unexpected terminal event before exit: %q", event.Type)
		}
	}
}

func TestTerminalCLIExitSequence(t *testing.T) {
	const output = `{"type":"output","dataBase64":"YQ=="}`
	const exit = `{"type":"exit","exitCode":143}`
	for _, input := range []string{exit, output + output + exit} {
		if err := readTerminalCLIExit(json.NewDecoder(strings.NewReader(input))); err != nil {
			t.Fatal(err)
		}
	}
	for _, input := range []string{output, `{"type":"error"}` + exit, `{"type":"output"}` + exit, `{"type":"exit"}`} {
		if err := readTerminalCLIExit(json.NewDecoder(strings.NewReader(input))); err == nil {
			t.Fatalf("accepted invalid event sequence %s", input)
		}
	}
}

func TestTerminalCLIActualSIGTERMUnblocksIdleStdinAndReaps(t *testing.T) {
	c, _, out, d := terminalCLIProcess(t, "exec sleep 30")
	if err := out.SetReadDeadline(time.Now().Add(4 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var event map[string]any
	if e := d.Decode(&event); e != nil {
		t.Fatal(e)
	}
	if event["type"] != "ready" {
		t.Fatal(event)
	}
	pid := int(event["pid"].(float64))
	if e := c.Process.Signal(syscall.SIGTERM); e != nil {
		t.Fatal(e)
	}
	if e := readTerminalCLIExit(d); e != nil {
		t.Fatal(e)
	}
	done := make(chan error, 1)
	go func() { done <- c.Wait() }()
	select {
	case e := <-done:
		if e != nil {
			t.Fatal(e)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("actual CLI SIGTERM timeout with idle input pipe")
	}
	if e := unix.Kill(pid, 0); e != unix.ESRCH {
		t.Fatalf("private child %d was not reaped: %v", pid, e)
	}
}
func TestTerminalCLIBlockedOutputHasRealDeadline(t *testing.T) {
	// /dev/zero floods the PTY immediately. A printf loop's throughput varies with
	// device load, and on a slower phone the pipe took longer to fill than this
	// test's outer bound, which measured the shell instead of the writer deadline.
	c, _, _, d := terminalCLIProcess(t, "cat /dev/zero")
	var event map[string]any
	if e := d.Decode(&event); e != nil {
		t.Fatal(e)
	}
	if event["type"] != "ready" {
		t.Fatal(event)
	}
	pid := int(event["pid"].(float64))
	// Keep stdin open and never drain stdout after ready. Otherwise early EOF
	// may perform a successful close before a slower device fills its pipe,
	// which does not test backpressure or the real writer deadline at all.
	done := make(chan error, 1)
	go func() { done <- c.Wait() }()
	select {
	case e := <-done:
		if e == nil {
			t.Fatal("blocked output CLI silently succeeded")
		}
	case <-time.After(7 * time.Second):
		t.Fatal("stdout deadline did not bound blocked writer")
	}
	if e := unix.Kill(pid, 0); e != unix.ESRCH {
		t.Fatalf("blocked-output child remains: %v", e)
	}
}
func TestTerminalCLICloseAfterResizeDoesNotDisableNonblock(t *testing.T) {
	c, in, _, d := terminalCLIProcess(t, "exec sleep 30")
	var event map[string]any
	if e := d.Decode(&event); e != nil {
		t.Fatal(e)
	}
	if event["type"] != "ready" {
		t.Fatal(event)
	}
	enc := json.NewEncoder(in)
	if e := enc.Encode(terminalFrame{Type: "resize", Rows: 42, Cols: 91}); e != nil {
		t.Fatal(e)
	}
	if e := enc.Encode(terminalFrame{Type: "input", DataBase64: strings.Repeat("QUFB", terminalMaxInput/3)}); e != nil {
		t.Fatal(e)
	}
	if e := c.Process.Signal(syscall.SIGTERM); e != nil {
		t.Fatal(e)
	}
	done := make(chan error, 1)
	go func() { done <- c.Wait() }()
	select {
	case <-done:
	case <-time.After(4 * time.Second):
		t.Fatal("resize/input disabled master nonblock cleanup")
	}
}
func TestTerminalNonblockingPipeDeadlineCapability(t *testing.T) {
	r, w, e := os.Pipe()
	if e != nil {
		t.Fatal(e)
	}
	defer r.Close()
	defer w.Close()
	pollable, e := terminalPipeFile(w, "test-pollable")
	if e != nil {
		t.Fatal(e)
	}
	defer pollable.Close()
	if e = pollable.SetWriteDeadline(time.Now().Add(10 * time.Millisecond)); e != nil {
		t.Fatal("write deadline unsupported", e)
	}
	_, e = pollable.Write([]byte(strings.Repeat("x", 1<<20)))
	if e == nil {
		t.Fatal("pipe did not time out")
	}
	if !os.IsTimeout(e) {
		t.Fatal("pipe did not time out", strconv.QuoteToASCII(strings.TrimSpace(e.Error())))
	}
}
