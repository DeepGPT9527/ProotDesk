package main

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func canonicalTempDir(t *testing.T) string {
	t.Helper()
	p, e := filepath.EvalSymlinks(t.TempDir())
	if e != nil {
		t.Fatal(e)
	}
	return p
}

// Do not skip functional fixtures on filesystems that prohibit hardlinks.
// Materialize the same data and attributes, and separately report capability.
func fixtureAlias(t *testing.T, source, target string) bool {
	t.Helper()
	var err error
	if os.Getenv("PROOTDESK_TEST_NO_HARDLINKS") == "1" {
		err = unix.EPERM
	} else {
		err = os.Link(source, target)
	}
	if err == nil {
		a, ae := os.Lstat(source)
		b, be := os.Lstat(target)
		if ae == nil && be == nil && a.Mode().IsRegular() && b.Mode().IsRegular() && os.SameFile(a, b) {
			return true
		}
		if be != nil {
			t.Fatal(be)
		}
		if err = os.Remove(target); err != nil {
			t.Fatal(err)
		}
	} else if !errors.Is(err, os.ErrPermission) && !errors.Is(err, unix.EXDEV) && !errors.Is(err, unix.EOPNOTSUPP) && !errors.Is(err, unix.ENOSYS) && !errors.Is(err, unix.EMLINK) {
		t.Fatal(err)
	}
	t.Log("Hardlinks unsupported/emulated in fixture filesystem; continuing with independent regular alias")
	b, err := os.ReadFile(source)
	if err != nil {
		t.Fatal(err)
	}
	st, err := os.Stat(source)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(target, b, 0600); err != nil {
		t.Fatal(err)
	}
	if err = os.Chmod(target, st.Mode()); err != nil {
		t.Fatal(err)
	}
	if err = os.Chtimes(target, st.ModTime(), st.ModTime()); err != nil {
		t.Fatal(err)
	}
	return false
}

