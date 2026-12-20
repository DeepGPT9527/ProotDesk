package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"sync"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"

	"golang.org/x/sys/unix"
)

const terminalMaxInput = 256 << 10
const terminalMaxFrame = 384 << 10
const terminalMaxDimension = 1000

var terminalSignalDefaults sync.Once

// Android app processes -- and therefore the core they start -- inherit
// SIGHUP/SIGINT/SIGQUIT with SIG_IGN, and execve keeps SIG_IGN across exec. An
// interactive shell started with SIGINT ignored cannot restore it (POSIX: a
// signal ignored on entry stays ignored), so the tty would still echo ^C while
// the signal is silently dropped for the whole foreground group: the child keeps
// running and the shell never returns to its prompt.
//
// Installing a handler that is never stopped makes execve reset those signals to
// SIG_DFL in the terminal child, which restores normal Ctrl-C semantics. This
// deliberately runs once, right before the first PTY child is spawned, so no
// other spawn path changes behaviour.
var terminalSignalSink chan os.Signal

func terminalPrepareChildSignals() {
	terminalSignalDefaults.Do(func() {
		terminalSignalSink = make(chan os.Signal, 1)
		// Also override inherited SIGCHLD=SIG_IGN/SA_NOCLDWAIT: ownership and
		// WNOWAIT require that only our explicit Wait releases child PIDs.
		signal.Notify(terminalSignalSink, syscall.SIGHUP, syscall.SIGINT, syscall.SIGQUIT, syscall.SIGCHLD)
	})
}

type terminalFrame struct {
	Type       string `json:"type"`
	DataBase64 string `json:"dataBase64,omitempty"`
	Rows       int    `json:"rows,omitempty"`
	Cols       int    `json:"cols,omitempty"`
	RequestID  int64  `json:"requestId,omitempty"`
}

// Complete short successful writes without replaying any accepted prefix after an
// error. A writer making no progress must fail instead of spinning indefinitely.
type terminalFullWriter struct{ io.Writer }

func (w terminalFullWriter) Write(data []byte) (int, error) {
	total := 0
	for len(data) > 0 {
		n, err := w.Writer.Write(data)
		if n < 0 || n > len(data) {
			return total, io.ErrShortWrite
		}
		total += n
		data = data[n:]
		if err != nil {
			return total, err
		}
		if n == 0 {
			return total, io.ErrShortWrite
		}
	}
	return total, nil
}

type terminalInputReceipt struct {
	refused   bool
	requestID int64
	bytes     int
}

