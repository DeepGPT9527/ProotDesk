package main

import (
	"archive/tar"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"path/filepath"
	"strings"

	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
	_ "golang.org/x/crypto/x509roots/fallback"
	"golang.org/x/sys/unix"
)

type Config struct {
	ImportedArchive bool     `json:"importedArchive"` // A missing key is reserved for legacy images with unknown origin.
	Image           string   `json:"image"`
	Digest          string   `json:"digest"`
	Platform        string   `json:"platform"`
	Env             []string `json:"env"`
	Entrypoint      []string `json:"entrypoint"`
	Cmd             []string `json:"cmd"`
	WorkingDir      string   `json:"workingDir"`
	ExposedPorts    []string `json:"exposedPorts"`
	Volumes         []string `json:"volumes"`
	RootfsBytes     int64    `json:"rootfsBytes"`
}

func event(stage, message string) {
	b, _ := json.Marshal(map[string]string{"stage": stage, "message": message})
	fmt.Println(string(b))
}
func main() {
	if len(os.Args) > 1 && os.Args[1] == "process-run" {
		os.Exit(processCLI(os.Args[2:]))
	}
	if len(os.Args) > 1 && os.Args[1] == "pty-run" {
		if terminalCLI(os.Args[2:]) != nil {
			os.Exit(1)
		}
		return
	}
	if len(os.Args) > 1 && strings.HasPrefix(os.Args[1], "fs-") {
		if filesCLI(os.Args[1], os.Args[2:]) != nil {
			os.Exit(1)
		}
		return
	}
	if dns := os.Getenv("PROOTDESK_DNS"); dns != "" {
		net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "udp", net.JoinHostPort(dns, "53"))
		}}
	}
	var err error
	if len(os.Args) < 3 {
		err = errors.New("usage: core container-backup <manifest> <output> | container-restore <archive> <newTarget> | pull <ref> <imageDir> | image-import <archive> <destObject> [reference] | image-export <object> <newArchive> [docker|oci] | metadata-refresh <imageDir> [--confirm-archive <digest>] | clone <imageDir> <containerDir> | volume-init <objectDir> <guestPath> <volumeDir> | mount-init <objectDir> <guestPath> <newHostPath> <file|directory> | copy-path <source> <newDest> | verify <rootfs>")
	} else {
		switch os.Args[1] {
		case "container-restore":
			if len(os.Args) != 4 {
				err = errors.New("container-restore archive newTarget")
			} else {
				err = containerRestore(os.Args[2], os.Args[3], os.Stdout)
			}
		case "container-backup":
			if len(os.Args) != 4 {
				err = errors.New("container-backup manifest output")
			} else {
				err = containerBackup(os.Args[2], os.Args[3], os.Stdout)
			}
		case "pull":
			if len(os.Args) != 4 {
				err = errors.New("pull requires reference and destination")
			} else {
				err = pull(os.Args[2], os.Args[3])
			}
		case "image-import":
			if len(os.Args) != 4 && len(os.Args) != 5 {
				err = errors.New("image-import requires archive, new object destination and optional reference")
			} else {
				ref := ""
				if len(os.Args) == 5 {
					ref = os.Args[4]
				}
				err = imageImport(os.Args[2], os.Args[3], ref)
			}
		case "image-export":
			if len(os.Args) != 4 && len(os.Args) != 5 {
				err = errors.New("image-export requires image object, new archive and optional docker|oci format")
			} else {
				format := "docker"
				if len(os.Args) == 5 {
					format = os.Args[4]
				}
				err = imageExport(os.Args[2], os.Args[3], format)
			}
		case "copy-path":
			if len(os.Args) != 4 {
				err = errors.New("copy-path requires source and new destination")
			} else {
				err = copyPath(os.Args[2], os.Args[3])
			}
		case "mount-init":
			if len(os.Args) != 6 {
				err = errors.New("mount-init requires object, guest path, new host path and file|directory")
			} else {
				err = mountInit(os.Args[2], os.Args[3], os.Args[4], os.Args[5])
			}
		case "metadata-refresh":
			err = metadataRefresh(os.Args[2], os.Args[3:]...)
		case "clone":
			if len(os.Args) != 4 {
				err = errors.New("clone requires image and destination")
			} else {
				err = clone(os.Args[2], os.Args[3])
			}
		case "volume-init":
			if len(os.Args) != 5 {
				err = errors.New("volume-init requires objectDir, guest path and new volume destination")
			} else {
				err = initVolume(os.Args[2], os.Args[3], os.Args[4])
			}
		case "verify":
			err = verify(os.Args[2])
		default:
			err = errors.New("unknown operation")
		}
	}
	if err != nil {
		reportError(err)
		os.Exit(1)
	}
	if os.Args[1] != "pull" {
		event("complete", "OK")
	}
}

// Stage complete objects in their destination filesystem. Never overwrite an existing object.
func atomicDir(dest string, fn func(string) error) error {
	return atomicDirWithPrefix(dest, ".staging-", fn)
}

