package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"testing"
)

func TestContainerRestoreIndependentRoundTrip(t *testing.T) {
	d := t.TempDir()
	for _, name := range []string{"rootfs", "rootfs/bin", "volume"} {
		if err := os.Mkdir(d+"/"+name, 0700); err != nil {
			t.Fatal(err)
		}
	}
	files := map[string]string{
		"meta.json":     `{"mounts":[{"kind":"directory"},{"kind":"file"}]}`,
		"config.json":   `{"image":"alpine:latest"}`,
		"rootfs/bin/sh": "executable",
		"volume/data":   "payload",
		"single":        "user file",
		"manifest":      fmt.Sprintf(`{"rootfs":"%s/rootfs","mounts":[{"source":"%s/volume","target":"/z","kind":"directory"},{"source":"%s/single","target":"/a","kind":"file"}]}`, d, d, d),
	}
	for name, value := range files {
		if err := os.WriteFile(d+"/"+name, []byte(value), 0700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink("/bin/sh", d+"/rootfs/shell"); err != nil {
		t.Fatal(err)
	}
	var pack, unpack bytes.Buffer
	if err := containerBackup(d+"/manifest", d+"/archive", &pack); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(d + "/archive")
	if err != nil {
		t.Fatal(err)
	}
	checkBackupProgress(t, pack.Bytes(), "pack", 0, info.Size())
	if err := containerRestore(d+"/archive", d+"/new", &unpack); err != nil {
		t.Fatal(err)
	}
	checkBackupProgress(t, unpack.Bytes(), "unpack", info.Size(), info.Size())
	for name, source := range map[string]string{"rootfs/bin/sh": "rootfs/bin/sh", "meta.json": "meta.json", "config.json": "config.json", "mounts/0/data": "volume/data", "mounts/1": "single"} {
		b, e := os.ReadFile(d + "/new/" + name)
		if e != nil || string(b) != files[source] {
			t.Fatalf("%s: %v %q", name, e, b)
		}
	}
	if s, e := os.Readlink(d + "/new/rootfs/shell"); e != nil || s != "/bin/sh" {
		t.Fatal(e, s)
	}
	if st, e := os.Stat(d + "/new/rootfs/bin/sh"); e != nil || st.Mode().Perm() != 0700 {
		t.Fatal("mode", e)
	}
	if err := containerRestore(d+"/archive", d+"/new", io.Discard); err == nil {
		t.Fatal("overwrote existing destination")
	}
	if err := os.WriteFile(d+"/new/mounts/0/data", []byte("changed"), 0600); err != nil {
		t.Fatal(err)
	}
	if b, e := os.ReadFile(d + "/volume/data"); e != nil || string(b) != "payload" {
		t.Fatal("mutated original", e)
	}
}

func TestContainerRestoreRejectsMalformedArchives(t *testing.T) {
	d := t.TempDir()
	makeArchive := func(meta string, extra ...tar.Header) []byte {
		var b bytes.Buffer
		gz := gzip.NewWriter(&b)
		tw := tar.NewWriter(gz)
		for name, value := range map[string]string{"meta.json": meta, "config.json": "{}"} {
			if e := tw.WriteHeader(&tar.Header{Name: name, Typeflag: tar.TypeReg, Size: int64(len(value))}); e != nil {
				t.Fatal(e)
			}
			if _, e := tw.Write([]byte(value)); e != nil {
				t.Fatal(e)
			}
		}
		for _, h := range append([]tar.Header{{Name: "rootfs", Typeflag: tar.TypeDir, Mode: 0700}, {Name: "rootfs/data", Typeflag: tar.TypeReg}}, extra...) {
			if e := tw.WriteHeader(&h); e != nil {
				t.Fatal(e)
			}
		}
		if e := tw.Close(); e != nil {
			t.Fatal(e)
		}
		if e := gz.Close(); e != nil {
			t.Fatal(e)
		}
		return b.Bytes()
	}
	const empty = `{"mounts":[]}`
	ok := makeArchive(empty)
	badCRC := bytes.Clone(ok)
	badCRC[len(ok)-8] ^= 1
	for name, data := range map[string][]byte{
		"crc":             badCRC,
		"truncated":       ok[:len(ok)-2],
		"concatenated":    append(bytes.Clone(ok), ok...),
		"malformedJSON":   makeArchive("null"),
		"missingMount":    makeArchive(`{"mounts":[{}]}`),
		"extraMount":      makeArchive(empty, tar.Header{Name: "mounts/0", Typeflag: tar.TypeReg}),
		"mismatchedMount": makeArchive(`{"mounts":[{"kind":"file"}]}`, tar.Header{Name: "mounts/0", Typeflag: tar.TypeDir}),
		"traversal":       makeArchive(empty, tar.Header{Name: "rootfs/../../escaped", Typeflag: tar.TypeReg}),
		"duplicate":       makeArchive(empty, tar.Header{Name: "rootfs/data", Typeflag: tar.TypeReg}),
		"unexpected":      makeArchive(empty, tar.Header{Name: "manifest.json", Typeflag: tar.TypeReg}),
		"symlinkParent":   makeArchive(empty, tar.Header{Name: "rootfs/link", Typeflag: tar.TypeSymlink, Linkname: d}, tar.Header{Name: "rootfs/link/escaped", Typeflag: tar.TypeReg}),
		"hardlink":        makeArchive(empty, tar.Header{Name: "rootfs/bad", Typeflag: tar.TypeLink, Linkname: "meta.json"}),
	} {
		t.Run(name, func(t *testing.T) {
			if e := os.WriteFile(d+"/archive", data, 0600); e != nil {
				t.Fatal(e)
			}
			var output bytes.Buffer
			if e := containerRestore(d+"/archive", d+"/new", &output); e == nil {
				t.Fatal("invalid archive accepted")
			}
			// These tiny archives fit in one buffered read, but even a full
			// read must not report 100% before CRC and metadata checks pass.
			checkBackupProgress(t, output.Bytes(), "unpack", int64(len(data)), 0)
			files, e := filepath.Glob(d + "/*")
			if e != nil || len(files) != 1 || files[0] != d+"/archive" {
				t.Fatal("unexpected residue", files, e)
			}
		})
	}
}
