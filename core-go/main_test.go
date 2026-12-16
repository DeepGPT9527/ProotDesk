package main

import (
	"archive/tar"
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func archive(t *testing.T, headers []*tar.Header, data []string) *bytes.Buffer {
	t.Helper()
	b := new(bytes.Buffer)
	w := tar.NewWriter(b)
	for i, h := range headers {
		if e := w.WriteHeader(h); e != nil {
			t.Fatal(e)
		}
		if h.Typeflag == tar.TypeReg {
			if _, e := w.Write([]byte(data[i])); e != nil {
				t.Fatal(e)
			}
		}
	}
	if e := w.Close(); e != nil {
		t.Fatal(e)
	}
	return b
}
func TestGuestAbsoluteLink(t *testing.T) {
	r := t.TempDir()
	b := archive(t, []*tar.Header{{Name: "usr/bin", Typeflag: tar.TypeDir, Mode: 0755}, {Name: "bin", Typeflag: tar.TypeSymlink, Linkname: "/usr/bin"}, {Name: "bin/tool", Typeflag: tar.TypeReg, Mode: 0755, Size: 2}}, []string{"", "", "ok"})
	if e := extract(b, r, 100, 10); e != nil {
		t.Fatal(e)
	}
	v, e := os.ReadFile(filepath.Join(r, "usr/bin/tool"))
	if e != nil || string(v) != "ok" {
		t.Fatal(e, string(v))
	}
}
func TestTraversalRejected(t *testing.T) {
	for _, name := range []string{"../escape", "etc/../../escape"} {
		r := t.TempDir()
		b := archive(t, []*tar.Header{{Name: name, Typeflag: tar.TypeReg, Size: 1}}, []string{"x"})
		if extract(b, r, 100, 10) == nil {
			t.Fatal(name)
		}
	}
}
func TestHostLinkStaysGuest(t *testing.T) {
	host := t.TempDir()
	r := t.TempDir()
	b := archive(t, []*tar.Header{{Name: "escape", Typeflag: tar.TypeSymlink, Linkname: host}, {Name: "escape/pwn", Typeflag: tar.TypeReg, Size: 1, Mode: 0644}}, []string{"", "x"})
	if e := extract(b, r, 100, 10); e != nil {
		t.Fatal(e)
	}
	if _, e := os.Stat(filepath.Join(host, "pwn")); !os.IsNotExist(e) {
		t.Fatal("host escaped")
	}
	p, e := guestPath(r, "escape/pwn", true)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = os.Stat(p); e != nil {
		t.Fatal(e)
	}
}
func TestLinkLoop(t *testing.T) {
	r := t.TempDir()
	os.Symlink("a", filepath.Join(r, "a"))
	if _, e := guestPath(r, "a/file", false); e == nil {
		t.Fatal("loop accepted")
	}
}
func TestHardlink(t *testing.T) {
	r := t.TempDir()
	b := archive(t, []*tar.Header{{Name: "first", Typeflag: tar.TypeLink, Linkname: "later"}, {Name: "later", Typeflag: tar.TypeReg, Size: 2, Mode: 0755}}, []string{"", "ok"})
	if e := extract(b, r, 100, 10); e != nil {
		t.Fatal(e)
	}
	v, e := os.ReadFile(filepath.Join(r, "first"))
	if e != nil || string(v) != "ok" {
		t.Fatal(e)
	}
	st, _ := os.Stat(filepath.Join(r, "first"))
	if st.Mode().Perm() != 0755 {
		t.Fatal(st.Mode())
	}
}
func TestLimitsAndMissingHardlink(t *testing.T) {
	for _, h := range []*tar.Header{{Name: "big", Typeflag: tar.TypeReg, Size: 2}, {Name: "missing", Typeflag: tar.TypeLink, Linkname: "none"}} {
		b := archive(t, []*tar.Header{h}, []string{"xx"})
		if extract(b, t.TempDir(), 1, 10) == nil {
			t.Fatal("invalid archive accepted")
		}
	}
}
func TestAtomicFailure(t *testing.T) {
	d := filepath.Join(t.TempDir(), "image")
	if atomicDir(d, func(s string) error { return os.ErrInvalid }) == nil {
		t.Fatal("expected fail")
	}
	if _, e := os.Stat(d); !os.IsNotExist(e) {
		t.Fatal("partial commit")
	}
	if e := atomicDir(d, func(s string) error { return nil }); e != nil {
		t.Fatal(e)
	}
	if atomicDir(d, func(s string) error { return nil }) == nil {
		t.Fatal("overwrite accepted")
	}
}
func TestAtomicDirWithPrefixScopesCloneStaging(t *testing.T) {
	root := t.TempDir()
	dest := filepath.Join(root, "container-123")
	prefix := ".staging-clone-container-123-"
	if err := atomicDirWithPrefix(dest, prefix, func(stage string) error {
		if filepath.Base(stage) == "" || len(filepath.Base(stage)) < len(prefix) || filepath.Base(stage)[:len(prefix)] != prefix {
			t.Fatalf("unexpected staging path: %s", stage)
		}
		return os.ErrInvalid
	}); err == nil {
		t.Fatal("expected injected failure")
	}
	entries, err := os.ReadDir(root)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 0 {
		t.Fatalf("failed operation left staging entries: %v", entries)
	}
	if err := atomicDirWithPrefix(dest, prefix, func(stage string) error { return os.WriteFile(filepath.Join(stage, "ok"), []byte("ok"), 0600) }); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dest, "ok")); err != nil {
		t.Fatal(err)
	}
	if err := atomicDirWithPrefix(filepath.Join(root, "other"), "../escape-", func(string) error { return nil }); err == nil {
		t.Fatal("path-bearing staging prefix accepted")
	}
}

func TestCloneIndependentAndDistroless(t *testing.T) {
	base := t.TempDir()
	src := filepath.Join(base, "image")
	os.MkdirAll(filepath.Join(src, "rootfs"), 0700)
	os.WriteFile(filepath.Join(src, "config.json"), []byte(`{"image":"test","cmd":["/app"]}`), 0600)
	os.WriteFile(filepath.Join(src, "rootfs/app"), []byte("original"), 0755)
	os.Symlink("/app", filepath.Join(src, "rootfs/link"))
	dest := filepath.Join(base, "container")
	if e := clone(src, dest); e != nil {
		t.Fatal(e)
	}
	os.WriteFile(filepath.Join(dest, "rootfs/app"), []byte("changed"), 0755)
	b, _ := os.ReadFile(filepath.Join(src, "rootfs/app"))
	if string(b) != "original" {
		t.Fatal("shared file")
	}
	l, e := os.Readlink(filepath.Join(dest, "rootfs/link"))
	if e != nil || l != "/app" {
		t.Fatal(e)
	}
	if e := verify(filepath.Join(dest, "rootfs")); e != nil {
		t.Fatal(e)
	}
}
