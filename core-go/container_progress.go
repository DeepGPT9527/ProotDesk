package main

import (
	"encoding/json"
	"io"
	"time"
)

// Count compressed bytes on the file side of gzip in both directions.
type backupProgress struct {
	output      *json.Encoder
	stage       string
	total       int64
	transferred int64
	lastSent    int64
	last        time.Time
}

func newBackupProgress(output io.Writer, stage string, total int64) *backupProgress {
	p := &backupProgress{output: json.NewEncoder(output), stage: stage, total: total, lastSent: -1}
	p.emit()
	return p
}

func (p *backupProgress) Write(b []byte) (int, error) {
	p.transferred += int64(len(b))
	// The compressed reader can read ahead. Reserve the full count until
	// the archive is verified and the staged directory has been published.
	if (p.total == 0 || p.transferred < p.total) && time.Since(p.last) >= 250*time.Millisecond {
		p.emit()
	}
	return len(b), nil
}

func (p *backupProgress) emit() {
	if p.lastSent == p.transferred {
		return
	}
	// Like pull progress, these events are advisory. Only main emits the
	// command's final complete or error event.
	_ = p.output.Encode(struct {
		Type       string `json:"type"`
		Stage      string `json:"stage"`
		Bytes      int64  `json:"bytes"`
		TotalBytes int64  `json:"totalBytes,omitempty"`
	}{"progress", p.stage, p.transferred, p.total})
	p.lastSent = p.transferred
	p.last = time.Now()
}
