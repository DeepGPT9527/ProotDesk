package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

type terminalWriteFunc func([]byte) (int, error)

func (f terminalWriteFunc) Write(p []byte) (int, error) { return f(p) }

func TestTerminalFullWriter(t *testing.T) {
	t.Run("short successful writes", func(t *testing.T) {
		var output bytes.Buffer
		writer := terminalFullWriter{terminalWriteFunc(func(p []byte) (int, error) {
			return output.Write(p[:min(3, len(p))])
		})}
		n, err := writer.Write([]byte("UTF8-输入-paste"))
		if err != nil || n != output.Len() || output.String() != "UTF8-输入-paste" {
			t.Fatalf("write=%d, %v, output=%q", n, err, output.String())
		}
	})
	t.Run("no progress fails", func(t *testing.T) {
		n, err := (terminalFullWriter{terminalWriteFunc(func([]byte) (int, error) { return 0, nil })}).Write([]byte("input"))
		if n != 0 || !errors.Is(err, io.ErrShortWrite) {
			t.Fatalf("write=%d, %v", n, err)
		}
	})
	t.Run("never retries partial error", func(t *testing.T) {
		calls := 0
		failure := errors.New("write failed")
		n, err := (terminalFullWriter{terminalWriteFunc(func([]byte) (int, error) {
			calls++
			return 2, failure
		})}).Write([]byte("input"))
		if n != 2 || !errors.Is(err, failure) || calls != 1 {
			t.Fatalf("write=%d, %v, calls=%d", n, err, calls)
		}
	})
}

func TestTerminalRequestIDValidation(t *testing.T) {
	for _, line := range []string{
		`{"type":"input","requestId":-1,"dataBase64":"YQ=="}`,
		`{"type":"input","requestId":null,"dataBase64":"YQ=="}`,
		`{"type":"input","requestId":"1","dataBase64":"YQ=="}`,
		`{"type":"input","requestId":1.5,"dataBase64":"YQ=="}`,
		`{"type":"input","requestId":9223372036854775808,"dataBase64":"YQ=="}`,
		`{"type":"input","requestId":1,"unknown":1,"dataBase64":"YQ=="}`,
		`{"type":"resize","rows":24,"cols":80,"requestId":0}`,
		`{"type":"resize","rows":24,"cols":80,"requestId":1}`,
		`{"type":"close","requestId":0}`,
		`{"type":"close","requestId":null}`,
	} {
		if _, _, err := terminalDecode([]byte(line)); err == nil {
			t.Fatalf("accepted invalid frame: %s", line)
		}
	}
	for _, line := range []string{
		`{"type":"input","dataBase64":"YQ=="}`,
		`{"type":"input","requestId":0,"dataBase64":"YQ=="}`,
		`{"type":"input","requestId":9223372036854775807,"dataBase64":"YQ=="}`,
	} {
		if _, data, err := terminalDecode([]byte(line)); err != nil || string(data) != "a" {
			t.Fatalf("legacy/tagged frame rejected: %v, %q", err, data)
		}
	}
}

// Run a real child using a raw PTY so large paste and Unicode input can be
// compared byte-for-byte without canonical line limits or echo false positives.
func TestTerminalRoundTripChild(t *testing.T) {
	if len(os.Args) < 2 || os.Args[len(os.Args)-1] != "pty-roundtrip-child" {
		return
	}
	fd := int(os.Stdin.Fd())
	term, err := unix.IoctlGetTermios(fd, unix.TCGETS)
	if err != nil {
		os.Exit(91)
	}
	term.Iflag &^= unix.IGNBRK | unix.BRKINT | unix.PARMRK | unix.ISTRIP | unix.INLCR | unix.IGNCR | unix.ICRNL | unix.IXON
	term.Oflag &^= unix.OPOST
	term.Lflag &^= unix.ECHO | unix.ECHONL | unix.ICANON | unix.ISIG | unix.IEXTEN
	term.Cflag = (term.Cflag &^ (unix.CSIZE | unix.PARENB)) | unix.CS8
	term.Cc[unix.VMIN], term.Cc[unix.VTIME] = 1, 0
	if err = unix.IoctlSetTermios(fd, unix.TCSETS, term); err != nil {
		os.Exit(92)
	}
	fmt.Println("ROUNDTRIP_READY")
	size, err := strconv.Atoi(os.Args[len(os.Args)-2])
	if err != nil {
		os.Exit(93)
	}
	data := make([]byte, size)
	if _, err = io.ReadFull(os.Stdin, data); err != nil {
		os.Exit(94)
	}
	fmt.Printf("ROUNDTRIP_HASH:%x\n", sha256.Sum256(data))
	os.Exit(0)
}