func atomicDirWithPrefix(dest, prefix string, fn func(string) error) error {
	if prefix == "" || filepath.Base(prefix) != prefix || strings.ContainsAny(prefix, `/\\`) {
		return errors.New("invalid staging prefix")
	}
	dest, err := filepath.Abs(dest)
	if err != nil {
		return err
	}
	if _, err = os.Lstat(dest); !os.IsNotExist(err) {
		return fmt.Errorf("destination exists or cannot be inspected: %s", dest)
	}
	parent := filepath.Dir(dest)
	if err = os.MkdirAll(parent, 0700); err != nil {
		return err
	}
	stage, err := os.MkdirTemp(parent, prefix)
	if err != nil {
		return err
	}
	defer os.RemoveAll(stage)
	if err = fn(stage); err != nil {
		return err
	}
	if _, err = os.Lstat(dest); !os.IsNotExist(err) {
		return errors.New("destination appeared during operation")
	}
	return unix.Renameat2(unix.AT_FDCWD, stage, unix.AT_FDCWD, dest, unix.RENAME_NOREPLACE)
}
func pull(ref, dest string) error {
	var img v1.Image
	err := atomicDir(dest, func(stage string) error {
		event("pull", "Resolving "+ref+" (linux/arm64)")
		var err error
		img, err = pullFromSources(ref)
		if err != nil {
			return err
		}
		cf, err := img.ConfigFile()
		if err != nil {
			return err
		}
		if cf.Architecture != "arm64" || cf.OS != "linux" {
			return errors.New("only linux/arm64 images are supported")
		}
		digest, err := img.Digest()
		if err != nil {
			return err
		}
		imageEvent(img, "extract", "Extracting verified OCI layers from disk")
		r := mutate.Extract(img)
		defer r.Close()
		root := filepath.Join(stage, "rootfs")
		if err = extract(r, root, 8<<30, 500000); err != nil {
			return err
		}
		cfg, err := metadataConfig(ref, digest.String(), cf.Config, root)
		if err != nil {
			return err
		}
		b, err := json.MarshalIndent(cfg, "", "  ")
		if err != nil {
			return err
		}
		return os.WriteFile(filepath.Join(stage, "config.json"), b, 0600)
	})
	if img != nil {
		if err != nil {
			if d, ok := img.(*diskImage); ok {
				return &pullError{error: err, progress: d.progress}
			}
		} else {
			imageEvent(img, "complete", "Image committed atomically")
		}
	}
	return err
}
func archiveName(name string) (string, error) {
	if strings.ContainsRune(name, 0) {
		return "", errors.New("NUL in archive path")
	}
	for _, s := range strings.Split(name, "/") {
		if s == ".." {
			return "", fmt.Errorf("parent traversal in archive: %q", name)
		}
	}
	return strings.TrimPrefix(path.Clean("/"+name), "/"), nil
}

// Resolve existing parent symlinks in guest space, not host space. Absolute guest
// links stay rooted at root. Returning a missing suffix is useful for creation.
func guestPath(root, name string, followLast bool) (string, error) {
	root, err := filepath.Abs(root)
	if err != nil {
		return "", err
	}
	parts := strings.Split(strings.TrimPrefix(path.Clean("/"+name), "/"), "/")
	var resolved []string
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
		candidate := filepath.Join(append([]string{root}, append(resolved, part)...)...)
		st, e := os.Lstat(candidate)
		if e != nil && !os.IsNotExist(e) {
			return "", e
		}
		if e == nil && st.Mode()&os.ModeSymlink != 0 && (followLast || len(parts) > 0) {
			links++
			if links > 40 {
				return "", errors.New("too many guest symlinks")
			}
			target, e := os.Readlink(candidate)
			if e != nil {
				return "", e
			}
			if strings.HasPrefix(target, "/") {
				resolved = nil
			}
			parts = append(strings.Split(target, "/"), parts...)
			continue
		}
		if len(parts) > 0 && e == nil && !st.IsDir() {
			return "", fmt.Errorf("non-directory parent: %s", candidate)
		}
		resolved = append(resolved, part)
	}
	result := filepath.Join(append([]string{root}, resolved...)...)
	rel, e := filepath.Rel(root, result)
	if e != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(os.PathSeparator)) {
		return "", errors.New("root escape")
	}
	return result, nil
}

type link struct{ target, source string }

