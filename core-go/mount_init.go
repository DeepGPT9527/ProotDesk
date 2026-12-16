package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
)

func mountInit(object, guest, dest, kind string) error {
	if kind != "file" && kind != "directory" {
		return errors.New("mount-init kind must be file or directory")
	}
	if !strings.HasPrefix(guest, "/") || guest == "/" || strings.ContainsRune(guest, 0) {
		return errors.New("mount guest path must be absolute and non-root")
	}
	for _, component := range strings.Split(guest, "/") {
		if component == ".." {
			return errors.New("parent traversal in mount guest path")
		}
	}
	root, err := filepath.Abs(filepath.Join(object, "rootfs"))
	if err != nil {
		return err
	}
	target, err := filepath.Abs(dest)
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(root, target)
	if err != nil {
		return err
	}
	if rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator))) {
		return errors.New("mount destination cannot be inside source rootfs")
	}
	if kind == "directory" {
		return initVolume(object, guest, dest)
	}
	if err = verify(root); err != nil {
		return err
	}
	source, err := guestPath(root, guest, true)
	if err != nil {
		return err
	}
	st, err := os.Lstat(source)
	if os.IsNotExist(err) {
		event("mount", "Initializing explicitly empty file mapping")
		return atomicPath(dest, func(payload string) error {
			f, e := os.OpenFile(payload, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
			if e != nil {
				return e
			}
			e = f.Sync()
			ce := f.Close()
			if e != nil {
				return e
			}
			return ce
		})
	}
	if err != nil {
		return err
	}
	if !st.Mode().IsRegular() {
		return errors.New("file mount source must resolve to a regular guest file")
	}
	event("mount", "Initializing file mapping from safe guest source")
	return copyPath(source, dest)
}
