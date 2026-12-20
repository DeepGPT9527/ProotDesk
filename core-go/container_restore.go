package main

import (
	"archive/tar"
	"bufio"
	"compress/gzip"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

const (
	backupPayload int64 = 32 << 30
	backupEntries       = 1_000_000
	backupJSON          = 4 << 20
)

type backupBudget struct {
	count int
	bytes int64
}

func (b *backupBudget) admit(h *tar.Header) error {
	b.count++
	if b.count > backupEntries || h.Size < 0 || h.Size > backupPayload-b.bytes {
		return errors.New("container backup exceeds file count or size limit")
	}
	b.bytes += h.Size
	name := h.Name
	if name == "" || name == "." || path.IsAbs(name) || path.Clean(name) != name || strings.ContainsRune(name, 0) || len(name) > 4096 || strings.Count(name, "/") > maxObjectDepth+1 {
		return errors.New("invalid container backup path")
	}
	if h.Typeflag != tar.TypeDir && h.Typeflag != tar.TypeReg && h.Typeflag != tar.TypeSymlink || h.Typeflag != tar.TypeReg && h.Size != 0 {
		return errors.New("unsupported container backup entry")
	}
	switch {
	case name == "config.json" || name == "meta.json":
		if h.Typeflag != tar.TypeReg || h.Size > backupJSON {
			return errors.New("invalid container backup JSON file")
		}
	case name == "rootfs":
		if h.Typeflag != tar.TypeDir {
			return errors.New("expected rootfs directory")
		}
	case strings.HasPrefix(name, "rootfs/"):
	case strings.HasPrefix(name, "mounts/"):
		idx, _, nested := strings.Cut(strings.TrimPrefix(name, "mounts/"), "/")
		n, err := strconv.Atoi(idx)
		if err != nil || n < 0 || n >= 512 || strconv.Itoa(n) != idx || !nested && h.Typeflag == tar.TypeSymlink {
			return errors.New("invalid container backup mount")
		}
	default:
		return errors.New("unexpected entry in container backup")
	}
	return nil
}

func containerRestore(archive, target string, output io.Writer) error {
	abs, err := filepath.Abs(archive)
	if err != nil {
		return err
	}
	f, st, err := fsRegularHost(abs, fsMaxExport)
	if err != nil {
		return err
	}
	defer f.Close()
	progress := newBackupProgress(output, "unpack", st.Size)
	err = atomicStagedPath(target, func(stage string) (string, error) {
		return stage, unpackContainer(io.TeeReader(f, progress), stage)
	}, renameNewPath)
	if err == nil {
		progress.emit()
	}
	return err
}

type backupDirectory struct {
	name     string
	mode     os.FileMode
	modified time.Time
}

func unpackContainer(input io.Reader, stage string) error {
	compressed := bufio.NewReader(input)
	gz, err := gzip.NewReader(compressed)
	if err != nil {
		return err
	}
	defer gz.Close()
	gz.Multistream(false)
	stream := &io.LimitedReader{R: gz, N: backupPayload + (8 << 30)}
	tr := tar.NewReader(stream)
	if err = os.Mkdir(filepath.Join(stage, "mounts"), 0700); err != nil {
		return err
	}

	// Both generations of the backup writer walk each source depth first.
	// Only open directory ancestors are valid parents. A link is never pushed
	// onto this stack, so even guest-absolute symlinks remain inert on disk.
	var dirs []backupDirectory
	closeUntil := func(parent string) error {
		for len(dirs) > 0 {
			d := dirs[len(dirs)-1]
			if d.name == parent {
				return nil
			}
			dirs = dirs[:len(dirs)-1]
			p := filepath.Join(stage, d.name)
			if err := os.Chtimes(p, d.modified, d.modified); err != nil {
				return err
			}
			if err := os.Chmod(p, d.mode); err != nil {
				return err
			}
		}
		if parent != "." && parent != "mounts" {
			return errors.New("missing or unsafe container backup parent directory")
		}
		return nil
	}
	var budget backupBudget
	var padding int64
	for {
		before := stream.N
		h, e := tr.Next()
		if e == io.EOF {
			// archive/tar also accepts EOF without the two final zero blocks.
			if before-stream.N != padding+1024 || stream.N == 0 {
				return errors.New("incomplete container backup")
			}
			break
		}
		if e != nil {
			return e
		}
		if e = budget.admit(h); e != nil {
			return e
		}
		padding = (-h.Size) & 511
		if e = closeUntil(path.Dir(h.Name)); e != nil {
			return e
		}
		p := filepath.Join(stage, h.Name)
		mode := os.FileMode(h.Mode) & 0777
		switch h.Typeflag {
		case tar.TypeDir:
			if e = os.Mkdir(p, 0700); e != nil {
				return e
			}
			dirs = append(dirs, backupDirectory{h.Name, mode, h.ModTime})
		case tar.TypeSymlink:
			if e = os.Symlink(h.Linkname, p); e != nil {
				return e
			}
			ts := unix.NsecToTimespec(h.ModTime.UnixNano())
			if e = unix.UtimesNanoAt(unix.AT_FDCWD, p, []unix.Timespec{ts, ts}, unix.AT_SYMLINK_NOFOLLOW); e != nil {
				return e
			}
		case tar.TypeReg:
			if h.Name == "meta.json" || h.Name == "config.json" {
				mode = 0600
			}
			if e = restoreRegular(p, tr, h, mode); e != nil {
				return e
			}
		}
	}
	// Reading to gzip EOF verifies CRC and uncompressed length. Do not accept
	// concatenated members or data appended beyond the tar end markers.
	var extra [1]byte
	if n, e := gz.Read(extra[:]); n != 0 || e != io.EOF {
		return errors.New("corrupt or trailing container backup data")
	}
	if _, e := compressed.ReadByte(); e != io.EOF {
		return errors.New("trailing container backup stream")
	}
	if err = closeUntil("."); err != nil {
		return err
	}
	if err = verify(filepath.Join(stage, "rootfs")); err != nil {
		return err
	}
	return checkBackupMetadata(stage)
}

func restoreRegular(p string, r io.Reader, h *tar.Header, mode os.FileMode) error {
	f, err := os.OpenFile(p, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = io.CopyN(f, r, h.Size)
	if err == nil {
		err = f.Chmod(mode)
	}
	ce := f.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	return os.Chtimes(p, h.ModTime, h.ModTime)
}

func checkBackupMetadata(stage string) error {
	var mounts []struct {
		Kind string `json:"kind"`
	}
	for _, name := range []string{"config.json", "meta.json"} {
		data, err := os.ReadFile(filepath.Join(stage, name))
		if err != nil {
			return err
		}
		var obj map[string]json.RawMessage
		if json.Unmarshal(data, &obj) != nil || obj == nil {
			return fmt.Errorf("invalid container backup %s", name)
		}
		if name == "meta.json" {
			raw, ok := obj["mounts"]
			if !ok {
				raw = json.RawMessage(`[{}]`)
			} // legacy implicit /data
			if json.Unmarshal(raw, &mounts) != nil || mounts == nil {
				return errors.New("invalid container mount metadata")
			}
		}
	}
	entries, err := os.ReadDir(filepath.Join(stage, "mounts"))
	if err != nil {
		return err
	}
	if len(entries) != len(mounts) {
		return errors.New("container backup mount count mismatch")
	}
	for i, m := range mounts {
		st, err := os.Lstat(filepath.Join(stage, "mounts", strconv.Itoa(i)))
		if err != nil {
			return err
		}
		if !((m.Kind == "" || m.Kind == "directory") && st.IsDir() || m.Kind == "file" && st.Mode().IsRegular()) {
			return errors.New("container backup mount type mismatch")
		}
	}
	return nil
}