func terminalDimensions(rows, cols int) error {
	if rows < 1 || rows > terminalMaxDimension || cols < 1 || cols > terminalMaxDimension {
		return errors.New("rows and cols must be 1..1000")
	}
	return nil
}
func terminalDecode(line []byte) (terminalFrame, []byte, error) {
	var f terminalFrame
	d := json.NewDecoder(bytes.NewReader(line))
	d.DisallowUnknownFields()
	if err := d.Decode(&f); err != nil {
		return f, nil, err
	}
	if err := d.Decode(new(any)); err != io.EOF {
		return f, nil, errors.New("frame must contain exactly one JSON object")
	}
	if f.RequestID < 0 {
		return f, nil, errors.New("requestId must not be negative")
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(line, &fields); err != nil {
		return f, nil, err
	}
	if raw, present := fields["requestId"]; present {
		if bytes.Equal(bytes.TrimSpace(raw), []byte("null")) {
			return f, nil, errors.New("requestId must be an integer")
		}
		if f.Type != "input" && f.Type != "protected-input" {
			return f, nil, errors.New("requestId is only allowed for input")
		}
	}
	switch f.Type {
	case "input", "protected-input":
		if f.Rows != 0 || f.Cols != 0 {
			return f, nil, errors.New("unexpected input dimensions")
		}
		if len(f.DataBase64) > base64.StdEncoding.EncodedLen(terminalMaxInput) {
			return f, nil, errors.New("input exceeds 256 KiB")
		}
		b, err := base64.StdEncoding.Strict().DecodeString(f.DataBase64)
		if err != nil || len(b) > terminalMaxInput {
			return f, nil, errors.New("invalid or oversized input base64")
		}
		if f.Type == "protected-input" {
			if f.RequestID <= 0 || len(b) < 2 || len(b) > 4096 || b[len(b)-1] != '\r' {
				return f, nil, errors.New("invalid protected input")
			}
			line := b[:len(b)-1]
			if !utf8.Valid(line) {
				return f, nil, errors.New("protected input must be UTF-8")
			}
			if bytes.IndexFunc(line, unicode.IsControl) >= 0 {
				return f, nil, errors.New("control character in protected input")
			}
		}
		return f, b, nil
	case "resize":
		if f.DataBase64 != "" {
			return f, nil, errors.New("unexpected resize data")
		}
		return f, nil, terminalDimensions(f.Rows, f.Cols)
	case "close":
		if f.Rows != 0 || f.Cols != 0 || f.DataBase64 != "" {
			return f, nil, errors.New("unexpected close fields")
		}
		return f, nil, nil
	default:
		return f, nil, errors.New("unknown terminal frame type")
	}
}
func terminalOpen(rows, cols int) (*os.File, *os.File, error) {
	fd, err := unix.Open("/dev/ptmx", unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC|unix.O_NONBLOCK, 0)
	if err != nil {
		return nil, nil, fmt.Errorf("open real PTY master: %w", err)
	}
	master := os.NewFile(uintptr(fd), "pty-master")
	fail := func(err error) (*os.File, *os.File, error) { master.Close(); return nil, nil, err }
	if err = unix.IoctlSetPointerInt(fd, unix.TIOCSPTLCK, 0); err != nil {
		return fail(fmt.Errorf("unlock PTY: %w", err))
	}
	n, err := unix.IoctlGetInt(fd, unix.TIOCGPTN)
	if err != nil {
		return fail(err)
	}
	if err = unix.IoctlSetWinsize(fd, unix.TIOCSWINSZ, &unix.Winsize{Row: uint16(rows), Col: uint16(cols)}); err != nil {
		return fail(err)
	}
	slaveFD, err := unix.Open(fmt.Sprintf("/dev/pts/%d", n), unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
	if err != nil {
		return fail(fmt.Errorf("open real PTY slave: %w", err))
	}
	return master, os.NewFile(uintptr(slaveFD), "pty-slave"), nil
}

// Check the slave settings through the PTY master, immediately before writing.
// A raw, no-echo shell line editor can echo input itself. Require canonical
// mode as well, and never try to change a guest program's terminal settings.
func terminalAcceptsProtectedLine(master *os.File) bool {
	conn, err := master.SyscallConn()
	if err != nil {
		return false
	}
	ok := false
	err = conn.Control(func(fd uintptr) {
		flags, e := unix.IoctlGetTermios(int(fd), unix.TCGETS)
		ok = e == nil && flags.Lflag&(unix.ECHO|unix.ICANON) == unix.ICANON && flags.Iflag&unix.ICRNL != 0 && flags.Iflag&unix.IGNCR == 0
	})
	return err == nil && ok
}

func terminalResize(master *os.File, rows, cols int) error {
	conn, e := master.SyscallConn()
	if e != nil {
		return e
	}
	var ioctlErr error
	e = conn.Control(func(fd uintptr) {
		ioctlErr = unix.IoctlSetWinsize(int(fd), unix.TIOCSWINSZ, &unix.Winsize{Row: uint16(rows), Col: uint16(cols)})
	})
	if e != nil {
		return e
	}
	return ioctlErr
}

// Only the private child session receives termination. Input ^C is never a signal
// to the container main: it is delivered as a byte through the TTY discipline.
func terminalRun(ctx context.Context, rows, cols int, argv []string, input io.ReadCloser, output io.Writer) error {
	emit := func(typ string, fields map[string]any) error {
		if fields == nil {
			fields = map[string]any{}
		}
		fields["stage"] = "terminal"
		fields["type"] = typ
		if f, ok := output.(*os.File); ok {
			_ = f.SetWriteDeadline(time.Now().Add(2 * time.Second))
		}
		return json.NewEncoder(terminalFullWriter{output}).Encode(fields)
	}
	fail := func(err error) error { _ = emit("error", map[string]any{"message": err.Error()}); return err }
	if err := terminalDimensions(rows, cols); err != nil {
		return fail(err)
	}
	if len(argv) == 0 || argv[0] == "" {
		return fail(errors.New("terminal program is required"))
	}
	master, slave, err := terminalOpen(rows, cols)
	if err != nil {
		return fail(err)
	}
	defer master.Close()
	defer slave.Close()
	argv = append([]string(nil), argv...)
	if filepath.Base(argv[0]) == "proot" {
		found := false
		for _, a := range argv[1:] {
			if a == "--kill-on-exit" {
				found = true
				break
			}
		}
		if !found {
			argv = append([]string{argv[0], "--kill-on-exit"}, argv[1:]...)
		}
	}
	terminalPrepareChildSignals()
	cmd := exec.Command(argv[0], argv[1:]...)
	cmd.Stdin = slave
	cmd.Stdout = slave
	cmd.Stderr = slave
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0}
	if err = cmd.Start(); err != nil {
		return fail(fmt.Errorf("start terminal child: %w", err))
	}
	slave.Close()
	// Observe exit without releasing the session leader's PID. cleanup still
	// needs the private process-group identity to stop PTY descendants safely.
	wait := make(chan error, 1)
	go func() {
		var info unix.Siginfo
		for {
			err := unix.Waitid(unix.P_PID, cmd.Process.Pid, &info, unix.WEXITED|unix.WNOWAIT, nil)
			if err != unix.EINTR {
				wait <- err
				return
			}
		}
	}()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var workers sync.WaitGroup
	frames := make(chan terminalFrame, 1)
	frameErrors := make(chan error, 1)
	accepted := make(chan terminalInputReceipt, 1)
	// Only the input worker writes this after cancellation; read after workers.Wait.
	var finalAccepted *terminalInputReceipt
	emitAccepted := func(ack terminalInputReceipt) error {
		if ack.refused {
			return emit("input-refused", map[string]any{"requestId": ack.requestID, "bytes": 0})
		}
		return emit("input-accepted", map[string]any{"requestId": ack.requestID, "bytes": ack.bytes})
	}
	workers.Add(1)
	go func() {
		defer workers.Done()
		s := bufio.NewScanner(input)
		s.Buffer(make([]byte, 4096), terminalMaxFrame)
		for s.Scan() {
			f, b, e := terminalDecode(s.Bytes())
			if e != nil {
				select {
				case frameErrors <- e:
				case <-ctx.Done():
				}
				return
			}
			switch f.Type {
			case "input", "protected-input":
				refused := f.Type == "protected-input" && !terminalAcceptsProtectedLine(master)
				if !refused {
					_, e = (terminalFullWriter{master}).Write(b)
				}
				if f.Type == "protected-input" {
					clear(b)
				}
				if e != nil {
					select {
					case frameErrors <- e:
					case <-ctx.Done():
					}
					return
				}
				if f.RequestID > 0 {
					ack := terminalInputReceipt{requestID: f.RequestID, bytes: len(b), refused: refused}
					select {
					case accepted <- ack:
					case <-ctx.Done():
						finalAccepted = &ack
						return
					}
				}
			case "resize":
				if e = terminalResize(master, f.Rows, f.Cols); e != nil {
					select {
					case frameErrors <- e:
					case <-ctx.Done():
					}
					return
				}
				// Preserve frame ordering: resize completes before the next input.
				// The ioctl signals the foreground group; notify proot leader too.
				_ = cmd.Process.Signal(syscall.SIGWINCH)
			default:
				select {
				case frames <- f:
				case <-ctx.Done():
					return
				}
				if f.Type == "close" {
					return
				}
			}
		}
		e := s.Err()
		if e == nil {
			e = io.EOF
		}
		select {
		case frameErrors <- e:
		case <-ctx.Done():
		}
	}()
	chunks := make(chan []byte, 16)
	readDone := make(chan error, 1)
	workers.Add(1)
	go func() {
		defer workers.Done()
		b := make([]byte, 16384)
		for {
			n, e := master.Read(b)
			if n > 0 {
				p := append([]byte(nil), b[:n]...)
				select {
				case chunks <- p:
				case <-ctx.Done():
					return
				}
			}
			if e != nil {
				readDone <- e
				return
			}
		}
	}()
	var childErr, errorResult error
	outputFailed := false
	reaped, observed := false, false
	var cleanupOnce sync.Once
	cleanup := func() {
		cleanupOnce.Do(func() {
			cancel()
			master.Close()
			input.Close()
			// No Wait has released this leader's PID yet, even after natural exit.
			_ = unix.Kill(-cmd.Process.Pid, unix.SIGHUP)
			_ = unix.Kill(-cmd.Process.Pid, unix.SIGTERM)
			if !observed {
				select {
				case childErr = <-wait:
					observed = childErr == nil
				case <-time.After(500 * time.Millisecond):
				}
			}
			// Also kill remaining group members after the leader exits naturally.
			// The final group signal MUST precede cmd.Wait, never follow it.
			_ = unix.Kill(-cmd.Process.Pid, unix.SIGKILL)
			_ = cmd.Process.Kill()
			if !observed {
				select {
				case childErr = <-wait:
					observed = childErr == nil
				case <-time.After(2 * time.Second):
					errorResult = errors.New("terminal child reap timed out")
				}
			}
			if observed {
				childErr = cmd.Wait()
				reaped = true
			}
			workers.Wait()
		})
	}
	defer cleanup()
	if err = emit("ready", map[string]any{"pid": cmd.Process.Pid}); err != nil {
		errorResult = err
		cleanup()
		return err
	}
	draining := false
	var drain <-chan time.Time
	done := false
	for !done {
		select {
		case <-ctx.Done():
			done = true
		case e := <-frameErrors:
			if e != io.EOF && !errors.Is(e, os.ErrClosed) {
				errorResult = e
			}
			done = true
		case f := <-frames:
			if f.Type == "close" {
				done = true
				break
			}
		case ack := <-accepted:
			if e := emitAccepted(ack); e != nil {
				errorResult = e
				outputFailed = true
				done = true
			}
		case b := <-chunks:
			if e := emit("output", map[string]any{"dataBase64": base64.StdEncoding.EncodeToString(b)}); e != nil {
				errorResult = e
				outputFailed = true
				done = true
			}
		case e := <-readDone:
			if !errors.Is(e, unix.EIO) && e != io.EOF && !errors.Is(e, os.ErrClosed) {
				errorResult = e
				done = true
				break
			}
			if draining {
				done = true
			} else {
				// Closing the slave need not exit its owner. Allow a natural
				// exit to retain its status, then bound cleanup of a live group.
				draining = true
				drain = time.After(200 * time.Millisecond)
			}
		case childErr = <-wait:
			observed = childErr == nil
			if childErr != nil {
				errorResult = childErr
			}
			draining = true
			drain = time.After(200 * time.Millisecond)
		case <-drain:
			done = true
		}
	}
	cleanup()
	if outputFailed {
		return errorResult
	}
	// Preserve successful input receipts even when the child exits immediately
	// after consuming a command or close/EOF races the main select loop.
	for len(accepted) > 0 {
		if e := emitAccepted(<-accepted); e != nil {
			return e
		}
	}
	if finalAccepted != nil {
		if e := emitAccepted(*finalAccepted); e != nil {
			return e
		}
	}
	// Flush already-read bytes before the final exit event; no raw terminal bytes.
	for len(chunks) > 0 {
		b := <-chunks
		if e := emit("output", map[string]any{"dataBase64": base64.StdEncoding.EncodeToString(b)}); e != nil {
			return e
		}
	}
	cleanup()
	if errorResult != nil {
		_ = emit("error", map[string]any{"message": errorResult.Error()})
	}
	code := 0
	if !reaped {
		code = -1
	} else if childErr != nil {
		code = cmd.ProcessState.ExitCode()
		if code < 0 {
			if s, ok := cmd.ProcessState.Sys().(syscall.WaitStatus); ok && s.Signaled() {
				code = 128 + int(s.Signal())
			}
		}
	}
	if e := emit("exit", map[string]any{"exitCode": code}); errorResult == nil {
		errorResult = e
	}
	return errorResult
}
func terminalPipeFile(f *os.File, name string) (*os.File, error) {
	fd, e := unix.FcntlInt(f.Fd(), unix.F_DUPFD_CLOEXEC, 0)
	if e != nil {
		return nil, e
	}
	if e = unix.SetNonblock(fd, true); e != nil {
		unix.Close(fd)
		return nil, e
	}
	// NewFile observes O_NONBLOCK, registers pipe/PTY with Go netpoll, and
	// guarantees Close unblocks Read and write deadlines actually apply.
	return os.NewFile(uintptr(fd), name), nil
}
func terminalCLI(args []string) error {
	fail := func(e error) error {
		_ = json.NewEncoder(os.Stdout).Encode(map[string]any{"stage": "terminal", "type": "error", "message": e.Error()})
		return e
	}
	if len(args) < 4 || args[2] != "--" {
		return fail(errors.New("usage: pty-run <rows> <cols> -- <program> [args...]"))
	}
	rows, e := strconv.Atoi(args[0])
	if e != nil {
		return fail(e)
	}
	cols, e := strconv.Atoi(args[1])
	if e != nil {
		return fail(e)
	}
	in, e := terminalPipeFile(os.Stdin, "terminal-input")
	if e != nil {
		return fail(e)
	}
	defer in.Close()
	out, e := terminalPipeFile(os.Stdout, "terminal-events")
	if e != nil {
		return fail(e)
	}
	defer out.Close()
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT, syscall.SIGHUP)
	defer stop()
	return terminalRun(ctx, rows, cols, args[3:], in, out)
}
