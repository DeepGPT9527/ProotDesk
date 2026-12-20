package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
)

func metadataImage(t *testing.T, changed bool) v1.Image {
	t.Helper()
	img := layeredFixture(t, "metadata fixture")
	cfg, e := img.ConfigFile()
	if e != nil {
		t.Fatal(e)
	}
	cfg.Config.ExposedPorts = map[string]struct{}{"8080/tcp": {}, "53/udp": {}}
	cfg.Config.Volumes = map[string]struct{}{"/app/data": {}, "/var/cache": {}}
	if changed {
		cfg.Config.ExposedPorts = map[string]struct{}{"9999/tcp": {}}
		cfg.Config.Volumes = map[string]struct{}{"/wrong": {}}
	}
	img, e = mutate.ConfigFile(img, cfg)
	if e != nil {
		t.Fatal(e)
	}
	return img
}
func legacyMetadataObject(t *testing.T, ref, digest string) (string, []byte) {
	t.Helper()
	dir := t.TempDir()
	root := filepath.Join(dir, "rootfs")
	if e := os.MkdirAll(root, 0700); e != nil {
		t.Fatal(e)
	}
	file := filepath.Join(root, "keep")
	if e := os.WriteFile(file, []byte("private rootfs content"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := os.Chmod(file, 0751); e != nil {
		t.Fatal(e)
	}
	when := time.Unix(1600000000, 0)
	if e := os.Chtimes(file, when, when); e != nil {
		t.Fatal(e)
	}
	if e := os.Symlink("/keep", filepath.Join(root, "link")); e != nil {
		t.Fatal(e)
	}
	fields := map[string]any{"image": ref, "digest": digest, "platform": "linux/arm64", "env": []string{"LOCAL=keep"}, "entrypoint": []string{"custom-entry"}, "cmd": []string{"custom-command"}, "workingDir": "/local", "future": map[string]any{"keep": true}}
	original, e := json.MarshalIndent(fields, "", "  ")
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(dir, "config.json"), original, 0600); e != nil {
		t.Fatal(e)
	}
	return dir, original
}
func assertMetadataRootUnchanged(t *testing.T, dir string) {
	t.Helper()
	file := filepath.Join(dir, "rootfs/keep")
	assertBlob(t, file, []byte("private rootfs content"))
	st, e := os.Stat(file)
	if e != nil {
		t.Fatal(e)
	}
	if st.Mode().Perm() != 0751 || !st.ModTime().Equal(time.Unix(1600000000, 0)) {
		t.Fatal("rootfs mode/mtime changed", st)
	}
	link, e := os.Readlink(filepath.Join(dir, "rootfs/link"))
	if e != nil || link != "/keep" {
		t.Fatal("rootfs symlink changed", link, e)
	}
	entries, e := os.ReadDir(filepath.Join(dir, "rootfs"))
	if e != nil || len(entries) != 2 {
		t.Fatal("rootfs entries changed", entries, e)
	}
}
func TestMetadataRefreshPinnedTagDriftNoLayerBlobs(t *testing.T) {
	t.Setenv("PROOTDESK_MIRRORS", "")
	t.Setenv("PROOTDESK_PIN_DIGEST", "sha256:"+strings.Repeat("a", 64))
	cache := filepath.Join(t.TempDir(), "unused-cache")
	t.Setenv("PROOTDESK_CACHE", cache)
	img := metadataImage(t, false)
	digest, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	configDigest, e := img.ConfigName()
	if e != nil {
		t.Fatal(e)
	}
	blobs := layerBlobs(t, img)
	inner := quietRegistry()
	var active atomic.Bool
	var tagGET, manifestGET, layerGET, configGET, otherBlobGET atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if active.Load() && r.Method == "GET" {
			if strings.HasSuffix(r.URL.Path, "/manifests/latest") {
				tagGET.Add(1)
			}
			if strings.HasSuffix(r.URL.Path, "/manifests/"+digest.String()) {
				manifestGET.Add(1)
			}
			if strings.Contains(r.URL.Path, "/blobs/") {
				hash := filepath.Base(r.URL.Path)
				if _, ok := blobs[hash]; ok {
					layerGET.Add(1)
				} else if hash == configDigest.String() {
					configGET.Add(1)
				} else {
					otherBlobGET.Add(1)
				}
			}
		}
		inner.ServeHTTP(w, r)
	}))
	defer srv.Close()
	tag := pushFixture(t, srv, img)
	pushFixture(t, srv, metadataImage(t, true))
	dir, _ := legacyMetadataObject(t, tag.Name(), digest.String())
	active.Store(true)
	if e = metadataRefresh(dir); e != nil {
		t.Fatal(e)
	}
	raw, e := os.ReadFile(filepath.Join(dir, "config.json"))
	if e != nil {
		t.Fatal(e)
	}
	var cfg Config
	if e = json.Unmarshal(raw, &cfg); e != nil {
		t.Fatal(e)
	}
	if cfg.Image != tag.Name() || cfg.Digest != digest.String() || cfg.RootfsBytes != int64(len("private rootfs content")) || !reflect.DeepEqual(cfg.ExposedPorts, []string{"53/udp", "8080/tcp"}) || !reflect.DeepEqual(cfg.Volumes, []string{"/app/data", "/var/cache"}) {
		t.Fatalf("wrong metadata %+v", cfg)
	}
	if !reflect.DeepEqual(cfg.Env, []string{"LOCAL=keep"}) || !reflect.DeepEqual(cfg.Cmd, []string{"custom-command"}) || cfg.WorkingDir != "/local" {
		t.Fatal("overrode existing basic fields", cfg)
	}
	var fields map[string]json.RawMessage
	json.Unmarshal(raw, &fields)
	if !bytes.Equal(fields["future"], []byte("{\n    \"keep\": true\n  }")) {
		var future map[string]bool
		if e = json.Unmarshal(fields["future"], &future); e != nil || !future["keep"] {
			t.Fatal("unknown field lost")
		}
	}
	assertMetadataRootUnchanged(t, dir)
	if tagGET.Load() != 0 || manifestGET.Load() != 1 || layerGET.Load() != 0 || configGET.Load() != 1 || otherBlobGET.Load() != 0 {
		t.Fatalf("tag=%d manifest=%d layer=%d config=%d otherBlob=%d", tagGET.Load(), manifestGET.Load(), layerGET.Load(), configGET.Load(), otherBlobGET.Load())
	}
	if _, e = os.Stat(cache); !os.IsNotExist(e) {
		t.Fatal("metadata refresh touched layer cache")
	}
}
func TestMetadataRefreshFailuresKeepOldConfig(t *testing.T) {
	for _, failure := range []string{"manifest", "config", "wrong-manifest", "atomic-rename"} {
		t.Run(failure, func(t *testing.T) {
			t.Setenv("PROOTDESK_MIRRORS", "")
			img := metadataImage(t, false)
			digest, e := img.Digest()
			if e != nil {
				t.Fatal(e)
			}
			configDigest, e := img.ConfigName()
			if e != nil {
				t.Fatal(e)
			}
			blobs := layerBlobs(t, img)
			wrong := metadataImage(t, true)
			wrongManifest, e := wrong.RawManifest()
			if e != nil {
				t.Fatal(e)
			}
			inner := quietRegistry()
			var active atomic.Bool
			var layerGET atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if active.Load() && r.Method == "GET" {
					if _, ok := blobs[filepath.Base(r.URL.Path)]; ok && strings.Contains(r.URL.Path, "/blobs/") {
						layerGET.Add(1)
					}
					if strings.HasSuffix(r.URL.Path, "/manifests/"+digest.String()) {
						if failure == "manifest" {
							w.WriteHeader(503)
							return
						}
						if failure == "wrong-manifest" {
							w.Header().Set("Content-Type", "application/vnd.docker.distribution.manifest.v2+json")
							w.Write(wrongManifest)
							return
						}
					}
					if failure == "config" && strings.HasSuffix(r.URL.Path, "/blobs/"+configDigest.String()) {
						w.WriteHeader(503)
						return
					}
				}
				inner.ServeHTTP(w, r)
			}))
			defer srv.Close()
			tag := pushFixture(t, srv, img)
			dir, original := legacyMetadataObject(t, tag.Name(), digest.String())
			active.Store(true)
			commit := os.Rename
			if failure == "atomic-rename" {
				commit = func(string, string) error { return os.ErrPermission }
			}
			e = refreshMetadata(context.Background(), dir, "", commit)
			if e == nil {
				t.Fatal("failure accepted")
			}
			assertBlob(t, filepath.Join(dir, "config.json"), original)
			assertMetadataRootUnchanged(t, dir)
			if layerGET.Load() != 0 {
				t.Fatal("metadata failure downloaded layers")
			}
			entries, e := os.ReadDir(dir)
			if e != nil {
				t.Fatal(e)
			}
			for _, entry := range entries {
				if strings.HasPrefix(entry.Name(), ".config-refresh-") {
					t.Fatal("temporary config leaked")
				}
			}
		})
	}
}
func TestMetadataRefreshRejectsInvalidDigestBeforeNetwork(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests.Add(1); w.WriteHeader(500) }))
	defer srv.Close()
	for _, digest := range []string{"", "sha256:not-a-hash", "sha512:" + strings.Repeat("a", 64), "sha256:" + strings.Repeat("A", 64)} {
		dir, original := legacyMetadataObject(t, srv.Listener.Addr().String()+"/library/demo:latest", digest)
		if e := metadataRefresh(dir); e == nil {
			t.Fatal("bad saved digest accepted", digest)
		}
		assertBlob(t, filepath.Join(dir, "config.json"), original)
		assertMetadataRootUnchanged(t, dir)
	}
	if requests.Load() != 0 {
		t.Fatal("invalid digest guessed a tag", requests.Load())
	}
}
func TestMetadataRefreshPreservesExistingDeclarationsFillsMissingBasics(t *testing.T) {
	t.Setenv("PROOTDESK_MIRRORS", "")
	img := metadataImage(t, false)
	srv := httptest.NewServer(quietRegistry())
	defer srv.Close()
	tag := pushFixture(t, srv, img)
	digest, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	dir, _ := legacyMetadataObject(t, tag.Name(), digest.String())
	fields := map[string]any{"image": tag.Name(), "digest": digest.String(), "exposedPorts": []string{"1234/custom"}, "volumes": []string{}, "rootfsBytes": -1, "future": "preserved"}
	original, e := json.Marshal(fields)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(dir, "config.json"), original, 0600); e != nil {
		t.Fatal(e)
	}
	if e = metadataRefresh(dir); e != nil {
		t.Fatal(e)
	}
	raw, e := os.ReadFile(filepath.Join(dir, "config.json"))
	if e != nil {
		t.Fatal(e)
	}
	var cfg Config
	if e = json.Unmarshal(raw, &cfg); e != nil {
		t.Fatal(e)
	}
	if !reflect.DeepEqual(cfg.ExposedPorts, []string{"1234/custom"}) || len(cfg.Volumes) != 0 || cfg.Volumes == nil || cfg.Platform != "linux/arm64" || !reflect.DeepEqual(cfg.Cmd, []string{"/app/b"}) || !reflect.DeepEqual(cfg.Env, []string{"FIXTURE=1"}) {
		t.Fatal(cfg)
	}
	assertMetadataRootUnchanged(t, dir)
}
func TestAtomicConfigRejectsConcurrentChange(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	if e := os.WriteFile(path, []byte("new owner data"), 0600); e != nil {
		t.Fatal(e)
	}
	called := false
	e := writeConfigAtomic(path, []byte("original data"), []byte("replacement"), func(string, string) error { called = true; return nil })
	if e == nil || called {
		t.Fatal("overwrote concurrent owner", e, called)
	}
	assertBlob(t, path, []byte("new owner data"))
}
func TestMetadataRefreshRejectsConfigSymlink(t *testing.T) {
	outside := filepath.Join(t.TempDir(), "keep")
	if e := os.WriteFile(outside, []byte("user bytes"), 0600); e != nil {
		t.Fatal(e)
	}
	dir := t.TempDir()
	if e := os.Symlink(outside, filepath.Join(dir, "config.json")); e != nil {
		t.Fatal(e)
	}
	if e := metadataRefresh(dir); e == nil {
		t.Fatal("symlink accepted")
	}
	assertBlob(t, outside, []byte("user bytes"))
}

