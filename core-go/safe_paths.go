package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"golang.org/x/sys/unix"
)

const maxObjectBytes int64 = 8 << 30
const maxObjectFiles = 500000
const maxObjectDepth = 256

type transferLimits struct {
	bytes        int64
	files, depth int
}

var defaultTransferLimits = transferLimits{maxObjectBytes, maxObjectFiles, maxObjectDepth}

// Search ancestors without requiring directory enumeration/read permission.
// Android's /data ancestors commonly permit search but not O_RDONLY opens.
// O_PATH descriptors are used only for safe relative lookup, never via /proc.
func openDirNoFollow(path string, create bool) (*os.File, error) {
	abs, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	fd, err := unix.Open("/", unix.O_PATH|unix.O_DIRECTORY|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	for _, part := range strings.Split(strings.TrimPrefix(abs, "/"), "/") {
		if part == "" || part == "." {
			continue
		}
		next, e := unix.Openat(fd, part, unix.O_PATH|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if e == unix.ENOENT && create {
			if e = unix.Mkdirat(fd, part, 0700); e != nil && e != unix.EEXIST {
				unix.Close(fd)
				return nil, e
			}
			next, e = unix.Openat(fd, part, unix.O_PATH|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		}
		unix.Close(fd)
		if e != nil {
			return nil, fmt.Errorf("unsafe/inaccessible directory component %q: %w", part, e)
		}
		fd = next
	}
	return os.NewFile(uintptr(fd), abs), nil
}
func sourceParent(source string) (*os.File, string, error) {
	abs, err := filepath.Abs(source)
	if err != nil {
		return nil, "", err
	}
	if abs == "/" {
		f, e := openDirNoFollow(abs, false)
		return f, ".", e
	}
	f, err := openDirNoFollow(filepath.Dir(abs), false)
	return f, filepath.Base(abs), err
}
func sameInode(a, b *unix.Stat_t) bool {
	return a.Dev == b.Dev && a.Ino == b.Ino && a.Mode&unix.S_IFMT == b.Mode&unix.S_IFMT
}

type sourceEntry struct {
	parent    int
	name, rel string
	stat      unix.Stat_t
}

func (e sourceEntry) openRegular() (*os.File, error) {
	fd, err := unix.Openat(e.parent, e.name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), e.name)
	var st unix.Stat_t
	if err = unix.Fstat(fd, &st); err != nil || !sameInode(&st, &e.stat) || st.Mode&unix.S_IFMT != unix.S_IFREG {
		f.Close()
		return nil, errors.New("source file changed or is not regular")
	}
	return f, nil
}
func (e sourceEntry) readlink() (string, error) {
	for size := 256; size <= 65536; size *= 2 {
		b := make([]byte, size)
		n, err := unix.Readlinkat(e.parent, e.name, b)
		if err != nil {
			return "", err
		}
		if n < size {
			var st unix.Stat_t
			if err = unix.Fstatat(e.parent, e.name, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil || !sameInode(&st, &e.stat) {
				return "", errors.New("source symlink changed")
			}
			return string(b[:n]), nil
		}
	}
	return "", errors.New("symlink target exceeds 64 KiB")
}
func walkNoFollow(source string, limits transferLimits, visit func(sourceEntry) error) error {
	parent, name, err := sourceParent(source)
	if err != nil {
		return err
	}
	defer parent.Close()
	var root unix.Stat_t
	if err = unix.Fstatat(int(parent.Fd()), name, &root, unix.AT_SYMLINK_NOFOLLOW); err != nil {
		return err
	}
	var bytes int64
	files := 0
	var walk func(int, string, string, int) error
	walk = func(parent int, name, rel string, depth int) error {
		if depth > limits.depth {
			return errors.New("source directory depth limit exceeded")
		}
		var st unix.Stat_t
		if err := unix.Fstatat(parent, name, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
			return err
		}
		if st.Dev != root.Dev {
			return errors.New("source crosses a filesystem boundary")
		}
		files++
		if files > limits.files {
			return errors.New("source file count limit exceeded")
		}
		kind := st.Mode & unix.S_IFMT
		if kind != unix.S_IFDIR && kind != unix.S_IFREG && kind != unix.S_IFLNK {
			return fmt.Errorf("unsupported source file type: %s", rel)
		}
		if kind == unix.S_IFREG {
			if st.Size < 0 || st.Size > limits.bytes-bytes {
				return errors.New("source byte limit exceeded")
			}
			bytes += st.Size
		}
		if err := visit(sourceEntry{parent: parent, name: name, rel: rel, stat: st}); err != nil {
			return err
		}
		if kind != unix.S_IFDIR {
			return nil
		}
		fd, err := unix.Openat(parent, name, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if err != nil {
			return err
		}
		dir := os.NewFile(uintptr(fd), rel)
		defer dir.Close()
		var actual unix.Stat_t
		if err = unix.Fstat(fd, &actual); err != nil || !sameInode(&st, &actual) {
			return errors.New("source directory changed")
		}
		entries, err := dir.ReadDir(-1)
		if err != nil {
			return err
		}
		if len(entries) > limits.files-files {
			return errors.New("source file count limit exceeded")
		}
		sort.Slice(entries, func(i, j int) bool { return entries[i].Name() < entries[j].Name() })
		for _, entry := range entries {
			n := entry.Name()
			if n == "." || n == ".." || strings.ContainsAny(n, "/\x00") {
				return errors.New("invalid directory entry")
			}
			if err = walk(fd, n, filepath.Join(rel, n), depth+1); err != nil {
				return err
			}
		}
		return nil
	}
	return walk(int(parent.Fd()), name, ".", 0)
}
func copyEntryBytes(e sourceEntry, out io.Writer) error {
	f, err := e.openRegular()
	if err != nil {
		return err
	}
	defer f.Close()
	if _, err = io.CopyN(out, f, e.stat.Size); err != nil {
		return err
	}
	var extra [1]byte
	n, err := f.Read(extra[:])
	if n != 0 || err != io.EOF {
		return errors.New("source grew during copy")
	}
	var now unix.Stat_t
	if err = unix.Fstat(int(f.Fd()), &now); err != nil {
		return err
	}
	if !sameInode(&now, &e.stat) || now.Size != e.stat.Size || now.Mtim != e.stat.Mtim {
		return errors.New("source changed during copy")
	}
	return nil
}
func applyEntryMetadata(path string, st unix.Stat_t, symlink bool) error {
	if !symlink {
		if err := unix.Chmod(path, st.Mode&07777); err != nil {
			return err
		}
	}
	return unix.UtimesNanoAt(unix.AT_FDCWD, path, []unix.Timespec{st.Atim, st.Mtim}, unix.AT_SYMLINK_NOFOLLOW)
}

// Publish through the absolute-path renameat2 scheme already used by atomicDir
// and verified on Android. No file I/O is routed through /proc/self/fd aliases.
// Destination parents are app-private/trusted; identity checks detect changes.
func renameNewPath(source, dest string) error {
	return unix.Renameat2(unix.AT_FDCWD, source, unix.AT_FDCWD, dest, unix.RENAME_NOREPLACE)
}
func atomicPath(dest string, fn func(string) error) error {
	return atomicPathWithRename(dest, fn, renameNewPath)
}
func atomicPathWithRename(dest string, fn func(string) error, publish func(string, string) error) error {
	return atomicStagedPath(dest, func(stage string) (string, error) {
		payload := filepath.Join(stage, "payload")
		return payload, fn(payload)
	}, publish)
}

// prepare may return the staging directory itself or its single payload.
// The former keeps a copied directory under its final parent throughout.
func atomicStagedPath(dest string, prepare func(string) (string, error), publish func(string, string) error) error {
	return stagePath(dest, prepare, publish, true)
}

func stagePath(dest string, prepare func(string) (string, error), publish func(string, string) error, createParent bool) error {
	abs, err := filepath.Abs(dest)
	if err != nil {
		return err
	}
	if abs == "/" {
		return errors.New("destination cannot be filesystem root")
	}
	parentPath := filepath.Dir(abs)
	parent, err := openDirNoFollow(parentPath, createParent)
	if err != nil {
		return fmt.Errorf("open destination parent: %w", err)
	}
	defer parent.Close()
	parentInfo, err := parent.Stat()
	if err != nil {
		return err
	}
	checkParent := func() error {
		current, err := openDirNoFollow(parentPath, false)
		if err != nil {
			return err
		}
		defer current.Close()
		info, err := current.Stat()
		if err != nil {
			return err
		}
		if !os.SameFile(parentInfo, info) {
			return errors.New("destination parent changed during operation")
		}
		return nil
	}
	if _, err = os.Lstat(abs); !os.IsNotExist(err) {
		return errors.New("destination exists or cannot be inspected")
	}
	stagePath, err := os.MkdirTemp(parentPath, ".path-staging-")
	if err != nil {
		return fmt.Errorf("create private staging: %w", err)
	}
	stageInfo, err := os.Lstat(stagePath)
	if err != nil {
		return err
	}
	stagePublished := false
	defer func() {
		if stagePublished {
			return
		}
		current, err := os.Lstat(stagePath)
		if err == nil && os.SameFile(stageInfo, current) {
			removePrivateStage(stagePath)
		}
	}()
	if err = checkParent(); err != nil {
		return err
	}
	payload, err := prepare(stagePath)
	if err != nil {
		return fmt.Errorf("prepare new destination: %w", err)
	}
	if payload != stagePath && payload != filepath.Join(stagePath, "payload") {
		return errors.New("invalid private staging payload")
	}
	if err = checkParent(); err != nil {
		return err
	}
	currentStage, err := os.Lstat(stagePath)
	if err != nil || !currentStage.IsDir() || !os.SameFile(stageInfo, currentStage) {
		return errors.New("private staging changed during operation")
	}
	var rootMetadata unix.Stat_t
	if err = unix.Lstat(payload, &rootMetadata); err != nil {
		return err
	}
	stage, err := os.Open(stagePath)
	if err != nil {
		return err
	}
	err = stage.Sync()
	ce := stage.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	if err = publish(payload, abs); err != nil {
		return fmt.Errorf("publish new destination: %w", err)
	}
	stagePublished = payload == stagePath
	// Moving a directory across parents can update its mtime on Android/F2FS
	// (the '..' entry changes). Preserve the prepared root's metadata after
	// successful publication too, but only if it is still the same new inode.
	var published unix.Stat_t
	if err = unix.Lstat(abs, &published); err != nil {
		return fmt.Errorf("destination already published; cannot inspect root metadata: %w", err)
	}
	if !sameInode(&rootMetadata, &published) {
		return errors.New("destination already published but changed before root metadata restoration")
	}
	if published.Mtim != rootMetadata.Mtim || published.Atim != rootMetadata.Atim || published.Mode&07777 != rootMetadata.Mode&07777 {
		if err = applyEntryMetadata(abs, rootMetadata, rootMetadata.Mode&unix.S_IFMT == unix.S_IFLNK); err != nil {
			return fmt.Errorf("destination already published; root metadata restoration failed: %w", err)
		}
	}
	syncParent, err := os.Open(parentPath)
	if err == nil {
		err = syncParent.Sync()
		syncParent.Close()
	}
	if err != nil && createParent {
		event("durability-warning", "Object published, but parent directory sync unavailable: "+err.Error())
	}
	return nil
}

// Cleanup only private staging after its writer has stopped. Links are unlinked,
// not chmodded/traversed. No capabilities, O_PATH chmod or proc aliases are used.
func removePrivateStage(path string) {
	st, err := os.Lstat(path)
	if err != nil {
		return
	}
	if !st.IsDir() {
		_ = os.Remove(path)
		return
	}
	if err = os.Chmod(path, 0700); err != nil {
		return
	}
	entries, err := os.ReadDir(path)
	if err != nil {
		return
	}
	for _, entry := range entries {
		removePrivateStage(filepath.Join(path, entry.Name()))
	}
	_ = os.Remove(path)
}

func materializeEntry(e sourceEntry, target string) error {
	f, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	err = copyEntryBytes(e, f)
	if err == nil {
		err = f.Sync()
	}
	ce := f.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	return applyEntryMetadata(target, e.stat, false)
}
func linkOrMaterialize(e sourceEntry, previous, target string, link func(string, string) error) (bool, error) {
	err := link(previous, target)
	if err == nil {
		// Some proot environments emulate link as symlink. Never keep a symlink to
		// a transient staging path and never claim inode sharing unless verified.
		a, ae := os.Lstat(previous)
		b, be := os.Lstat(target)
		if ae == nil && be == nil && a.Mode().IsRegular() && b.Mode().IsRegular() && os.SameFile(a, b) {
			return true, nil
		}
		if be != nil {
			return false, be
		}
		if err = os.Remove(target); err != nil {
			return false, err
		}
	} else if !errors.Is(err, os.ErrPermission) && !errors.Is(err, unix.EXDEV) && !errors.Is(err, unix.EOPNOTSUPP) && !errors.Is(err, unix.ENOSYS) && !errors.Is(err, unix.EMLINK) {
		return false, err
	}
	event("copy-warning", "Hardlink unavailable or emulated; materializing an independent file, inode sharing is not preserved")
	return false, materializeEntry(e, target)
}

func copyPath(source, dest string) error { return copyPathLimited(source, dest, defaultTransferLimits) }
func copyPathLimited(source, dest string, limits transferLimits) error {
	event("copy", "Copying path without following links")
	return copyPathChecked(source, dest, limits, renameNewPath, true)
}
func copyPathChecked(source, dest string, limits transferLimits, publish func(string, string) error, createParent bool) error {
	src, err := filepath.Abs(source)
	if err != nil {
		return err
	}
	dst, err := filepath.Abs(dest)
	if err != nil {
		return err
	}
	// Reject staging inside the source tree, otherwise recursive backup would
	// consume its own output. Path ancestors are verified no-follow below.
	rel, err := filepath.Rel(src, dst)
	if err != nil {
		return err
	}
	if rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator))) {
		return errors.New("destination is inside or equals source")
	}
	return stagePath(dst, func(stage string) (string, error) {
		payload := filepath.Join(stage, "payload")
		type attrs struct {
			path string
			st   unix.Stat_t
		}
		var dirs []attrs
		type inode struct {
			dev uint64
			ino uint64
		}
		type saved struct {
			path string
			st   unix.Stat_t
		}
		links := map[inode]saved{}
		err := walkNoFollow(src, limits, func(e sourceEntry) error {
			target := payload
			if e.rel != "." {
				target = filepath.Join(payload, e.rel)
			}
			switch e.stat.Mode & unix.S_IFMT {
			case unix.S_IFDIR:
				if e.rel == "." {
					// A cross-parent rename needs write permission on the moved
					// directory for '..'. Publish this sibling in place instead,
					// with even read-only modes finalized before the rename.
					payload, target = stage, stage
				} else if err := os.Mkdir(target, 0700); err != nil {
					return err
				}
				dirs = append(dirs, attrs{target, e.stat})
				return nil
			case unix.S_IFLNK:
				link, err := e.readlink()
				if err != nil {
					return err
				}
				if err = os.Symlink(link, target); err != nil {
					return err
				}
				return applyEntryMetadata(target, e.stat, true)
			case unix.S_IFREG:
				key := inode{uint64(e.stat.Dev), uint64(e.stat.Ino)}
				if previous, ok := links[key]; ok {
					if previous.st.Size != e.stat.Size || previous.st.Mtim != e.stat.Mtim {
						return errors.New("hardlinked source changed during copy")
					}
					_, err := linkOrMaterialize(e, previous.path, target, os.Link)
					return err
				}
				if err := materializeEntry(e, target); err != nil {
					return err
				}
				links[key] = saved{target, e.stat}
				return nil
			}
			return errors.New("unsupported source")
		})
		if err != nil {
			return "", err
		}
		for i := len(dirs) - 1; i >= 0; i-- {
			if err = applyEntryMetadata(dirs[i].path, dirs[i].st, false); err != nil {
				return "", err
			}
		}
		return payload, nil
	}, publish, createParent)
}
