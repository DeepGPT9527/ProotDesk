package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	v1 "github.com/google/go-containerregistry/pkg/v1"
)

func blobFixture(data []byte) v1.Descriptor {
	h := sha256.Sum256(data)
	return v1.Descriptor{Digest: v1.Hash{Algorithm: "sha256", Hex: hex.EncodeToString(h[:])}, Size: int64(len(data))}
}
func testCache(t *testing.T) *blobCache {
	t.Helper()
	c, e := newBlobCache(t.TempDir())
	if e != nil {
		t.Fatal(e)
	}
	c.attempts = 3
	c.backoff = time.Millisecond
	return c
}
func writePart(t *testing.T, c *blobCache, d v1.Descriptor, data []byte) string {
	t.Helper()
	_, p, _ := c.paths(d)
	if e := os.WriteFile(p, data, 0600); e != nil {
		t.Fatal(e)
	}
	return p
}
func assertBlob(t *testing.T, p string, data []byte) {
	t.Helper()
	b, e := os.ReadFile(p)
	if e != nil || !bytes.Equal(b, data) {
		t.Fatalf("blob mismatch %s: %v (%d bytes)", p, e, len(b))
	}
}
func serveBytes(w http.ResponseWriter, data []byte) {
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.Write(data)
}
func breakConnection(t *testing.T, w http.ResponseWriter, data []byte, n int) {
	t.Helper()
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.WriteHeader(200)
	w.Write(data[:n])
	w.(http.Flusher).Flush()
	conn, _, e := w.(http.Hijacker).Hijack()
	if e != nil {
		t.Error(e)
		return
	}
	conn.Close()
}
func TestBlobInterruptedConnectionResumes206(t *testing.T) {
	data := bytes.Repeat([]byte("compressible-blob"), 4096)
	d := blobFixture(data)
	c := testCache(t)
	var calls atomic.Int32
	var badRange atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if calls.Add(1) == 1 {
			breakConnection(t, w, data, 19013)
			return
		}
		if r.Header.Get("Range") != "bytes=19013-" {
			badRange.Store(true)
		}
		w.Header().Set("Content-Range", fmt.Sprintf("bytes 19013-%d/%d", len(data)-1, len(data)))
		w.Header().Set("Content-Length", strconv.Itoa(len(data)-19013))
		w.WriteHeader(206)
		w.Write(data[19013:])
	}))
	defer srv.Close()
	p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if calls.Load() != 2 || badRange.Load() {
		t.Fatalf("calls=%d, invalid Range=%v", calls.Load(), badRange.Load())
	}
	// Cache reuse must require no registry request at all.
	p, e = c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if calls.Load() != 2 {
		t.Fatal("cache redownloaded")
	}
}
func TestBlobIgnoredRange200ReplacesPrefix(t *testing.T) {
	data := bytes.Repeat([]byte("original"), 1024)
	d := blobFixture(data)
	c := testCache(t)
	writePart(t, c, d, data[:101])
	var got string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { got = r.Header.Get("Range"); serveBytes(w, data) }))
	defer srv.Close()
	p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if got != "bytes=101-" {
		t.Fatal(got)
	}
}
func TestBlob416AlwaysVerifiesPart(t *testing.T) {
	data := []byte("whole compressed blob")
	d := blobFixture(data)
	for _, valid := range []bool{true, false} {
		t.Run(strconv.FormatBool(valid), func(t *testing.T) {
			c := testCache(t)
			part := append([]byte{}, data...)
			if !valid {
				part[0] ^= 1
			}
			p := writePart(t, c, d, part)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Header.Get("Range") != fmt.Sprintf("bytes=%d-", len(data)) {
					t.Error("missing full-part Range")
				}
				w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", len(data)))
				w.WriteHeader(416)
			}))
			defer srv.Close()
			e := c.attempt(context.Background(), srv.Client(), srv.URL, d, p, func(int64, string, bool) {})
			if (e == nil) != valid {
				t.Fatalf("valid=%v err=%v", valid, e)
			}
		})
	}
}
func TestBlob416IncompletePartRestarts(t *testing.T) {
	data := []byte("expected whole blob")
	d := blobFixture(data)
	c := testCache(t)
	writePart(t, c, d, data[:3])
	var calls atomic.Int32
	var ranges []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ranges = append(ranges, r.Header.Get("Range"))
		if calls.Add(1) == 1 {
			w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", len(data)))
			w.WriteHeader(416)
			return
		}
		serveBytes(w, data)
	}))
	defer srv.Close()
	p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if calls.Load() != 2 || ranges[0] != "bytes=3-" || ranges[1] != "" {
		t.Fatal(ranges)
	}
}
func TestBlobDigestMismatchRetainsFailedBytes(t *testing.T) {
	data := []byte("authentic")
	bad := []byte("tampered!")
	d := blobFixture(data)
	c := testCache(t)
	var calls atomic.Int32
	var last layerProgress
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Header.Get("Range") != "" {
			t.Error("known-invalid part resumed")
		}
		serveBytes(w, bad)
	}))
	defer srv.Close()
	_, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, func(n int64, s string, _ bool) { last = layerProgress{Downloaded: n, State: s} })
	if e == nil || !strings.Contains(e.Error(), "sha256 mismatch") || calls.Load() != 3 {
		t.Fatalf("calls=%d err=%v", calls.Load(), e)
	}
	complete, part, _ := c.paths(d)
	if _, e = os.Stat(complete); !os.IsNotExist(e) {
		t.Fatal("corrupt blob was published")
	}
	assertBlob(t, part, bad)
	if last.State != "failed" || last.Downloaded != int64(len(bad)) {
		t.Fatal(last)
	}
}
func TestBlobRetryBackoffAndPreservedPart(t *testing.T) {
	data := []byte("blob bytes")
	d := blobFixture(data)
	c := testCache(t)
	c.backoff = 10 * time.Millisecond
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if calls.Add(1) <= 2 {
			w.WriteHeader(503)
			return
		}
		serveBytes(w, data)
	}))
	defer srv.Close()
	start := time.Now()
	p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if calls.Load() != 3 || time.Since(start) < 30*time.Millisecond {
		t.Fatalf("backoff/calls=%d elapsed=%v", calls.Load(), time.Since(start))
	}
	c2 := testCache(t)
	part := writePart(t, c2, d, data[:4])
	bad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(503) }))
	defer bad.Close()
	if _, e = c2.fetch(context.Background(), bad.Client(), bad.URL, d, nil); e == nil {
		t.Fatal("failure expected")
	}
	assertBlob(t, part, data[:4])
}
func TestBlobRejectsOversizedBodyAndMalformed206(t *testing.T) {
	data := []byte("blob bytes")
	d := blobFixture(data)
	for _, kind := range []string{"oversized", "bad-range", "wrong-length"} {
		t.Run(kind, func(t *testing.T) {
			c := testCache(t)
			part := writePart(t, c, d, data[:3])
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch kind {
				case "oversized":
					w.WriteHeader(200)
					w.(http.Flusher).Flush()
					w.Write(append(data, '!'))
				case "bad-range":
					w.Header().Set("Content-Range", fmt.Sprintf("bytes 2-%d/%d", len(data)-1, len(data)))
					w.WriteHeader(206)
					w.Write(data[3:])
				case "wrong-length":
					w.Header().Set("Content-Length", "1")
					w.Write([]byte("x"))
				}
			}))
			defer srv.Close()
			if _, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil); e == nil {
				t.Fatal("invalid response accepted")
			}
			full, _, _ := c.paths(d)
			if _, e := os.Stat(full); !os.IsNotExist(e) {
				t.Fatal("invalid blob published")
			}
			if kind != "oversized" {
				assertBlob(t, part, data[:3])
			}
		})
	}
}
func TestBlobCorruptCacheAndCompletePart(t *testing.T) {
	data := []byte("valid blob")
	d := blobFixture(data)
	for _, kind := range []string{"corrupt-cache", "valid-part", "bad-part"} {
		t.Run(kind, func(t *testing.T) {
			c := testCache(t)
			full, part, _ := c.paths(d)
			var calls atomic.Int32
			switch kind {
			case "corrupt-cache":
				os.WriteFile(full, []byte("other blob"), 0600)
			case "valid-part":
				os.WriteFile(part, data, 0600)
			case "bad-part":
				os.WriteFile(part, []byte("other blob"), 0600)
			}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				if r.Header.Get("Range") != "" {
					t.Error("bad full prefix resumed")
				}
				serveBytes(w, data)
			}))
			defer srv.Close()
			p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
			if e != nil {
				t.Fatal(e)
			}
			assertBlob(t, p, data)
			want := int32(1)
			if kind == "valid-part" {
				want = 0
			}
			if calls.Load() != want {
				t.Fatal(calls.Load())
			}
		})
	}
}
func TestBlobCacheConcurrentGoroutines(t *testing.T) {
	data := bytes.Repeat([]byte("blob"), 1024)
	d := blobFixture(data)
	c := testCache(t)
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { calls.Add(1); serveBytes(w, data) }))
	defer srv.Close()
	var wg sync.WaitGroup
	for n := 0; n < 8; n++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
			if e != nil {
				t.Error(e)
				return
			}
			assertBlob(t, p, data)
		}()
	}
	wg.Wait()
	if calls.Load() != 1 {
		t.Fatal("duplicate writes", calls.Load())
	}
}
func TestBlobCacheProcessHelper(t *testing.T) {
	if os.Getenv("PROOTDESK_BLOB_TEST_HELPER") != "1" {
		t.Skip("subprocess helper")
	}
	c, e := newBlobCache(os.Getenv("PROOTDESK_BLOB_TEST_ROOT"))
	if e != nil {
		t.Fatal(e)
	}
	d := blobFixture([]byte("process-locked-blob"))
	if _, e = c.fetch(context.Background(), http.DefaultClient, os.Getenv("PROOTDESK_BLOB_TEST_URL"), d, nil); e != nil {
		t.Fatal(e)
	}
}
func TestBlobCacheCrossProcessLock(t *testing.T) {
	data := []byte("process-locked-blob")
	root := t.TempDir()
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		time.Sleep(150 * time.Millisecond)
		serveBytes(w, data)
	}))
	defer srv.Close()
	exe, e := os.Executable()
	if e != nil {
		t.Fatal(e)
	}
	cmds := make([]*exec.Cmd, 2)
	outputs := make([]bytes.Buffer, 2)
	for n := range cmds {
		cmds[n] = exec.Command(exe, "-test.run=^TestBlobCacheProcessHelper$")
		cmds[n].Env = append(os.Environ(), "PROOTDESK_BLOB_TEST_HELPER=1", "PROOTDESK_BLOB_TEST_ROOT="+root, "PROOTDESK_BLOB_TEST_URL="+srv.URL)
		cmds[n].Stdout = &outputs[n]
		cmds[n].Stderr = &outputs[n]
		if e = cmds[n].Start(); e != nil {
			t.Fatal(e)
		}
	}
	for n, cmd := range cmds {
		if e = cmd.Wait(); e != nil {
			t.Fatalf("child %d: %v %s", n, e, outputs[n].String())
		}
	}
	if calls.Load() != 1 {
		t.Fatal("processes redownloaded", calls.Load())
	}
}
func TestBlobLockCancellationAndSymlinkRejection(t *testing.T) {
	c := testCache(t)
	d := blobFixture([]byte("blob"))
	_, part, lock := c.paths(d)
	lf, e := lockBlob(context.Background(), lock)
	if e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	if _, e = c.fetch(ctx, http.DefaultClient, "http://unused.invalid", d, nil); e == nil {
		t.Fatal("lock ignored cancellation")
	}
	lf.Close()
	outside := t.TempDir() + "/keep"
	os.WriteFile(outside, []byte("safe"), 0600)
	os.Symlink(outside, part)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { serveBytes(w, []byte("blob")) }))
	defer srv.Close()
	if _, e = c.fetch(context.Background(), srv.Client(), srv.URL, d, nil); e == nil {
		t.Fatal("part symlink accepted")
	}
	assertBlob(t, outside, []byte("safe"))
}
func TestPullProgressJSONLAndThrottling(t *testing.T) {
	data := []byte("blob")
	d := blobFixture(data)
	p := newPullProgress("sha256:image", []v1.Descriptor{d, d})
	var output bytes.Buffer
	p.output = &output
	p.emit("pull", "initial", true)
	for n := 0; n < 100; n++ {
		p.update(0, int64(n), "downloading", false)
	}
	p.update(0, 3, "failed", true)
	lines := bytes.Split(bytes.TrimSpace(output.Bytes()), []byte("\n"))
	if len(lines) != 2 {
		t.Fatal("unthrottled progress", len(lines))
	}
	for _, line := range lines {
		var e struct {
			Stage, Message, ImageDigest string
			Layers                      []layerProgress
		}
		if err := json.Unmarshal(line, &e); err != nil {
			t.Fatal(err)
		}
		if e.Stage == "" || e.Message == "" || e.ImageDigest != "sha256:image" || len(e.Layers) != 2 {
			t.Fatal(string(line))
		}
	}
	if p.layers[0].Downloaded != 3 || p.layers[0].State != "failed" {
		t.Fatal(p.layers)
	}
}
func TestBlobInvalidDescriptors(t *testing.T) {
	c := testCache(t)
	for _, d := range []v1.Descriptor{{Digest: v1.Hash{Algorithm: "sha256", Hex: "../escape"}}, {Digest: v1.Hash{Algorithm: "sha512", Hex: strings.Repeat("a", 64)}}, {Digest: v1.Hash{Algorithm: "sha256", Hex: strings.Repeat("a", 64)}, Size: -1}, {Digest: v1.Hash{Algorithm: "sha256", Hex: strings.Repeat("a", 64)}, Size: 9 << 30}} {
		if _, e := c.fetch(context.Background(), http.DefaultClient, "http://unused.invalid", d, nil); e == nil {
			t.Fatal("invalid digest/size accepted")
		}
	}
}

