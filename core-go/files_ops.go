package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"
)

type fsEntry struct {
	Name       string `json:"name"`
	Path       string `json:"path"`
	Kind       string `json:"kind"`
	Size       int64  `json:"size"`
	Mode       string `json:"mode"`
	ModifiedMs int64  `json:"modifiedMs"`
	Mounted    bool   `json:"mounted"`
	Identity   string `json:"identity"`
}

func (n *fsNamespace) entryFor(r *fsNode) fsEntry {
	k := "file"
	switch r.stat.Mode & unix.S_IFMT {
	case unix.S_IFDIR:
		k = "directory"
	case unix.S_IFLNK:
		k = "symlink"
	}
	// Bind the listing to this object and its mount, even when another mount
	// exposes a hard link to the same file. Never send host paths to the UI.
	source, target, root := n.Rootfs, "/", n.stat
	if r.fence >= 0 {
		m := &n.Mounts[r.fence]
		source, target, root = m.Source, m.Target, m.stat
	}
	h := sha256.New()
	fmt.Fprintf(h, "%s\x00%s\x00%d:%d:%d:%d:%d:%d:%d:%d",
		source, target, root.Dev, root.Ino, r.stat.Dev, r.stat.Ino,
		r.stat.Ctim.Sec, r.stat.Ctim.Nsec, r.stat.Mtim.Sec, r.stat.Mtim.Nsec)
	return fsEntry{Name: path.Base(r.guest), Path: r.guest, Kind: k, Size: r.stat.Size,
		Mode: fmt.Sprintf("%04o", r.stat.Mode&07777), ModifiedMs: r.stat.Mtim.Sec*1000 + r.stat.Mtim.Nsec/1000000,
		Mounted: r.fence >= 0 || r.virtual, Identity: hex.EncodeToString(h.Sum(nil))}
}
func (n *fsNamespace) list(p string, offset, limit int) (map[string]any, error) {
	if offset < 0 || limit < 1 || limit > 500 {
		return nil, errors.New("offset must be >=0 and limit 1..500")
	}
	r, e := n.resolve(p, true, false)
	if e != nil {
		return nil, e
	}
	defer r.close()
	if r.stat.Mode&unix.S_IFMT != unix.S_IFDIR {
		return nil, errors.New("list requires directory")
	}
	names := map[string]bool{}
	if !r.virtual {
		fd, e := unix.Openat(int(r.parent.Fd()), r.name, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if e != nil {
			return nil, e
		}
		f := os.NewFile(uintptr(fd), "fs-list")
		var st unix.Stat_t
		e = unix.Fstat(fd, &st)
		if e != nil || !sameInode(&st, &r.stat) {
			f.Close()
			return nil, errors.New("listed directory changed")
		}
		es, e := f.ReadDir(maxObjectFiles + 1)
		f.Close()
		if e != nil && e != io.EOF {
			return nil, e
		}
		if len(es) > maxObjectFiles {
			return nil, errors.New("directory entry limit exceeded")
		}
		for _, entry := range es {
			names[entry.Name()] = true
		}
	}
	for _, m := range n.Mounts {
		prefix := r.guest + "/"
		if r.guest == "/" {
			prefix = "/"
		}
		if strings.HasPrefix(m.Target, prefix) {
			suffix := strings.TrimPrefix(m.Target, prefix)
			if suffix != "" {
				names[strings.Split(suffix, "/")[0]] = true
			}
		}
	}
	ordered := make([]string, 0, len(names))
	skippedNonUTF8 := 0
	for name := range names {
		// encoding/json replaces invalid bytes with U+FFFD, conflating distinct paths.
		if !utf8.ValidString(name) {
			skippedNonUTF8++
			continue
		}
		if fsSystemPath(path.Join(r.guest, name)) {
			continue
		}
		ordered = append(ordered, name)
	}
	sort.Strings(ordered)
	entries := make([]fsEntry, 0)
	for i, name := range ordered {
		node, e := n.resolve(path.Join(r.guest, name), false, false)
		if e != nil {
			return nil, e
		}
		if i >= offset && i-offset < limit {
			entries = append(entries, n.entryFor(node))
		}
		node.close()
	}
	var next any
	if offset < len(ordered) && limit < len(ordered)-offset {
		next = offset + limit
	}
	return map[string]any{"stage": "fs", "type": "list", "path": r.guest, "entries": entries, "total": len(ordered), "nextOffset": next, "skippedNonUtf8": skippedNonUTF8}, nil
}
func fsHash(f *os.File, st unix.Stat_t, out io.Writer, maxBytes int64) (string, error) {
	h := sha256.New()
	buf := make([]byte, 65536)
	var total int64
	for {
		n, e := f.Read(buf)
		if n > 0 {
			if int64(n) > st.Size-total {
				return "", errors.New("file grew while reading")
			}
			h.Write(buf[:n])
			keep := int64(n)
			if keep > maxBytes-total {
				keep = maxBytes - total
			}
			if out != nil && keep > 0 {
				if _, err := out.Write(buf[:keep]); err != nil {
					return "", err
				}
			}
			total += int64(n)
		}
		if e == io.EOF {
			break
		}
		if e != nil {
			return "", e
		}
	}
	var now unix.Stat_t
	if e := unix.Fstat(int(f.Fd()), &now); e != nil {
		return "", e
	}
	if total != st.Size || !sameInode(&st, &now) || st.Size != now.Size || st.Mtim != now.Mtim || st.Ctim != now.Ctim {
		return "", errors.New("file changed while reading")
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}
func (n *fsNamespace) read(p, dest string, maxBytes int64) (map[string]any, error) {
	if maxBytes < 0 || maxBytes > fsMaxExport {
		return nil, errors.New("maxBytes must be 0..10GiB")
	}
	if e := fsCanonicalHost(dest); e != nil {
		return nil, e
	}
	r, e := n.resolve(p, true, false)
	if e != nil {
		return nil, e
	}
	defer r.close()
	if r.stat.Mode&unix.S_IFMT != unix.S_IFREG || r.stat.Size < 0 || r.stat.Size > fsMaxExport {
		return nil, errors.New("read requires regular file <=10GiB")
	}
	f, e := (sourceEntry{parent: int(r.parent.Fd()), name: r.name, stat: r.stat}).openRegular()
	if e != nil {
		return nil, e
	}
	defer f.Close()
	outNode, e := fsHostDestination(dest)
	if e != nil {
		return nil, e
	}
	defer outNode.close()
	var hash string
	e = fsPublish(outNode, false, nil, func(payload string) error {
		out, e := os.OpenFile(payload, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if e != nil {
			return e
		}
		hash, e = fsHash(f, r.stat, out, maxBytes)
		if e == nil {
			e = out.Sync()
		}
		ce := out.Close()
		if e == nil {
			e = ce
		}
		return e
	})
	if e != nil {
		return nil, e
	}
	return map[string]any{"stage": "fs", "type": "read", "path": r.guest, "size": r.stat.Size, "sha256": hash, "truncated": r.stat.Size > maxBytes}, nil
}
func fsHostDestination(p string) (*fsNode, error) {
	if e := fsCanonicalHost(p); e != nil {
		return nil, e
	}
	parent, name, e := sourceParent(p)
	if e != nil {
		return nil, e
	}
	r := &fsNode{parent: parent, name: name, host: p, missing: true}
	var st unix.Stat_t
	e = unix.Fstatat(int(parent.Fd()), name, &st, unix.AT_SYMLINK_NOFOLLOW)
	if e != unix.ENOENT {
		r.close()
		return nil, errors.New("private output already exists or cannot be inspected")
	}
	return r, nil
}

// Privately prepare/fsync/revalidate/CAS then atomically publish. Never unlink
// old data on failure. Absolute rename preserves the Android-tested 0.3 rule.
func fsPublish(r *fsNode, replace bool, before func() error, prepare func(string) error) error {
	return fsPublishChecked(r, replace, before, prepare, nil, unix.Renameat2)
}
func fsPublishChecked(r *fsNode, replace bool, before func() error, prepare func(string) error, verifyOld func(string, unix.Stat_t) error, publish func(int, string, int, string, uint) error) error {
	if e := r.checkParent(); e != nil {
		return e
	}
	stage, e := os.MkdirTemp(filepath.Dir(r.host), ".fs-staging-")
	if e != nil {
		return e
	}
	info, e := os.Lstat(stage)
	if e != nil {
		return e
	}
	cleanupSafe := true
	defer func() {
		current, e := os.Lstat(stage)
		if cleanupSafe && e == nil && os.SameFile(info, current) {
			removePrivateStage(stage)
		}
	}()
	if e = r.checkParent(); e != nil {
		return e
	}
	payload := filepath.Join(stage, "payload")
	if e = prepare(payload); e != nil {
		return e
	}
	current, e := os.Lstat(stage)
	if e != nil || !current.IsDir() || !os.SameFile(info, current) {
		return errors.New("private stage changed")
	}
	var prepared unix.Stat_t
	if e = unix.Lstat(payload, &prepared); e != nil {
		return e
	}
	if prepared.Mode&unix.S_IFMT != unix.S_IFREG {
		return errors.New("prepared payload is not regular")
	}
	if e = r.checkParent(); e != nil {
		return e
	}
	if before != nil {
		if e = before(); e != nil {
			return e
		}
	}
	flag := uint(unix.RENAME_NOREPLACE)
	if replace {
		flag = unix.RENAME_EXCHANGE
	}
	if replace {
		cleanupSafe = false
	}
	if e = publish(unix.AT_FDCWD, payload, unix.AT_FDCWD, r.host, flag); e != nil {
		var staged unix.Stat_t
		if inspect := unix.Lstat(payload, &staged); inspect == nil && sameInode(&staged, &prepared) {
			cleanupSafe = true
		}
		if !cleanupSafe {
			return fmt.Errorf("%w; uncertain publication recovery data retained at %s", e, stage)
		}
		return e
	}
	rollback := func(cause error) error {
		if !replace {
			return cause
		}
		var current unix.Stat_t
		if e := unix.Lstat(r.host, &current); e == nil && sameInode(&current, &prepared) {
			// Exchange back, never unlink. If another writer changes the target
			// concurrently, its data is still preserved in the private stage.
			if e = publish(unix.AT_FDCWD, payload, unix.AT_FDCWD, r.host, unix.RENAME_EXCHANGE); e == nil {
				var staged unix.Stat_t
				if e = unix.Lstat(payload, &staged); e == nil && sameInode(&staged, &prepared) {
					cleanupSafe = true
					return cause
				}
			}
		}
		return fmt.Errorf("%w; recovery data retained at %s", cause, stage)
	}
	if replace {
		var old unix.Stat_t
		if e = unix.Lstat(payload, &old); e != nil {
			return rollback(e)
		}
		if !sameInode(&old, &r.stat) || old.Size != r.stat.Size || old.Mtim != r.stat.Mtim || old.Mode != r.stat.Mode {
			return rollback(errors.New("destination changed during atomic replacement"))
		}
		if verifyOld != nil {
			if e = verifyOld(payload, old); e != nil {
				return rollback(e)
			}
		}
	}
	var published unix.Stat_t
	if e = unix.Lstat(r.host, &published); e != nil {
		return rollback(fmt.Errorf("already published; metadata inspection failed: %w", e))
	}
	if !sameInode(&prepared, &published) {
		return rollback(errors.New("already published inode changed"))
	}
	if published.Mode&07777 != prepared.Mode&07777 || published.Mtim != prepared.Mtim || published.Atim != prepared.Atim {
		if e = applyEntryMetadata(r.host, prepared, false); e != nil {
			return rollback(fmt.Errorf("already published; metadata restoration failed: %w", e))
		}
	}
	cleanupSafe = true
	if f, e := os.Open(filepath.Dir(r.host)); e == nil {
		_ = f.Sync()
		f.Close()
	}
	return nil
}
func fsExpected(expected string) error {
	if expected == "-" {
		return nil
	}
	b, e := hex.DecodeString(expected)
	if e != nil || len(b) != 32 || strings.ToLower(expected) != expected {
		return errors.New("expected SHA256 must be lowercase hex or '-'")
	}
	return nil
}
func (n *fsNamespace) write(p, input string, overwrite bool, expected string) (map[string]any, error) {
	if e := fsExpected(expected); e != nil {
		return nil, e
	}
	if !overwrite && expected != "-" {
		return nil, errors.New("CAS is only valid for explicit replace")
	}
	r, e := n.resolve(p, false, true)
	if e != nil {
		return nil, e
	}
	defer r.close()
	fileMountRoot := r.fence >= 0 && n.Mounts[r.fence].Kind == "file" && r.guest == n.Mounts[r.fence].Target
	if !fileMountRoot {
		if e = n.mutable(r); e != nil {
			return nil, e
		}
	}
	if overwrite {
		if r.missing || r.stat.Mode&unix.S_IFMT != unix.S_IFREG || r.stat.Size < 0 || r.stat.Size > fsMaxExport {
			return nil, errors.New("replace requires existing regular file <=10GiB")
		}
	} else if !r.missing {
		return nil, errors.New("create refuses existing entry")
	}
	f, st, e := fsRegularHost(input, fsMaxPayload)
	if e != nil {
		return nil, e
	}
	defer f.Close()
	checkOld := func() error {
		if e := r.current(); e != nil {
			return e
		}
		if overwrite && expected != "-" {
			old, e := (sourceEntry{parent: int(r.parent.Fd()), name: r.name, stat: r.stat}).openRegular()
			if e != nil {
				return e
			}
			hash, e := fsHash(old, r.stat, nil, 0)
			old.Close()
			if e != nil {
				return e
			}
			if hash != expected {
				return errors.New("expected SHA256 mismatch")
			}
		}
		return nil
	}
	if e = checkOld(); e != nil {
		return nil, e
	}
	verifyOld := func(payload string, oldStat unix.Stat_t) error {
		if expected == "-" {
			return nil
		}
		old, _, e := fsRegularHost(payload, fsMaxExport)
		if e != nil {
			return e
		}
		defer old.Close()
		hash, e := fsHash(old, oldStat, nil, 0)
		if e != nil {
			return e
		}
		if hash != expected {
			return errors.New("expected SHA256 mismatch after atomic exchange")
		}
		return nil
	}
	var hash string
	e = fsPublishChecked(r, overwrite, checkOld, func(payload string) error {
		out, e := os.OpenFile(payload, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if e != nil {
			return e
		}
		hash, e = fsHash(f, st, out, st.Size)
		if e == nil && overwrite {
			e = unix.Fchmod(int(out.Fd()), r.stat.Mode&07777)
		}
		if e == nil {
			e = out.Sync()
		}
		ce := out.Close()
		if e == nil {
			e = ce
		}
		return e
	}, verifyOld, unix.Renameat2)
	if e != nil {
		return nil, e
	}
	return map[string]any{"stage": "fs", "type": "write", "path": r.guest, "size": st.Size, "sha256": hash}, nil
}
func (n *fsNamespace) mkdir(p string) (map[string]any, error) {
	r, e := n.resolve(p, false, true)
	if e != nil {
		return nil, e
	}
	defer r.close()
	if e = n.mutable(r); e != nil {
		return nil, e
	}
	if !r.missing {
		return nil, errors.New("mkdir refuses existing entry")
	}
	if e = r.checkParent(); e != nil {
		return nil, e
	}
	if e = unix.Mkdirat(int(r.parent.Fd()), r.name, 0755); e != nil {
		return nil, e
	}
	return map[string]any{"stage": "fs", "type": "mkdir", "path": r.guest}, nil
}
func (n *fsNamespace) rename(from, to string) (map[string]any, error) {
	a, e := n.resolve(from, false, false)
	if e != nil {
		return nil, e
	}
	defer a.close()
	b, e := n.resolve(to, false, true)
	if e != nil {
		return nil, e
	}
	defer b.close()
	return n.renameNodes(a, b)
}
func (n *fsNamespace) renameNodes(a, b *fsNode) (map[string]any, error) {
	var e error
	if e = n.mutable(a); e != nil {
		return nil, e
	}
	if e = n.mutable(b); e != nil {
		return nil, e
	}
	if a.fence != b.fence {
		return nil, errors.New("rename across mount fence is forbidden")
	}
	if !b.missing {
		return nil, errors.New("rename never overwrites")
	}
	if a.stat.Mode&unix.S_IFMT == unix.S_IFDIR && strings.HasPrefix(b.guest, a.guest+"/") {
		return nil, errors.New("cannot rename directory inside itself")
	}
	if e = a.checkParent(); e != nil {
		return nil, e
	}
	if e = b.checkParent(); e != nil {
		return nil, e
	}
	if e = renameNewPath(a.host, b.host); e != nil {
		return nil, e
	}
	var st unix.Stat_t
	if e = unix.Lstat(b.host, &st); e != nil {
		return nil, fmt.Errorf("already renamed; metadata inspection: %w", e)
	}
	if !sameInode(&st, &a.stat) {
		return nil, errors.New("renamed inode changed")
	}
	if st.Mtim != a.stat.Mtim || st.Atim != a.stat.Atim || st.Mode != a.stat.Mode {
		if e = applyEntryMetadata(b.host, a.stat, a.stat.Mode&unix.S_IFMT == unix.S_IFLNK); e != nil {
			return nil, fmt.Errorf("already renamed; metadata restoration: %w", e)
		}
	}
	return map[string]any{"stage": "fs", "type": "rename", "path": a.guest, "to": b.guest}, nil
}
func (n *fsNamespace) delete(p string, recursive bool) (map[string]any, error) {
	r, e := n.resolve(p, false, false)
	if e != nil {
		return nil, e
	}
	defer r.close()
	return n.deleteNode(r, recursive)
}
func (n *fsNamespace) deleteNode(r *fsNode, recursive bool) (map[string]any, error) {
	var e error
	if e = n.mutable(r); e != nil {
		return nil, e
	}
	if e = r.checkParent(); e != nil {
		return nil, e
	}
	if !recursive || r.stat.Mode&unix.S_IFMT != unix.S_IFDIR {
		flag := 0
		if r.stat.Mode&unix.S_IFMT == unix.S_IFDIR {
			flag = unix.AT_REMOVEDIR
		}
		if e = unix.Unlinkat(int(r.parent.Fd()), r.name, flag); e != nil {
			return nil, e
		}
	} else {
		var entries []sourceEntry
		if e = walkNoFollow(r.host, defaultTransferLimits, func(entry sourceEntry) error {
			entries = append(entries, sourceEntry{rel: entry.rel, stat: entry.stat})
			return nil
		}); e != nil {
			return nil, e
		}
		for i := len(entries) - 1; i >= 0; i-- {
			entry := entries[i]
			gp := r.guest
			if entry.rel != "." {
				gp = path.Join(gp, filepath.ToSlash(entry.rel))
			}
			node, e := n.resolve(gp, false, false)
			if e != nil {
				return nil, e
			}
			if !sameInode(&node.stat, &entry.stat) || node.stat.Mode != entry.stat.Mode || (node.stat.Mode&unix.S_IFMT != unix.S_IFDIR && (node.stat.Size != entry.stat.Size || node.stat.Mtim != entry.stat.Mtim)) {
				node.close()
				return nil, errors.New("recursive entry changed")
			}
			flag := 0
			if node.stat.Mode&unix.S_IFMT == unix.S_IFDIR {
				flag = unix.AT_REMOVEDIR
			}
			e = unix.Unlinkat(int(node.parent.Fd()), node.name, flag)
			node.close()
			if e != nil {
				return nil, e
			}
		}
	}
	return map[string]any{"stage": "fs", "type": "delete", "path": r.guest}, nil
}
func fsBool(s string) (bool, error) {
	switch s {
	case "true":
		return true, nil
	case "false":
		return false, nil
	}
	return false, errors.New("boolean must be exactly true or false")
}
func filesCLI(op string, args []string) error {
	run := func() (map[string]any, error) {
		if len(args) < 2 {
			return nil, errors.New("fs command requires namespace and guest path")
		}
		n, e := fsLoad(args[0])
		if e != nil {
			return nil, e
		}
		defer n.close()
		switch op {
		case "fs-batch":
			if len(args) != 2 {
				return nil, errors.New("fs-batch manifest privateSelection")
			}
			return n.batchFile(args[1])
		case "fs-list":
			if len(args) > 4 {
				return nil, errors.New("fs-list manifest path [offset] [limit]")
			}
			offset, limit := 0, 100
			if len(args) > 2 {
				offset, e = strconv.Atoi(args[2])
				if e != nil {
					return nil, e
				}
			}
			if len(args) > 3 {
				limit, e = strconv.Atoi(args[3])
				if e != nil {
					return nil, e
				}
			}
			return n.list(args[1], offset, limit)
		case "fs-read":
			if len(args) != 4 {
				return nil, errors.New("fs-read manifest path newPrivateOutput maxBytes")
			}
			max, e := strconv.ParseInt(args[3], 10, 64)
			if e != nil {
				return nil, e
			}
			return n.read(args[1], args[2], max)
		case "fs-write":
			if len(args) != 5 {
				return nil, errors.New("fs-write manifest path inputPrivateFile overwrite(true|false) expectedSha256|'-'")
			}
			b, e := fsBool(args[3])
			if e != nil {
				return nil, e
			}
			return n.write(args[1], args[2], b, args[4])
		case "fs-mkdir":
			if len(args) != 2 {
				return nil, errors.New("fs-mkdir manifest path")
			}
			return n.mkdir(args[1])
		case "fs-rename":
			if len(args) != 3 {
				return nil, errors.New("fs-rename manifest from to")
			}
			return n.rename(args[1], args[2])
		case "fs-delete":
			if len(args) != 3 {
				return nil, errors.New("fs-delete manifest path recursive(true|false)")
			}
			b, e := fsBool(args[2])
			if e != nil {
				return nil, e
			}
			return n.delete(args[1], b)
		}
		return nil, errors.New("unknown fs operation")
	}
	result, e := run()
	if e != nil {
		failure := map[string]any{"stage": "fs", "type": "error", "message": e.Error()}
		if op == "fs-batch" && result != nil {
			failure["completed"] = result["completed"]
		}
		_ = json.NewEncoder(os.Stdout).Encode(failure)
		return e
	}
	return json.NewEncoder(os.Stdout).Encode(result)
}
