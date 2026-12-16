package main

import (
	"archive/tar"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/google/go-containerregistry/pkg/name"
	"github.com/google/go-containerregistry/pkg/registry"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/empty"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
	"github.com/google/go-containerregistry/pkg/v1/remote"
	"github.com/google/go-containerregistry/pkg/v1/tarball"
)

func quietRegistry() http.Handler { return registry.New(registry.Logger(log.New(io.Discard, "", 0))) }
func layeredFixture(t *testing.T, suffix string) v1.Image {
	t.Helper()
	layers := []*bytes.Buffer{
		archive(t, []*tar.Header{{Name: "app/a", Typeflag: tar.TypeReg, Mode: 0644, Size: 3}, {Name: "app/removed", Typeflag: tar.TypeReg, Mode: 0644, Size: 3}}, []string{"old", "bye"}),
		archive(t, []*tar.Header{{Name: "app/a", Typeflag: tar.TypeReg, Mode: 0644, Size: 3}, {Name: "app/.wh.removed", Typeflag: tar.TypeReg, Mode: 0644, Size: 0}}, []string{"new", ""}),
		archive(t, []*tar.Header{{Name: "app/b", Typeflag: tar.TypeReg, Mode: 0755, Size: int64(len(suffix))}, {Name: "link", Typeflag: tar.TypeSymlink, Linkname: "/app/b"}}, []string{suffix, ""}),
	}
	img := empty.Image
	for _, data := range layers {
		l, e := tarball.LayerFromReader(data)
		if e != nil {
			t.Fatal(e)
		}
		img, e = mutate.AppendLayers(img, l)
		if e != nil {
			t.Fatal(e)
		}
	}
	cfg, e := img.ConfigFile()
	if e != nil {
		t.Fatal(e)
	}
	cfg.OS = "linux"
	cfg.Architecture = "arm64"
	cfg.Config.Cmd = []string{"/app/b"}
	cfg.Config.Env = []string{"FIXTURE=1"}
	img, e = mutate.ConfigFile(img, cfg)
	if e != nil {
		t.Fatal(e)
	}
	return img
}
func pushFixture(t *testing.T, srv *httptest.Server, img v1.Image) name.Tag {
	t.Helper()
	tag, e := name.NewTag(srv.Listener.Addr().String()+"/library/demo:latest", name.Insecure)
	if e != nil {
		t.Fatal(e)
	}
	if e = remote.Write(tag, img); e != nil {
		t.Fatal(e)
	}
	return tag
}
func layerBlobs(t *testing.T, img v1.Image) map[string][]byte {
	t.Helper()
	layers, e := img.Layers()
	if e != nil {
		t.Fatal(e)
	}
	out := map[string][]byte{}
	for _, l := range layers {
		d, e := l.Digest()
		if e != nil {
			t.Fatal(e)
		}
		r, e := l.Compressed()
		if e != nil {
			t.Fatal(e)
		}
		b, e := io.ReadAll(r)
		r.Close()
		if e != nil {
			t.Fatal(e)
		}
		out[d.String()] = b
	}
	return out
}
func TestPullMultiLayerUsesDiskAndCache(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_MIRRORS", "")
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	img := layeredFixture(t, "executable")
	blobs := layerBlobs(t, img)
	inner := quietRegistry()
	var mu sync.Mutex
	counts := map[string]int{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "GET" {
			h := filepath.Base(r.URL.Path)
			if _, ok := blobs[h]; ok {
				mu.Lock()
				counts[h]++
				mu.Unlock()
			}
		}
		inner.ServeHTTP(w, r)
	}))
	defer srv.Close()
	tag := pushFixture(t, srv, img)
	digest, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	for n := 0; n < 2; n++ {
		dest := filepath.Join(t.TempDir(), "image")
		if e = pull(tag.Name(), dest); e != nil {
			t.Fatal(e)
		}
		assertBlob(t, filepath.Join(dest, "rootfs/app/a"), []byte("new"))
		assertBlob(t, filepath.Join(dest, "rootfs/app/b"), []byte("executable"))
		if _, e = os.Stat(filepath.Join(dest, "rootfs/app/removed")); !os.IsNotExist(e) {
			t.Fatal("whiteout failed")
		}
		data, e := os.ReadFile(filepath.Join(dest, "config.json"))
		if e != nil {
			t.Fatal(e)
		}
		var cfg Config
		if e = json.Unmarshal(data, &cfg); e != nil {
			t.Fatal(e)
		}
		if cfg.Digest != digest.String() || cfg.RootfsBytes != 13 || cfg.Platform != "linux/arm64" {
			t.Fatal(cfg)
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if len(counts) != 3 {
		t.Fatal(counts)
	}
	for _, n := range counts {
		if n != 1 {
			t.Fatal("mutate.Extract or second pull redownloaded blob", counts)
		}
	}
}
func TestMirrorBlobFailureResumesSameManifestDespiteTagDrift(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	img := layeredFixture(t, "first image")
	manifest, e := img.Manifest()
	if e != nil {
		t.Fatal(e)
	}
	digest, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	blobs := layerBlobs(t, img)
	target := manifest.Layers[0].Digest.String()
	cut := len(blobs[target]) / 2
	firstInner := quietRegistry()
	var failures atomic.Int32
	first := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/blobs/"+target) {
			if failures.Add(1) == 1 {
				breakConnection(t, w, blobs[target], cut)
			} else {
				w.WriteHeader(503)
			}
			return
		}
		firstInner.ServeHTTP(w, r)
	}))
	defer first.Close()
	pushFixture(t, first, img)
	secondInner := quietRegistry()
	var tagLookups atomic.Int32
	var digestLookups atomic.Int32
	var resumed atomic.Bool
	second := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "GET" && strings.Contains(r.URL.Path, "/manifests/") {
			if strings.HasSuffix(r.URL.Path, "/latest") {
				tagLookups.Add(1)
			}
			if strings.HasSuffix(r.URL.Path, "/"+digest.String()) {
				digestLookups.Add(1)
			}
		}
		if r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/blobs/"+target) {
			if r.Header.Get("Range") != fmt.Sprintf("bytes=%d-", cut) {
				t.Error("mirror didn't resume same digest part", r.Header.Get("Range"))
			} else {
				resumed.Store(true)
			}
			w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", cut, len(blobs[target])-1, len(blobs[target])))
			w.Header().Set("Content-Length", strconv.Itoa(len(blobs[target])-cut))
			w.WriteHeader(206)
			w.Write(blobs[target][cut:])
			return
		}
		secondInner.ServeHTTP(w, r)
	}))
	defer second.Close()
	pushFixture(t, second, img)
	pushFixture(t, second, layeredFixture(t, "different tag"))
	raw, _ := json.Marshal([]string{first.Listener.Addr().String(), second.Listener.Addr().String()})
	t.Setenv("PROOTDESK_MIRRORS", string(raw))
	dest := filepath.Join(t.TempDir(), "image")
	if e = pull("demo:latest", dest); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(dest, "rootfs/app/b"), []byte("first image"))
	if failures.Load() != 4 || !resumed.Load() || tagLookups.Load() != 0 || digestLookups.Load() != 1 {
		t.Fatalf("failures=%d resumed=%v tag=%d digest=%d", failures.Load(), resumed.Load(), tagLookups.Load(), digestLookups.Load())
	}
}
func TestMirrorCannotMixDifferentManifests(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	img := layeredFixture(t, "original")
	manifest, e := img.Manifest()
	if e != nil {
		t.Fatal(e)
	}
	originalDigest, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	target := manifest.Layers[0].Digest.String()
	inner := quietRegistry()
	first := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/blobs/"+target) {
			w.WriteHeader(503)
			return
		}
		inner.ServeHTTP(w, r)
	}))
	defer first.Close()
	pushFixture(t, first, img)
	secondInner := quietRegistry()
	var wrongTagRequests atomic.Int32
	second := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Deliberately lie about serving the pinned digest: remote must reject it.
		if r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/manifests/"+originalDigest.String()) {
			b, _ := layeredFixture(t, "unrelated").RawManifest()
			w.Header().Set("Content-Type", "application/vnd.docker.distribution.manifest.v2+json")
			w.Write(b)
			return
		}
		if r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/manifests/latest") {
			wrongTagRequests.Add(1)
		}
		secondInner.ServeHTTP(w, r)
	}))
	defer second.Close()
	pushFixture(t, second, layeredFixture(t, "unrelated"))
	candidates, _ := mirrorCandidates("demo:latest", []string{first.Listener.Addr().String(), second.Listener.Addr().String()})
	candidates = candidates[:2] // Hermetic local sources; production includes DockerHub last.
	dest := filepath.Join(t.TempDir(), "image")
	e = atomicDir(dest, func(stage string) error { _, e := pullCandidates(context.Background(), candidates, ""); return e })
	if e == nil {
		t.Fatal("different manifest accepted")
	}
	if _, e = os.Stat(dest); !os.IsNotExist(e) {
		t.Fatal("failed image committed")
	}
	if wrongTagRequests.Load() != 0 {
		t.Fatal("pinned request looked up tag")
	}
}
func TestPinnedPlatformDigestSurvivesTagChange(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_MIRRORS", "")
	img := layeredFixture(t, "pinned")
	srv := httptest.NewServer(quietRegistry())
	defer srv.Close()
	tag := pushFixture(t, srv, img)
	d, e := img.Digest()
	if e != nil {
		t.Fatal(e)
	}
	pushFixture(t, srv, layeredFixture(t, "newtag"))
	t.Setenv("PROOTDESK_PIN_DIGEST", d.String())
	dest := filepath.Join(t.TempDir(), "image")
	if e = pull(tag.Name(), dest); e != nil {
		t.Fatal(e)
	}
	assertBlob(t, filepath.Join(dest, "rootfs/app/b"), []byte("pinned"))
	t.Setenv("PROOTDESK_PIN_DIGEST", "sha256:not-valid")
	if _, e = pullSources(context.Background(), tag.Name(), os.Getenv("PROOTDESK_PIN_DIGEST")); e == nil {
		t.Fatal("bad pin accepted")
	}
}
func TestRegistryBasicAuthenticationReusedForBlobs(t *testing.T) {
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_MIRRORS", "")
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	inner := quietRegistry()
	var protected atomic.Bool
	var authorizedBlobs atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if protected.Load() {
			user, pass, ok := r.BasicAuth()
			if !ok || user != "fixture" || pass != "test-only" {
				w.Header().Set("WWW-Authenticate", `Basic realm="fixture"`)
				w.WriteHeader(401)
				return
			}
			if r.Method == "GET" && strings.Contains(r.URL.Path, "/blobs/") {
				authorizedBlobs.Add(1)
			}
		}
		inner.ServeHTTP(w, r)
	}))
	defer srv.Close()
	tag := pushFixture(t, srv, layeredFixture(t, "authenticated"))
	config := t.TempDir()
	auth := `{"auths":{"` + srv.Listener.Addr().String() + `":{"auth":"Zml4dHVyZTp0ZXN0LW9ubHk="}}}`
	if e := os.WriteFile(filepath.Join(config, "config.json"), []byte(auth), 0600); e != nil {
		t.Fatal(e)
	}
	t.Setenv("DOCKER_CONFIG", config)
	protected.Store(true)
	dest := filepath.Join(t.TempDir(), "image")
	if e := pull(tag.Name(), dest); e != nil {
		t.Fatal(e)
	}
	if authorizedBlobs.Load() != 4 {
		t.Fatal("config and three layers not authenticated", authorizedBlobs.Load())
	}
}

