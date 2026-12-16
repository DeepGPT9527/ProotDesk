package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type fsFixture struct {
	base, root, vol, nested, mapped, manifest, payload string
	n                                                  *fsNamespace
}

func fsTestFixture(t *testing.T) *fsFixture {
	t.Helper()
	b := canonicalTempDir(t)
	f := &fsFixture{base: b, root: filepath.Join(b, "rootfs"), vol: filepath.Join(b, "volume"), nested: filepath.Join(b, "nested-volume"), mapped: filepath.Join(b, "mapped-file"), manifest: filepath.Join(b, "namespace.json"), payload: filepath.Join(b, "input")}
	for _, p := range []string{f.root, f.vol, f.nested, filepath.Join(f.root, "dir"), filepath.Join(f.root, "proc"), filepath.Join(f.root, "sys"), filepath.Join(f.root, "dev")} {
		if e := os.Mkdir(p, 0755); e != nil {
			t.Fatal(e)
		}
	}
	for p, s := range map[string]string{filepath.Join(f.root, "dir/plain"): "root data", filepath.Join(f.vol, "data"): "volume data", filepath.Join(f.nested, "data"): "nested data", f.mapped: "file mapping", f.payload: "replacement"} {
		if e := os.WriteFile(p, []byte(s), 0640); e != nil {
			t.Fatal(e)
		}
	}
	mounts := []fsMount{{Target: "/vol", Source: f.vol, Kind: "directory"}, {Target: "/vol/sub/deep", Source: f.nested, Kind: "directory"}, {Target: "/missing/deep/file", Source: f.mapped, Kind: "file"}}
	f.save(t, mounts)
	n, e := fsLoad(f.manifest)
	if e != nil {
		t.Fatal(e)
	}
	f.n = n
	t.Cleanup(func() { f.n.close() })
	return f
}
func (f *fsFixture) save(t *testing.T, mounts []fsMount) {
	t.Helper()
	b, e := json.Marshal(fsNamespace{Rootfs: f.root, Mounts: mounts})
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(f.manifest, b, 0600); e != nil {
		t.Fatal(e)
	}
}
func fsSHA(s string) string { v := sha256.Sum256([]byte(s)); return hex.EncodeToString(v[:]) }
func fsMustReject(t *testing.T, result map[string]any, e error) {
	t.Helper()
	if e == nil || result != nil {
		t.Fatalf("unsafe operation succeeded: %v %v", result, e)
	}
}
func fsReadFixture(t *testing.T, f *fsFixture, p, want string, max int64) map[string]any {
	t.Helper()
	out := filepath.Join(f.base, fmt.Sprintf("export-%d", time.Now().UnixNano()))
	r, e := f.n.read(p, out, max)
	if e != nil {
		t.Fatal(p, e)
	}
	expected := []byte(want)
	if int64(len(expected)) > max {
		expected = expected[:max]
	}
	assertBlob(t, out, expected)
	if r["sha256"] != fsSHA(want) || r["size"] != int64(len(want)) || r["truncated"] != (int64(len(want)) > max) {
		t.Fatal(r)
	}
	return r
}
func TestFSListSkipsInvalidUTF8BeforePaginationAndPreservesReplacementRune(t *testing.T) {
	f := fsTestFixture(t)
	write := func(name string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(f.root, "dir", name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	write("file-\ufffd")
	page, err := f.n.list("/dir", 0, 1)
	if err != nil {
		t.Fatal(err)
	}
	entries := page["entries"].([]fsEntry)
	if len(entries) != 1 || entries[0].Path != "/dir/file-\ufffd" || page["nextOffset"] != 1 || page["skippedNonUtf8"] != 0 {
		t.Fatalf("unexpected first page: %v", page)
	}
	write("file-\xfe")
	write("file-\xff")
	for offset, want := range []string{"/dir/file-\ufffd", "/dir/plain"} {
		page, err = f.n.list("/dir", offset, 1)
		if err != nil {
			t.Fatal(err)
		}
		var next any
		if offset == 0 {
			next = 1
		}
		entries = page["entries"].([]fsEntry)
		if len(entries) != 1 || entries[0].Path != want || page["nextOffset"] != next ||
			page["total"] != 2 || page["skippedNonUtf8"] != 2 {
			t.Fatalf("unexpected page at offset %d: %v", offset, page)
		}
	}
}

func TestFSListPageContinuity(t *testing.T) {
	f := fsTestFixture(t)
	dir := filepath.Join(f.root, "pages")
	if err := os.Mkdir(dir, 0755); err != nil {
		t.Fatal(err)
	}
	const total = 602
	for i := total - 1; i >= 0; i-- {
		if err := os.WriteFile(filepath.Join(dir, fmt.Sprintf("%03d", i)), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	offset := 0
	for _, limit := range []int{1, 100, 500, 100} {
		page, err := f.n.list("/pages", offset, limit)
		if err != nil {
			t.Fatal(err)
		}
		entries := page["entries"].([]fsEntry)
		if page["total"] != total || len(entries) != min(limit, total-offset) {
			t.Fatalf("offset %d: total=%v, count=%d", offset, page["total"], len(entries))
		}
		for _, entry := range entries {
			if entry.Name != fmt.Sprintf("%03d", offset) {
				t.Fatalf("offset %d: unexpected entry %q", offset, entry.Name)
			}
			offset++
		}
		if offset == total {
			if page["nextOffset"] != nil {
				t.Fatalf("unexpected final nextOffset %v", page["nextOffset"])
			}
		} else if page["nextOffset"] != offset {
			t.Fatalf("expected nextOffset %d, got %v", offset, page["nextOffset"])
		}
	}
	if offset != total {
		t.Fatalf("read %d of %d entries", offset, total)
	}
}

func TestFSOverlayMergedListAndPagination(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.list("/", 0, 2)
	if e != nil {
		t.Fatal(e)
	}
	entries := r["entries"].([]fsEntry)
	if r["total"] != 3 || r["nextOffset"] != 2 || len(entries) != 2 || entries[0].Name != "dir" || entries[1].Name != "missing" || !entries[1].Mounted {
		t.Fatal(r)
	}
	r, e = f.n.list("/", 2, 500)
	if e != nil {
		t.Fatal(e)
	}
	if r["nextOffset"] != nil || r["entries"].([]fsEntry)[0].Name != "vol" {
		t.Fatal(r)
	}
	r, e = f.n.list("/missing", 0, 100)
	if e != nil || r["entries"].([]fsEntry)[0].Name != "deep" {
		t.Fatal(r, e)
	}
	r, e = f.n.list("/vol", 0, 100)
	if e != nil {
		t.Fatal(e)
	}
	entries = r["entries"].([]fsEntry)
	if len(entries) != 2 || entries[0].Name != "data" || entries[1].Name != "sub" || !entries[1].Mounted {
		t.Fatal(r)
	}
	r, e = f.n.list("/", 100, 1)
	if e != nil || len(r["entries"].([]fsEntry)) != 0 || r["nextOffset"] != nil {
		t.Fatal(r, e)
	}
}
func TestFSOverlayLongestMountAndRawRead(t *testing.T) {
	f := fsTestFixture(t)
	fsReadFixture(t, f, "/dir/plain", "root data", 3)
	fsReadFixture(t, f, "/vol/data", "volume data", fsMaxExport)
	fsReadFixture(t, f, "/vol/sub/deep/data", "nested data", fsMaxExport)
	fsReadFixture(t, f, "/missing/deep/file", "file mapping", 0)
}
func TestFSGuestAbsoluteRelativeLinksAndDotDot(t *testing.T) {
	f := fsTestFixture(t)
	for p, s := range map[string]string{"absolute": "/vol/data", "relative": "../vol/data", "parent": "/vol/sub/deep", "hostescape": f.mapped, "system": "/proc/self/environ"} {
		if e := os.Symlink(s, filepath.Join(f.root, "dir", p)); e != nil {
			t.Fatal(e)
		}
	}
	fsReadFixture(t, f, "/dir/absolute", "volume data", fsMaxExport)
	fsReadFixture(t, f, "/dir/relative", "volume data", fsMaxExport)
	fsReadFixture(t, f, "/dir/parent/../deep/data", "nested data", fsMaxExport)
	r, e := f.n.read("/dir/hostescape", filepath.Join(f.base, "should-not-exist"), 100)
	fsMustReject(t, r, e)
	r, e = f.n.read("/dir/system", filepath.Join(f.base, "forbidden"), 100)
	fsMustReject(t, r, e)
	r, e = f.n.list("/dir", 0, 100)
	if e != nil {
		t.Fatal(e)
	}
	found := false
	for _, entry := range r["entries"].([]fsEntry) {
		if entry.Name == "absolute" {
			found = entry.Kind == "symlink"
		}
	}
	if !found {
		t.Fatal("list followed final symlink")
	}
}
func TestFSSymlinkFortyHopBoundary(t *testing.T) {
	f := fsTestFixture(t)
	for i := 1; i <= 41; i++ {
		target := fmt.Sprintf("s%d", i-1)
		if i == 1 {
			target = "dir/plain"
		}
		if e := os.Symlink(target, filepath.Join(f.root, fmt.Sprintf("s%d", i))); e != nil {
			t.Fatal(e)
		}
	}
	fsReadFixture(t, f, "/s40", "root data", 100)
	r, e := f.n.read("/s41", filepath.Join(f.base, "out"), 100)
	fsMustReject(t, r, e)
}
func TestFSWriteCreateReplaceCASAndMode(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.write("/dir/new", f.payload, false, "-")
	if e != nil || r["sha256"] != fsSHA("replacement") {
		t.Fatal(r, e)
	}
	assertBlob(t, filepath.Join(f.root, "dir/new"), []byte("replacement"))
	r, e = f.n.write("/dir/new", f.payload, false, "-")
	fsMustReject(t, r, e)
	r, e = f.n.write("/dir/plain", f.payload, true, strings.Repeat("0", 64))
	fsMustReject(t, r, e)
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("root data"))
	if e = unix.Chmod(filepath.Join(f.root, "dir/plain"), 0751); e != nil {
		t.Fatal(e)
	}
	r, e = f.n.write("/dir/plain", f.payload, true, fsSHA("root data"))
	if e != nil {
		t.Fatal(r, e)
	}
	st, e := os.Stat(filepath.Join(f.root, "dir/plain"))
	if e != nil || st.Mode().Perm() != 0751 {
		t.Fatal(st, e)
	}
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("replacement"))
	r, e = f.n.write("/vol/data", f.payload, true, fsSHA("volume data"))
	if e != nil {
		t.Fatal(r, e)
	}
	assertBlob(t, filepath.Join(f.vol, "data"), []byte("replacement"))
	r, e = f.n.write("/missing/deep/file", f.payload, true, fsSHA("file mapping"))
	if e != nil {
		t.Fatal(r, e)
	}
	assertBlob(t, f.mapped, []byte("replacement"))
}
func TestFSWriteRefusesLinksDirsMissingAndPayloadSymlinks(t *testing.T) {
	f := fsTestFixture(t)
	if e := os.Symlink("plain", filepath.Join(f.root, "dir/link")); e != nil {
		t.Fatal(e)
	}
	for _, p := range []string{"/dir/link", "/dir", "/missing-target"} {
		r, e := f.n.write(p, f.payload, true, "-")
		fsMustReject(t, r, e)
	}
	alias := filepath.Join(f.base, "payload-alias")
	if e := os.Symlink(f.payload, alias); e != nil {
		t.Fatal(e)
	}
	r, e := f.n.write("/dir/new", alias, false, "-")
	fsMustReject(t, r, e)
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("root data"))
	r, e = f.n.write("/dir/new", f.payload, false, fsSHA("root data"))
	fsMustReject(t, r, e)
}
func TestFSRenameNoOverwriteSameFenceAndMetadata(t *testing.T) {
	f := fsTestFixture(t)
	when := time.Unix(1600000000, 123456789)
	p := filepath.Join(f.root, "dir")
	if e := os.Chtimes(p, when, when); e != nil {
		t.Fatal(e)
	}
	r, e := f.n.rename("/dir", "/renamed")
	if e != nil {
		t.Fatal(r, e)
	}
	st, e := os.Stat(filepath.Join(f.root, "renamed"))
	if e != nil || !st.ModTime().Equal(when) {
		t.Fatal(st, e)
	}
	r, e = f.n.rename("/renamed/plain", "/vol/copied")
	fsMustReject(t, r, e)
	r, e = f.n.rename("/vol/data", "/vol/sub/deep/copied")
	fsMustReject(t, r, e)
	r, e = f.n.rename("/vol/data", "/missing/deep/file")
	fsMustReject(t, r, e)
	r, e = f.n.rename("/renamed", "/renamed/inside")
	fsMustReject(t, r, e)
	if e = os.WriteFile(filepath.Join(f.root, "existing"), []byte("keep"), 0600); e != nil {
		t.Fatal(e)
	}
	r, e = f.n.rename("/renamed/plain", "/existing")
	fsMustReject(t, r, e)
	assertBlob(t, filepath.Join(f.root, "existing"), []byte("keep"))
}
func TestFSMountRootAndAncestorDeletionRenameRefused(t *testing.T) {
	f := fsTestFixture(t)
	for _, p := range []string{"/", "/vol", "/missing", "/missing/deep/file", "/vol/sub"} {
		r, e := f.n.delete(p, true)
		fsMustReject(t, r, e)
		r, e = f.n.rename(p, "/other")
		fsMustReject(t, r, e)
	}
}
func TestFSMkdirNoOverwriteAndRemoveNoFollow(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.mkdir("/dir/newdir")
	if e != nil {
		t.Fatal(r, e)
	}
	r, e = f.n.mkdir("/dir/newdir")
	fsMustReject(t, r, e)
	if e = os.Symlink("/vol", filepath.Join(f.root, "dir/newdir/link")); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(f.root, "dir/newdir/data"), []byte("delete"), 0600); e != nil {
		t.Fatal(e)
	}
	r, e = f.n.delete("/dir/newdir", false)
	fsMustReject(t, r, e)
	r, e = f.n.delete("/dir/newdir", true)
	if e != nil {
		t.Fatal(r, e)
	}
	assertBlob(t, filepath.Join(f.vol, "data"), []byte("volume data"))
	if _, e = os.Lstat(filepath.Join(f.root, "dir/newdir")); !os.IsNotExist(e) {
		t.Fatal(e)
	}
}
func TestFSSpecialFilesPreflightPreservesDirectory(t *testing.T) {
	f := fsTestFixture(t)
	if e := unix.Mkfifo(filepath.Join(f.root, "dir/fifo"), 0600); e != nil {
		t.Fatal(e)
	}
	r, e := f.n.read("/dir/fifo", filepath.Join(f.base, "out"), 100)
	fsMustReject(t, r, e)
	r, e = f.n.list("/dir", 0, 100)
	fsMustReject(t, r, e)
	r, e = f.n.delete("/dir", true)
	fsMustReject(t, r, e)
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("root data"))
}
func TestFSSystemPathsAndBounds(t *testing.T) {
	f := fsTestFixture(t)
	for _, p := range []string{"/proc", "/sys/anything", "/dev/null"} {
		r, e := f.n.list(p, 0, 100)
		fsMustReject(t, r, e)
		r, e = f.n.mkdir(p)
		fsMustReject(t, r, e)
		r, e = f.n.delete(p, true)
		fsMustReject(t, r, e)
	}
	for _, v := range [][2]int{{-1, 10}, {0, 0}, {0, 501}, {0, 1000}} {
		r, e := f.n.list("/", v[0], v[1])
		fsMustReject(t, r, e)
	}
	for _, max := range []int64{-1, fsMaxExport + 1} {
		r, e := f.n.read("/dir/plain", filepath.Join(f.base, "out"), max)
		fsMustReject(t, r, e)
	}
	for _, s := range []string{"1", "TRUE", "False", ""} {
		if _, e := fsBool(s); e == nil {
			t.Fatal(s)
		}
	}
}
func TestFSReadOutputCreateNewAndNoPayloadInJSON(t *testing.T) {
	f := fsTestFixture(t)
	out := filepath.Join(f.base, "existing")
	if e := os.WriteFile(out, []byte("keep"), 0600); e != nil {
		t.Fatal(e)
	}
	r, e := f.n.read("/dir/plain", out, 100)
	fsMustReject(t, r, e)
	assertBlob(t, out, []byte("keep"))
	r = fsReadFixture(t, f, "/dir/plain", "root data", 100)
	b, e := json.Marshal(r)
	if e != nil {
		t.Fatal(e)
	}
	if bytes.Contains(b, []byte("root data")) || bytes.Contains(b, []byte("dataBase64")) || bytes.Contains(b, []byte(`"text"`)) {
		t.Fatal("read content leaked into JSON")
	}
}
func TestFSNamespaceStrictNoFollowAndMountTypes(t *testing.T) {
	f := fsTestFixture(t)
	alias := filepath.Join(f.base, "alias")
	if e := os.Symlink(f.root, alias); e != nil {
		t.Fatal(e)
	}
	cases := []fsNamespace{{Rootfs: alias}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.payload, Target: "/x", Kind: "directory"}}}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.root, Target: "/x", Kind: "file"}}}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.root, Target: "/proc/x", Kind: "directory"}}}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.root, Target: "/a/../b", Kind: "directory"}}}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.root, Target: "/x", Kind: "directory"}, {Source: f.vol, Target: "/x", Kind: "directory"}}}, {Rootfs: f.root, Mounts: []fsMount{{Source: f.payload, Target: "/x", Kind: "file"}, {Source: f.vol, Target: "/x/sub", Kind: "directory"}}}}
	for _, n := range cases {
		b, _ := json.Marshal(n)
		if e := os.WriteFile(f.manifest, b, 0600); e != nil {
			t.Fatal(e)
		}
		actual, e := fsLoad(f.manifest)
		if e == nil {
			actual.close()
			t.Fatalf("accepted unsafe namespace: %s", b)
		}
	}
	if e := os.WriteFile(f.manifest, []byte(`{"rootfs":"`+f.root+`","unknown":1}`), 0600); e != nil {
		t.Fatal(e)
	}
	if n, e := fsLoad(f.manifest); e == nil {
		n.close()
		t.Fatal("unknown namespace fields accepted")
	}
}
func TestFSSearchOnlyAncestorsRealOperations(t *testing.T) {
	f := fsTestFixture(t)
	search := filepath.Join(f.base, "search")
	owned := filepath.Join(search, "owned")
	if e := os.MkdirAll(owned, 0700); e != nil {
		t.Fatal(e)
	}
	root := filepath.Join(owned, "rootfs")
	if e := os.Mkdir(root, 0700); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(root, "data"), []byte("search only"), 0644); e != nil {
		t.Fatal(e)
	}
	ns := filepath.Join(owned, "ns.json")
	b, _ := json.Marshal(fsNamespace{Rootfs: root})
	if e := os.WriteFile(ns, b, 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(search, 0111); e != nil {
		t.Fatal(e)
	}
	defer os.Chmod(search, 0700)
	n, e := fsLoad(ns)
	if e != nil {
		t.Fatal(e)
	}
	defer n.close()
	r, e := n.read("/data", filepath.Join(owned, "out"), 100)
	if e != nil {
		t.Fatal(r, e)
	}
	r, e = n.write("/new", f.payload, false, "-")
	if e != nil {
		t.Fatal(r, e)
	}
	r, e = n.rename("/new", "/renamed")
	if e != nil {
		t.Fatal(r, e)
	}
	r, e = n.delete("/renamed", false)
	if e != nil {
		t.Fatal(r, e)
	}
}
func TestFSPublicationFailurePreservesOldAndUnknownDestination(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.resolve("/dir/plain", false, false)
	if e != nil {
		t.Fatal(e)
	}
	defer r.close()
	e = fsPublish(r, true, nil, func(p string) error {
		if e := os.WriteFile(p, []byte("new"), 0600); e != nil {
			return e
		}
		return errors.New("injected prepare failure")
	})
	if e == nil {
		t.Fatal("failed prepare published")
	}
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("root data"))
	r2, e := f.n.resolve("/dir/new", false, true)
	if e != nil {
		t.Fatal(e)
	}
	defer r2.close()
	e = fsPublish(r2, false, nil, func(p string) error {
		if e := os.WriteFile(p, []byte("ours"), 0600); e != nil {
			return e
		}
		return os.WriteFile(filepath.Join(f.root, "dir/new"), []byte("unknown"), 0600)
	})
	if e == nil {
		t.Fatal("unknown destination overwritten")
	}
	assertBlob(t, filepath.Join(f.root, "dir/new"), []byte("unknown"))
	es, e := os.ReadDir(filepath.Join(f.root, "dir"))
	if e != nil {
		t.Fatal(e)
	}
	for _, entry := range es {
		if strings.HasPrefix(entry.Name(), ".fs-staging-") {
			t.Fatal("private staging leaked")
		}
	}
}
func TestFSCLIExactRawProtocol(t *testing.T) {
	f := fsTestFixture(t)
	old := os.Stdout
	r, w, e := os.Pipe()
	if e != nil {
		t.Fatal(e)
	}
	os.Stdout = w
	out := filepath.Join(f.base, "cli-output")
	e = filesCLI("fs-read", []string{f.manifest, "/dir/plain", out, "4"})
	w.Close()
	os.Stdout = old
	b, re := io.ReadAll(r)
	r.Close()
	if e != nil || re != nil {
		t.Fatal(e, re)
	}
	var result map[string]any
	if e = json.Unmarshal(b, &result); e != nil {
		t.Fatal(string(b), e)
	}
	if result["stage"] != "fs" || result["type"] != "read" || result["sha256"] != fsSHA("root data") || result["size"] != float64(9) || result["truncated"] != true {
		t.Fatal(result)
	}
	assertBlob(t, out, []byte("root"))
	t.Logf("actual CLI output: %s", bytes.TrimSpace(b))
}