func extract(r io.Reader, root string, maxBytes int64, maxFiles int) error {
	if err := os.MkdirAll(root, 0700); err != nil {
		return err
	}
	tr := tar.NewReader(r)
	var links []link
	var size int64
	files := 0
	for {
		h, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		files++
		if files > maxFiles {
			return errors.New("archive file limit exceeded")
		}
		if h.Size < 0 || h.Size > maxBytes-size {
			return errors.New("archive byte limit exceeded")
		}
		size += h.Size
		name, err := archiveName(h.Name)
		if err != nil {
			return err
		}
		if name == "" || name == "." {
			continue
		}
		target, err := guestPath(root, name, false)
		if err != nil {
			return err
		}
		if target == root {
			return errors.New("entry resolves to root")
		}
		if err = os.MkdirAll(filepath.Dir(target), 0700); err != nil {
			return err
		}
		switch h.Typeflag {
		case tar.TypeDir:
			st, e := os.Lstat(target)
			if e == nil && !st.IsDir() {
				if e = os.RemoveAll(target); e != nil {
					return e
				}
			}
			if err = os.MkdirAll(target, os.FileMode(h.Mode)&0777|0700); err != nil {
				return err
			}
		case tar.TypeReg, tar.TypeRegA:
			if err = os.RemoveAll(target); err != nil {
				return err
			}
			f, e := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
			if e != nil {
				return e
			}
			_, e = io.CopyN(f, tr, h.Size)
			closeErr := f.Close()
			if e != nil {
				return e
			}
			if closeErr != nil {
				return closeErr
			}
			if err = os.Chmod(target, os.FileMode(h.Mode)&0777); err != nil {
				return err
			}
		case tar.TypeSymlink:
			if strings.ContainsRune(h.Linkname, 0) {
				return errors.New("NUL in symlink")
			}
			if err = os.RemoveAll(target); err != nil {
				return err
			}
			if err = os.Symlink(h.Linkname, target); err != nil {
				return err
			}
		case tar.TypeLink:
			source, e := archiveName(h.Linkname)
			if e != nil {
				return e
			}
			links = append(links, link{name, source})
		case tar.TypeChar, tar.TypeBlock, tar.TypeFifo:
			// Rootless Android cannot reproduce device nodes. Runtime binds /dev.
		default:
			return fmt.Errorf("unsupported tar entry type %d", h.Typeflag)
		}
	}
	for len(links) > 0 {
		var pending []link
		progress := false
		for _, l := range links {
			src, e := guestPath(root, l.source, true)
			if e != nil {
				return e
			}
			st, e := os.Stat(src)
			if os.IsNotExist(e) {
				pending = append(pending, l)
				continue
			}
			if e != nil {
				return e
			}
			if !st.Mode().IsRegular() {
				return errors.New("hardlink source not regular")
			}
			if st.Size() > maxBytes-size {
				return errors.New("hardlink expansion exceeds byte limit")
			}
			size += st.Size()
			dst, e := guestPath(root, l.target, false)
			if e != nil {
				return e
			}
			if dst == root || dst == src {
				return errors.New("invalid hardlink destination")
			}
			if e = os.MkdirAll(filepath.Dir(dst), 0700); e != nil {
				return e
			}
			if e = os.RemoveAll(dst); e != nil {
				return e
			}
			if e = copyRegular(src, dst, st.Mode()); e != nil {
				return e
			}
			progress = true
		}
		if !progress {
			return errors.New("unresolved hardlinks")
		}
		links = pending
	}
	return nil
}
func copyRegular(src, dst string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, in)
	ce := out.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	return os.Chmod(dst, mode.Perm())
}
func clone(src, dest string) error {
	config, err := os.ReadFile(filepath.Join(src, "config.json"))
	if err != nil {
		return err
	}
	var cfg Config
	if err = json.Unmarshal(config, &cfg); err != nil {
		return err
	}
	root := filepath.Join(src, "rootfs")
	if err = verify(root); err != nil {
		return err
	}
	prefix := ".staging-clone-" + filepath.Base(dest) + "-"
	return atomicDirWithPrefix(dest, prefix, func(stage string) error {
		event("clone", "Creating independent writable rootfs")
		target := filepath.Join(stage, "rootfs")
		if err := filepath.WalkDir(root, func(p string, d os.DirEntry, e error) error {
			if e != nil {
				return e
			}
			rel, e := filepath.Rel(root, p)
			if e != nil {
				return e
			}
			to := filepath.Join(target, rel)
			st, e := os.Lstat(p)
			if e != nil {
				return e
			}
			switch {
			case st.IsDir():
				return os.MkdirAll(to, st.Mode().Perm()|0700)
			case st.Mode()&os.ModeSymlink != 0:
				link, e := os.Readlink(p)
				if e != nil {
					return e
				}
				return os.Symlink(link, to)
			case st.Mode().IsRegular():
				return copyRegular(p, to, st.Mode())
			default:
				return fmt.Errorf("unsupported rootfs file %s", rel)
			}
		}); err != nil {
			return err
		}
		return os.WriteFile(filepath.Join(stage, "config.json"), config, 0600)
	})
}
func verify(root string) error {
	st, err := os.Lstat(root)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return errors.New("rootfs is not a real directory")
	}
	entries, err := os.ReadDir(root)
	if err != nil {
		return err
	}
	if len(entries) == 0 {
		return errors.New("empty rootfs")
	}
	return nil
}
