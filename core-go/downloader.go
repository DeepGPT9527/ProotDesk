package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	v1 "github.com/google/go-containerregistry/pkg/v1"
	"golang.org/x/sys/unix"
)

// Sizes and offsets always refer to the original compressed registry blob.
type layerProgress struct {
	Digest     string `json:"digest"`
	Size       int64  `json:"size"`
	Downloaded int64  `json:"downloaded"`
	State      string `json:"state"`
}

// Keep the final CLI error attached to the last full progress snapshot.
type pullError struct {
	error
	progress *pullProgress
}

func (e *pullError) Unwrap() error { return e.error }
func reportError(err error) {
	var pe *pullError
	if errors.As(err, &pe) {
		pe.progress.emit("error", err.Error(), true)
	} else {
		event("error", err.Error())
	}
}

type pullProgress struct {
	mu     sync.Mutex
	digest string
	layers []layerProgress
	last   time.Time
	output io.Writer
}

func newPullProgress(digest string, layers []v1.Descriptor) *pullProgress {
	p := &pullProgress{digest: digest, output: os.Stdout, layers: make([]layerProgress, len(layers))}
	for i, l := range layers {
		p.layers[i] = layerProgress{Digest: l.Digest.String(), Size: l.Size, State: "pending"}
	}
	return p
}
func (p *pullProgress) emit(stage, message string, force bool) {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.emitLocked(stage, message, force)
}
func (p *pullProgress) emitLocked(stage, message string, force bool) {
	if !force && time.Since(p.last) < 250*time.Millisecond {
		return
	}
	b, _ := json.Marshal(struct {
		Stage       string          `json:"stage"`
		Message     string          `json:"message"`
		ImageDigest string          `json:"imageDigest"`
		Layers      []layerProgress `json:"layers"`
	}{stage, message, p.digest, p.layers})
	fmt.Fprintln(p.output, string(b))
	p.last = time.Now()
}
func (p *pullProgress) update(i int, downloaded int64, state string, force bool) {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.layers[i].Downloaded = downloaded
	p.layers[i].State = state
	p.emitLocked("download", state+" "+p.layers[i].Digest, force)
}

// One persistent lock inode per digest. Never unlink locks: doing so could let
// different processes hold locks on different inodes for the same blob.
type blobCache struct {
	root     string
	attempts int
	backoff  time.Duration
}

func newBlobCache(root string) (*blobCache, error) {
	if root == "" {
		base, err := os.UserCacheDir()
		if err != nil {
			return nil, err
		}
		root = filepath.Join(base, "prootdesk")
	}
	root, err := filepath.Abs(root)
	if err != nil {
		return nil, err
	}
	root = filepath.Join(root, "sha256")
	if err = os.MkdirAll(root, 0700); err != nil {
		return nil, err
	}
	st, err := os.Lstat(root)
	if err != nil || !st.IsDir() {
		return nil, fmt.Errorf("cache must be a real directory: %s", root)
	}
	return &blobCache{root: root, attempts: 4, backoff: 250 * time.Millisecond}, nil
}
func validBlob(d v1.Descriptor) error {
	if d.Digest.Algorithm != "sha256" || len(d.Digest.Hex) != 64 || strings.ToLower(d.Digest.Hex) != d.Digest.Hex {
		return errors.New("only lowercase sha256 blob digests are supported")
	}
	if _, err := hex.DecodeString(d.Digest.Hex); err != nil {
		return err
	}
	if d.Size < 0 || d.Size > 8<<30 {
		return errors.New("compressed blob size is outside 0..8 GiB")
	}
	return nil
}
func openCacheFile(path string, flags int) (*os.File, error) {
	fd, err := unix.Open(path, flags|unix.O_CLOEXEC|unix.O_NOFOLLOW|unix.O_NONBLOCK, 0600)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), path)
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() {
		f.Close()
		return nil, errors.New("cache entry must be a regular file")
	}
	return f, nil
}
func (c *blobCache) paths(d v1.Descriptor) (string, string, string) {
	base := filepath.Join(c.root, d.Digest.Hex)
	return base, base + ".part", base + ".lock"
}
func waitContext(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}
func lockBlob(ctx context.Context, path string) (*os.File, error) {
	f, err := openCacheFile(path, unix.O_CREAT|unix.O_RDWR)
	if err != nil {
		return nil, err
	}
	for {
		err = unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB)
		if err == nil {
			return f, nil
		}
		if err != unix.EWOULDBLOCK && err != unix.EAGAIN {
			f.Close()
			return nil, err
		}
		if err = waitContext(ctx, 100*time.Millisecond); err != nil {
			f.Close()
			return nil, err
		}
	}
}
func verifyBlob(path string, d v1.Descriptor) error {
	f, err := openCacheFile(path, unix.O_RDONLY)
	if err != nil {
		return err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return err
	}
	if st.Size() != d.Size {
		return fmt.Errorf("blob size mismatch: got %d, expected %d", st.Size(), d.Size)
	}
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil {
		return err
	}
	if n != d.Size || hex.EncodeToString(h.Sum(nil)) != d.Digest.Hex {
		return errors.New("blob sha256 mismatch")
	}
	return nil
}
func partSize(path string) int64 {
	st, err := os.Lstat(path)
	if err != nil || !st.Mode().IsRegular() {
		return 0
	}
	return st.Size()
}

