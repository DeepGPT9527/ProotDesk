package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

// process-run owns a private child session AND adopts orphaned descendants. The
// supervisor is the sole reaper and never signals a captured PID after reaping
// it: a direct child's PID cannot be reused until this parent reaps it. The
// initial process-group ID is likewise reserved by the unreaped session leader.
// No PID read from a persisted file, process name, or shared app group is killed.
type supervisedChild struct {
	pid   int
	state byte
}

func processStat(data string) (ppid int, state byte, err error) {
	// comm is parenthesized and may contain spaces and ')' characters.
	end := strings.LastIndex(data, ") ")
	if end < 0 {
		return 0, 0, errors.New("invalid proc stat")
	}
	fields := strings.Fields(data[end+2:])
	if len(fields) < 2 || len(fields[0]) != 1 {
		return 0, 0, errors.New("invalid proc stat fields")
	}
	ppid, err = strconv.Atoi(fields[1])
	return ppid, fields[0][0], err
}

func processChildren(parent int) ([]supervisedChild, error) {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil, err
	}
	var children []supervisedChild
	for _, entry := range entries {
		pid, e := strconv.Atoi(entry.Name())
		if e != nil || pid <= 0 {
			continue
		}
		data, e := os.ReadFile("/proc/" + entry.Name() + "/stat")
		if e != nil { // Other UIDs may be hidden; our unreaped children stay visible.
			continue
		}
		ppid, state, e := processStat(string(data))
		if e == nil && ppid == parent {
			children = append(children, supervisedChild{pid, state})
		}
	}
	return children, nil
}

func processDead(state byte) bool { return state == 'Z' || state == 'X' }

func processStopRequested(control string) (bool, error) {
	f, err := os.OpenFile(control, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return false, err
	}
	defer f.Close()
	stat, err := f.Stat()
	if err != nil {
		return false, err
	}
	if !stat.Mode().IsRegular() || stat.Size() > 16 {
		return false, errors.New("process control is not a small regular file")
	}
	b, err := io.ReadAll(io.LimitReader(f, 17))
	if err != nil {
		return false, err
	}
	return string(b) == "stop\n", nil
}

// This optional marker is only used for on-demand statistics. A missing
// marker must never prevent startup or change the stop protocol.
func publishSupervisorPID(control string) func() {
	if !strings.HasSuffix(control, ".control") {
		return func() {}
	}
	path := control + ".pid"
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return func() {}
	}
	_, err = f.WriteString(strconv.Itoa(os.Getpid()))
	if closeErr := f.Close(); err != nil || closeErr != nil {
		_ = os.Remove(path)
		return func() {}
	}
	return func() { _ = os.Remove(path) }
}

