package main

import (
	"bytes"
	"encoding/json"
	"testing"
	"testing/synctest"
	"time"
)

func checkBackupProgress(t *testing.T, data []byte, stage string, total, wantLast int64) {
	t.Helper()
	previous := int64(-1)
	for _, line := range bytes.Split(bytes.TrimSuffix(data, []byte("\n")), []byte("\n")) {
		var e struct {
			Type       string `json:"type"`
			Stage      string `json:"stage"`
			Bytes      *int64 `json:"bytes"`
			TotalBytes *int64 `json:"totalBytes"`
		}
		if err := json.Unmarshal(line, &e); err != nil {
			t.Fatal(err)
		}
		if e.Type != "progress" || e.Stage != stage || e.Bytes == nil || *e.Bytes <= previous || previous == -1 && *e.Bytes != 0 {
			t.Fatalf("unexpected %s progress after %d: %s", stage, previous, line)
		}
		if total == 0 && e.TotalBytes != nil || total > 0 && (e.TotalBytes == nil || *e.TotalBytes != total) {
			t.Fatalf("unexpected total, want %d: %s", total, line)
		}
		previous = *e.Bytes
	}
	if previous != wantLast {
		t.Fatalf("%s ended at %d bytes, want %d", stage, previous, wantLast)
	}
}

func TestContainerProgressThrottlesAndFlushes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var out bytes.Buffer
		p := newBackupProgress(&out, "unpack", 102)
		for range 100 {
			p.Write([]byte{0})
		}
		checkBackupProgress(t, out.Bytes(), "unpack", 102, 0)
		time.Sleep(250 * time.Millisecond)
		p.Write([]byte{0})
		checkBackupProgress(t, out.Bytes(), "unpack", 102, 101)
		time.Sleep(250 * time.Millisecond)
		p.Write([]byte{0})
		checkBackupProgress(t, out.Bytes(), "unpack", 102, 101)
		p.emit()
		p.emit()
		checkBackupProgress(t, out.Bytes(), "unpack", 102, 102)
	})
}
