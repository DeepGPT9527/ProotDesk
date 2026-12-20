package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"

	"github.com/google/go-containerregistry/pkg/name"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"golang.org/x/sys/unix"
)

// Upgrade old image metadata without a pull/extract and without touching rootfs.
// The saved platform digest, not a tag or PROOTDESK_PIN_DIGEST, is authoritative.
func metadataRefresh(imageDir string, options ...string) error {
	var confirmedDigest string
	if len(options) != 0 {
		if len(options) != 2 || options[0] != "--confirm-archive" || options[1] == "" {
			return errors.New("metadata-refresh <imageDir> [--confirm-archive <digest>]")
		}
		confirmedDigest = options[1]
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Minute)
	defer cancel()
	return refreshMetadata(ctx, imageDir, confirmedDigest, os.Rename)
}
func refreshMetadata(ctx context.Context, imageDir, confirmedDigest string, commit func(string, string) error) error {
	imageDir, err := filepath.Abs(imageDir)
	if err != nil {
		return err
	}
	st, err := os.Lstat(imageDir)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return errors.New("image directory must be a real directory")
	}
	lock, err := lockBlob(ctx, filepath.Join(imageDir, ".metadata-refresh.lock"))
	if err != nil {
		return err
	}
	defer lock.Close()
	defer unix.Flock(int(lock.Fd()), unix.LOCK_UN)
	configPath := filepath.Join(imageDir, "config.json")
	original, err := readImageConfig(configPath)
	if err != nil {
		return err
	}
	var cfg Config
	if err = json.Unmarshal(original, &cfg); err != nil {
		return err
	}
	var fields map[string]json.RawMessage
	if err = json.Unmarshal(original, &fields); err != nil {
		return err
	}
	if cfg.Image == "" {
		return errors.New("saved image reference is missing")
	}
	hash, err := v1.NewHash(cfg.Digest)
	if err != nil {
		return fmt.Errorf("saved platform digest is missing or invalid: %w", err)
	}
	if err = validBlob(v1.Descriptor{Digest: hash}); err != nil {
		return fmt.Errorf("invalid saved platform digest: %w", err)
	}
	if cfg.Platform != "" && cfg.Platform != "linux/arm64" {
		return errors.New("only saved linux/arm64 images can refresh metadata")
	}
	// Legacy pulls and imports shared the same format. Only a positive source
	// confirmation for this exact image may switch it to persistent offline mode.
	if confirmedDigest != "" {
		if _, marked := fields["importedArchive"]; marked || cfg.Platform != "linux/arm64" || cfg.Digest != confirmedDigest {
			return errors.New("archive confirmation requires an unmarked ARM64 image with the exact saved digest")
		}
		cfg.ImportedArchive = true
		fields["importedArchive"] = json.RawMessage("true")
	}
	root := filepath.Join(imageDir, "rootfs")
	if err = verify(root); err != nil {
		return err
	}
	var size int64
	if cfg.ImportedArchive {
		// A reconstructed manifest is not guaranteed to exist in the source registry.
		size, err = treeBytes(root)
		if err != nil {
			return err
		}
		event("metadata", "Recomputing local archive size; retaining imported settings")
	} else {
		candidates, err := configuredCandidates(cfg.Image)
		if err != nil {
			return err
		}
		event("metadata", "Refreshing manifest/config pinned to "+cfg.Digest+"; no layer download")
		cf, err := pinnedMetadata(ctx, candidates, cfg.Digest)
		if err != nil {
			return err
		}
		metadata, err := metadataConfig(cfg.Image, cfg.Digest, cf.Config, root)
		if err != nil {
			return err
		}
		// Preserve existing values (including explicit empty arrays), user overrides
		// and unknown future JSON fields. Only absent/null basic fields are filled.
		values := map[string]any{
			"exposedPorts": metadata.ExposedPorts, "volumes": metadata.Volumes,
			"platform": "linux/arm64", "env": cf.Config.Env, "entrypoint": cf.Config.Entrypoint,
			"cmd": cf.Config.Cmd, "workingDir": cf.Config.WorkingDir,
		}
		for key, value := range values {
			raw, ok := fields[key]
			if !ok || bytes.Equal(bytes.TrimSpace(raw), []byte("null")) {
				encoded, e := json.Marshal(value)
				if e != nil {
					return e
				}
				fields[key] = encoded
			}
		}
		size = metadata.RootfsBytes
	}
	// Rootfs size comes from the existing disk tree, never from downloaded layers.
	fields["rootfsBytes"], err = json.Marshal(size)
	if err != nil {
		return err
	}
	updated, err := json.MarshalIndent(fields, "", "  ")
	if err != nil {
		return err
	}
	if err = ctx.Err(); err != nil {
		return err
	}
	if err = writeConfigAtomic(configPath, original, updated, commit); err != nil {
		return err
	}
	event("metadata", "Image metadata refreshed atomically; rootfs unchanged")
	return nil
}
func readImageConfig(path string) ([]byte, error) {
	f, err := openCacheFile(path, unix.O_RDONLY)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	const limit = 10 << 20
	b, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return nil, err
	}
	if len(b) > limit {
		return nil, errors.New("image config exceeds 10 MiB")
	}
	return b, nil
}
func pinnedMetadata(ctx context.Context, candidates []string, digest string) (*v1.ConfigFile, error) {
	var last error
	for _, candidate := range candidates {
		r, err := name.ParseReference(candidate)
		if err != nil {
			return nil, err
		}
		r = r.Context().Digest(digest)
		event("mirror", "Trying metadata "+r.Name())
		cf, err := sourceMetadata(ctx, r, digest)
		if err == nil {
			return cf, nil
		}
		last = err
		event("mirror-error", fmt.Sprintf("Metadata source failed: %s: %v", r.Name(), err))
	}
	return nil, fmt.Errorf("all pinned metadata sources failed: %w", last)
}
func sourceMetadata(parent context.Context, r name.Reference, digest string) (*v1.ConfigFile, error) {
	ctx, cancel := context.WithTimeout(parent, 2*time.Minute)
	defer cancel()
	img, _, cleanup, err := sourceImage(ctx, r)
	defer cleanup()
	if err != nil {
		return nil, err
	}
	actual, err := img.Digest()
	if err != nil {
		return nil, err
	}
	if actual.String() != digest {
		return nil, errors.New("metadata source returned a different platform manifest")
	}
	cf, err := img.ConfigFile()
	if err != nil {
		return nil, err
	}
	if cf.OS != "linux" || cf.Architecture != "arm64" {
		return nil, errors.New("metadata is not linux/arm64")
	}
	return cf, nil
}

// All failures before rename leave the old bytes intact. Test callers can inject
// a failed rename to verify the publication boundary without platform permission
// assumptions. A post-commit directory fsync problem is reported as a durability
// warning, not a failed/rolled-back transaction: publication has already happened.
func writeConfigAtomic(path string, original, updated []byte, commit func(string, string) error) error {
	parent := filepath.Dir(path)
	dir, err := os.Open(parent)
	if err != nil {
		return err
	}
	defer dir.Close()
	f, err := os.CreateTemp(parent, ".config-refresh-*")
	if err != nil {
		return err
	}
	temp := f.Name()
	defer os.Remove(temp)
	defer f.Close()
	if _, err = f.Write(updated); err != nil {
		return err
	}
	if err = f.Sync(); err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	// Refuse concurrent changes from clients which do not take our refresh lock.
	current, err := readImageConfig(path)
	if err != nil {
		return err
	}
	if !bytes.Equal(current, original) {
		return errors.New("image config changed during metadata refresh")
	}
	if err = commit(temp, path); err != nil {
		return err
	}
	if err = dir.Sync(); err != nil {
		event("metadata-warning", "Config published, but directory durability sync failed: "+err.Error())
	}
	return nil
}