// Optional public-network smoke test. Default suite is fully hermetic and only
// uploads generated fixtures to httptest loopback listeners.
func TestPublicMultiLayerImage(t *testing.T) {
	ref := os.Getenv("PROOTDESK_TEST_PUBLIC_IMAGE")
	if ref == "" {
		t.Skip("set PROOTDESK_TEST_PUBLIC_IMAGE for opt-in public pull")
	}
	t.Setenv("PROOTDESK_CACHE", t.TempDir())
	t.Setenv("PROOTDESK_PIN_DIGEST", "")
	dest := filepath.Join(t.TempDir(), "image")
	if e := pull(ref, dest); e != nil {
		t.Fatal(e)
	}
	b, e := os.ReadFile(filepath.Join(dest, "config.json"))
	if e != nil {
		t.Fatal(e)
	}
	var cfg Config
	if e = json.Unmarshal(b, &cfg); e != nil {
		t.Fatal(e)
	}
	if cfg.Digest == "" || cfg.Platform != "linux/arm64" || cfg.RootfsBytes <= 0 {
		t.Fatal(cfg)
	}
	c, e := newBlobCache(os.Getenv("PROOTDESK_CACHE"))
	if e != nil {
		t.Fatal(e)
	}
	entries, e := os.ReadDir(c.root)
	if e != nil {
		t.Fatal(e)
	}
	n := 0
	for _, entry := range entries {
		if len(entry.Name()) == 64 {
			n++
		}
	}
	if n < 2 {
		t.Fatalf("public fixture has only %d layers; choose a multi-layer image", n)
	}
	t.Logf("public image=%s digest=%s layers=%d rootfsBytes=%d", ref, cfg.Digest, n, cfg.RootfsBytes)
}