func TestTerminalRealPTYInputAcceptedRoundTrip(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	legacy := "legacy-prefix:"
	parts := []string{"中文输入/换行\n", strings.Repeat("粘贴-paste-0123456789\n", 8192)}
	payload := legacy + strings.Join(parts, "")
	h := testTerminal(t, exe, "-test.run=^TestTerminalRoundTripChild$", "--", strconv.Itoa(len(payload)), "pty-roundtrip-child")
	h.until(t, "ROUNDTRIP_READY")
	h.input(t, legacy) // Old Android clients receive no unsolicited input receipts.
	for i, part := range parts {
		h.send(t, terminalFrame{Type: "input", RequestID: int64(i + 1), DataBase64: base64.StdEncoding.EncodeToString([]byte(part))})
	}
	var receipts []int64
	for {
		e := h.next(t)
		switch e["type"] {
		case "output":
			b, err := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
			if err != nil {
				t.Fatal(err)
			}
			h.text += string(b)
		case "input-accepted":
			id := int64(e["requestId"].(float64))
			if len(receipts) >= len(parts) || id != int64(len(receipts)+1) || e["bytes"] != float64(len(parts[id-1])) {
				t.Fatalf("unexpected/out-of-order receipt: %v after %v", e, receipts)
			}
			receipts = append(receipts, id)
		case "error":
			t.Fatal(e)
		case "exit":
			want := fmt.Sprintf("ROUNDTRIP_HASH:%x", sha256.Sum256([]byte(payload)))
			if e["exitCode"] != float64(0) || len(receipts) != len(parts) || !strings.Contains(h.text, want) {
				t.Fatalf("roundtrip failed: %v receipts=%v output=%q want=%q", e, receipts, h.text, want)
			}
			return
		default:
			t.Fatalf("unexpected terminal event: %v", e)
		}
	}
}

func TestTerminalInputReceiptsPrecedeCloseExit(t *testing.T) {
	h := testTerminal(t, terminalTestShell(t), "-c", "sleep 30")
	for i := int64(1); i <= 20; i++ {
		h.send(t, terminalFrame{Type: "input", RequestID: i, DataBase64: "YQ=="})
	}
	h.send(t, terminalFrame{Type: "close"})
	var count int64
	for {
		e := h.next(t)
		switch e["type"] {
		case "input-accepted":
			count++
			if e["requestId"] != float64(count) || e["bytes"] != float64(1) {
				t.Fatalf("out-of-order/duplicate receipt: %v after %d", e, count)
			}
		case "exit":
			if count != 20 {
				t.Fatalf("close exit lost successful input receipts: %d", count)
			}
			return
		case "error":
			t.Fatal(e)
		}
	}
}

func TestTerminalNestedSupervisorInputReceiptRoundTrip(t *testing.T) {
	inner := []string{"env", "PROOTDESK_PROCESS_TEST_HELPER=pty", os.Args[0], "-test.run=^TestProcessSupervisorHelper$", "--", "24", "80", "--", terminalTestShell(t), "-c",
		"stty -echo; printf 'NESTED_%s\\n' READY; IFS= read -r input; printf 'RESULT:%s\\n' \"$input\""}
	h := startProcessHarness(t, inner...)
	until := time.Now().Add(5 * time.Second)
	for {
		output, err := os.ReadFile(h.output)
		if err != nil {
			t.Fatal(err)
		}
		decoder := json.NewDecoder(bytes.NewReader(output))
		var readyOutput strings.Builder
		for {
			var e map[string]any
			if decoder.Decode(&e) != nil {
				break
			}
			if e["type"] == "output" {
				b, _ := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
				readyOutput.Write(b)
			}
		}
		if strings.Contains(readyOutput.String(), "NESTED_READY") {
			break
		}
		if time.Now().After(until) {
			t.Fatalf("nested PTY not ready: %s", output)
		}
		time.Sleep(10 * time.Millisecond)
	}
	data := "嵌套链-PTY-输入\n"
	if err := json.NewEncoder(h.stdin).Encode(terminalFrame{Type: "input", RequestID: 7, DataBase64: base64.StdEncoding.EncodeToString([]byte(data))}); err != nil {
		t.Fatal(err)
	}
	h.wait(t, 0)
	output, err := os.ReadFile(h.output)
	if err != nil {
		t.Fatal(err)
	}
	decoder := json.NewDecoder(bytes.NewReader(output))
	var transcript strings.Builder
	ack, exited := false, false
	for {
		var e map[string]any
		if err := decoder.Decode(&e); err == io.EOF {
			break
		} else if err != nil {
			t.Fatalf("nested transport emitted invalid JSONL: %v output=%s", err, output)
		}
		switch e["type"] {
		case "input-accepted":
			if ack || exited || e["requestId"] != float64(7) || e["bytes"] != float64(len(data)) {
				t.Fatalf("bad nested receipt: %v", e)
			}
			ack = true
		case "output":
			b, err := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
			if err != nil {
				t.Fatal(err)
			}
			transcript.Write(b)
		case "exit":
			if !ack || e["exitCode"] != float64(0) {
				t.Fatalf("nested child exited before ACK: %v", e)
			}
			exited = true
		case "error":
			t.Fatal(e)
		}
	}
	if !ack || !exited || !strings.Contains(transcript.String(), "RESULT:"+strings.TrimSuffix(data, "\n")) {
		t.Fatalf("nested PTY roundtrip failed: ack=%v exit=%v output=%q", ack, exited, transcript.String())
	}
}