func TestLegacyArchiveConfirmationIsOfflineAndAtomic(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()
	digest := "sha256:" + strings.Repeat("b", 64)
	dir, original := legacyMetadataObject(t, srv.Listener.Addr().String()+"/library/demo:latest", digest)
	path := filepath.Join(dir, "config.json")
	for _, args := range [][]string{
		{"--confirm-archive"}, {"--confirm-archive", ""}, {"--other", digest},
		{"--confirm-archive", "sha256:" + strings.Repeat("c", 64)}, {"--confirm-archive", digest, "extra"},
	} {
		if err := metadataRefresh(dir, args...); err == nil {
			t.Fatalf("accepted invalid confirmation %q", args)
		}
		assertBlob(t, path, original)
	}
	if err := refreshMetadata(context.Background(), dir, digest, func(string, string) error { return os.ErrPermission }); err == nil {
		t.Fatal("rename failure not reported")
	}
	assertBlob(t, path, original)
	if err := metadataRefresh(dir, "--confirm-archive", digest); err != nil {
		t.Fatal(err)
	}
	if err := metadataRefresh(dir); err != nil {
		t.Fatal(err)
	}
	if requests.Load() != 0 {
		t.Fatal("confirmed legacy archive refresh contacted a registry")
	}
	updated, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var want, got map[string]any
	if err := json.Unmarshal(original, &want); err != nil {
		t.Fatal(err)
	}
	want["importedArchive"] = true
	want["rootfsBytes"] = float64(len("private rootfs content"))
	if err := json.Unmarshal(updated, &got); err != nil || !reflect.DeepEqual(got, want) {
		t.Fatalf("unexpected changes to archive metadata: %v, %v", err, got)
	}
	assertMetadataRootUnchanged(t, dir)
}

func TestArchiveConfirmationRejectsExplicitOrigin(t *testing.T) {
	digest := "sha256:" + strings.Repeat("d", 64)
	dir, _ := legacyMetadataObject(t, "example.org/library/imported:latest", digest)
	path := filepath.Join(dir, "config.json")
	for _, imported := range []bool{false, true} {
		raw, err := json.Marshal(Config{Image: "example.org/library/imported:latest", Digest: digest, Platform: "linux/arm64", ImportedArchive: imported})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, raw, 0600); err != nil {
			t.Fatal(err)
		}
		if err := metadataRefresh(dir, "--confirm-archive", digest); err == nil {
			t.Fatalf("reclassified known origin %t", imported)
		}
		assertBlob(t, path, raw)
	}
}
