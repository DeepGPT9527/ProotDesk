package main

import (
	"errors"
	"golang.org/x/sys/unix"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestFSAtomicExchangeRejectsConcurrentReplacementWithoutDeletingUnknown(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.resolve("/dir/plain", false, false)
	if e != nil {
		t.Fatal(e)
	}
	defer r.close()
	calls := 0
	publish := func(af int, a string, bf int, b string, flag uint) error {
		calls++
		if calls == 1 {
			if e := os.Rename(b, filepath.Join(f.base, "known-old")); e != nil {
				return e
			}
			if e := os.WriteFile(b, []byte("unknown replacement"), 0600); e != nil {
				return e
			}
		}
		return unix.Renameat2(af, a, bf, b, flag)
	}
	e = fsPublishChecked(r, true, nil, func(p string) error { return os.WriteFile(p, []byte("ours"), 0600) }, nil, publish)
	if e == nil {
		t.Fatal("concurrent destination replacement committed")
	}
	assertBlob(t, r.host, []byte("unknown replacement"))
	assertBlob(t, filepath.Join(f.base, "known-old"), []byte("root data"))
	if calls != 2 {
		t.Fatal("no safe rollback", calls, e)
	}
}
func TestFSAtomicExchangeCASChecksSwappedOldBytes(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.resolve("/dir/plain", false, false)
	if e != nil {
		t.Fatal(e)
	}
	defer r.close()
	calls := 0
	publish := func(af int, a string, bf int, b string, flag uint) error {
		calls++
		if calls == 1 {
			if e := os.WriteFile(b, []byte("evil data"), 0600); e != nil {
				return e
			}
			if e := unix.UtimesNanoAt(unix.AT_FDCWD, b, []unix.Timespec{r.stat.Atim, r.stat.Mtim}, unix.AT_SYMLINK_NOFOLLOW); e != nil {
				return e
			}
		}
		return unix.Renameat2(af, a, bf, b, flag)
	}
	verify := func(p string, st unix.Stat_t) error {
		old, _, e := fsRegularHost(p, fsMaxExport)
		if e != nil {
			return e
		}
		defer old.Close()
		hash, e := fsHash(old, st, nil, 0)
		if e != nil {
			return e
		}
		if hash != fsSHA("root data") {
			return errors.New("CAS mismatch after exchange")
		}
		return nil
	}
	e = fsPublishChecked(r, true, nil, func(p string) error { return os.WriteFile(p, []byte("ours"), 0600) }, verify, publish)
	if e == nil {
		t.Fatal("same inode+size+mtime malicious write evaded CAS")
	}
	assertBlob(t, r.host, []byte("evil data"))
}
func TestFSAtomicExchangeRollbackFailureRetainsOldRecoveryData(t *testing.T) {
	f := fsTestFixture(t)
	r, e := f.n.resolve("/dir/plain", false, false)
	if e != nil {
		t.Fatal(e)
	}
	defer r.close()
	calls := 0
	var recovery string
	publish := func(af int, a string, bf int, b string, flag uint) error {
		calls++
		recovery = a
		if calls > 1 {
			return unix.EPERM
		}
		return unix.Renameat2(af, a, bf, b, flag)
	}
	e = fsPublishChecked(r, true, nil, func(p string) error { return os.WriteFile(p, []byte("ours"), 0600) }, func(string, unix.Stat_t) error { return errors.New("forced verification failure") }, publish)
	if e == nil || !strings.Contains(e.Error(), "recovery data retained") {
		t.Fatal(e)
	}
	assertBlob(t, recovery, []byte("root data"))
	assertBlob(t, r.host, []byte("ours"))
}
func TestFSAtomicExchangeUnsupportedAndUncertainFailureNeverDeletesOld(t *testing.T) {
	for _, uncertain := range []bool{false, true} {
		t.Run(map[bool]string{false: "unsupported", true: "uncertain"}[uncertain], func(t *testing.T) {
			f := fsTestFixture(t)
			r, e := f.n.resolve("/dir/plain", false, false)
			if e != nil {
				t.Fatal(e)
			}
			defer r.close()
			var staged string
			publish := func(af int, a string, bf int, b string, flag uint) error {
				staged = a
				if uncertain {
					if e := unix.Renameat2(af, a, bf, b, flag); e != nil {
						return e
					}
					return unix.EIO
				}
				return unix.ENOSYS
			}
			e = fsPublishChecked(r, true, nil, func(p string) error { return os.WriteFile(p, []byte("ours"), 0600) }, nil, publish)
			if e == nil {
				t.Fatal("failing publication succeeded")
			}
			if uncertain {
				assertBlob(t, staged, []byte("root data"))
				assertBlob(t, r.host, []byte("ours"))
			} else {
				assertBlob(t, r.host, []byte("root data"))
			}
		})
	}
}
func TestFSBoundedPayloadManifestAndReadSizes(t *testing.T) {
	f := fsTestFixture(t)
	large := filepath.Join(f.base, "large-payload")
	file, e := os.Create(large)
	if e != nil {
		t.Fatal(e)
	}
	if e = file.Truncate(fsMaxPayload + 1); e != nil {
		t.Fatal(e)
	}
	file.Close()
	result, e := f.n.write("/dir/new", large, false, "-")
	fsMustReject(t, result, e)
	if _, e = os.Lstat(filepath.Join(f.root, "dir/new")); !os.IsNotExist(e) {
		t.Fatal("oversized payload published")
	}
	data := filepath.Join(f.root, "huge")
	file, e = os.Create(data)
	if e != nil {
		t.Fatal(e)
	}
	if e = file.Truncate(fsMaxExport + 1); e != nil {
		t.Fatal(e)
	}
	file.Close()
	result, e = f.n.read("/huge", filepath.Join(f.base, "out"), 10)
	fsMustReject(t, result, e)
	manifest := filepath.Join(f.base, "large-manifest")
	file, e = os.Create(manifest)
	if e != nil {
		t.Fatal(e)
	}
	if e = file.Truncate(fsMaxManifest + 1); e != nil {
		t.Fatal(e)
	}
	file.Close()
	if n, e := fsLoad(manifest); e == nil {
		n.close()
		t.Fatal("oversized manifest accepted")
	}
}
func TestFSHardlinkedFileReplacementDoesNotModifyOtherInodeAlias(t *testing.T) {
	f := fsTestFixture(t)
	original := filepath.Join(f.root, "dir/plain")
	alias := filepath.Join(f.root, "dir/alias")
	fixtureAlias(t, original, alias)
	result, e := f.n.write("/dir/plain", f.payload, true, fsSHA("root data"))
	if e != nil {
		t.Fatal(result, e)
	}
	assertBlob(t, alias, []byte("root data"))
	assertBlob(t, original, []byte("replacement"))
}
