package main

import (
	"archive/tar"
	"bufio"
	"bytes"
	"compress/gzip"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/google/go-containerregistry/pkg/name"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/empty"
	"github.com/google/go-containerregistry/pkg/v1/layout"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
	"github.com/google/go-containerregistry/pkg/v1/tarball"
	"golang.org/x/sys/unix"
)

func archiveObjectFixture(t *testing.T) (string, Config) {
	t.Helper()
	object := canonicalTempDir(t)
	root := filepath.Join(object, "rootfs")
	for _, p := range []string{root, filepath.Join(root, "usr"), filepath.Join(root, "usr/lib"), filepath.Join(root, "empty"), filepath.Join(root, "tmp")} {
		if e := os.Mkdir(p, 0700); e != nil {
			t.Fatal(e)
		}
	}
	file := filepath.Join(root, "usr/lib/tool")
	if e := os.WriteFile(file, []byte("snapshot payload"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(file, 0751); e != nil {
		t.Fatal(e)
	}
	fixtureAlias(t, file, filepath.Join(root, "hard"))
	if e := os.Symlink("/usr/lib/tool", filepath.Join(root, "tool-link")); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink("lib/tool", filepath.Join(root, "usr/link")); e != nil {
		t.Fatal(e)
	}
	outside := filepath.Join(canonicalTempDir(t), "host-secret")
	if e := os.WriteFile(outside, []byte("HOST CONTENT MUST NOT BE ARCHIVED"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink(outside, filepath.Join(root, "host-link")); e != nil {
		t.Fatal(e)
	}
	when := time.Unix(1600000000, 123456789)
	for _, p := range []string{file, filepath.Join(root, "hard"), root, filepath.Join(root, "usr"), filepath.Join(root, "usr/lib"), filepath.Join(root, "empty"), filepath.Join(root, "tmp")} {
		if e := os.Chtimes(p, when, when); e != nil {
			t.Fatal(e)
		}
	}
	for _, p := range []string{filepath.Join(root, "tool-link"), filepath.Join(root, "usr/link"), filepath.Join(root, "host-link")} {
		if e := unix.UtimesNanoAt(unix.AT_FDCWD, p, []unix.Timespec{unix.NsecToTimespec(when.UnixNano()), unix.NsecToTimespec(when.UnixNano())}, unix.AT_SYMLINK_NOFOLLOW); e != nil {
			t.Fatal(e)
		}
	}
	if e := os.Chmod(filepath.Join(root, "empty"), 0555); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(filepath.Join(root, "tmp"), os.ModeSticky|0777); e != nil {
		t.Fatal(e)
	}
	cfg := Config{Image: "fixture.local/demo:v1", Digest: "sha256:" + strings.Repeat("b", 64), Platform: "linux/arm64", Env: []string{"A=x=y", "B=hello world"}, Entrypoint: []string{"/entry"}, Cmd: []string{"serve", "argument with spaces"}, WorkingDir: "/usr/lib", ExposedPorts: []string{"53/udp", "80/tcp"}, Volumes: []string{"/tmp", "/var/data"}, RootfsBytes: 32}
	b, e := json.MarshalIndent(cfg, "", "  ")
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(object, "config.json"), b, 0600); e != nil {
		t.Fatal(e)
	}
	return object, cfg
}
func assertArchiveRootEqual(t *testing.T, a, b string) {
	t.Helper()
	for _, name := range []string{".", "usr", "usr/lib", "empty", "tmp", "usr/lib/tool", "hard", "tool-link", "usr/link", "host-link"} {
		x, e := os.Lstat(filepath.Join(a, name))
		if e != nil {
			t.Fatal(e)
		}
		y, e := os.Lstat(filepath.Join(b, name))
		if e != nil {
			t.Fatal(e)
		}
		if x.Mode() != y.Mode() || !x.ModTime().Equal(y.ModTime()) {
			t.Fatalf("rootfs attributes %s source=%s/%v dest=%s/%v", name, x.Mode(), x.ModTime(), y.Mode(), y.ModTime())
		}
		if x.Mode().IsRegular() {
			raw, e := os.ReadFile(filepath.Join(a, name))
			if e != nil {
				t.Fatal(e)
			}
			assertBlob(t, filepath.Join(b, name), raw)
		}
		if x.Mode()&os.ModeSymlink != 0 {
			l, e := os.Readlink(filepath.Join(a, name))
			if e != nil {
				t.Fatal(e)
			}
			r, e := os.Readlink(filepath.Join(b, name))
			if e != nil || l != r {
				t.Fatal("symlink mismatch", name, l, r, e)
			}
		}
	}
}

type archiveReadCloser struct {
	io.Reader
	close func() error
}

func (r *archiveReadCloser) Close() error { return r.close() }
func archiveOpener(path string) tarball.Opener {
	return func() (io.ReadCloser, error) {
		f, e := os.Open(path)
		if e != nil {
			return nil, e
		}
		buf := bufio.NewReader(f)
		magic, e := buf.Peek(2)
		if e != nil && e != io.EOF {
			f.Close()
			return nil, e
		}
		if len(magic) == 2 && magic[0] == 0x1f && magic[1] == 0x8b {
			gz, e := gzip.NewReader(buf)
			if e != nil {
				f.Close()
				return nil, e
			}
			return &archiveReadCloser{Reader: gz, close: func() error {
				e := gz.Close()
				ce := f.Close()
				if e != nil {
					return e
				}
				return ce
			}}, nil
		}
		return &archiveReadCloser{Reader: buf, close: f.Close}, nil
	}
}
func independentlyReadImage(t *testing.T, archive, format string) v1.Image {
	t.Helper()
	var img v1.Image
	var e error
	if format == "docker" {
		img, e = tarball.Image(archiveOpener(archive), nil)
	} else {
		unpacked := canonicalTempDir(t)
		f, e := os.Open(archive)
		if e != nil {
			t.Fatal(e)
		}
		e = unpackImageArchive(f, unpacked)
		f.Close()
		if e != nil {
			t.Fatal(e)
		}
		index, e := layout.ImageIndexFromPath(unpacked)
		if e != nil {
			t.Fatal(e)
		}
		img, e = index.Image(v1.Hash{})
		if e != nil {
			t.Fatal(e)
		}
	}
	if e != nil {
		t.Fatal("independent standard archive reader failed", e)
	}
	return img
}
func assertStandardImageDigests(t *testing.T, img v1.Image) {
	t.Helper()
	manifest, e := img.Manifest()
	if e != nil {
		t.Fatal(e)
	}
	raw, e := img.RawConfigFile()
	if e != nil {
		t.Fatal(e)
	}
	h, n, e := v1.SHA256(bytes.NewReader(raw))
	if e != nil || h != manifest.Config.Digest || n != manifest.Config.Size {
		t.Fatal("standard config digest mismatch", e)
	}
	cf, e := img.ConfigFile()
	if e != nil {
		t.Fatal(e)
	}
	layers, e := img.Layers()
	if e != nil || len(layers) != 1 || len(cf.RootFS.DiffIDs) != 1 {
		t.Fatal("not a standard single layer", len(layers), e)
	}
	for i, l := range layers {
		r, e := l.Compressed()
		if e != nil {
			t.Fatal(e)
		}
		h, n, e := v1.SHA256(r)
		r.Close()
		if e != nil || h != manifest.Layers[i].Digest || n != manifest.Layers[i].Size {
			t.Fatal("standard compressed digest mismatch", e)
		}
		r, e = l.Uncompressed()
		if e != nil {
			t.Fatal(e)
		}
		h, _, e = v1.SHA256(r)
		r.Close()
		if e != nil || h != cf.RootFS.DiffIDs[i] {
			t.Fatal("standard DiffID mismatch", e)
		}
	}
}
func TestImageArchiveExportImportRoundTripAndIndependentReaders(t *testing.T) {
	object, original := archiveObjectFixture(t)
	originalConfig, e := os.ReadFile(filepath.Join(object, "config.json"))
	if e != nil {
		t.Fatal(e)
	}
	for _, format := range []string{"docker", "oci"} {
		for _, suffix := range []string{".tar", ".tar.gz", ".tgz"} {
			t.Run(format+suffix, func(t *testing.T) {
				archive := filepath.Join(canonicalTempDir(t), "image"+suffix)
				if e := imageExport(object, archive, format); e != nil {
					t.Fatal(e)
				}
				standard := independentlyReadImage(t, archive, format)
				assertStandardImageDigests(t, standard)
				digest, e := standard.Digest()
				if e != nil {
					t.Fatal(e)
				}
				if digest.String() == original.Digest {
					t.Fatal("snapshot falsely claims registry digest")
				}
				cf, e := standard.ConfigFile()
				if e != nil {
					t.Fatal(e)
				}
				if cf.Config.Labels[sourceDigestLabel] != original.Digest || cf.Config.Labels[sourceImageLabel] != original.Image {
					t.Fatal("snapshot provenance absent", cf.Config.Labels)
				}
				layers, _ := standard.Layers()
				r, e := layers[0].Uncompressed()
				if e != nil {
					t.Fatal(e)
				}
				tr := tar.NewReader(r)
				regular := 0
				for {
					h, e := tr.Next()
					if e == io.EOF {
						break
					}
					if e != nil {
						t.Fatal(e)
					}
					if h.Typeflag == tar.TypeReg {
						regular++
						raw, e := io.ReadAll(tr)
						if e != nil || string(raw) != "snapshot payload" {
							t.Fatal("host symlink content read", string(raw), e)
						}
					}
				}
				r.Close()
				a, err := os.Stat(filepath.Join(object, "rootfs/usr/lib/tool"))
				if err != nil {
					t.Fatal(err)
				}
				aliasInfo, err := os.Stat(filepath.Join(object, "rootfs/hard"))
				if err != nil {
					t.Fatal(err)
				}
				wantRegular := 2
				if os.SameFile(a, aliasInfo) {
					wantRegular = 1
				}
				if regular != wantRegular {
					t.Fatal("snapshot did not reflect actual source inode semantics / followed host link", regular, wantRegular)
				}
				dest := filepath.Join(canonicalTempDir(t), "imported")
				if e = imageImport(archive, dest, ""); e != nil {
					t.Fatal(e)
				}
				assertArchiveRootEqual(t, filepath.Join(object, "rootfs"), filepath.Join(dest, "rootfs"))
				assertBlob(t, filepath.Join(object, "config.json"), originalConfig)
				b, e := os.ReadFile(filepath.Join(dest, "config.json"))
				if e != nil {
					t.Fatal(e)
				}
				var got Config
				if e = json.Unmarshal(b, &got); e != nil {
					t.Fatal(e)
				}
				want := original
				want.ImportedArchive = true
				want.Digest = digest.String()
				if !reflect.DeepEqual(got, want) {
					t.Fatalf("metadata not preserved: got=%+v want=%+v", got, want)
				}
				entries, e := os.ReadDir(dest)
				if e != nil || len(entries) != 2 {
					t.Fatal("archive staging leaked into image", entries, e)
				}
				got.RootfsBytes = -1
				stale, e := json.Marshal(got)
				if e != nil {
					t.Fatal(e)
				}
				if e = os.WriteFile(filepath.Join(dest, "config.json"), stale, 0600); e != nil {
					t.Fatal(e)
				}
				if e = metadataRefresh(dest); e != nil {
					t.Fatal(e)
				}
				fresh, e := os.ReadFile(filepath.Join(dest, "config.json"))
				if e != nil {
					t.Fatal(e)
				}
				var refreshed Config
				if e = json.Unmarshal(fresh, &refreshed); e != nil || !reflect.DeepEqual(refreshed, want) {
					t.Fatal("offline refresh changed imported configuration", e)
				}
				if e = imageImport(archive, dest, ""); e == nil {
					t.Fatal("image object overwritten")
				}
				if e = imageExport(object, archive, format); e == nil {
					t.Fatal("archive overwritten")
				}
			})
		}
	}
}
func TestImageArchiveExportWithUnavailableTempDir(t *testing.T) {
	for _, tc := range []struct{ format, tmpKind string }{
		{"docker", "file"},
		{"docker", "missing"},
		{"docker", "permission"},
		{"oci", "file"},
		{"oci", "missing"},
		{"oci", "permission"},
	} {
		t.Run(tc.format+"/"+tc.tmpKind, func(t *testing.T) {
			// Prepare every fixture and reader directory before invalidating TMPDIR.
			object, _ := archiveObjectFixture(t)
			outputDir := canonicalTempDir(t)
			archive := filepath.Join(outputDir, "image.tar")
			unpacked := canonicalTempDir(t)
			imported := filepath.Join(canonicalTempDir(t), "imported")
			unavailable := filepath.Join(canonicalTempDir(t), "tmp")
			if tc.tmpKind == "file" {
				if err := os.WriteFile(unavailable, []byte("not a directory"), 0600); err != nil {
					t.Fatal(err)
				}
			} else if tc.tmpKind == "permission" {
				if err := os.Mkdir(unavailable, 0500); err != nil {
					t.Fatal(err)
				}
				defer os.Chmod(unavailable, 0700)
			}
			t.Setenv("TMPDIR", unavailable)
			if probe, err := os.MkdirTemp("", ".image-export-probe-"); err == nil {
				os.RemoveAll(probe)
				if tc.tmpKind == "permission" {
					t.Skip("filesystem/user bypasses directory write permission")
				}
				t.Fatal("invalid TMPDIR unexpectedly accepted a temporary directory")
			} else if tc.tmpKind == "permission" && !os.IsPermission(err) {
				t.Fatal("TMPDIR probe did not fail with permission denied", err)
			}

			exportErr := imageExport(object, archive, tc.format)
			entries, err := os.ReadDir(outputDir)
			if err != nil {
				t.Fatal(err)
			}
			for _, entry := range entries {
				if entry.Name() != filepath.Base(archive) {
					t.Errorf("private export staging/work directory leaked: %s", entry.Name())
				}
			}
			if exportErr != nil {
				t.Fatal(exportErr)
			}
			info, err := os.Stat(archive)
			if err != nil {
				t.Fatal(err)
			}
			if !info.Mode().IsRegular() || info.Mode().Perm() != 0600 || info.Size() <= 0 {
				t.Fatal("export is not a nonempty private regular file", info)
			}
			file, err := os.Open(archive)
			if err != nil {
				t.Fatal(err)
			}
			archiveHash, archiveSize, hashErr := v1.SHA256(file)
			closeErr := file.Close()
			if hashErr != nil || closeErr != nil || archiveSize != info.Size() {
				t.Fatal("archive SHA256/size read failed", archiveSize, hashErr, closeErr)
			}
			t.Logf("format=%s TMPDIR=%s size=%d sha256=%s mode=%#o", tc.format, tc.tmpKind, archiveSize, archiveHash.Hex, info.Mode().Perm())

			var img v1.Image
			if tc.format == "docker" {
				img, err = tarball.Image(archiveOpener(archive), nil)
			} else {
				f, openErr := os.Open(archive)
				if openErr != nil {
					t.Fatal(openErr)
				}
				err = unpackImageArchive(f, unpacked)
				closeErr := f.Close()
				if err != nil {
					t.Fatal(err)
				}
				if closeErr != nil {
					t.Fatal(closeErr)
				}
				index, indexErr := layout.ImageIndexFromPath(unpacked)
				if indexErr != nil {
					t.Fatal(indexErr)
				}
				img, err = index.Image(v1.Hash{})
			}
			if err != nil {
				t.Fatal("independent standard archive reader failed", err)
			}
			assertStandardImageDigests(t, img)
			r := mutate.Extract(img)
			defer r.Close()
			tr := tar.NewReader(r)
			found := false
			for {
				h, err := tr.Next()
				if err == io.EOF {
					break
				}
				if err != nil {
					t.Fatal(err)
				}
				if h.Typeflag == tar.TypeReg {
					payload, err := io.ReadAll(tr)
					if err != nil || string(payload) != "snapshot payload" {
						t.Fatal("exported snapshot payload mismatch", string(payload), err)
					}
					found = true
				}
			}
			if !found {
				t.Fatal("exported snapshot payload missing")
			}
			if err := imageImport(archive, imported, ""); err != nil {
				t.Fatal("reimport with unavailable TMPDIR", err)
			}
			assertArchiveRootEqual(t, filepath.Join(object, "rootfs"), filepath.Join(imported, "rootfs"))
		})
	}
}

func TestImageArchiveExportFailureCleansPrivateStaging(t *testing.T) {
	for _, format := range []string{"docker", "oci"} {
		for _, failure := range []string{"unreadable-source", "unsupported-source", "unwritable-output", "existing-output"} {
			t.Run(format+"/"+failure, func(t *testing.T) {
				object, _ := archiveObjectFixture(t)
				outputDir := canonicalTempDir(t)
				archive := filepath.Join(outputDir, "image.tar")
				switch failure {
				case "unreadable-source":
					file := filepath.Join(object, "rootfs/usr/lib/tool")
					if err := os.Chmod(file, 0000); err != nil {
						t.Fatal(err)
					}
					defer os.Chmod(file, 0751)
					if probe, err := os.Open(file); err == nil {
						probe.Close()
						t.Skip("filesystem/user bypasses file read permission")
					} else if !os.IsPermission(err) {
						t.Fatal(err)
					}
				case "unsupported-source":
					if err := unix.Mkfifo(filepath.Join(object, "rootfs/unsupported-fifo"), 0600); err != nil {
						t.Fatal(err)
					}
				case "unwritable-output":
					if err := os.Chmod(outputDir, 0500); err != nil {
						t.Fatal(err)
					}
					defer os.Chmod(outputDir, 0700)
					if probe, err := os.MkdirTemp(outputDir, ".write-probe-"); err == nil {
						os.Remove(probe)
						t.Skip("filesystem/user bypasses directory write permission")
					} else if !os.IsPermission(err) {
						t.Fatal(err)
					}
				case "existing-output":
					if err := os.WriteFile(archive, []byte("existing archive must survive"), 0600); err != nil {
						t.Fatal(err)
					}
				}
				if err := imageExport(object, archive, format); err == nil {
					t.Fatal("export failure unexpectedly succeeded")
				}
				entries, err := os.ReadDir(outputDir)
				if err != nil {
					t.Fatal(err)
				}
				if failure == "existing-output" {
					assertBlob(t, archive, []byte("existing archive must survive"))
					if len(entries) != 1 || entries[0].Name() != filepath.Base(archive) {
						t.Fatal("existing output changed or staging leaked", entries)
					}
				} else if len(entries) != 0 {
					t.Fatal("partial output or private export staging leaked", entries)
				}
			})
		}
	}
}

func TestImageArchiveLocalRoundTripPreservesShortImageReference(t *testing.T) {
	t.Setenv("PROOTDESK_IPV4", "0")
	t.Setenv("PROOTDESK_IPV6", "0")
	object, cfg := archiveObjectFixture(t)
	cfg.Image = "demo:latest"
	b, e := json.Marshal(cfg)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(object, "config.json"), b, 0600); e != nil {
		t.Fatal(e)
	}
	for _, format := range []string{"docker", "oci"} {
		t.Run(format, func(t *testing.T) {
			archive := filepath.Join(canonicalTempDir(t), "image.tar")
			if e := imageExport(object, archive, format); e != nil {
				t.Fatal(e)
			}
			dest := filepath.Join(canonicalTempDir(t), "image")
			if e := imageImport(archive, dest, ""); e != nil {
				t.Fatal(e)
			}
			b, e := os.ReadFile(filepath.Join(dest, "config.json"))
			if e != nil {
				t.Fatal(e)
			}
			var got Config
			if e = json.Unmarshal(b, &got); e != nil {
				t.Fatal(e)
			}
			if got.Image != cfg.Image {
				t.Fatal("source reference silently normalized/lost", got.Image)
			}
		})
	}
}

func packLayout(t *testing.T, root, archive string) {
	t.Helper()
	f, e := os.Create(archive)
	if e != nil {
		t.Fatal(e)
	}
	e = writeRootfsTar(root, f)
	ce := f.Close()
	if e != nil {
		t.Fatal(e)
	}
	if ce != nil {
		t.Fatal(ce)
	}
}
func TestImageImportMultipleDockerImagesRequiresUniqueReference(t *testing.T) {
	a := metadataImage(t, false)
	b := metadataImage(t, true)
	tagA, _ := name.NewTag("fixture.local/demo:a")
	tagB, _ := name.NewTag("fixture.local/demo:b")
	archive := filepath.Join(canonicalTempDir(t), "multi.tar")
	if e := tarball.MultiWriteToFile(archive, map[name.Tag]v1.Image{tagA: a, tagB: b}); e != nil {
		t.Fatal(e)
	}
	for _, ref := range []string{"", "fixture.local/demo:absent"} {
		dest := filepath.Join(canonicalTempDir(t), "bad")
		if e := imageImport(archive, dest, ref); e == nil {
			t.Fatal("ambiguous/absent image selected")
		}
		if _, e := os.Stat(dest); !os.IsNotExist(e) {
			t.Fatal("partial committed")
		}
	}
	dest := filepath.Join(canonicalTempDir(t), "selected")
	if e := imageImport(archive, dest, tagB.Name()); e != nil {
		t.Fatal(e)
	}
	raw, e := os.ReadFile(filepath.Join(dest, "config.json"))
	if e != nil {
		t.Fatal(e)
	}
	var cfg Config
	json.Unmarshal(raw, &cfg)
	if cfg.Image != tagB.Name() || !reflect.DeepEqual(cfg.ExposedPorts, []string{"9999/tcp"}) || !reflect.DeepEqual(cfg.Volumes, []string{"/wrong"}) {
		t.Fatal("wrong Docker image metadata selected", cfg)
	}
}
func TestImageImportOCISelectionAndNestedPlatforms(t *testing.T) {
	a := metadataImage(t, false)
	b := metadataImage(t, true)
	for _, nested := range []bool{false, true} {
		t.Run(map[bool]string{false: "multi-reference", true: "nested-multi-platform"}[nested], func(t *testing.T) {
			root := canonicalTempDir(t)
			lp, e := layout.Write(root, empty.Index)
			if e != nil {
				t.Fatal(e)
			}
			if !nested {
				if e = lp.AppendImage(a, layout.WithAnnotations(map[string]string{"org.opencontainers.image.ref.name": "fixture.local/demo:a"})); e != nil {
					t.Fatal(e)
				}
				if e = lp.AppendImage(b, layout.WithAnnotations(map[string]string{"org.opencontainers.image.ref.name": "fixture.local/demo:b"})); e != nil {
					t.Fatal(e)
				}
			} else {
				cf, e := b.ConfigFile()
				if e != nil {
					t.Fatal(e)
				}
				cf.Architecture = "amd64"
				amd, e := mutate.ConfigFile(b, cf)
				if e != nil {
					t.Fatal(e)
				}
				index := mutate.AppendManifests(empty.Index, mutate.IndexAddendum{Add: amd, Descriptor: v1.Descriptor{Platform: &v1.Platform{OS: "linux", Architecture: "amd64"}}}, mutate.IndexAddendum{Add: a, Descriptor: v1.Descriptor{Platform: &v1.Platform{OS: "linux", Architecture: "arm64"}}})
				if e = lp.AppendIndex(index, layout.WithAnnotations(map[string]string{"org.opencontainers.image.ref.name": "fixture.local/demo:multi"})); e != nil {
					t.Fatal(e)
				}
			}
			archive := filepath.Join(canonicalTempDir(t), "oci.tar")
			packLayout(t, root, archive)
			ref := "fixture.local/demo:b"
			if nested {
				ref = ""
			}
			if !nested {
				if e = imageImport(archive, filepath.Join(canonicalTempDir(t), "bad"), ""); e == nil {
					t.Fatal("OCI reference ambiguity accepted")
				}
			}
			dest := filepath.Join(canonicalTempDir(t), "image")
			if e = imageImport(archive, dest, ref); e != nil {
				t.Fatal(e)
			}
			raw, e := os.ReadFile(filepath.Join(dest, "config.json"))
			if e != nil {
				t.Fatal(e)
			}
			var cfg Config
			json.Unmarshal(raw, &cfg)
			if cfg.Platform != "linux/arm64" {
				t.Fatal(cfg)
			}
			if nested {
				if !reflect.DeepEqual(cfg.ExposedPorts, []string{"53/udp", "8080/tcp"}) {
					t.Fatal("wrong platform image", cfg)
				}
			} else if !reflect.DeepEqual(cfg.ExposedPorts, []string{"9999/tcp"}) {
				t.Fatal("wrong OCI reference", cfg)
			}
		})
	}
}
func writeOuterFixture(t *testing.T, file string, headers []*tar.Header, data []string) {
	t.Helper()
	b := archive(t, headers, data)
	if e := os.WriteFile(file, b.Bytes(), 0600); e != nil {
		t.Fatal(e)
	}
}
func TestImageImportRejectsOuterTraversalLinksDuplicatesAndMissingMetadata(t *testing.T) {
	outside := canonicalTempDir(t)
	keep := filepath.Join(outside, "keep")
	if e := os.WriteFile(keep, []byte("host"), 0600); e != nil {
		t.Fatal(e)
	}
	fixtures := [][]*tar.Header{
		{{Name: "../escape", Typeflag: tar.TypeReg, Size: 1}}, {{Name: "/absolute", Typeflag: tar.TypeReg, Size: 1}},
		{{Name: "manifest.json", Typeflag: tar.TypeSymlink, Linkname: keep}}, {{Name: "manifest.json", Typeflag: tar.TypeLink, Linkname: "../keep"}},
		{{Name: "manifest.json", Typeflag: tar.TypeReg, Size: 1}, {Name: "./manifest.json", Typeflag: tar.TypeReg, Size: 1}},
		{{Name: "unknown.txt", Typeflag: tar.TypeReg, Size: 1}},
	}
	for i, headers := range fixtures {
		file := filepath.Join(canonicalTempDir(t), "bad.tar")
		payload := make([]string, len(headers))
		for n := range payload {
			payload[n] = "x"
		}
		writeOuterFixture(t, file, headers, payload)
		dest := filepath.Join(canonicalTempDir(t), "bad")
		if e := imageImport(file, dest, ""); e == nil {
			t.Fatal("malicious outer accepted", i)
		}
		if _, e := os.Stat(dest); !os.IsNotExist(e) {
			t.Fatal("bad object committed")
		}
		assertBlob(t, keep, []byte("host"))
	}
	// Declared huge payload is rejected before trying to consume missing bytes.
	file := filepath.Join(canonicalTempDir(t), "huge.tar")
	f, e := os.Create(file)
	if e != nil {
		t.Fatal(e)
	}
	tw := tar.NewWriter(f)
	if e = tw.WriteHeader(&tar.Header{Name: "huge", Typeflag: tar.TypeReg, Size: maxObjectBytes + 1}); e != nil {
		t.Fatal(e)
	}
	f.Close()
	if e = imageImport(file, filepath.Join(canonicalTempDir(t), "bad"), ""); e == nil {
		t.Fatal("huge outer accepted")
	}
}
func archiveLayerImage(t *testing.T, headers []*tar.Header, data []string) v1.Image {
	t.Helper()
	layer, e := tarball.LayerFromReader(archive(t, headers, data))
	if e != nil {
		t.Fatal(e)
	}
	img, e := mutate.AppendLayers(empty.Image, layer)
	if e != nil {
		t.Fatal(e)
	}
	cfg, e := img.ConfigFile()
	if e != nil {
		t.Fatal(e)
	}
	cfg.OS = "linux"
	cfg.Architecture = "arm64"
	img, e = mutate.ConfigFile(img, cfg)
	if e != nil {
		t.Fatal(e)
	}
	return img
}
func saveDockerFixture(t *testing.T, img v1.Image) string {
	t.Helper()
	file := filepath.Join(canonicalTempDir(t), "docker.tar")
	tag, _ := name.NewTag("fixture.local/test:latest")
	if e := tarball.WriteToFile(file, tag, img); e != nil {
		t.Fatal(e)
	}
	return file
}
func TestImageImportRejectsRawLayerTraversalAndDiffIDMismatch(t *testing.T) {
	for _, headers := range [][]*tar.Header{{{Name: "a/../../escape", Typeflag: tar.TypeReg, Mode: 0644, Size: 1}}, {{Name: "/absolute", Typeflag: tar.TypeReg, Mode: 0644, Size: 1}}, {{Name: "a", Typeflag: tar.TypeLink, Linkname: "../host"}}} {
		img := archiveLayerImage(t, headers, []string{"x"})
		file := saveDockerFixture(t, img)
		if e := imageImport(file, filepath.Join(canonicalTempDir(t), "bad"), ""); e == nil {
			t.Fatal("raw traversal was cleaned away before validation", headers)
		}
	}
	// Mutate an already valid save archive, because the library exporter itself
	// rejects an in-memory image whose DiffIDs no longer resolve to its layers.
	file := saveDockerFixture(t, metadataImage(t, false))
	root := canonicalTempDir(t)
	f, e := os.Open(file)
	if e != nil {
		t.Fatal(e)
	}
	e = unpackImageArchive(f, root)
	f.Close()
	if e != nil {
		t.Fatal(e)
	}
	var manifest tarball.Manifest
	if _, e = readArchiveJSON(root, "manifest.json", &manifest); e != nil {
		t.Fatal(e)
	}
	var cf v1.ConfigFile
	if _, e = readArchiveJSON(root, manifest[0].Config, &cf); e != nil {
		t.Fatal(e)
	}
	cf.RootFS.DiffIDs[0] = v1.Hash{Algorithm: "sha256", Hex: strings.Repeat("a", 64)}
	encoded, e := json.Marshal(cf)
	if e != nil {
		t.Fatal(e)
	}
	hash, _, e := v1.SHA256(bytes.NewReader(encoded))
	if e != nil {
		t.Fatal(e)
	}
	manifest[0].Config = hash.String()
	if e = os.WriteFile(filepath.Join(root, manifest[0].Config), encoded, 0600); e != nil {
		t.Fatal(e)
	}
	encoded, e = json.Marshal(manifest)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(root, "manifest.json"), encoded, 0600); e != nil {
		t.Fatal(e)
	}
	file = filepath.Join(canonicalTempDir(t), "bad-diffid.tar")
	packLayout(t, root, file)
	if e = imageImport(file, filepath.Join(canonicalTempDir(t), "bad"), ""); e == nil || !strings.Contains(e.Error(), "diffID mismatch") {
		t.Fatal("config DiffID lie accepted", e)
	}
}
func TestImageImportTarHardlinkRecordsNeedNoHostHardlinkCapability(t *testing.T) {
	when := time.Unix(1600000000, 123456789)
	img := archiveLayerImage(t, []*tar.Header{{Name: "data", Typeflag: tar.TypeReg, Mode: 0751, Size: 4, ModTime: when, Format: tar.FormatPAX}, {Name: "alias", Typeflag: tar.TypeLink, Linkname: "data", Mode: 0751, ModTime: when, Format: tar.FormatPAX}}, []string{"data", ""})
	dest := filepath.Join(canonicalTempDir(t), "image")
	if err := imageImport(saveDockerFixture(t, img), dest, ""); err != nil {
		t.Fatal(err)
	}
	a := filepath.Join(dest, "rootfs/data")
	b := filepath.Join(dest, "rootfs/alias")
	assertBlob(t, a, []byte("data"))
	assertBlob(t, b, []byte("data"))
	x, err := os.Stat(a)
	if err != nil {
		t.Fatal(err)
	}
	y, err := os.Stat(b)
	if err != nil {
		t.Fatal(err)
	}
	if os.SameFile(x, y) || x.Mode().Perm() != 0751 || y.Mode().Perm() != 0751 || !x.ModTime().Equal(when) || !y.ModTime().Equal(when) {
		t.Fatal("tar hardlink was not safely materialized", x, y)
	}
}

func TestImageImportGuestAbsoluteLinkNeverEscapesHost(t *testing.T) {
	outside := canonicalTempDir(t)
	img := archiveLayerImage(t, []*tar.Header{{Name: "link", Typeflag: tar.TypeSymlink, Linkname: outside}, {Name: "link/pwn", Typeflag: tar.TypeReg, Mode: 0644, Size: 2}}, []string{"", "ok"})
	dest := filepath.Join(canonicalTempDir(t), "image")
	if e := imageImport(saveDockerFixture(t, img), dest, ""); e != nil {
		t.Fatal(e)
	}
	if _, e := os.Stat(filepath.Join(outside, "pwn")); !os.IsNotExist(e) {
		t.Fatal("guest link wrote to host")
	}
	// mutate.Extract treats a symlink as a non-directory shadow and ignores a
	// child entry below it. The guest link itself stays data, never a host walk.
	root := filepath.Join(dest, "rootfs")
	link, e := os.Readlink(filepath.Join(root, "link"))
	if e != nil || link != outside {
		t.Fatal(link, e)
	}
}
func TestImageImportRejectsOCIBlobDigestSizeAndGzipCRC(t *testing.T) {
	object, _ := archiveObjectFixture(t)
	for _, kind := range []string{"layer-sha", "config-sha", "manifest-sha", "layer-size", "gzip-crc"} {
		t.Run(kind, func(t *testing.T) {
			file := filepath.Join(canonicalTempDir(t), "oci.tar")
			if kind == "gzip-crc" {
				file += ".gz"
			}
			if e := imageExport(object, file, "oci"); e != nil {
				t.Fatal(e)
			}
			if kind == "gzip-crc" {
				data, e := os.ReadFile(file)
				if e != nil {
					t.Fatal(e)
				}
				data[len(data)-1] ^= 1
				if e = os.WriteFile(file, data, 0600); e != nil {
					t.Fatal(e)
				}
			} else {
				root := canonicalTempDir(t)
				f, e := os.Open(file)
				if e != nil {
					t.Fatal(e)
				}
				e = unpackImageArchive(f, root)
				f.Close()
				if e != nil {
					t.Fatal(e)
				}
				var index v1.IndexManifest
				_, e = readArchiveJSON(root, "index.json", &index)
				if e != nil {
					t.Fatal(e)
				}
				md := index.Manifests[0]
				var manifest v1.Manifest
				_, e = readArchiveJSON(root, filepath.ToSlash(filepath.Join("blobs", md.Digest.Algorithm, md.Digest.Hex)), &manifest)
				if e != nil {
					t.Fatal(e)
				}
				d := manifest.Layers[0]
				if kind == "config-sha" {
					d = manifest.Config
				}
				if kind == "manifest-sha" {
					d = md
				}
				p := filepath.Join(root, "blobs", d.Digest.Algorithm, d.Digest.Hex)
				data, e := os.ReadFile(p)
				if e != nil {
					t.Fatal(e)
				}
				if kind == "layer-size" {
					data = append(data, 0)
				} else {
					data[0] ^= 1
				}
				if e = os.WriteFile(p, data, 0600); e != nil {
					t.Fatal(e)
				}
				file = filepath.Join(canonicalTempDir(t), "corrupt.tar")
				packLayout(t, root, file)
			}
			dest := filepath.Join(canonicalTempDir(t), "bad")
			if e := imageImport(file, dest, ""); e == nil {
				t.Fatal("bad digest/size/CRC accepted", kind)
			}
			if _, e := os.Stat(dest); !os.IsNotExist(e) {
				t.Fatal("bad image committed")
			}
		})
	}
}
func TestImageArchiveRejectsInputOutputAliasesAndUnknownFormat(t *testing.T) {
	object, _ := archiveObjectFixture(t)
	if e := imageExport(object, filepath.Join(canonicalTempDir(t), "bad.tar"), "unknown"); e == nil {
		t.Fatal("unknown export format accepted")
	}
	if e := imageExport(object, filepath.Join(object, "inside.tar"), "docker"); e == nil {
		t.Fatal("export modifies source object")
	}
	archive := filepath.Join(canonicalTempDir(t), "image.tar")
	if e := imageExport(object, archive, "docker"); e != nil {
		t.Fatal(e)
	}
	alias := filepath.Join(canonicalTempDir(t), "alias.tar")
	if e := os.Symlink(archive, alias); e != nil {
		t.Fatal(e)
	}
	if e := imageImport(alias, filepath.Join(canonicalTempDir(t), "bad"), ""); e == nil {
		t.Fatal("archive source symlink followed")
	}
}
