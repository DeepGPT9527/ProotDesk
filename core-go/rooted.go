package main

import (
	"errors"
	"fmt"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

func metadataConfig(ref, digest string, c v1.Config, root string) (Config, error) {
	cfg := Config{Image: ref, Digest: digest, Platform: "linux/arm64", Env: c.Env, Entrypoint: c.Entrypoint, Cmd: c.Cmd, WorkingDir: c.WorkingDir, ExposedPorts: []string{}, Volumes: []string{}}
	for port := range c.ExposedPorts {
		cfg.ExposedPorts = append(cfg.ExposedPorts, port)
	}
	for target := range c.Volumes {
		cfg.Volumes = append(cfg.Volumes, target)
	}
	sort.Strings(cfg.ExposedPorts)
	sort.Strings(cfg.Volumes)
	var err error
	cfg.RootfsBytes, err = treeBytes(root)
	return cfg, err
}
func treeBytes(root string) (int64, error) {
	var size int64
	err := filepath.WalkDir(root, func(p string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		st, err := os.Lstat(p)
		if err != nil {
			return err
		}
		if st.Mode().IsRegular() {
			if st.Size() > int64(^uint64(0)>>1)-size {
				return errors.New("filesystem size overflow")
			}
			size += st.Size()
		}
		return nil
	})
	return size, err
}

// copyTree copies contents without following symlinks. The root must be a real directory.
func copyTree(src, dest string) error {
	st, err := os.Lstat(src)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return errors.New("copy source is not a real directory")
	}
	return filepath.WalkDir(src, func(p string, d os.DirEntry, e error) error {
		if e != nil {
			return e
		}
		rel, e := filepath.Rel(src, p)
		if e != nil {
			return e
		}
		to := filepath.Join(dest, rel)
		st, e := os.Lstat(p)
		if e != nil {
			return e
		}
		switch {
		case st.IsDir():
			return os.MkdirAll(to, st.Mode().Perm()|0700)
		case st.Mode()&os.ModeSymlink != 0:
			link, e := os.Readlink(p)
			if e != nil {
				return e
			}
			return os.Symlink(link, to)
		case st.Mode().IsRegular():
			return copyRegular(p, to, st.Mode())
		default:
			return fmt.Errorf("unsupported volume entry: %s", rel)
		}
	})
}

// Object can be an image or a stopped container: both store their files under rootfs.
// A new volume is initialized atomically; an existing volume is never overwritten.
func initVolume(object, guest, dest string) error {
	if !strings.HasPrefix(guest, "/") || guest == "/" || strings.ContainsRune(guest, 0) {
		return errors.New("volume target must be an absolute non-root guest path")
	}
	for _, s := range strings.Split(guest, "/") {
		if s == ".." {
			return errors.New("parent traversal in volume path")
		}
	}
	root := filepath.Join(object, "rootfs")
	if err := verify(root); err != nil {
		return err
	}
	source, err := guestPath(root, guest, true)
	if err != nil {
		return err
	}
	st, err := os.Lstat(source)
	missing := os.IsNotExist(err)
	if err != nil && !missing {
		return err
	}
	if !missing && !st.IsDir() {
		return errors.New("volume source must be a directory")
	}
	return atomicDir(dest, func(stage string) error {
		event("volume", "Initializing new private volume")
		if missing {
			return nil
		}
		return copyTree(source, stage)
	})
}