func TestTerminalJSONOutputCompletesShortWrites(t *testing.T) {
	var output bytes.Buffer
	writer := terminalWriteFunc(func(p []byte) (int, error) { return output.Write(p[:min(5, len(p))]) })
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ir, iw := io.Pipe()
	defer iw.Close()
	if err := terminalRun(ctx, 24, 80, []string{terminalTestShell(t), "-c", "printf 'SHORT_%s\\n' OUTPUT"}, ir, writer); err != nil {
		t.Fatal(err)
	}
	decoder := json.NewDecoder(&output)
	var transcript strings.Builder
	ready, exited := false, false
	for {
		var e map[string]any
		if err := decoder.Decode(&e); err == io.EOF {
			break
		} else if err != nil {
			t.Fatal(err)
		}
		switch e["type"] {
		case "ready":
			ready = true
		case "output":
			b, err := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
			if err != nil {
				t.Fatal(err)
			}
			transcript.Write(b)
		case "exit":
			exited = e["exitCode"] == float64(0)
		default:
			t.Fatalf("unexpected event: %v", e)
		}
	}
	if !ready || !exited || !strings.Contains(transcript.String(), "SHORT_OUTPUT") {
		t.Fatalf("incomplete output: ready=%v exit=%v text=%q", ready, exited, transcript.String())
	}
}

func TestTerminalProtectedInputChecksEchoWithoutClosingSession(t *testing.T) {
	h := testTerminal(t, terminalTestShell(t), "-c", `stty echo icanon icrnl; echo VISIBLE; IFS= read -r first
test "$first" = ok || exit 10
stty -echo -icanon; echo RAW; IFS= read -r second
test "$second" = next || exit 11
stty icanon -echo; echo PRIVATE; IFS= read -r third
test "$third" = hidden || exit 12
echo SUCCESS`)
	for i, stage := range []string{"VISIBLE", "RAW"} {
		h.until(t, stage)
		h.send(t, terminalFrame{Type: "protected-input", RequestID: int64(i + 1), DataBase64: "aGlkZGVuDQ=="})
		e := h.next(t)
		if e["type"] != "input-refused" || e["requestId"] != float64(i+1) || e["bytes"] != float64(0) {
			t.Fatalf("expected refusal, got %v", e)
		}
		h.input(t, []string{"ok\r", "next\r"}[i])
	}
	h.until(t, "PRIVATE")
	h.send(t, terminalFrame{Type: "protected-input", RequestID: 3, DataBase64: "aGlkZGVuDQ=="})
	ack := false
	for {
		e := h.next(t)
		switch e["type"] {
		case "output":
			data, err := base64.StdEncoding.DecodeString(e["dataBase64"].(string))
			if err != nil {
				t.Fatal(err)
			}
			h.text += string(data)
		case "input-accepted":
			ack = e["requestId"] == float64(3) && e["bytes"] == float64(7)
		case "exit":
			if !ack || e["exitCode"] != float64(0) || !strings.Contains(h.text, "SUCCESS") || strings.Contains(h.text, "hidden") {
				t.Fatal("protected line was not delivered privately")
			}
			return
		default:
			t.Fatalf("unexpected PTY event %v", e)
		}
	}
}

func TestTerminalProtectedInputRequiresBoundedAcknowledgedSingleLine(t *testing.T) {
	for _, data := range []string{"", "\r", "abc", "one\rtwo\r", "a\x7fb\r", "x\x03\r", "a\u0085b\r", string([]byte{0xff, '\r'}), strings.Repeat("z", 4096) + "\r"} {
		frame, _ := json.Marshal(terminalFrame{Type: "protected-input", RequestID: 1, DataBase64: base64.StdEncoding.EncodeToString([]byte(data))})
		if _, _, err := terminalDecode(frame); err == nil {
			t.Fatal("accepted invalid protected input")
		}
	}
	if _, _, err := terminalDecode([]byte(`{"type":"protected-input","dataBase64":"YQ0="}`)); err == nil {
		t.Fatal("accepted protected input without request ID")
	}
}