func copyFixture(t *testing.T) string {
	t.Helper()
	root := canonicalTempDir(t)
	if e := os.Mkdir(filepath.Join(root, "nested"), 0700); e != nil {
		t.Fatal(e)
	}
	file := filepath.Join(root, "nested/file")
	if e := os.WriteFile(file, []byte("copy bytes"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(file, 0751); e != nil {
		t.Fatal(e)
	}
	fixtureAlias(t, file, filepath.Join(root, "hardlink"))
	if e := os.Symlink("nested/file", filepath.Join(root, "relative")); e != nil {
		t.Fatal(e)
	}
	outside := filepath.Join(canonicalTempDir(t), "host-secret")
	if e := os.WriteFile(outside, []byte("DO NOT READ VIA SYMLINK"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink(outside, filepath.Join(root, "host-link")); e != nil {
		t.Fatal(e)
	}
	when := time.Unix(1600000000, 123456789)
	for _, p := range []string{file, filepath.Join(root, "hardlink"), filepath.Join(root, "nested"), root} {
		if e := os.Chtimes(p, when, when); e != nil {
			t.Fatal(e)
		}
	}
	if e := os.Chmod(filepath.Join(root, "nested"), os.ModeSticky|0770); e != nil {
		t.Fatal(e)
	}
	if e := unix.UtimesNanoAt(unix.AT_FDCWD, filepath.Join(root, "relative"), []unix.Timespec{unix.NsecToTimespec(when.UnixNano()), unix.NsecToTimespec(when.UnixNano())}, unix.AT_SYMLINK_NOFOLLOW); e != nil {
		t.Fatal(e)
	}
	return root
}
func TestHardlinkCapabilityMaterializedFixturesStillRun(t *testing.T) {
	root := canonicalTempDir(t)
	source := filepath.Join(root, "source")
	alias := filepath.Join(root, "alias")
	if err := os.WriteFile(source, []byte("capability"), 0600); err != nil {
		t.Fatal(err)
	}
	supported := fixtureAlias(t, source, alias)
	a, err := os.Lstat(source)
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.Lstat(alias)
	if err != nil {
		t.Fatal(err)
	}
	if !b.Mode().IsRegular() || os.SameFile(a, b) != supported {
		t.Fatal("fixture did not report actual hardlink capability")
	}
	assertBlob(t, alias, []byte("capability"))
	t.Logf("native hardlink capability=%v; data tests run regardless", supported)
}
func TestHardlinkPermissionAndSymlinkEmulationMaterializeRealData(t *testing.T) {
	for _, emulate := range []bool{false, true} {
		t.Run(map[bool]string{false: "permission-denied", true: "link2symlink"}[emulate], func(t *testing.T) {
			root := canonicalTempDir(t)
			source := filepath.Join(root, "source")
			previous := filepath.Join(root, "previous")
			target := filepath.Join(root, "target")
			for _, path := range []string{source, previous} {
				if err := os.WriteFile(path, []byte("same source bytes"), 0600); err != nil {
					t.Fatal(err)
				}
			}
			if err := os.Chmod(source, 0751); err != nil {
				t.Fatal(err)
			}
			when := time.Unix(1600000000, 123456789)
			if err := os.Chtimes(source, when, when); err != nil {
				t.Fatal(err)
			}
			parent, leaf, err := sourceParent(source)
			if err != nil {
				t.Fatal(err)
			}
			defer parent.Close()
			var st unix.Stat_t
			if err = unix.Fstatat(int(parent.Fd()), leaf, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
				t.Fatal(err)
			}
			link := func(string, string) error { return unix.EPERM }
			if emulate {
				link = func(a, b string) error { return os.Symlink(a, b) }
			}
			shared, err := linkOrMaterialize(sourceEntry{parent: int(parent.Fd()), name: leaf, stat: st}, previous, target, link)
			if err != nil || shared {
				t.Fatal("hardlink restriction prevented data copy / falsely shared", shared, err)
			}
			result, err := os.Lstat(target)
			if err != nil || !result.Mode().IsRegular() || result.Mode().Perm() != 0751 || !result.ModTime().Equal(when) {
				t.Fatal("materialization attributes", result, err)
			}
			assertBlob(t, target, []byte("same source bytes"))
			if err = os.WriteFile(target, []byte("independent"), 0600); err != nil {
				t.Fatal(err)
			}
			assertBlob(t, source, []byte("same source bytes"))
			assertBlob(t, previous, []byte("same source bytes"))
		})
	}
}
func TestSearchOnlyAncestorsAllowActualCopyImportExportAndMount(t *testing.T) {
	base := canonicalTempDir(t)
	search := filepath.Join(base, "search-only")
	owned := filepath.Join(search, "app-private")
	if err := os.MkdirAll(owned, 0700); err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(owned, "source")
	if err := os.WriteFile(source, []byte("search permission is sufficient"), 0600); err != nil {
		t.Fatal(err)
	}
	object := filepath.Join(owned, "object")
	if err := os.MkdirAll(filepath.Join(object, "rootfs"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(object, "rootfs/data"), []byte("guest data"), 0600); err != nil {
		t.Fatal(err)
	}
	config := []byte(`{"image":"fixture.local/search:latest","digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","platform":"linux/arm64","cmd":["/data"]}`)
	if err := os.WriteFile(filepath.Join(object, "config.json"), config, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(search, 0111); err != nil {
		t.Fatal(err)
	}
	defer os.Chmod(search, 0700)
	dest := filepath.Join(owned, "copy")
	if err := copyPath(source, dest); err != nil {
		t.Fatal("copy through search-only ancestor", err)
	}
	assertBlob(t, dest, []byte("search permission is sufficient"))
	archive := filepath.Join(owned, "image.tar")
	if err := imageExport(object, archive, "oci"); err != nil {
		t.Fatal("export through search-only ancestor", err)
	}
	imported := filepath.Join(owned, "imported")
	if err := imageImport(archive, imported, ""); err != nil {
		t.Fatal("import through search-only ancestor", err)
	}
	assertBlob(t, filepath.Join(imported, "rootfs/data"), []byte("guest data"))
	mount := filepath.Join(owned, "file-mapping")
	if err := mountInit(object, "/data", mount, "file"); err != nil {
		t.Fatal("mount through search-only ancestor", err)
	}
	assertBlob(t, mount, []byte("guest data"))
	empty := filepath.Join(owned, "empty-mapping")
	if err := mountInit(object, "/missing", empty, "file"); err != nil {
		t.Fatal(err)
	}
	assertBlob(t, empty, []byte{})
}

func TestCopyPathPreservesModesTimesHardlinksAndSymlinks(t *testing.T) {
	source := copyFixture(t)
	dest := filepath.Join(canonicalTempDir(t), "copied")
	if e := copyPath(source, dest); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(dest, "nested/file"), []byte("copy bytes"))
	assertBlob(t, filepath.Join(dest, "hardlink"), []byte("copy bytes"))
	a, e := os.Stat(filepath.Join(dest, "nested/file"))
	if e != nil {
		t.Fatal(e)
	}
	b, e := os.Stat(filepath.Join(dest, "hardlink"))
	if e != nil {
		t.Fatal(e)
	}
	sourceInfo, e := os.Stat(filepath.Join(source, "nested/file"))
	if e != nil {
		t.Fatal(e)
	}
	sourceAlias, e := os.Stat(filepath.Join(source, "hardlink"))
	if e != nil {
		t.Fatal(e)
	}
	shared := os.SameFile(a, b)
	if os.SameFile(a, sourceInfo) || (!os.SameFile(sourceInfo, sourceAlias) && shared) || a.Mode().Perm() != 0751 || !a.ModTime().Equal(sourceInfo.ModTime()) || b.Mode().Perm() != 0751 || !b.ModTime().Equal(sourceAlias.ModTime()) {
		t.Fatal("incorrect copied data/attributes/inode ownership", a, b)
	}
	if os.SameFile(sourceInfo, sourceAlias) && !shared {
		t.Log("Destination hardlinks unavailable: regular materialization preserved attributes")
	}
	for _, name := range []string{".", "nested", "relative"} {
		x, e := os.Lstat(filepath.Join(source, name))
		if e != nil {
			t.Fatal(e)
		}
		y, e := os.Lstat(filepath.Join(dest, name))
		if e != nil {
			t.Fatal(e)
		}
		if x.Mode() != y.Mode() || !x.ModTime().Equal(y.ModTime()) {
			t.Fatalf("attributes %s: source=%v dest=%v", name, x, y)
		}
	}
	for _, name := range []string{"relative", "host-link"} {
		x, e := os.Readlink(filepath.Join(source, name))
		if e != nil {
			t.Fatal(e)
		}
		y, e := os.Readlink(filepath.Join(dest, name))
		if e != nil || x != y {
			t.Fatal("symlink was followed", name, x, y, e)
		}
	}
	if e = os.WriteFile(filepath.Join(dest, "nested/file"), []byte("changed"), 0600); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(source, "nested/file"), []byte("copy bytes"))
	if shared {
		assertBlob(t, filepath.Join(dest, "hardlink"), []byte("changed"))
	} else {
		assertBlob(t, filepath.Join(dest, "hardlink"), []byte("copy bytes"))
	}
}
func TestCopyPathReadOnlyDirectoryRoot(t *testing.T) {
	for _, mode := range []os.FileMode{0500, 0555} {
		t.Run(mode.String(), func(t *testing.T) {
			source := canonicalTempDir(t)
			dest := filepath.Join(canonicalTempDir(t), "copy")
			nested := filepath.Join(source, "nested")
			if err := os.Mkdir(nested, 0700); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(filepath.Join(nested, "file"), []byte("preserved"), 0600); err != nil {
				t.Fatal(err)
			}
			when := time.Unix(1600000000, 123456789)
			defer func() {
				for _, root := range []string{source, dest} {
					_ = os.Chmod(root, 0700)
					_ = os.Chmod(filepath.Join(root, "nested"), 0700)
				}
			}()
			for _, dir := range []string{nested, source} {
				if err := os.Chtimes(dir, when, when); err != nil {
					t.Fatal(err)
				}
				if err := os.Chmod(dir, mode); err != nil {
					t.Fatal(err)
				}
			}
			if err := copyPath(source, dest); err != nil {
				t.Fatal(err)
			}
			for _, root := range []string{source, dest} {
				for _, dir := range []string{root, filepath.Join(root, "nested")} {
					st, err := os.Lstat(dir)
					if err != nil || !st.IsDir() || st.Mode().Perm() != mode || !st.ModTime().Equal(when) {
						t.Fatalf("incorrect directory metadata at %s: %v %v", dir, st, err)
					}
				}
				assertBlob(t, filepath.Join(root, "nested/file"), []byte("preserved"))
			}
		})
	}
}

func TestReadOnlyDirectoryPublicationPreservesRacedDestination(t *testing.T) {
	parent := canonicalTempDir(t)
	dest := filepath.Join(parent, "copy")
	err := atomicStagedPath(dest, func(stage string) (string, error) {
		if err := os.WriteFile(filepath.Join(stage, "new"), []byte("private"), 0600); err != nil {
			return "", err
		}
		return stage, os.Chmod(stage, 0500)
	}, func(stage, target string) error {
		if err := os.Mkdir(target, 0700); err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(target, "existing"), []byte("keep"), 0600); err != nil {
			return err
		}
		return renameNewPath(stage, target)
	})
	if !errors.Is(err, os.ErrExist) {
		t.Fatalf("expected conflicting destination, got %v", err)
	}
	assertBlob(t, filepath.Join(dest, "existing"), []byte("keep"))
	if entries, err := os.ReadDir(parent); err != nil || len(entries) != 1 || entries[0].Name() != "copy" {
		t.Fatalf("staging leaked: %v %v", entries, err)
	}
}

func TestCopyPathFileAndTopLevelSymlink(t *testing.T) {
	source := copyFixture(t)
	destRoot := canonicalTempDir(t)
	if e := copyPath(filepath.Join(source, "nested/file"), filepath.Join(destRoot, "file")); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(destRoot, "file"), []byte("copy bytes"))
	if e := copyPath(filepath.Join(source, "host-link"), filepath.Join(destRoot, "link")); e != nil {
		t.Fatal(e)
	}
	a, _ := os.Readlink(filepath.Join(source, "host-link"))
	b, e := os.Readlink(filepath.Join(destRoot, "link"))
	if e != nil || a != b {
		t.Fatal(a, b, e)
	}
}
func TestCopyPathRejectsLimitsSpecialFilesAndSymlinkParents(t *testing.T) {
	source := copyFixture(t)
	for _, limit := range []transferLimits{{1, 100, 100}, {1000, 1, 100}, {1000, 100, 0}} {
		dest := filepath.Join(canonicalTempDir(t), "rejected")
		if e := copyPathLimited(source, dest, limit); e == nil {
			t.Fatal("limit accepted", limit)
		}
		if _, e := os.Lstat(dest); !os.IsNotExist(e) {
			t.Fatal("partial copy committed")
		}
	}
	fifo := filepath.Join(canonicalTempDir(t), "fifo")
	if e := unix.Mkfifo(fifo, 0600); e != nil {
		t.Fatal(e)
	}
	if e := copyPath(fifo, filepath.Join(canonicalTempDir(t), "fifo-copy")); e == nil {
		t.Fatal("FIFO accepted")
	}
	aliasParent := canonicalTempDir(t)
	if e := os.Symlink(source, filepath.Join(aliasParent, "alias")); e != nil {
		t.Fatal(e)
	}
	if e := copyPath(filepath.Join(aliasParent, "alias/nested/file"), filepath.Join(canonicalTempDir(t), "copy")); e == nil {
		t.Fatal("source ancestor symlink followed")
	}
	if e := copyPath(filepath.Join(source, "nested/file"), filepath.Join(aliasParent, "alias/new")); e == nil {
		t.Fatal("destination ancestor symlink followed")
	}
	if _, e := os.Stat(filepath.Join(source, "new")); !os.IsNotExist(e) {
		t.Fatal("host alias destination modified")
	}
	if e := copyPath(source, filepath.Join(source, "inside")); e == nil {
		t.Fatal("recursive self copy accepted")
	}
}
func TestAtomicDirectoryPublicationRestoresRenameChangedRootTimes(t *testing.T) {
	dest := filepath.Join(canonicalTempDir(t), "root")
	when := time.Unix(1600000000, 123456789)
	publish := func(source, target string) error {
		if err := renameNewPath(source, target); err != nil {
			return err
		}
		// Simulate Android/F2FS updating root mtime for a cross-parent '..' move.
		return os.Chtimes(target, time.Now(), time.Now())
	}
	err := atomicPathWithRename(dest, func(payload string) error {
		if err := os.Mkdir(payload, 0700); err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(payload, "data"), []byte("complete"), 0600); err != nil {
			return err
		}
		return os.Chtimes(payload, when, when)
	}, publish)
	if err != nil {
		t.Fatal(err)
	}
	var st unix.Stat_t
	if err = unix.Lstat(dest, &st); err != nil {
		t.Fatal(err)
	}
	expected := unix.Timespec{Sec: when.Unix(), Nsec: int64(when.Nanosecond())}
	if st.Atim != expected || st.Mtim != expected {
		t.Fatal("published root metadata not restored", st.Atim, st.Mtim)
	}
	assertBlob(t, filepath.Join(dest, "data"), []byte("complete"))
}

func TestAtomicPathNoOverwriteAndFailure(t *testing.T) {
	dest := filepath.Join(canonicalTempDir(t), "target")
	if e := atomicPath(dest, func(p string) error {
		if e := os.WriteFile(p, []byte("partial"), 0600); e != nil {
			return e
		}
		return os.ErrInvalid
	}); e == nil {
		t.Fatal("failure ignored")
	}
	if _, e := os.Lstat(dest); !os.IsNotExist(e) {
		t.Fatal("partial published")
	}
	if e := atomicPath(dest, func(p string) error {
		if e := os.WriteFile(p, []byte("ours"), 0600); e != nil {
			return e
		}
		return os.WriteFile(dest, []byte("owner"), 0600)
	}); e == nil {
		t.Fatal("raced target overwritten")
	}
	assertBlob(t, dest, []byte("owner"))
	if e := copyPath(dest, dest); e == nil {
		t.Fatal("same source/dest accepted")
	}
}
func TestAtomicPathFailureCleansOpaquePrivateDirsWithoutFollowingLinks(t *testing.T) {
	parent := canonicalTempDir(t)
	outside := filepath.Join(canonicalTempDir(t), "host")
	if e := os.WriteFile(outside, []byte("host"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(outside, 0511); e != nil {
		t.Fatal(e)
	}
	e := atomicPath(filepath.Join(parent, "target"), func(payload string) error {
		if e := os.Mkdir(payload, 0700); e != nil {
			return e
		}
		nested := filepath.Join(payload, "opaque")
		if e := os.Mkdir(nested, 0700); e != nil {
			return e
		}
		if e := os.Symlink(outside, filepath.Join(nested, "link")); e != nil {
			return e
		}
		if e := os.Chmod(nested, 0000); e != nil {
			return e
		}
		return os.ErrInvalid
	})
	if e == nil {
		t.Fatal("failure ignored")
	}
	entries, e := os.ReadDir(parent)
	if e != nil || len(entries) != 0 {
		t.Fatal("private staging leaked", entries, e)
	}
	st, e := os.Stat(outside)
	if e != nil || st.Mode().Perm() != 0511 {
		t.Fatal("cleanup touched host link", st, e)
	}
	assertBlob(t, outside, []byte("host"))
}

func TestCopyPathDoesNotEnterProcSymlink(t *testing.T) {
	source := canonicalTempDir(t)
	if e := os.Symlink("/proc", filepath.Join(source, "proc-link")); e != nil {
		t.Fatal(e)
	}
	dest := filepath.Join(canonicalTempDir(t), "copy")
	if e := copyPath(source, dest); e != nil {
		t.Fatal(e)
	}
	link, e := os.Readlink(filepath.Join(dest, "proc-link"))
	if e != nil || link != "/proc" {
		t.Fatal(link, e)
	}
	// Actual mounted device transitions are rejected by st.Dev in walkNoFollow;
	// mount privileges are intentionally not requested in the hermetic suite.
}
func TestMountInitGuestFileSymlinksAndExplicitKinds(t *testing.T) {
	object := canonicalTempDir(t)
	root := filepath.Join(object, "rootfs")
	if e := os.MkdirAll(filepath.Join(root, "usr/data"), 0700); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(root, "usr/data/123.json"), []byte("config data"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink("/usr/data", filepath.Join(root, "data")); e != nil {
		t.Fatal(e)
	}
	destRoot := canonicalTempDir(t)
	if e := mountInit(object, "/data/123.json", filepath.Join(destRoot, "file"), "file"); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(destRoot, "file"), []byte("config data"))
	if e := mountInit(object, "/missing.json", filepath.Join(destRoot, "empty-file"), "file"); e != nil {
		t.Fatal(e)
	}
	st, e := os.Stat(filepath.Join(destRoot, "empty-file"))
	if e != nil || !st.Mode().IsRegular() || st.Size() != 0 {
		t.Fatal(st, e)
	}
	if e := mountInit(object, "/data", filepath.Join(destRoot, "directory"), "directory"); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(destRoot, "directory/123.json"), []byte("config data"))
	if e := mountInit(object, "/nonexistent.json", filepath.Join(destRoot, "explicit-dir"), "directory"); e != nil {
		t.Fatal(e)
	}
	st, e = os.Stat(filepath.Join(destRoot, "explicit-dir"))
	if e != nil || !st.IsDir() {
		t.Fatal(st, e)
	}
	for _, test := range [][2]string{{"/data", "file"}, {"/data/123.json", "directory"}, {"/data", "auto"}, {"/", "file"}, {"/data/../123.json", "file"}} {
		if e := mountInit(object, test[0], filepath.Join(canonicalTempDir(t), "bad"), test[1]); e == nil {
			t.Fatal("wrong type/path accepted", test)
		}
	}
	if e := mountInit(object, "/data/123.json", filepath.Join(root, "bad"), "file"); e == nil {
		t.Fatal("modified original rootfs")
	}
	outside := filepath.Join(canonicalTempDir(t), "secret")
	if e := os.WriteFile(outside, []byte("host secret"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink(outside, filepath.Join(root, "host-link")); e != nil {
		t.Fatal(e)
	}
	if e := mountInit(object, "/host-link", filepath.Join(destRoot, "guest-missing"), "file"); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(destRoot, "guest-missing"), []byte{})
	assertBlob(t, outside, []byte("host secret"))
}
