package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/google/go-containerregistry/pkg/authn"
	"github.com/google/go-containerregistry/pkg/name"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/partial"
	"github.com/google/go-containerregistry/pkg/v1/remote"
	"github.com/google/go-containerregistry/pkg/v1/remote/transport"
	"github.com/google/go-containerregistry/pkg/v1/types"
)

func mirrorCandidates(ref string, mirrors []string) ([]string, error) {
	r, err := name.ParseReference(ref)
	if err != nil {
		return nil, err
	}
	registry := r.Context().Registry.Name()
	if registry != "index.docker.io" && registry != "docker.io" && registry != "registry-1.docker.io" {
		return []string{ref}, nil
	}
	suffix := ":" + r.Identifier()
	if _, ok := r.(name.Digest); ok {
		suffix = "@" + r.Identifier()
	}
	result := []string{}
	seen := map[string]bool{}
	for _, host := range mirrors {
		host = strings.TrimSpace(host)
		if host == "" {
			continue
		}
		if strings.Contains(host, "/") || strings.Contains(host, "@") {
			return nil, fmt.Errorf("invalid mirror domain")
		}
		if _, err := name.NewRegistry(host); err != nil {
			return nil, err
		}
		candidate := host + "/" + r.Context().RepositoryStr() + suffix
		if !seen[candidate] {
			result = append(result, candidate)
			seen[candidate] = true
		}
	}
	if !seen[ref] {
		result = append(result, ref)
	}
	return result, nil
}

// Metadata/authentication stay with go-containerregistry. Only compressed layer
// blobs are downloaded here; the returned image has no network-backed layers.
func pullFromSources(ref string) (v1.Image, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Minute)
	defer cancel()
	return pullSources(ctx, ref, os.Getenv("PROOTDESK_PIN_DIGEST"))
}
func pullSources(ctx context.Context, ref, pin string) (v1.Image, error) {
	candidates, err := configuredCandidates(ref)
	if err != nil {
		return nil, err
	}
	return pullCandidates(ctx, candidates, pin)
}
func configuredCandidates(ref string) ([]string, error) {
	var mirrors []string
	if raw := os.Getenv("PROOTDESK_MIRRORS"); raw != "" {
		if err := json.Unmarshal([]byte(raw), &mirrors); err != nil {
			return nil, fmt.Errorf("invalid mirror settings: %w", err)
		}
	}
	if len(mirrors) > 8 {
		return nil, fmt.Errorf("at most eight mirrors are supported")
	}
	return mirrorCandidates(ref, mirrors)
}

