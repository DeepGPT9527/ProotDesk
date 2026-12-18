package main

import (
	"archive/tar"
	"compress/gzip"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

func containerBackup(manifest, target string) (err error) {
	n, err := fsLoad(manifest)
	if err != nil {
		return err
	}
	defer n.close()
	f, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer func() {
		if err != nil {
			os.Remove(target)
		}
	}()
	defer func() {
		if e := f.Close(); err == nil {
			err = e
		}
	}()
	gz := gzip.NewWriter(f)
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
	add := func(src, prefix string) error {
		return filepath.Walk(src, func(p string, st os.FileInfo, e error) error {
			if e != nil {
				return e
			}
			rel, e := filepath.Rel(src, p)
			if e != nil {
				return e
			}
			link := ""
			if st.Mode()&os.ModeSymlink != 0 {
				link, e = os.Readlink(p)
				if e != nil {
					return e
				}
			}
			h, e := tar.FileInfoHeader(st, link)
			if e != nil {
				return e
			}
			h.Name = filepath.Join(prefix, rel)
			if e = tw.WriteHeader(h); e != nil {
				return e
			}
			if !st.Mode().IsRegular() {
				return nil
			}
			r, e := os.Open(p)
			if e != nil {
				return e
			}
			defer r.Close()
			_, e = io.CopyN(tw, r, st.Size())
			return e
		})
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
