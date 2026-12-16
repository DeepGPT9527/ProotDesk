package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"golang.org/x/sys/unix"
	"io"
	"os"
	"path"
	"path/filepath"
	"strings"
)

const fsMaxManifest = 1 << 20
const fsMaxPayload int64 = 64 << 20
const fsMaxExport int64 = 10 << 30

type fsMount struct {
	Source string `json:"source"`
	Target string `json:"target"`
	Kind   string `json:"kind"`
	dir    *os.File
	parent *os.File
	name   string
	stat   unix.Stat_t
}
type fsNamespace struct {
	Rootfs string    `json:"rootfs"`
	Mounts []fsMount `json:"mounts"`
	root   *os.File
	stat   unix.Stat_t
}

func fsCanonicalHost(p string) error {
	if !filepath.IsAbs(p) || filepath.Clean(p) != p || strings.ContainsRune(p, 0) || p == "/" {
		return errors.New("host path must be canonical absolute non-root")
	}
	if fsSystemPath(p) {
		return errors.New("virtual system host source is forbidden")
	}
	return nil
}
func fsSystemPath(p string) bool {
	for _, s := range []string{"/proc", "/sys", "/dev"} {
		if p == s || strings.HasPrefix(p, s+"/") {
			return true
		}
	}
	return false
}
func fsGuest(p string) error {
	if !strings.HasPrefix(p, "/") || strings.ContainsRune(p, 0) || len(p) > 4096 || len(strings.Split(p, "/")) > maxObjectDepth {
		return errors.New("guest path must be absolute and bounded")
	}
	return nil
}
func fsRegularHost(p string, limit int64) (*os.File, unix.Stat_t, error) {
	var st unix.Stat_t
	if e := fsCanonicalHost(p); e != nil {
		return nil, st, e
	}
	parent, name, e := sourceParent(p)
	if e != nil {
		return nil, st, e
	}
	defer parent.Close()
	if e = unix.Fstatat(int(parent.Fd()), name, &st, unix.AT_SYMLINK_NOFOLLOW); e != nil {
		return nil, st, e
	}
	if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Size < 0 || st.Size > limit {
		return nil, st, errors.New("private input must be a bounded real regular file")
	}
	f, e := (sourceEntry{parent: int(parent.Fd()), name: name, stat: st}).openRegular()
	return f, st, e
}
func fsLoad(p string) (*fsNamespace, error) {
	f, _, e := fsRegularHost(p, fsMaxManifest)
	if e != nil {
		return nil, e
	}
	defer f.Close()
	b, e := io.ReadAll(io.LimitReader(f, fsMaxManifest+1))
	if e != nil {
		return nil, e
	}
	if len(b) > fsMaxManifest {
		return nil, errors.New("namespace manifest too large")
	}
	n := &fsNamespace{}
	d := json.NewDecoder(bytes.NewReader(b))
	d.DisallowUnknownFields()
	if e = d.Decode(n); e != nil {
		return nil, e
	}
	if d.Decode(new(any)) != io.EOF {
		return nil, errors.New("namespace contains trailing JSON")
	}
	if len(n.Mounts) > 512 {
		return nil, errors.New("too many namespace mounts")
	}
	if e = fsCanonicalHost(n.Rootfs); e != nil {
		return nil, e
	}
	n.root, e = openDirNoFollow(n.Rootfs, false)
	if e != nil {
		return nil, e
	}
	fail := func(e error) (*fsNamespace, error) { n.close(); return nil, e }
	if e = unix.Fstat(int(n.root.Fd()), &n.stat); e != nil {
		return fail(e)
	}
	seen := map[string]bool{}
	for i := range n.Mounts {
		m := &n.Mounts[i]
		if e = fsGuest(m.Target); e != nil {
			return fail(e)
		}
		if path.Clean(m.Target) != m.Target || m.Target == "/" || fsSystemPath(m.Target) || seen[m.Target] {
			return fail(errors.New("mount target must be unique canonical non-system non-root guest path"))
		}
		seen[m.Target] = true
		if e = fsCanonicalHost(m.Source); e != nil {
			return fail(e)
		}
		switch m.Kind {
		case "directory":
			m.dir, e = openDirNoFollow(m.Source, false)
			if e == nil {
				e = unix.Fstat(int(m.dir.Fd()), &m.stat)
			}
		case "file":
			m.parent, m.name, e = sourceParent(m.Source)
			if e == nil {
				e = unix.Fstatat(int(m.parent.Fd()), m.name, &m.stat, unix.AT_SYMLINK_NOFOLLOW)
			}
			if e == nil && m.stat.Mode&unix.S_IFMT != unix.S_IFREG {
				e = errors.New("file mount must be a real regular file")
			}
		default:
			e = errors.New("mount kind must be file or directory")
		}
		if e != nil {
			return fail(e)
		}
	}
	for _, m := range n.Mounts {
		if m.Kind == "file" {
			for _, other := range n.Mounts {
				if strings.HasPrefix(other.Target, m.Target+"/") {
					return fail(errors.New("nested mount beneath file mount"))
				}
			}
		}
	}
	return n, nil
}
func (n *fsNamespace) close() {
	if n.root != nil {
		n.root.Close()
	}
	for i := range n.Mounts {
		m := &n.Mounts[i]
		if m.dir != nil {
			m.dir.Close()
		}
		if m.parent != nil {
			m.parent.Close()
		}
	}
}
func (n *fsNamespace) fence(p string) int {
	best := -1
	l := 0
	for i, m := range n.Mounts {
		if (p == m.Target || strings.HasPrefix(p, m.Target+"/")) && len(m.Target) > l {
			best = i
			l = len(m.Target)
		}
	}
	return best
}
func (n *fsNamespace) mountAncestor(p string) bool {
	for _, m := range n.Mounts {
		if p == "/" || strings.HasPrefix(m.Target, p+"/") {
			return true
		}
	}
	return false
}

