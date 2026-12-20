package main

import (
	"archive/tar"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"

	"golang.org/x/sys/unix"
)

func containerBackup(manifest, target string, output io.Writer) (err error) {
	n, err := fsLoad(manifest)
	if err != nil {
		return err
	}
	defer n.close()
	f, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	progress := newBackupProgress(output, "pack", 0)
	defer func() {
		if err != nil {
			os.Remove(target)
		} else {
			progress.emit()
		}
	}()
	defer func() {
		if e := f.Close(); err == nil {
			err = e
		}
	}()
	gz := gzip.NewWriter(&backupWriter{io.MultiWriter(f, progress), fsMaxExport})
	defer func() {
		if e := gz.Close(); err == nil {
			err = e
		}
	}()
	tw := tar.NewWriter(gz)
	defer func() {
		if e := tw.Close(); err == nil {
			err = e
		}
	}()
	var budget backupBudget
	add := func(src, prefix string) error {
		return appendTarTree(tw, src, prefix, transferLimits{backupPayload, backupEntries, maxObjectDepth}, budget.admit)
	}
	for _, name := range []string{"meta.json", "config.json", "rootfs"} {
		if err = add(filepath.Join(filepath.Dir(n.Rootfs), name), name); err != nil {
			return err
		}
	}
	for i, m := range n.Mounts {
		if err = add(m.Source, fmt.Sprintf("mounts/%d", i)); err != nil {
			return err
		}
	}
	return nil
}

type backupWriter struct {
	dst       io.Writer
	remaining int64
}

func (w *backupWriter) Write(p []byte) (int, error) {
	if int64(len(p)) > w.remaining {
		return 0, errors.New("compressed backup exceeds 10 GiB")
	}
	n, e := w.dst.Write(p)
	w.remaining -= int64(n)
	return n, e
}

func appendTarTree(tw *tar.Writer, src, prefix string, limits transferLimits, admit func(*tar.Header) error) error {
	return walkNoFollow(src, limits, func(e sourceEntry) error {
		h := &tar.Header{Name: filepath.Join(prefix, e.rel), Mode: int64(e.stat.Mode & 0777), ModTime: time.Unix(e.stat.Mtim.Sec, 0)}
		switch e.stat.Mode & unix.S_IFMT {
		case unix.S_IFDIR:
			h.Typeflag = tar.TypeDir
		case unix.S_IFREG:
			h.Typeflag = tar.TypeReg
			h.Size = e.stat.Size
		case unix.S_IFLNK:
			link, err := e.readlink()
			if err != nil {
				return err
			}
			h.Typeflag = tar.TypeSymlink
			h.Linkname = link
		}
		if err := admit(h); err != nil {
			return err
		}
		if err := tw.WriteHeader(h); err != nil {
			return err
		}
		if h.Typeflag == tar.TypeReg {
			return copyEntryBytes(e, tw)
		}
		return nil
	})
}
