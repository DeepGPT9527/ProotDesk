package main

import (
	"archive/tar"
	"compress/gzip"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"
)

func selectedEntries(t *testing.T, f *fsFixture, paths ...string) []fsEntry {
	t.Helper()
	var entries []fsEntry
	for _, p := range paths {
		node, err := f.n.resolve(p, false, false)
		if err != nil {
			t.Fatal(err)
		}
		entries = append(entries, f.n.entryFor(node))
		node.close()
	}
	return entries
}

func TestBatchCopyAndArchivePreserveGuestLinksAndFiles(t *testing.T) {
	f := fsTestFixture(t)
	if err := os.Symlink("/vol/data", filepath.Join(f.root, "link")); err != nil {
		t.Fatal(err)
	}
	req := fsBatch{Action: "copy", Target: "/vol", Entries: selectedEntries(t, f, "/link", "/dir")}
	body, _ := json.Marshal(req)
	if err := os.WriteFile(f.payload, body, 0600); err != nil {
		t.Fatal(err)
	}
	if result, err := f.n.batchFile(f.payload); err != nil || result["completed"] != 2 {
		t.Fatal(result, err)
	}
	assertBlob(t, filepath.Join(f.vol, "dir/plain"), []byte("root data"))
	if link, err := os.Readlink(filepath.Join(f.vol, "link")); err != nil || link != "/vol/data" {
		t.Fatal(link, err)
	}
	req.Action, req.Target = "archive", "/bundle.tar.gz"
	if result, err := f.n.batch(req); err != nil || result["completed"] != 2 {
		t.Fatal(result, err)
	}
	file, err := os.Open(filepath.Join(f.root, "bundle.tar.gz"))
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	zr, err := gzip.NewReader(file)
	if err != nil {
		t.Fatal(err)
	}
	defer zr.Close()
	reader := tar.NewReader(zr)
	for _, name := range []string{"link", "dir", "dir/plain"} {
		h, err := reader.Next()
		if err != nil || h.Name != name {
			t.Fatal(h, err)
		}
		if name == "link" && (h.Typeflag != tar.TypeSymlink || h.Linkname != "/vol/data") {
			t.Fatal(h)
		}
		if name == "dir/plain" {
			b, err := io.ReadAll(reader)
			if err != nil || string(b) != "root data" {
				t.Fatal(string(b), err)
			}
		}
	}
	if _, err := reader.Next(); err != io.EOF {
		t.Fatal(err)
	}
	if _, err := f.n.batch(req); err == nil {
		t.Fatal("overwrote existing archive")
	}
}