type integrityError struct{ error }

// Fetch leaves partial bytes on any failure. A known-invalid prefix is reset
// only when the next attempt actually begins; no failed blob is ever published.
func (c *blobCache) fetch(ctx context.Context, client *http.Client, blobURL string, d v1.Descriptor, progress func(int64, string, bool)) (result string, err error) {
	if err := validBlob(d); err != nil {
		return "", err
	}
	if progress == nil {
		progress = func(int64, string, bool) {}
	}
	complete, part, lock := c.paths(d)
	lf, err := lockBlob(ctx, lock)
	if err != nil {
		progress(partSize(part), "failed", true)
		return "", err
	}
	defer lf.Close()
	defer unix.Flock(int(lf.Fd()), unix.LOCK_UN)
	defer func() {
		if err != nil {
			progress(partSize(part), "failed", true)
		}
	}()
	if _, err = os.Lstat(complete); err == nil {
		progress(partSize(complete), "verifying", true)
		if err = verifyBlob(complete, d); err == nil {
			progress(d.Size, "cached", true)
			return complete, nil
		}
		// Keep invalid bytes as a part, never trust a cache name alone.
		if err = os.Rename(complete, part); err != nil {
			return "", err
		}
	} else if !os.IsNotExist(err) {
		return "", err
	}
	// A process may have died after the last byte or before renaming.
	if partSize(part) == d.Size {
		progress(d.Size, "verifying", true)
		if verifyBlob(part, d) == nil {
			if err = c.publish(part, complete); err != nil {
				return "", err
			}
			progress(d.Size, "complete", true)
			return complete, nil
		}
	}
	reset := partSize(part) >= d.Size && partSize(part) > 0
	var last error
	for attempt := 0; attempt < c.attempts; attempt++ {
		if err = ctx.Err(); err != nil {
			last = err
			break
		}
		if attempt > 0 {
			if err = waitContext(ctx, c.backoff*time.Duration(1<<uint(attempt-1))); err != nil {
				last = err
				break
			}
		}
		if reset {
			f, e := openCacheFile(part, unix.O_CREAT|unix.O_WRONLY|unix.O_TRUNC)
			if e != nil {
				last = e
				break
			}
			e = f.Close()
			if e != nil {
				last = e
				break
			}
			reset = false
		}
		progress(partSize(part), "downloading", true)
		last = c.attempt(ctx, client, blobURL, d, part, progress)
		if last == nil {
			progress(partSize(part), "verifying", true)
			if last = verifyBlob(part, d); last == nil {
				if last = c.publish(part, complete); last == nil {
					progress(d.Size, "complete", true)
					return complete, nil
				}
			} else {
				reset = true
			}
		}
		var invalid integrityError
		if errors.As(last, &invalid) {
			reset = true
		}
		progress(partSize(part), "downloading", false)
	}
	return "", fmt.Errorf("blob %s failed after at most %d attempts: %w", d.Digest, c.attempts, last)
}
func (c *blobCache) publish(part, complete string) error {
	f, err := openCacheFile(part, unix.O_RDWR)
	if err != nil {
		return err
	}
	err = f.Sync()
	ce := f.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	if err = os.Rename(part, complete); err != nil {
		return err
	}
	dir, err := os.Open(c.root)
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}
func (c *blobCache) attempt(ctx context.Context, client *http.Client, blobURL string, d v1.Descriptor, part string, progress func(int64, string, bool)) error {
	offset := partSize(part)
	if offset > d.Size {
		return integrityError{errors.New("part is larger than manifest size")}
	}
	requestCtx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	req, err := http.NewRequestWithContext(requestCtx, http.MethodGet, blobURL, nil)
	if err != nil {
		return err
	}
	// Disable transparent Content-Encoding decoding: digest/Range apply to wire bytes.
	req.Header.Set("Accept-Encoding", "identity")
	if offset > 0 {
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-", offset))
	}
	resp, err := client.Do(req)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			return fmt.Errorf("blob request: %w", ue.Err)
		}
		return err
	}
	defer resp.Body.Close()
	if resp.Header.Get("Content-Encoding") != "" && resp.Header.Get("Content-Encoding") != "identity" {
		return errors.New("unexpected blob Content-Encoding")
	}
	if resp.StatusCode == http.StatusRequestedRangeNotSatisfiable {
		if cr := resp.Header.Get("Content-Range"); cr != "" && cr != "bytes */"+strconv.FormatInt(d.Size, 10) {
			return integrityError{errors.New("416 total size mismatch")}
		}
		if err = verifyBlob(part, d); err != nil {
			return integrityError{fmt.Errorf("416 part failed verification: %w", err)}
		}
		return nil
	}
	bodySize := d.Size
	flags := unix.O_CREAT | unix.O_WRONLY
	switch resp.StatusCode {
	case http.StatusOK:
		// A server may ignore Range. This response is a complete representation;
		// truncate only now, never append it to an existing prefix.
		offset = 0
		flags |= unix.O_TRUNC
	case http.StatusPartialContent:
		start, end, total, err := parseContentRange(resp.Header.Get("Content-Range"))
		if err != nil || start != offset || total != d.Size || end < start || end >= total {
			return errors.New("invalid 206 Content-Range")
		}
		bodySize = end - start + 1
		flags |= unix.O_APPEND
	default:
		return fmt.Errorf("blob HTTP %d", resp.StatusCode)
	}
	if resp.ContentLength >= 0 && resp.ContentLength != bodySize {
		return errors.New("blob response Content-Length mismatch")
	}
	f, err := openCacheFile(part, flags)
	if err != nil {
		return err
	}
	writer := &blobWriter{f: f, n: offset, progress: progress}
	n, copyErr := io.Copy(writer, io.LimitReader(resp.Body, bodySize+1))
	syncErr := f.Sync()
	closeErr := f.Close()
	if n > bodySize {
		return integrityError{errors.New("blob body exceeds declared size")}
	}
	if copyErr != nil {
		return copyErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	if n != bodySize || writer.n != d.Size {
		return io.ErrUnexpectedEOF
	}
	return nil
}
func parseContentRange(raw string) (int64, int64, int64, error) {
	// Strict grammar rejects duplicate headers, wildcards and integer overflow.
	if !strings.HasPrefix(raw, "bytes ") {
		return 0, 0, 0, errors.New("missing bytes range")
	}
	spans := strings.Split(strings.TrimPrefix(raw, "bytes "), "/")
	if len(spans) != 2 {
		return 0, 0, 0, errors.New("invalid range")
	}
	bounds := strings.Split(spans[0], "-")
	if len(bounds) != 2 {
		return 0, 0, 0, errors.New("invalid bounds")
	}
	values := make([]int64, 3)
	for i, s := range []string{bounds[0], bounds[1], spans[1]} {
		if s == "" || strings.Trim(s, "0123456789") != "" {
			return 0, 0, 0, errors.New("invalid range number")
		}
		n, e := strconv.ParseInt(s, 10, 64)
		if e != nil {
			return 0, 0, 0, e
		}
		values[i] = n
	}
	return values[0], values[1], values[2], nil
}

type blobWriter struct {
	f        *os.File
	n        int64
	progress func(int64, string, bool)
}

func (w *blobWriter) Write(b []byte) (int, error) {
	n, err := w.f.Write(b)
	w.n += int64(n)
	w.progress(w.n, "downloading", false)
	return n, err
}