type fsNode struct {
	parent            *os.File
	name, guest, host string
	stat              unix.Stat_t
	fence             int
	virtual, missing  bool
}

func (r *fsNode) close() {
	if r.parent != nil {
		r.parent.Close()
	}
}
func fsDup(fd int) (*os.File, error) {
	n, e := unix.FcntlInt(uintptr(fd), unix.F_DUPFD_CLOEXEC, 0)
	if e != nil {
		return nil, e
	}
	return os.NewFile(uintptr(n), "fs-anchor"), nil
}

// Every host lookup is anchored, no-follow, O_PATH search; never /proc aliases.
func (n *fsNamespace) lookup(p string) (*fsNode, error) {
	if fsSystemPath(p) {
		return nil, errors.New("virtual system paths are forbidden")
	}
	r := &fsNode{guest: p, fence: n.fence(p)}
	base := n.Rootfs
	fd := int(n.root.Fd())
	rootStat := n.stat
	rel := strings.TrimPrefix(p, "/")
	if r.fence >= 0 {
		m := &n.Mounts[r.fence]
		base = m.Source
		rootStat = m.stat
		rel = strings.TrimPrefix(strings.TrimPrefix(p, m.Target), "/")
		if m.Kind == "file" {
			if rel != "" {
				return nil, errors.New("file mount is not a directory")
			}
			f, e := fsDup(int(m.parent.Fd()))
			if e != nil {
				return nil, e
			}
			r.parent = f
			r.name = m.name
			r.host = m.Source
			if e = unix.Fstatat(int(f.Fd()), r.name, &r.stat, unix.AT_SYMLINK_NOFOLLOW); e != nil {
				r.close()
				return nil, e
			}
			if !sameInode(&r.stat, &m.stat) {
				r.close()
				return nil, errors.New("mount source changed")
			}
			return r, nil
		}
		fd = int(m.dir.Fd())
	}
	r.host = base
	if rel != "" {
		r.host = filepath.Join(base, rel)
	}
	parts := strings.Split(rel, "/")
	if rel == "" {
		parts = []string{"."}
	}
	parent, e := fsDup(fd)
	if e != nil {
		return nil, e
	}
	r.parent = parent
	for _, part := range parts[:len(parts)-1] {
		next, err := unix.Openat(int(r.parent.Fd()), part, unix.O_PATH|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if err != nil {
			r.close()
			if err == unix.ENOENT && n.mountAncestor(p) {
				r.parent = nil
				r.virtual = true
				r.stat = unix.Stat_t{Mode: unix.S_IFDIR | 0755}
				return r, nil
			}
			return nil, err
		}
		var st unix.Stat_t
		err = unix.Fstat(next, &st)
		if err != nil || st.Dev != rootStat.Dev {
			unix.Close(next)
			r.close()
			return nil, errors.New("host filesystem fence crossed")
		}
		r.parent.Close()
		r.parent = os.NewFile(uintptr(next), "fs-parent")
	}
	r.name = parts[len(parts)-1]
	e = unix.Fstatat(int(r.parent.Fd()), r.name, &r.stat, unix.AT_SYMLINK_NOFOLLOW)
	if e == unix.ENOENT {
		r.missing = true
		if n.mountAncestor(p) {
			r.virtual = true
			r.missing = false
			r.stat = unix.Stat_t{Mode: unix.S_IFDIR | 0755}
		}
		return r, nil
	}
	if e != nil {
		r.close()
		return nil, e
	}
	if r.stat.Dev != rootStat.Dev {
		r.close()
		return nil, errors.New("host filesystem fence crossed")
	}
	kind := r.stat.Mode & unix.S_IFMT
	if kind != unix.S_IFREG && kind != unix.S_IFDIR && kind != unix.S_IFLNK {
		r.close()
		return nil, errors.New("special file types are forbidden")
	}
	return r, nil
}

// Symlinks are guest-space paths; reselect longest mount at each component.
func (n *fsNamespace) resolve(p string, followLast, allowMissing bool) (*fsNode, error) {
	if e := fsGuest(p); e != nil {
		return nil, e
	}
	parts := strings.Split(p, "/")
	resolved := []string{}
	links := 0
	for len(parts) > 0 {
		part := parts[0]
		parts = parts[1:]
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			if len(resolved) > 0 {
				resolved = resolved[:len(resolved)-1]
			}
			continue
		}
		guest := "/" + strings.Join(append(append([]string(nil), resolved...), part), "/")
		if e := fsGuest(guest); e != nil {
			return nil, e
		}
		r, e := n.lookup(guest)
		if e != nil {
			return nil, e
		}
		if r.stat.Mode&unix.S_IFMT == unix.S_IFLNK && (followLast || len(parts) > 0) {
			links++
			if links > 40 {
				r.close()
				return nil, errors.New("more than 40 guest symlinks")
			}
			s, e := (sourceEntry{parent: int(r.parent.Fd()), name: r.name, stat: r.stat}).readlink()
			r.close()
			if e != nil {
				return nil, e
			}
			if strings.HasPrefix(s, "/") {
				resolved = nil
			}
			parts = append(strings.Split(s, "/"), parts...)
			continue
		}
		if r.missing && (!allowMissing || len(parts) > 0) {
			r.close()
			return nil, os.ErrNotExist
		}
		if len(parts) > 0 && r.stat.Mode&unix.S_IFMT != unix.S_IFDIR {
			r.close()
			return nil, errors.New("guest parent is not a directory")
		}
		r.close()
		resolved = append(resolved, part)
	}
	r, e := n.lookup("/" + strings.Join(resolved, "/"))
	if e != nil {
		return nil, e
	}
	if r.missing && !allowMissing {
		r.close()
		return nil, os.ErrNotExist
	}
	return r, nil
}
func (n *fsNamespace) mutable(r *fsNode) error {
	if r.guest == "/" || r.virtual {
		return errors.New("cannot modify namespace root or virtual mount ancestor")
	}
	for _, m := range n.Mounts {
		if r.guest == m.Target || strings.HasPrefix(m.Target, r.guest+"/") {
			return errors.New("cannot modify mount root or mount ancestor")
		}
	}
	return nil
}
func (r *fsNode) current() error {
	if r.parent == nil {
		return errors.New("virtual node has no physical parent")
	}
	var st unix.Stat_t
	e := unix.Fstatat(int(r.parent.Fd()), r.name, &st, unix.AT_SYMLINK_NOFOLLOW)
	if r.missing {
		if e == unix.ENOENT {
			return nil
		}
		return errors.New("destination appeared")
	}
	if e != nil {
		return e
	}
	if !sameInode(&st, &r.stat) || st.Size != r.stat.Size || st.Mtim != r.stat.Mtim || st.Mode != r.stat.Mode {
		return errors.New("guest entry changed")
	}
	return nil
}

// Absolute publication is the 0.3 Android scheme, with no-follow identity check.
func (r *fsNode) checkParent() error {
	f, e := openDirNoFollow(filepath.Dir(r.host), false)
	if e != nil {
		return e
	}
	defer f.Close()
	var a, b unix.Stat_t
	if e = unix.Fstat(int(f.Fd()), &a); e != nil {
		return e
	}
	if e = unix.Fstat(int(r.parent.Fd()), &b); e != nil {
		return e
	}
	if !sameInode(&a, &b) {
		return errors.New("guest parent moved or changed")
	}
	return r.current()
}

// FILES_OPERATIONS