func TestBlob206MultipleSubranges(t *testing.T) {
	data := []byte("0123456789")
	d := blobFixture(data)
	c := testCache(t)
	writePart(t, c, d, data[:2])
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		raw := strings.TrimSuffix(strings.TrimPrefix(r.Header.Get("Range"), "bytes="), "-")
		start, e := strconv.Atoi(raw)
		if e != nil {
			t.Error(e)
			w.WriteHeader(400)
			return
		}
		end := start + 2
		if end >= len(data) {
			end = len(data) - 1
		}
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, len(data)))
		w.Header().Set("Content-Length", strconv.Itoa(end-start+1))
		w.WriteHeader(206)
		w.Write(data[start : end+1])
	}))
	defer srv.Close()
	p, e := c.fetch(context.Background(), srv.Client(), srv.URL, d, nil)
	if e != nil {
		t.Fatal(e)
	}
	assertBlob(t, p, data)
	if calls.Load() != 3 {
		t.Fatal(calls.Load())
	}
}
func TestPullErrorRetainsSnapshot(t *testing.T) {
	p := newPullProgress("sha256:selected", []v1.Descriptor{blobFixture([]byte("blob"))})
	var b bytes.Buffer
	p.output = &b
	p.layers[0].State = "failed"
	p.layers[0].Downloaded = 3
	reportError(&pullError{error: io.ErrUnexpectedEOF, progress: p})
	var e struct {
		Stage, ImageDigest string
		Layers             []layerProgress
	}
	if err := json.Unmarshal(bytes.TrimSpace(b.Bytes()), &e); err != nil {
		t.Fatal(err)
	}
	if e.Stage != "error" || e.ImageDigest != "sha256:selected" || len(e.Layers) != 1 || e.Layers[0].Downloaded != 3 || e.Layers[0].State != "failed" {
		t.Fatal(e)
	}
}

var _ io.Writer = (*blobWriter)(nil)