func TestBatchPreflightsWholeSelectionAndRejectsStaleEntries(t *testing.T) {
	f := fsTestFixture(t)
	if err := os.WriteFile(filepath.Join(f.root, "data"), []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	entries := selectedEntries(t, f, "/dir", "/data")
	stale := entries[1]
	stale.ModifiedMs++
	for _, req := range []fsBatch{
		{Action: "copy", Target: "/vol", Entries: entries},
		{Action: "move", Target: "/vol", Entries: entries[:1]},
		{Action: "copy", Target: "/dir", Entries: entries},
		{Action: "archive", Target: "/dir/out", Entries: entries},
		{Action: "archive", Target: "/x", Entries: selectedEntries(t, f, "/vol")},
		{Action: "copy", Target: "/proc", Entries: entries},
		{Action: "delete", Entries: entries},
		{Action: "delete", Recursive: true, Entries: []fsEntry{entries[0], stale}},
		{Action: "delete", Entries: []fsEntry{entries[1], entries[1]}},
		{Action: "delete", Entries: make([]fsEntry, 65)},
		{Action: "delete", Recursive: true, Entries: selectedEntries(t, f, "/dir", "/dir/plain")},
	} {
		if _, err := f.n.batch(req); err == nil {
			t.Fatal("unsafe batch", req)
		}
	}
	if _, err := os.Lstat(filepath.Join(f.vol, "dir")); !os.IsNotExist(err) {
		t.Fatal("partial write", err)
	}
	assertBlob(t, filepath.Join(f.root, "dir/plain"), []byte("root data"))
	assertBlob(t, filepath.Join(f.vol, "data"), []byte("volume data"))
}

func TestBatchRefusesSameMetadataReplacementBeforeAnyDeletion(t *testing.T) {
	f := fsTestFixture(t)
	original := filepath.Join(f.root, "dir/plain")
	other := filepath.Join(f.root, "dir/first")
	if err := os.WriteFile(other, []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	list, err := f.n.list("/dir", 0, 10)
	if err != nil {
		t.Fatal(err)
	}
	entries := list["entries"].([]fsEntry)
	st, err := os.Stat(original)
	if err != nil {
		t.Fatal(err)
	}
	fresh := filepath.Join(f.base, "replacement")
	if err := os.WriteFile(fresh, []byte("new bytes"), st.Mode().Perm()); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(fresh, st.ModTime(), st.ModTime()); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fresh, original); err != nil {
		t.Fatal(err)
	}
	current := selectedEntries(t, f, "/dir/plain")[0]
	if len(entries) != 2 || len(entries[1].Identity) != 64 || entries[1].Identity == current.Identity {
		t.Fatal("missing or unchanged identity", entries)
	}
	current.Identity = entries[1].Identity
	if current != entries[1] {
		t.Fatal("fixture must preserve visible metadata")
	}
	if _, err := f.n.batch(fsBatch{Action: "delete", Entries: entries}); err == nil {
		t.Fatal("deleted replacement")
	}
	assertBlob(t, original, []byte("new bytes"))
	assertBlob(t, other, []byte("keep"))
}

func TestBatchRefusesRemappedSourceEvenWithTheSameInode(t *testing.T) {
	f := fsTestFixture(t)
	remapped := filepath.Join(f.base, "other-source")
	if err := os.Mkdir(remapped, 0700); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(remapped, "data")
	if err := os.Link(filepath.Join(f.vol, "data"), alias); err != nil {
		t.Fatal(err)
	}
	entries := selectedEntries(t, f, "/vol/data")
	// The two directory mappings expose the very same inode under the same guest name.
	f.save(t, []fsMount{{Target: "/vol", Source: remapped, Kind: "directory"}})
	n, err := fsLoad(f.manifest)
	if err != nil {
		t.Fatal(err)
	}
	defer n.close()
	if _, err := n.batch(fsBatch{Action: "delete", Entries: entries}); err == nil {
		t.Fatal("deleted entry after remount")
	}
	assertBlob(t, alias, []byte("volume data"))
}

func TestBatchMovesAndDeletesWithConfirmation(t *testing.T) {
	f := fsTestFixture(t)
	if _, err := f.n.mkdir("/new"); err != nil {
		t.Fatal(err)
	}
	if _, err := f.n.batch(fsBatch{Action: "move", Target: "/new", Entries: selectedEntries(t, f, "/dir")}); err != nil {
		t.Fatal(err)
	}
	assertBlob(t, filepath.Join(f.root, "new/dir/plain"), []byte("root data"))
	if _, err := f.n.batch(fsBatch{Action: "delete", Recursive: true, Entries: selectedEntries(t, f, "/new/dir")}); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(filepath.Join(f.root, "new/dir")); !os.IsNotExist(err) {
		t.Fatal(err)
	}
}

func TestBatchPartialCopyReportsCountAndArchiveFailurePublishesNothing(t *testing.T) {
	f := fsTestFixture(t)
	if err := os.WriteFile(filepath.Join(f.root, "first"), []byte("one"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := unix.Mkfifo(filepath.Join(f.root, "dir/fifo"), 0600); err != nil {
		t.Fatal(err)
	}
	req := fsBatch{Action: "copy", Target: "/vol", Entries: selectedEntries(t, f, "/first", "/dir")}
	result, err := f.n.batch(req)
	if err == nil || result["completed"] != 1 {
		t.Fatal(result, err)
	}
	assertBlob(t, filepath.Join(f.vol, "first"), []byte("one"))
	req.Action, req.Target = "archive", "/vol/bad.tar.gz"
	if _, err := f.n.batch(req); err == nil {
		t.Fatal("special file accepted")
	}
	items, err := os.ReadDir(f.vol)
	if err != nil || len(items) != 2 {
		t.Fatal(items, err)
	}
}