func pullCandidates(ctx context.Context, candidates []string, pin string) (v1.Image, error) {
	if len(candidates) == 0 {
		return nil, fmt.Errorf("no image sources")
	}
	if pin != "" {
		h, e := v1.NewHash(pin)
		if e != nil {
			return nil, fmt.Errorf("invalid pinned digest: %w", e)
		}
		if e = validBlob(v1.Descriptor{Digest: h}); e != nil {
			return nil, e
		}
	}
	cache, err := newBlobCache(os.Getenv("PROOTDESK_CACHE"))
	if err != nil {
		return nil, err
	}
	var selected v1.Image
	var manifest *v1.Manifest
	var progress *pullProgress
	var layers []v1.Layer
	var last error
	locked := pin
	for _, candidate := range candidates {
		r, e := name.ParseReference(candidate)
		if e != nil {
			return nil, e
		}
		if locked != "" {
			r = r.Context().Digest(locked)
		}
		event("mirror", "Trying "+r.Name())
		sourceCtx, cancelSource := context.WithTimeout(ctx, 2*time.Minute)
		img, client, cleanup, e := sourceImage(sourceCtx, r)
		defer cleanup()
		defer cancelSource()
		if e == nil {
			var digest v1.Hash
			digest, e = img.Digest()
			if e == nil && locked != "" && digest.String() != locked {
				e = fmt.Errorf("source manifest differs from pinned digest")
			}
			if e == nil {
				locked = digest.String() // Never resolve a mutable tag again after this point.
				var m *v1.Manifest
				m, e = img.Manifest()
				if e == nil && progress == nil {
					manifest = m
					for _, d := range m.Layers {
						if e = validBlob(d); e != nil {
							break
						}
					}
					if e == nil {
						progress = newPullProgress(locked, m.Layers)
						for i, d := range m.Layers {
							complete, part, _ := cache.paths(d)
							progress.layers[i].Downloaded = partSize(part)
							if st, err := os.Lstat(complete); err == nil && st.Mode().IsRegular() {
								progress.layers[i].Downloaded = st.Size()
							}
						}
						progress.emit("pull", "Resolved linux/arm64 manifest", true)
						layers = make([]v1.Layer, len(m.Layers))
					}
				}
			}
		}
		if e == nil {
			var cf *v1.ConfigFile
			cf, e = img.ConfigFile()
			if e == nil && (cf.OS != "linux" || cf.Architecture != "arm64") {
				e = fmt.Errorf("only linux/arm64 images are supported")
			}
			if e == nil && len(cf.RootFS.DiffIDs) != len(manifest.Layers) {
				e = fmt.Errorf("config diffID count differs from manifest layers")
			}
		}
		cancelSource() // Manifest and config are now cached in img; blob requests have their own contexts.
		if e == nil {
			if selected == nil {
				selected = img
			}
			for i, d := range manifest.Layers {
				if layers[i] != nil {
					continue
				}
				u := fmt.Sprintf("https://%s/v2/%s/blobs/%s", r.Context().Registry.RegistryStr(), r.Context().RepositoryStr(), d.Digest)
				var disk string
				disk, e = cache.fetch(ctx, client, u, d, func(n int64, state string, force bool) { progress.update(i, n, state, force) })
				if e != nil {
					break
				}
				layers[i], e = partial.CompressedToLayer(&diskLayer{path: disk, desc: d})
				if e != nil {
					break
				}
			}
		}
		if e == nil {
			progress.emit("download", "All compressed layers verified", true)
			return &diskImage{Image: selected, layers: layers, progress: progress}, nil
		}
		last = e
		if progress != nil {
			progress.emit("mirror-error", fmt.Sprintf("Source failed: %s: %v", r.Name(), e), true)
		} else {
			event("mirror-error", fmt.Sprintf("Source failed: %s: %v", r.Name(), e))
		}
	}
	err = fmt.Errorf("all image sources failed: %w", last)
	if progress != nil {
		return nil, &pullError{error: err, progress: progress}
	}
	return nil, err
}
func sourceImage(ctx context.Context, ref name.Reference) (v1.Image, *http.Client, func(), error) {
	base, err := registryHTTPTransport()
	if err != nil {
		return nil, nil, func() {}, err
	}
	auth, err := authn.DefaultKeychain.Resolve(ref.Context())
	if err != nil {
		return nil, nil, base.CloseIdleConnections, err
	}
	tr, err := transport.NewWithContext(ctx, ref.Context().Registry, auth, base, []string{ref.Context().Scope(transport.PullScope)})
	if err != nil {
		return nil, nil, base.CloseIdleConnections, err
	}
	img, err := remote.Image(ref, remote.WithContext(ctx), remote.WithTransport(tr), remote.WithAuth(auth), remote.WithPlatform(v1.Platform{OS: "linux", Architecture: "arm64"}))
	return img, &http.Client{Transport: tr}, base.CloseIdleConnections, err
}

type diskLayer struct {
	path string
	desc v1.Descriptor
}

func (l *diskLayer) Digest() (v1.Hash, error)            { return l.desc.Digest, nil }
func (l *diskLayer) Size() (int64, error)                { return l.desc.Size, nil }
func (l *diskLayer) MediaType() (types.MediaType, error) { return l.desc.MediaType, nil }
func (l *diskLayer) Compressed() (io.ReadCloser, error)  { return openCacheFile(l.path, 0) }

type diskImage struct {
	v1.Image
	layers   []v1.Layer
	progress *pullProgress
}

func (i *diskImage) Layers() ([]v1.Layer, error) { return i.layers, nil }
func (i *diskImage) LayerByDigest(h v1.Hash) (v1.Layer, error) {
	for _, l := range i.layers {
		d, e := l.Digest()
		if e != nil {
			return nil, e
		}
		if d == h {
			return l, nil
		}
	}
	return nil, fmt.Errorf("no local layer for digest %s", h)
}
func (i *diskImage) LayerByDiffID(h v1.Hash) (v1.Layer, error) {
	cf, err := i.ConfigFile()
	if err != nil {
		return nil, err
	}
	for n, d := range cf.RootFS.DiffIDs {
		if d == h && n < len(i.layers) {
			return i.layers[n], nil
		}
	}
	return nil, fmt.Errorf("no local layer for diffID %s", h)
}
func imageEvent(img v1.Image, stage, message string) {
	if d, ok := img.(*diskImage); ok {
		d.progress.emit(stage, message, true)
	} else {
		event(stage, message)
	}
}
