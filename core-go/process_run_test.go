package main

import (
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// Each supervisor runs in its own OS process: subreaper and Wait4(-1) must never
// affect the Go test runner or an unrelated test's children.
func TestProcessSupervisorHelper(t *testing.T) {
	mode := os.Getenv("PROOTDESK_PROCESS_TEST_HELPER")
	if mode == "" {
		return
	}
	if os.Getenv("PROOTDESK_PROCESS_TEST_IGNORE_CHLD") == "1" {
		signal.Ignore(syscall.SIGCHLD)
	}
	for i, arg := range os.Args {
		if arg != "--" {
			continue
		}
		if mode == "pty" {
			if terminalCLI(os.Args[i+1:]) != nil {
				os.Exit(1)
			}
			os.Exit(0)
		}
		os.Exit(processCLI(os.Args[i+1:]))
	}
	os.Exit(2)
}

type processHarness struct {
	cmd             *exec.Cmd
	control, output string
	done            chan struct{}
	err             error
	stdin           *os.File
}

func startProcessHarness(t *testing.T, argv ...string) *processHarness {
	t.Helper()
	return startProcessHarnessWithControl(t, "", argv...)
}

func startProcessHarnessWithControl(t *testing.T, control string, argv ...string) *processHarness {
	t.Helper()
	dir := t.TempDir()
	h := &processHarness{control: filepath.Join(dir, "test.control"), output: filepath.Join(dir, "output"), done: make(chan struct{})}
	if err := os.WriteFile(h.control, []byte(control), 0600); err != nil {
		t.Fatal(err)
	}
	out, err := os.Create(h.output)
	if err != nil {
		t.Fatal(err)
	}
	in, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	h.stdin = writer
	args := append([]string{"-test.run=^TestProcessSupervisorHelper$", "--", h.control, "--"}, argv...)
	h.cmd = exec.Command(os.Args[0], args...)
	h.cmd.Env = append(os.Environ(), "PROOTDESK_PROCESS_TEST_HELPER=run", "GORACE=atexit_sleep_ms=0")
	h.cmd.Stdin, h.cmd.Stdout, h.cmd.Stderr = in, out, out
	if err := h.cmd.Start(); err != nil {
		t.Fatal(err)
	}
	in.Close()
	out.Close()
	go func() { h.err = h.cmd.Wait(); close(h.done) }()
	t.Cleanup(func() {
		_ = os.WriteFile(h.control, []byte("stop\n"), 0600)
		select {
		case <-h.done:
		case <-time.After(5 * time.Second):
			t.Errorf("fixture supervisor %d did not clean up", h.cmd.Process.Pid)
		}
		h.stdin.Close()
	})
	return h
}

func (h *processHarness) stop(t *testing.T) {
	t.Helper()
	if err := os.WriteFile(h.control, []byte("stop\n"), 0600); err != nil {
		t.Fatal(err)
	}
}
func (h *processHarness) wait(t *testing.T, code int) {
	t.Helper()
	select {
	case <-h.done:
		if h.cmd.ProcessState.ExitCode() != code {
			b, _ := os.ReadFile(h.output)
			t.Fatalf("exit=%d want=%d: %v\n%s", h.cmd.ProcessState.ExitCode(), code, h.err, b)
		}
	case <-time.After(4 * time.Second):
		b, _ := os.ReadFile(h.output)
		t.Fatalf("supervised process cleanup timed out\n%s", b)
	}
}
func awaitProcessFile(t *testing.T, path string) int {
	t.Helper()
	end := time.Now().Add(4 * time.Second)
	for time.Now().Before(end) {
		b, _ := os.ReadFile(path)
		if pid, err := strconv.Atoi(strings.TrimSpace(string(b))); err == nil && pid > 0 {
			return pid
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("fixture did not publish PID: %s", path)
	return 0
}
func assertProcessReaped(t *testing.T, pid int) {
	t.Helper()
	if err := syscall.Kill(pid, 0); err != syscall.ESRCH {
		t.Fatalf("fixture PID %d remains (kill0=%v)", pid, err)
	}
}
func quoteProcessArg(s string) string { return "'" + strings.ReplaceAll(s, "'", "'\\''") + "'" }

func TestProcessSupervisorPreexistingStopSkipsLaunch(t *testing.T) {
	marker := filepath.Join(t.TempDir(), "started")
	h := startProcessHarnessWithControl(t, "stop\n", "/bin/sh", "-c", "echo started > "+quoteProcessArg(marker))
	h.wait(t, 143)
	if _, err := os.Lstat(marker); !os.IsNotExist(err) {
		t.Fatalf("pre-cancelled program wrote its marker: %v", err)
	}
	// A missing executable makes any attempted launch observable even if the
	// first command would have been terminated before it could write a marker.
	startProcessHarnessWithControl(t, "stop\n", filepath.Join(t.TempDir(), "missing")).wait(t, 143)
}

func TestProcessSupervisorStopsExecSleepAndPreservesUnrelatedProcess(t *testing.T) {
	other := exec.Command("sleep", "3600")
	if err := other.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { other.Process.Kill(); other.Wait() }()
	pidFile := filepath.Join(t.TempDir(), "pid")
	h := startProcessHarness(t, "/bin/sh", "-c", "echo $$ > "+quoteProcessArg(pidFile)+"; exec sleep 3600")
	pid := awaitProcessFile(t, pidFile)
	h.stop(t)
	h.wait(t, 143)
	assertProcessReaped(t, pid)
	if err := other.Process.Signal(syscall.Signal(0)); err != nil {
		t.Fatalf("unrelated process was affected: %v", err)
	}
}

func TestProcessSupervisorOverridesInheritedIgnoredSigchld(t *testing.T) {
	t.Setenv("PROOTDESK_PROCESS_TEST_IGNORE_CHLD", "1")
	pidFile := filepath.Join(t.TempDir(), "pid")
	h := startProcessHarness(t, "/bin/sh", "-c", "echo $$ > "+quoteProcessArg(pidFile)+"; exec sleep 3600")
	pid := awaitProcessFile(t, pidFile)
	h.stop(t)
	h.wait(t, 143)
	assertProcessReaped(t, pid)
}

func TestProcessSupervisorEscalatesTermTrapAndReapsGrandchild(t *testing.T) {
	dir := t.TempDir()
	rootFile, leafFile := filepath.Join(dir, "root"), filepath.Join(dir, "leaf")
	h := startProcessHarness(t, "/bin/sh", "-c", "trap ':' TERM; echo $$ > "+quoteProcessArg(rootFile)+"; while :; do sleep 3600 & echo $! > "+quoteProcessArg(leafFile)+"; wait $!; done")
	root, leaf := awaitProcessFile(t, rootFile), awaitProcessFile(t, leafFile)
	h.stop(t)
	h.wait(t, 137)
	assertProcessReaped(t, root)
	assertProcessReaped(t, leaf)
}

func TestProcessSupervisorRuntimeControlErrorSurvivesCleanup(t *testing.T) {
	for _, mode := range []string{"stop", "removed", "restored"} {
		t.Run(mode, func(t *testing.T) {
			dir := t.TempDir()
			rootFile, leafFile, termFile := filepath.Join(dir, "root"), filepath.Join(dir, "leaf"), filepath.Join(dir, "term")
			// Delay the successful TERM handler so a failed control file can be
			// restored before cleanup completes. The helper must retain the error.
			handler := "echo $$ > " + quoteProcessArg(termFile) + "; sleep .1; exit 0"
			script := "trap " + quoteProcessArg(handler) + " TERM; sleep 30 & echo $! > " + quoteProcessArg(leafFile) + "; echo $$ > " + quoteProcessArg(rootFile) + "; wait"
			h := startProcessHarness(t, "/bin/sh", "-c", script)
			root, leaf := awaitProcessFile(t, rootFile), awaitProcessFile(t, leafFile)
			if mode == "stop" {
				h.stop(t)
			} else if err := os.Remove(h.control); err != nil {
				t.Fatal(err)
			}
			if mode == "restored" {
				awaitProcessFile(t, termFile)
				if err := os.WriteFile(h.control, nil, 0600); err != nil {
					t.Fatal(err)
				}
			}
			code := 1
			if mode == "stop" {
				code = 0
			}
			h.wait(t, code)
			assertProcessReaped(t, root)
			assertProcessReaped(t, leaf)
			output, err := os.ReadFile(h.output)
			if err != nil {
				t.Fatal(err)
			}
			if mode != "stop" && (!strings.Contains(string(output), "[process-run] process control:") || !strings.Contains(string(output), h.control)) {
				t.Fatalf("missing runtime control error: %s", output)
			}
			t.Logf("control=%s helper exit=%d; root and descendant reaped", mode, code)
		})
	}
}

func TestProcessSupervisorNaturalExitReapsSetsidDaemonAndKeepsExitCode(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "daemon")
	script := "setsid /bin/sh -c " + quoteProcessArg("trap '' TERM; echo $$ > "+quoteProcessArg(pidFile)+"; exec sleep 3600") + " >/dev/null 2>&1 & while [ ! -s " + quoteProcessArg(pidFile) + " ]; do sleep .01; done; exit 17"
	h := startProcessHarness(t, "/bin/sh", "-c", script)
	pid := awaitProcessFile(t, pidFile)
	h.wait(t, 17)
	assertProcessReaped(t, pid)
}

func TestProcessSupervisorDrainsRuntimeOrphanZombies(t *testing.T) {
	ready := filepath.Join(t.TempDir(), "ready")
	script := "i=0; while [ $i -lt 24 ]; do /bin/sh -c 'sleep .1 &' ; i=$((i+1)); done; echo $$ > " + quoteProcessArg(ready) + "; exec sleep 3600"
	h := startProcessHarness(t, "/bin/sh", "-c", script)
	awaitProcessFile(t, ready)
	end := time.Now().Add(3 * time.Second)
	for {
		children, err := processChildren(h.cmd.Process.Pid)
		if err != nil {
			t.Fatal(err)
		}
		if len(children) == 1 {
			break
		}
		if time.Now().After(end) {
			t.Fatalf("runtime orphan zombies were not drained: %+v", children)
		}
		time.Sleep(25 * time.Millisecond)
	}
	h.stop(t)
	h.wait(t, 143)
}

func TestProcessSupervisorStopsNestedPtySession(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "pty-child")
	// The child test binary invokes the real PTY wrapper. Override only its
	// helper mode via env(1), keeping the outer process-run mode unchanged.
	inner := []string{"env", "PROOTDESK_PROCESS_TEST_HELPER=pty", os.Args[0], "-test.run=^TestProcessSupervisorHelper$", "--", "24", "80", "--", "/bin/sh", "-c", "echo $$ > " + quoteProcessArg(pidFile) + "; exec sleep 3600"}
	h := startProcessHarness(t, inner...)
	pid := awaitProcessFile(t, pidFile)
	h.stop(t)
	h.wait(t, 0)
	assertProcessReaped(t, pid)
}

func processThreadFixture(t *testing.T) string {
	t.Helper()
	cc, err := exec.LookPath("cc")
	if err != nil {
		t.Skip("C compiler unavailable for leader-Z fixture")
	}
	dir := t.TempDir()
	src, binary := filepath.Join(dir, "leader.c"), filepath.Join(dir, "leader")
	code := `#include <pthread.h>
#include <stdio.h>
#include <unistd.h>
static void *worker(void *unused) { for (;;) sleep(60); return 0; }
int main(int argc, char **argv) { pthread_t t; if (pthread_create(&t, 0, worker, 0)) return 2; FILE *f=fopen(argv[1],"w"); fprintf(f,"%d\n",getpid()); fclose(f); pthread_exit(0); }
`
	if err := os.WriteFile(src, []byte(code), 0600); err != nil {
		t.Fatal(err)
	}
	if out, err := exec.Command(cc, "-pthread", "-o", binary, src).CombinedOutput(); err != nil {
		t.Fatalf("compile thread fixture: %v\n%s", err, out)
	}
	return binary
}

func TestProcessSupervisorLeaderZombieIsStillRunningUntilStop(t *testing.T) {
	binary := processThreadFixture(t)
	pidFile := filepath.Join(t.TempDir(), "pid")
	h := startProcessHarness(t, binary, pidFile)
	pid := awaitProcessFile(t, pidFile)
	time.Sleep(200 * time.Millisecond)
	select {
	case <-h.done:
		t.Fatal("leader-Z with a live worker was treated as natural process exit")
	default:
	}
	h.stop(t)
	h.wait(t, 143)
	assertProcessReaped(t, pid)
}

func TestProcessSupervisorKillsAdoptedLeaderZombieWorker(t *testing.T) {
	binary := processThreadFixture(t)
	pidFile := filepath.Join(t.TempDir(), "pid")
	script := quoteProcessArg(binary) + " " + quoteProcessArg(pidFile) + " & while [ ! -s " + quoteProcessArg(pidFile) + " ]; do sleep .01; done; sleep .1; exit 19"
	h := startProcessHarness(t, "/bin/sh", "-c", script)
	pid := awaitProcessFile(t, pidFile)
	h.wait(t, 19)
	assertProcessReaped(t, pid)
}

func TestProcessControlRejectsSymlinkAndFifo(t *testing.T) {
	dir := t.TempDir()
	target, link, fifo := filepath.Join(dir, "target"), filepath.Join(dir, "link"), filepath.Join(dir, "fifo")
	if err := os.WriteFile(target, []byte("stop\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, link); err != nil {
		t.Fatal(err)
	}
	if _, err := processStopRequested(link); err == nil {
		t.Fatal("accepted symlink stop control")
	}
	if err := syscall.Mkfifo(fifo, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := processStopRequested(fifo); err == nil {
		t.Fatal("accepted blocking FIFO stop control")
	}
}

func TestProcessStatHandlesSpacesAndClosingParentheses(t *testing.T) {
	ppid, state, err := processStat("123 (worker ) name) Z 42 123 123 0")
	if err != nil || ppid != 42 || state != 'Z' {
		t.Fatal(fmt.Sprintf("parse ppid=%d state=%c error=%v", ppid, state, err))
	}
	if _, _, err := processStat("broken"); err == nil {
		t.Fatal("accepted invalid proc stat")
	}
}

func TestSupervisorStatsMarkerLifetime(t *testing.T) {
	h := startProcessHarness(t, "sleep", "60")
	marker := h.control + ".pid"
	if got := awaitProcessFile(t, marker); got != h.cmd.Process.Pid {
		t.Fatalf("supervisor PID=%d, want %d", got, h.cmd.Process.Pid)
	}
	if info, err := os.Stat(marker); err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("marker permissions: %v %v", info, err)
	}
	h.stop(t)
	h.wait(t, 143)
	if _, err := os.Lstat(marker); !os.IsNotExist(err) {
		t.Fatalf("left stats marker: %v", err)
	}
}

func TestStatsMarkerNeverOverwritesExistingEntry(t *testing.T) {
	control := filepath.Join(t.TempDir(), "existing.control")
	if err := os.WriteFile(control+".pid", []byte("existing"), 0600); err != nil {
		t.Fatal(err)
	}
	publishSupervisorPID(control)()
	if data, err := os.ReadFile(control + ".pid"); err != nil || string(data) != "existing" {
		t.Fatalf("changed pre-existing marker: %q %v", data, err)
	}
}