func processRun(control string, argv []string, input *os.File, output, stderr io.Writer) (int, error) {
	if len(argv) == 0 || argv[0] == "" {
		return 1, errors.New("process program is required")
	}
	// Must be set before spawning. This works without root on Linux/Android and
	// covers PTY wrappers/job-control sessions and daemons that call setsid().
	if err := unix.Prctl(unix.PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0); err != nil {
		return 1, fmt.Errorf("enable child subreaper: %w", err)
	}
	termination := make(chan os.Signal, 4)
	signal.Notify(termination, syscall.SIGTERM, syscall.SIGHUP, syscall.SIGINT)
	defer signal.Stop(termination)
	terminalPrepareChildSignals()
	// Pdeathsig is tied to the spawning Linux thread, so retain that thread for
	// the complete lifetime of the child as well as the supervisor process.
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	cmd := exec.Command(argv[0], argv[1:]...)
	cmd.Stdin, cmd.Stdout, cmd.Stderr = input, output, stderr
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Pdeathsig: syscall.SIGKILL}
	// Engine can cancel while the supervisor itself is still starting. Honor
	// a pending stop before the program gets a chance to modify its data.
	if stopped, err := processStopRequested(control); err != nil {
		return 1, fmt.Errorf("process control: %w", err)
	} else if stopped {
		return 128 + int(syscall.SIGTERM), nil
	}
	if err := cmd.Start(); err != nil {
		return 1, fmt.Errorf("start supervised process: %w", err)
	}
	defer cmd.Process.Release()
	defer publishSupervisorPID(control)()
	root := cmd.Process.Pid
	parent := os.Getpid()
	var stopping time.Time
	var infrastructureErr error
	var warned bool
	rootHeld, code := true, 1
	groupTermed := false
	termed := make(map[int]bool)
	for {
		children, err := processChildren(parent)
		// The root cannot disappear: nobody in this helper calls Wait before the
		// final reap below. Fail closed on a broken/hidden proc view.
		rootVisible, live := false, false
		for _, child := range children {
			rootVisible = rootVisible || child.pid == root
			live = live || !processDead(child.state)
		}
		// A thread-group leader can be Z while another thread is still alive.
		// Only the kernel's waitable-exit observation authorizes natural exit.
		rootDead := false
		if rootHeld {
			var info unix.Siginfo
			if e := unix.Waitid(unix.P_PID, root, &info, unix.WEXITED|unix.WNOWAIT|unix.WNOHANG|unix.WALL, nil); e == nil {
				rootDead = info.Signo != 0
			}
		}
		requested, controlErr := processStopRequested(control)
		if infrastructureErr == nil {
			if err != nil {
				infrastructureErr = fmt.Errorf("process children: %w", err)
			} else if controlErr != nil {
				infrastructureErr = fmt.Errorf("process control: %w", controlErr)
			}
		}
		select {
		case <-termination:
			requested = true
		default:
		}
		if stopping.IsZero() && (requested || rootDead || err != nil || controlErr != nil || !rootVisible) {
			stopping = time.Now()
		}
		if !stopping.IsZero() {
			sig := syscall.SIGTERM
			if time.Since(stopping) >= 300*time.Millisecond {
				sig = syscall.SIGKILL
			}
			// Only the private initial group, while its identity is reserved.
			// Never use the app's inherited PGID or signal a reaped leader.
			if rootHeld && (sig == syscall.SIGKILL || !groupTermed) {
				_ = unix.Kill(-root, sig)
				groupTermed, termed[root] = true, true
			}
			for _, child := range children {
				// Include leader-Z processes: their worker threads may still be
				// alive. This PID is ours until our sole reaper releases it.
				// TERM once per child allows handlers to finish without a storm.
				if sig == syscall.SIGKILL || !termed[child.pid] {
					_ = unix.Kill(child.pid, sig)
					termed[child.pid] = true
				}
			}
			if err == nil && !live {
				// /proc is only a discovery aid, not proof that no child exists.
				// ECHILD from the sole kernel reaper is the success condition. A
				// hidden/live child (pid=0) or other error keeps this helper alive.
				for {
					var status syscall.WaitStatus
					pid, e := syscall.Wait4(-1, &status, syscall.WNOHANG|unix.WALL, nil)
					if e == syscall.EINTR {
						continue
					}
					if e == syscall.ECHILD {
						return code, infrastructureErr
					}
					if e != nil || pid <= 0 {
						break
					}
					if pid == root {
						rootHeld = false // No further group signal may use this ID.
						if status.Signaled() {
							code = 128 + int(status.Signal())
						} else {
							code = status.ExitStatus()
						}
					}
				}
			}
			if !warned && time.Since(stopping) >= 1500*time.Millisecond {
				fmt.Fprintln(stderr, "[process-run] cleanup pending; supervisor retains owned children")
				warned = true
			}
		} else {
			// Long-running mains can orphan short-lived double-fork workers.
			// Reap only non-root waitable children, and discard this snapshot
			// before the next iteration may send any signals. Keep root reserved.
			for _, child := range children {
				if child.pid != root {
					var status syscall.WaitStatus
					_, _ = syscall.Wait4(child.pid, &status, syscall.WNOHANG|unix.WALL, nil)
				}
			}
		}
		// A failed KILL/proc observation must keep the supervisor registered;
		// exiting here would falsely tell Engine that descendants were reaped.
		time.Sleep(25 * time.Millisecond)
	}
}

func processCLI(args []string) int {
	if len(args) < 3 || args[1] != "--" {
		fmt.Fprintln(os.Stderr, "process-run requires control path, -- and program")
		return 1
	}
	code, err := processRun(args[0], args[2:], os.Stdin, os.Stdout, os.Stderr)
	if err != nil {
		fmt.Fprintln(os.Stderr, "[process-run]", err)
		return 1
	}
	return code
}
