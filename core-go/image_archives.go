package main

import (
	"archive/tar"
	"bufio"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"

	"github.com/google/go-containerregistry/pkg/name"
	v1 "github.com/google/go-containerregistry/pkg/v1"
	"github.com/google/go-containerregistry/pkg/v1/empty"
	"github.com/google/go-containerregistry/pkg/v1/mutate"
	"github.com/google/go-containerregistry/pkg/v1/partial"
	"github.com/google/go-containerregistry/pkg/v1/tarball"
	"github.com/google/go-containerregistry/pkg/v1/types"
	"golang.org/x/sys/unix"
)

const maxArchiveMetadata = 10 << 20
const maxArchiveStream = maxObjectBytes + int64(maxObjectFiles)*2048 + 1<<20
const sourceImageLabel = "dev.prootdesk.snapshot.source.image"
const sourceDigestLabel = "dev.prootdesk.snapshot.source.digest"

type boundedReader struct {
	r         io.Reader
	remaining int64
}

func (b *boundedReader) Read(p []byte) (int, error) {
	if b.remaining <= 0 {
		var one [1]byte
		n, e := b.r.Read(one[:])
		if n > 0 {
			return 0, errors.New("archive stream limit exceeded")
		}
		return 0, e
	}
	if int64(len(p)) > b.remaining {
		p = p[:b.remaining]
	}
	n, e := b.r.Read(p)
	b.remaining -= int64(n)
	return n, e
}
func strictArchiveName(raw string) (string, error) {
	if strings.HasPrefix(raw, "/") {
		return "", errors.New("absolute archive path rejected")
	}
	name, err := archiveName(raw)
	if err != nil {
		return "", err
	}
	if len(strings.Split(name, "/")) > maxObjectDepth {
		return "", errors.New("archive path depth limit exceeded")
	}
	return name, nil
}
func regularArchivePath(root, raw string) (string, error) {
	name, err := strictArchiveName(raw)
	if err != nil {
		return "", err
	}
	if name == "" {
		return "", errors.New("archive metadata path cannot be root")
	}
	p := filepath.Join(root, filepath.FromSlash(name))
	st, err := os.Lstat(p)
	if err != nil {
		return "", err
	}
	if !st.Mode().IsRegular() {
		return "", errors.New("archive metadata/blob must be regular file")
	}
	return p, nil
}
func readArchiveJSON(root, name string, out any) ([]byte, error) {
	p, err := regularArchivePath(root, name)
	if err != nil {
		return nil, err
	}
	f, err := openCacheFile(p, unix.O_RDONLY)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	b, err := io.ReadAll(io.LimitReader(f, maxArchiveMetadata+1))
	if err != nil {
		return nil, err
	}
	if len(b) > maxArchiveMetadata {
		return nil, errors.New("archive metadata exceeds 10 MiB")
	}
	if err = json.Unmarshal(b, out); err != nil {
		return nil, err
	}
	return b, nil
}
func unpackImageArchive(file *os.File, root string) error {
	buffered := bufio.NewReader(file)
	var reader io.Reader = buffered
	magic, err := buffered.Peek(2)
	if err != nil && err != io.EOF {
		return err
	}
	if len(magic) == 2 && magic[0] == 0x1f && magic[1] == 0x8b {
		gz, e := gzip.NewReader(buffered)
		if e != nil {
			return e
		}
		defer gz.Close()
		reader = gz
	}
	limited := &boundedReader{r: reader, remaining: maxArchiveStream}
	tr := tar.NewReader(limited)
	seen := map[string]bool{}
	var payload int64
	count := 0
	for {
		h, e := tr.Next()
		if e == io.EOF {
			break
		}
		if e != nil {
			return e
		}
		count++
		if count > maxObjectFiles {
			return errors.New("outer archive entry limit exceeded")
		}
		name, e := strictArchiveName(h.Name)
		if e != nil {
			return e
		}
		if name == "" {
			if h.Typeflag == tar.TypeDir {
				continue
			}
			return errors.New("outer archive entry resolves to root")
		}
		if seen[name] {
			return fmt.Errorf("duplicate archive member %q", name)
		}
		seen[name] = true
		if h.Size < 0 || h.Size > maxObjectBytes-payload {
			return errors.New("outer archive byte limit exceeded")
		}
		payload += h.Size
		p := filepath.Join(root, filepath.FromSlash(name))
		if e = os.MkdirAll(filepath.Dir(p), 0700); e != nil {
			return e
		}
		switch h.Typeflag {
		case tar.TypeDir:
			if e = os.MkdirAll(p, 0700); e != nil {
				return e
			}
		case tar.TypeReg, tar.TypeRegA:
			f, e := openCacheFile(p, unix.O_CREAT|unix.O_EXCL|unix.O_WRONLY)
			if e != nil {
				return e
			}
			_, e = io.CopyN(f, tr, h.Size)
			ce := f.Close()
			if e != nil {
				return e
			}
			if ce != nil {
				return ce
			}
		default:
			return fmt.Errorf("outer image archive links/special entries rejected: %q", h.Name)
		}
	}
	// Consume gzip trailers too: a tar EOF alone doesn't verify the gzip CRC.
	_, err = io.Copy(io.Discard, limited)
	return err
}

type checkedArchiveLayer struct {
	*diskLayer
	diffID v1.Hash
}

func (l *checkedArchiveLayer) DiffID() (v1.Hash, error) { return l.diffID, nil }

type archiveCore struct {
	manifest, config []byte
	media            types.MediaType
	layers           map[v1.Hash]*checkedArchiveLayer
}

func (a *archiveCore) RawManifest() ([]byte, error)        { return a.manifest, nil }
func (a *archiveCore) RawConfigFile() ([]byte, error)      { return a.config, nil }
func (a *archiveCore) MediaType() (types.MediaType, error) { return a.media, nil }
func (a *archiveCore) LayerByDigest(h v1.Hash) (partial.CompressedLayer, error) {
	l, ok := a.layers[h]
	if !ok {
		return nil, fmt.Errorf("archive layer %s missing", h)
	}
	return l, nil
}

type archiveBudget struct {
	bytes   int64
	entries int
}

func validateArchiveLayer(l *diskLayer, want v1.Hash, budget *archiveBudget) (*checkedArchiveLayer, error) {
	if err := validBlob(v1.Descriptor{Digest: want}); err != nil {
		return nil, fmt.Errorf("invalid config diffID: %w", err)
	}
	layer, err := partial.CompressedToLayer(l)
	if err != nil {
		return nil, err
	}
	r, err := layer.Uncompressed()
	if err != nil {
		return nil, err
	}
	defer r.Close()
	hash := sha256.New()
	limited := &boundedReader{r: io.TeeReader(r, hash), remaining: maxArchiveStream}
	tr := tar.NewReader(limited)
	for {
		h, e := tr.Next()
		if e == io.EOF {
			break
		}
		if e != nil {
			return nil, e
		}
		budget.entries++
		if budget.entries > maxObjectFiles {
			return nil, errors.New("image layer entry limit exceeded")
		}
		if h.Size < 0 || h.Size > maxObjectBytes-budget.bytes {
			return nil, errors.New("image layer expansion limit exceeded")
		}
		budget.bytes += h.Size
		if _, e = strictArchiveName(h.Name); e != nil {
			return nil, e
		}
		switch h.Typeflag {
		case tar.TypeReg, tar.TypeRegA, tar.TypeDir, tar.TypeChar, tar.TypeBlock, tar.TypeFifo:
		case tar.TypeSymlink:
			if strings.ContainsRune(h.Linkname, 0) {
				return nil, errors.New("NUL in guest symlink")
			}
		case tar.TypeLink:
			if _, e = archiveName(h.Linkname); e != nil {
				return nil, e
			}
		default:
			return nil, fmt.Errorf("unsupported image tar type %d", h.Typeflag)
		}
	}
	if _, err = io.Copy(io.Discard, limited); err != nil {
		return nil, err
	}
	actual := v1.Hash{Algorithm: "sha256", Hex: hex.EncodeToString(hash.Sum(nil))}
	if actual != want {
		return nil, fmt.Errorf("archive layer diffID mismatch: expected %s, got %s", want, actual)
	}
	return &checkedArchiveLayer{diskLayer: l, diffID: actual}, nil
}
func descriptorForFile(p string, media types.MediaType) (v1.Descriptor, error) {
	f, err := openCacheFile(p, unix.O_RDONLY)
	if err != nil {
		return v1.Descriptor{}, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return v1.Descriptor{}, err
	}
	if st.Size() > maxObjectBytes {
		return v1.Descriptor{}, errors.New("archive blob exceeds 8 GiB")
	}
	digest, n, err := v1.SHA256(f)
	return v1.Descriptor{Digest: digest, Size: n, MediaType: media}, err
}
func archiveReferenceEqual(a, b string) bool {
	if a == b {
		return true
	}
	ra, e := name.ParseReference(a)
	if e != nil {
		return false
	}
	rb, e := name.ParseReference(b)
	return e == nil && ra.Name() == rb.Name()
}
func importedImageName(reference string, tags []string, cf *v1.ConfigFile, digest v1.Hash) string {
	if reference != "" {
		return reference
	}
	if label := cf.Config.Labels[sourceImageLabel]; label != "" {
		if _, err := name.ParseReference(label); err == nil {
			if len(tags) == 0 {
				return label
			}
			for _, tag := range tags {
				if archiveReferenceEqual(label, tag) {
					return label
				}
			}
		}
	}
	if len(tags) == 1 {
		return tags[0]
	}
	return "imported:" + digest.Hex[:12]
}
func loadDockerArchive(root, reference string) (v1.Image, string, error) {
	var manifests tarball.Manifest
	if _, err := readArchiveJSON(root, "manifest.json", &manifests); err != nil {
		return nil, "", err
	}
	if len(manifests) == 0 || len(manifests) > 1000 {
		return nil, "", errors.New("Docker-save image count must be 1..1000")
	}
	selected := -1
	for i, m := range manifests {
		for _, tag := range m.RepoTags {
			if _, err := name.NewTag(tag); err != nil {
				return nil, "", err
			}
		}
		match := reference == "" && len(manifests) == 1
		for _, tag := range m.RepoTags {
			if reference != "" && archiveReferenceEqual(tag, reference) {
				match = true
			}
		}
		if len(manifests) == 1 && len(m.RepoTags) == 0 && reference != "" {
			if _, err := name.ParseReference(reference); err != nil {
				return nil, "", err
			}
			match = true
		}
		if match {
			if selected != -1 {
				return nil, "", errors.New("Docker-save reference matches multiple images")
			}
			selected = i
		}
	}
	if selected == -1 {
		return nil, "", errors.New("Docker-save is ambiguous or requested reference is absent; select an existing RepoTag")
	}
	m := manifests[selected]
	var cf v1.ConfigFile
	rawConfig, err := readArchiveJSON(root, m.Config, &cf)
	if err != nil {
		return nil, "", err
	}
	if cf.OS != "linux" || cf.Architecture != "arm64" || cf.RootFS.Type != "layers" || len(cf.RootFS.DiffIDs) != len(m.Layers) || len(m.Layers) > 10000 {
		return nil, "", errors.New("Docker-save config must describe linux/arm64 with matching layer diffIDs")
	}
	configHash, configSize, err := v1.SHA256(bytes.NewReader(rawConfig))
	if err != nil {
		return nil, "", err
	}
	// Common Docker-save config names are content-addressed. Reject a mismatch
	// when the archive gives such a name rather than trusting it as metadata.
	base := path.Base(m.Config)
	expected := strings.TrimSuffix(base, ".json")
	if len(expected) == 64 {
		if expected != configHash.Hex {
			return nil, "", errors.New("Docker-save config filename digest mismatch")
		}
	}
	if strings.HasPrefix(expected, "sha256:") && expected != configHash.String() {
		return nil, "", errors.New("Docker-save config filename digest mismatch")
	}
	manifest := v1.Manifest{SchemaVersion: 2, MediaType: types.DockerManifestSchema2, Config: v1.Descriptor{Digest: configHash, Size: configSize, MediaType: types.DockerConfigJSON}}
	core := &archiveCore{config: rawConfig, media: manifest.MediaType, layers: map[v1.Hash]*checkedArchiveLayer{}}
	budget := new(archiveBudget)
	for i, raw := range m.Layers {
		p, e := regularArchivePath(root, raw)
		if e != nil {
			return nil, "", e
		}
		f, e := openCacheFile(p, unix.O_RDONLY)
		if e != nil {
			return nil, "", e
		}
		var magic [4]byte
		n, e := f.Read(magic[:])
		f.Close()
		if e != nil && e != io.EOF {
			return nil, "", e
		}
		media := types.DockerUncompressedLayer
		if n >= 2 && magic[0] == 0x1f && magic[1] == 0x8b {
			media = types.DockerLayer
		}
		if n == 4 && bytes.Equal(magic[:], []byte{0x28, 0xb5, 0x2f, 0xfd}) {
			media = types.OCILayerZStd
		}
		d, e := descriptorForFile(p, media)
		if e != nil {
			return nil, "", e
		}
		checked, e := validateArchiveLayer(&diskLayer{path: p, desc: d}, cf.RootFS.DiffIDs[i], budget)
		if e != nil {
			return nil, "", e
		}
		manifest.Layers = append(manifest.Layers, d)
		core.layers[d.Digest] = checked
	}
	core.manifest, err = json.Marshal(manifest)
	if err != nil {
		return nil, "", err
	}
	img, err := partial.CompressedToImage(core)
	if err != nil {
		return nil, "", err
	}
	digest, err := img.Digest()
	if err != nil {
		return nil, "", err
	}
	return img, importedImageName(reference, m.RepoTags, &cf, digest), nil
}
func verifiedOCIBlob(root string, d v1.Descriptor, metadata bool) (string, error) {
	if err := validBlob(d); err != nil {
		return "", err
	}
	if metadata && d.Size > maxArchiveMetadata {
		return "", errors.New("OCI metadata exceeds 10 MiB")
	}
	relative := path.Join("blobs", d.Digest.Algorithm, d.Digest.Hex)
	p := filepath.Join(root, filepath.FromSlash(relative))
	if d.Data != nil {
		h, n, err := v1.SHA256(bytes.NewReader(d.Data))
		if err != nil || h != d.Digest || n != d.Size {
			return "", errors.New("OCI inline descriptor digest/size mismatch")
		}
		if _, err = os.Lstat(p); os.IsNotExist(err) {
			if err = os.MkdirAll(filepath.Dir(p), 0700); err != nil {
				return "", err
			}
			if err = os.WriteFile(p, d.Data, 0600); err != nil {
				return "", err
			}
		}
	}
	if _, err := regularArchivePath(root, relative); err != nil {
		return "", err
	}
	if err := verifyBlob(p, d); err != nil {
		return "", err
	}
	return p, nil
}
func loadOCIArchive(root, reference string) (v1.Image, string, error) {
	var layoutVersion struct {
		Version string `json:"imageLayoutVersion"`
	}
	if _, err := readArchiveJSON(root, "oci-layout", &layoutVersion); err != nil {
		return nil, "", err
	}
	if layoutVersion.Version != "1.0.0" {
		return nil, "", errors.New("unsupported OCI layout version")
	}
	var index v1.IndexManifest
	if _, err := readArchiveJSON(root, "index.json", &index); err != nil {
		return nil, "", err
	}
	if index.SchemaVersion != 2 || len(index.Manifests) == 0 || len(index.Manifests) > 1000 {
		return nil, "", errors.New("invalid OCI image index")
	}
	var roots []v1.Descriptor
	for _, d := range index.Manifests {
		ref := d.Annotations["org.opencontainers.image.ref.name"]
		if (reference == "" && len(index.Manifests) == 1) || (reference != "" && (d.Digest.String() == reference || (ref != "" && archiveReferenceEqual(ref, reference)))) {
			roots = append(roots, d)
		}
	}
	if len(roots) == 0 {
		return nil, "", errors.New("OCI index is ambiguous or requested reference is absent")
	}
	type candidate struct {
		img       v1.Image
		reference string
	}
	var selected []candidate
	stack := map[v1.Hash]bool{}
	visited := map[v1.Hash]v1.Descriptor{}
	var descend func(v1.Descriptor, string, int) error
	descend = func(d v1.Descriptor, ref string, depth int) error {
		if depth > 16 || stack[d.Digest] {
			return errors.New("OCI index cycle/depth limit")
		}
		if previous, ok := visited[d.Digest]; ok {
			if previous.Size != d.Size || previous.MediaType != d.MediaType {
				return errors.New("conflicting repeated OCI descriptor")
			}
			if d.Data != nil {
				hash, size, err := v1.SHA256(bytes.NewReader(d.Data))
				if err != nil || hash != d.Digest || size != d.Size {
					return errors.New("repeated OCI inline data mismatch")
				}
			}
			return nil
		}
		if len(visited) >= 10000 {
			return errors.New("OCI descriptor graph exceeds 10000 nodes")
		}
		visited[d.Digest] = d
		stack[d.Digest] = true
		defer delete(stack, d.Digest)
		p, err := verifiedOCIBlob(root, d, true)
		if err != nil {
			return err
		}
		raw, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		if d.MediaType == types.OCIImageIndex || d.MediaType == types.DockerManifestList {
			var nested v1.IndexManifest
			if err = json.Unmarshal(raw, &nested); err != nil {
				return err
			}
			if nested.SchemaVersion != 2 || len(nested.Manifests) > 1000 {
				return errors.New("invalid nested OCI index")
			}
			for _, child := range nested.Manifests {
				if err = descend(child, ref, depth+1); err != nil {
					return err
				}
			}
			return nil
		}
		if d.MediaType != types.OCIManifestSchema1 && d.MediaType != types.DockerManifestSchema2 {
			return fmt.Errorf("unsupported OCI descriptor media type %s", d.MediaType)
		}
		var manifest v1.Manifest
		if err = json.Unmarshal(raw, &manifest); err != nil {
			return err
		}
		if manifest.SchemaVersion != 2 {
			return errors.New("invalid OCI image manifest")
		}
		if manifest.Config.MediaType != types.OCIConfigJSON && manifest.Config.MediaType != types.DockerConfigJSON {
			return errors.New("OCI artifact config is not an image config")
		}
		configPath, err := verifiedOCIBlob(root, manifest.Config, true)
		if err != nil {
			return err
		}
		rawConfig, err := os.ReadFile(configPath)
		if err != nil {
			return err
		}
		var cf v1.ConfigFile
		if err = json.Unmarshal(rawConfig, &cf); err != nil {
			return err
		}
		if cf.OS != "linux" || cf.Architecture != "arm64" {
			return nil
		}
		if cf.RootFS.Type != "layers" || len(cf.RootFS.DiffIDs) != len(manifest.Layers) || len(manifest.Layers) > 10000 {
			return errors.New("OCI config layer diffID count mismatch")
		}
		core := &archiveCore{manifest: raw, config: rawConfig, media: d.MediaType, layers: map[v1.Hash]*checkedArchiveLayer{}}
		budget := new(archiveBudget)
		for i, ld := range manifest.Layers {
			if ld.MediaType != types.OCILayer && ld.MediaType != types.OCIUncompressedLayer && ld.MediaType != types.OCILayerZStd && ld.MediaType != types.DockerLayer && ld.MediaType != types.DockerUncompressedLayer {
				return fmt.Errorf("unsupported OCI layer type %s", ld.MediaType)
			}
			lp, e := verifiedOCIBlob(root, ld, false)
			if e != nil {
				return e
			}
			checked, e := validateArchiveLayer(&diskLayer{path: lp, desc: ld}, cf.RootFS.DiffIDs[i], budget)
			if e != nil {
				return e
			}
			core.layers[ld.Digest] = checked
		}
		img, err := partial.CompressedToImage(core)
		if err != nil {
			return err
		}
		label := ref
		if label == "" {
			label = cf.Config.Labels[sourceImageLabel]
		}
		if label == "" {
			label = "imported:" + d.Digest.Hex[:12]
		}
		selected = append(selected, candidate{img, label})
		if len(selected) > 1000 {
			return errors.New("too many OCI image candidates")
		}
		return nil
	}
	for _, rootDesc := range roots {
		ref := rootDesc.Annotations["org.opencontainers.image.ref.name"]
		if err := descend(rootDesc, ref, 0); err != nil {
			return nil, "", err
		}
	}
	if len(selected) != 1 {
		return nil, "", fmt.Errorf("OCI selection must contain exactly one linux/arm64 image, got %d", len(selected))
	}
	if reference != "" {
		selected[0].reference = reference
	}
	return selected[0].img, selected[0].reference, nil
}

func imageImport(archive, dest, reference string) error {
	parent, leaf, err := sourceParent(archive)
	if err != nil {
		return err
	}
	defer parent.Close()
	var st unix.Stat_t
	if err = unix.Fstatat(int(parent.Fd()), leaf, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
		return err
	}
	entry := sourceEntry{parent: int(parent.Fd()), name: leaf, stat: st}
	file, err := entry.openRegular()
	if err != nil {
		return err
	}
	defer file.Close()
	if st.Size > maxArchiveStream {
		return errors.New("image archive exceeds size limit")
	}
	return atomicPath(dest, func(stage string) error {
		if err := os.Mkdir(stage, 0700); err != nil {
			return err
		}
		event("import", "Inspecting local image archive; no registry access")
		input := filepath.Join(stage, ".archive-input")
		if err := os.Mkdir(input, 0700); err != nil {
			return err
		}
		if err := unpackImageArchive(file, input); err != nil {
			return err
		}
		var after unix.Stat_t
		if err := unix.Fstat(int(file.Fd()), &after); err != nil {
			return err
		}
		if after.Size != st.Size || after.Mtim != st.Mtim {
			return errors.New("source archive changed during import")
		}
		var img v1.Image
		var ref string
		var err error
		if _, e := os.Lstat(filepath.Join(input, "manifest.json")); e == nil {
			// Modern docker-save archives can also contain an auxiliary OCI layout.
			// The Docker compatibility manifest is authoritative; never mix its config
			// and layers with the auxiliary index.
			img, ref, err = loadDockerArchive(input, reference)
		} else if _, e = os.Lstat(filepath.Join(input, "oci-layout")); e == nil {
			img, ref, err = loadOCIArchive(input, reference)
		} else {
			return errors.New("archive is neither Docker-save nor OCI image layout")
		}
		if err != nil {
			return err
		}
		cf, err := img.ConfigFile()
		if err != nil {
			return err
		}
		digest, err := img.Digest()
		if err != nil {
			return err
		}
		event("extract", "Flattening validated archive layers with safe guest-root extraction")
		root := filepath.Join(stage, "rootfs")
		if err = extractImageWithMetadata(img, root); err != nil {
			return err
		}
		if err = verify(root); err != nil {
			return err
		}
		cfg, err := metadataConfig(ref, digest.String(), cf.Config, root)
		if err != nil {
			return err
		}
		cfg.ImportedArchive = true
		encoded, err := json.MarshalIndent(cfg, "", "  ")
		if err != nil {
			return err
		}
		if err = os.WriteFile(filepath.Join(stage, "config.json"), encoded, 0600); err != nil {
			return err
		}
		if err = os.RemoveAll(input); err != nil {
			return err
		}
		event("import", "Imported image digest "+digest.String()+" (Docker-save identity is reconstructed, not an original registry digest)")
		return nil
	})
}

// Preserve file timestamps/modes around the existing extraction implementation,
// rather than changing pull/clone/volume-init semantics. The pipe is streaming.
func extractImageWithMetadata(img v1.Image, root string) error {
	flat := mutate.Extract(img)
	defer flat.Close()
	pr, pw := io.Pipe()
	done := make(chan error, 1)
	var headers []*tar.Header
	go func() {
		tr := tar.NewReader(flat)
		tw := tar.NewWriter(pw)
		var err error
		for {
			var h *tar.Header
			h, err = tr.Next()
			if err == io.EOF {
				err = nil
				break
			}
			if err != nil {
				break
			}
			copyHeader := *h
			headers = append(headers, &copyHeader)
			if len(headers) > maxObjectFiles {
				err = errors.New("flattened archive entry limit")
				break
			}
			if err = tw.WriteHeader(h); err != nil {
				break
			}
			if h.Size > 0 {
				if _, err = io.CopyN(tw, tr, h.Size); err != nil {
					break
				}
			}
		}
		if err == nil {
			err = tw.Close()
		}
		pw.CloseWithError(err)
		done <- err
	}()
	err := extract(pr, root, maxObjectBytes, maxObjectFiles)
	pr.CloseWithError(err)
	flat.Close()
	pipeErr := <-done
	if err != nil {
		return err
	}
	if pipeErr != nil {
		return pipeErr
	}
	return preserveArchiveMetadata(root, headers)
}
func preserveArchiveMetadata(root string, headers []*tar.Header) error {
	type pendingLink struct{ target, source string }
	var dirs []*tar.Header
	var links []pendingLink
	apply := func(p string, h *tar.Header, symlink bool) error {
		st, err := os.Lstat(p)
		if err != nil {
			return err
		}
		if symlink {
			if st.Mode()&os.ModeSymlink == 0 {
				return errors.New("guest symlink type changed during extraction")
			}
		} else {
			if err = unix.Chmod(p, uint32(h.Mode)&07777); err != nil {
				return err
			}
		}
		mtime := h.ModTime
		atime := h.AccessTime
		if atime.IsZero() {
			atime = mtime
		}
		return unix.UtimesNanoAt(unix.AT_FDCWD, p, []unix.Timespec{{Sec: atime.Unix(), Nsec: int64(atime.Nanosecond())}, {Sec: mtime.Unix(), Nsec: int64(mtime.Nanosecond())}}, unix.AT_SYMLINK_NOFOLLOW)
	}
	for _, h := range headers {
		name, err := archiveName(h.Name)
		if err != nil {
			return err
		}
		p, err := guestPath(root, name, false)
		if err != nil {
			return err
		}
		switch h.Typeflag {
		case tar.TypeDir:
			dirs = append(dirs, h)
		case tar.TypeReg, tar.TypeRegA:
			if err = apply(p, h, false); err != nil {
				return err
			}
		case tar.TypeSymlink:
			if err = apply(p, h, true); err != nil {
				return err
			}
		case tar.TypeLink:
			s, err := archiveName(h.Linkname)
			if err != nil {
				return err
			}
			source, err := guestPath(root, s, true)
			if err != nil {
				return err
			}
			links = append(links, pendingLink{p, source})
		}
	}
	// Existing safe extract materializes hardlinks. Preserve the resolved source
	// attributes in dependency order without introducing host hardlinks.
	for len(links) > 0 {
		pending := map[string]bool{}
		for _, l := range links {
			pending[l.target] = true
		}
		var remaining []pendingLink
		progress := false
		for _, l := range links {
			if pending[l.source] {
				remaining = append(remaining, l)
				continue
			}
			var st unix.Stat_t
			if err := unix.Lstat(l.source, &st); err != nil {
				return err
			}
			if st.Mode&unix.S_IFMT != unix.S_IFREG {
				return errors.New("hardlink metadata source is not regular")
			}
			if err := applyEntryMetadata(l.target, st, false); err != nil {
				return err
			}
			progress = true
		}
		if !progress {
			return errors.New("hardlink metadata dependency cycle")
		}
		links = remaining
	}
	for i := len(dirs) - 1; i >= 0; i-- {
		h := dirs[i]
		name, err := archiveName(h.Name)
		if err != nil {
			return err
		}
		p, err := guestPath(root, name, false)
		if err != nil {
			return err
		}
		st, err := os.Lstat(p)
		if err != nil {
			return err
		}
		if !st.IsDir() {
			return errors.New("guest directory type changed")
		}
		if err = apply(p, h, false); err != nil {
			return err
		}
	}
	return nil
}

func writeRootfsTar(root string, w io.Writer) error {
	tw := tar.NewWriter(w)
	type inode struct{ dev, ino uint64 }
	seen := map[inode]string{}
	err := walkNoFollow(root, defaultTransferLimits, func(e sourceEntry) error {
		name := filepath.ToSlash(e.rel)
		h := &tar.Header{Name: name, Mode: int64(e.stat.Mode & 07777), Uid: int(e.stat.Uid), Gid: int(e.stat.Gid), ModTime: time.Unix(e.stat.Mtim.Sec, e.stat.Mtim.Nsec), AccessTime: time.Unix(e.stat.Atim.Sec, e.stat.Atim.Nsec), Format: tar.FormatPAX}
		switch e.stat.Mode & unix.S_IFMT {
		case unix.S_IFDIR:
			h.Typeflag = tar.TypeDir
		case unix.S_IFLNK:
			link, err := e.readlink()
			if err != nil {
				return err
			}
			h.Typeflag = tar.TypeSymlink
			h.Linkname = link
		case unix.S_IFREG:
			key := inode{uint64(e.stat.Dev), uint64(e.stat.Ino)}
			if first, ok := seen[key]; ok {
				h.Typeflag = tar.TypeLink
				h.Linkname = first
			} else {
				h.Typeflag = tar.TypeReg
				h.Size = e.stat.Size
				seen[key] = name
			}
		}
		if err := tw.WriteHeader(h); err != nil {
			return err
		}
		if h.Typeflag == tar.TypeReg {
			return copyEntryBytes(e, tw)
		}
		return nil
	})
	if err != nil {
		tw.Close()
		return err
	}
	return tw.Close()
}
func snapshotImage(root string, cfg Config, work, format string) (v1.Image, error) {
	p := filepath.Join(work, "snapshot-layer.tar.gz")
	f, err := os.OpenFile(p, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return nil, err
	}
	compressedHash := sha256.New()
	diffHash := sha256.New()
	gz, err := gzip.NewWriterLevel(io.MultiWriter(f, compressedHash), gzip.BestSpeed)
	if err != nil {
		f.Close()
		return nil, err
	}
	err = writeRootfsTar(root, io.MultiWriter(gz, diffHash))
	if err == nil {
		err = gz.Close()
	} else {
		gz.Close()
	}
	if err == nil {
		err = f.Sync()
	}
	ce := f.Close()
	if err != nil {
		return nil, err
	}
	if ce != nil {
		return nil, ce
	}
	st, err := os.Stat(p)
	if err != nil {
		return nil, err
	}
	media := types.DockerLayer
	if format == "oci" {
		media = types.OCILayer
	}
	d := v1.Descriptor{Digest: v1.Hash{Algorithm: "sha256", Hex: hex.EncodeToString(compressedHash.Sum(nil))}, Size: st.Size(), MediaType: media}
	if err = validBlob(d); err != nil {
		return nil, err
	}
	layer, err := partial.CompressedToLayer(&checkedArchiveLayer{diskLayer: &diskLayer{path: p, desc: d}, diffID: v1.Hash{Algorithm: "sha256", Hex: hex.EncodeToString(diffHash.Sum(nil))}})
	if err != nil {
		return nil, err
	}
	img, err := mutate.AppendLayers(empty.Image, layer)
	if err != nil {
		return nil, err
	}
	cf, err := img.ConfigFile()
	if err != nil {
		return nil, err
	}
	cf.OS = "linux"
	cf.Architecture = "arm64"
	cf.Config = v1.Config{Env: cfg.Env, Entrypoint: cfg.Entrypoint, Cmd: cfg.Cmd, WorkingDir: cfg.WorkingDir, ExposedPorts: map[string]struct{}{}, Volumes: map[string]struct{}{}, Labels: map[string]string{sourceImageLabel: cfg.Image, sourceDigestLabel: cfg.Digest, "dev.prootdesk.snapshot.kind": "flat-rootfs"}}
	for _, port := range cfg.ExposedPorts {
		cf.Config.ExposedPorts[port] = struct{}{}
	}
	for _, volume := range cfg.Volumes {
		cf.Config.Volumes[volume] = struct{}{}
	}
	img, err = mutate.ConfigFile(img, cf)
	if err != nil {
		return nil, err
	}
	if format == "oci" {
		img = mutate.MediaType(img, types.OCIManifestSchema1)
		img = mutate.ConfigMediaType(img, types.OCIConfigJSON)
	}
	return img, nil
}
func writeTarBytes(tw *tar.Writer, name string, b []byte) error {
	if err := tw.WriteHeader(&tar.Header{Name: name, Mode: 0600, Typeflag: tar.TypeReg, Size: int64(len(b))}); err != nil {
		return err
	}
	_, err := tw.Write(b)
	return err
}
func writeOCIArchive(img v1.Image, reference string, w io.Writer) error {
	digest, err := img.Digest()
	if err != nil {
		return err
	}
	manifest, err := img.RawManifest()
	if err != nil {
		return err
	}
	config, err := img.RawConfigFile()
	if err != nil {
		return err
	}
	configHash, err := img.ConfigName()
	if err != nil {
		return err
	}
	index := v1.IndexManifest{SchemaVersion: 2, MediaType: types.OCIImageIndex, Manifests: []v1.Descriptor{{Digest: digest, Size: int64(len(manifest)), MediaType: types.OCIManifestSchema1, Platform: &v1.Platform{OS: "linux", Architecture: "arm64"}, Annotations: map[string]string{"org.opencontainers.image.ref.name": reference}}}}
	indexBytes, err := json.Marshal(index)
	if err != nil {
		return err
	}
	tw := tar.NewWriter(w)
	defer tw.Close()
	if err = writeTarBytes(tw, "oci-layout", []byte(`{"imageLayoutVersion":"1.0.0"}`)); err != nil {
		return err
	}
	if err = writeTarBytes(tw, "index.json", indexBytes); err != nil {
		return err
	}
	if err = writeTarBytes(tw, path.Join("blobs", "sha256", digest.Hex), manifest); err != nil {
		return err
	}
	if err = writeTarBytes(tw, path.Join("blobs", "sha256", configHash.Hex), config); err != nil {
		return err
	}
	layers, err := img.Layers()
	if err != nil {
		return err
	}
	for _, layer := range layers {
		d, e := layer.Digest()
		if e != nil {
			return e
		}
		size, e := layer.Size()
		if e != nil {
			return e
		}
		r, e := layer.Compressed()
		if e != nil {
			return e
		}
		e = tw.WriteHeader(&tar.Header{Name: path.Join("blobs", "sha256", d.Hex), Mode: 0600, Typeflag: tar.TypeReg, Size: size})
		if e == nil {
			_, e = io.CopyN(tw, r, size)
		}
		ce := r.Close()
		if e != nil {
			return e
		}
		if ce != nil {
			return ce
		}
	}
	return tw.Close()
}
func readImageConfigAt(dir *os.File) ([]byte, error) {
	var st unix.Stat_t
	if err := unix.Fstatat(int(dir.Fd()), "config.json", &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
		return nil, err
	}
	file, err := (sourceEntry{parent: int(dir.Fd()), name: "config.json", stat: st}).openRegular()
	if err != nil {
		return nil, err
	}
	defer file.Close()
	b, err := io.ReadAll(io.LimitReader(file, maxArchiveMetadata+1))
	if err != nil {
		return nil, err
	}
	if len(b) > maxArchiveMetadata {
		return nil, errors.New("image config exceeds 10 MiB")
	}
	return b, nil
}

func imageExport(object, dest, format string) error {
	if format == "" {
		format = "docker"
	}
	if format != "docker" && format != "oci" {
		return errors.New("image-export format must be docker or oci")
	}
	object, err := filepath.Abs(object)
	if err != nil {
		return err
	}
	destAbs, err := filepath.Abs(dest)
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(object, destAbs)
	if err != nil {
		return err
	}
	if rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(os.PathSeparator))) {
		return errors.New("archive destination cannot be inside source image object")
	}
	dir, err := openDirNoFollow(object, false)
	if err != nil {
		return err
	}
	defer dir.Close()
	encoded, err := readImageConfigAt(dir)
	if err != nil {
		return err
	}
	var cfg Config
	if err = json.Unmarshal(encoded, &cfg); err != nil {
		return err
	}
	if cfg.Image == "" {
		return errors.New("image config has no image reference")
	}
	if cfg.Platform != "" && cfg.Platform != "linux/arm64" {
		return errors.New("only linux/arm64 image objects can export")
	}
	root := filepath.Join(object, "rootfs")
	if err = verify(root); err != nil {
		return err
	}
	return atomicPath(destAbs, func(payload string) error {
		// Android apps cannot rely on a writable system /tmp. Keep layer scratch
		// space inside the destination's private staging, independent of TMPDIR.
		work, err := os.MkdirTemp(filepath.Dir(payload), ".image-export-")
		if err != nil {
			return fmt.Errorf("create private export work directory: %w", err)
		}
		defer os.RemoveAll(work)
		event("export", "Creating a new single-layer flat-rootfs snapshot; original registry layers/digest are not reconstructed")
		img, err := snapshotImage(root, cfg, work, format)
		if err != nil {
			return err
		}
		digest, err := img.Digest()
		if err != nil {
			return err
		}
		out, err := os.OpenFile(payload, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		var writer io.Writer = out
		var gz *gzip.Writer
		lowerDest := strings.ToLower(destAbs)
		if strings.HasSuffix(lowerDest, ".gz") || strings.HasSuffix(lowerDest, ".tgz") {
			gz = gzip.NewWriter(out)
			writer = gz
		}
		if format == "docker" {
			ref, e := name.ParseReference(cfg.Image)
			if e != nil {
				out.Close()
				return e
			}
			err = tarball.Write(ref, img, writer)
		} else {
			err = writeOCIArchive(img, cfg.Image, writer)
		}
		if gz != nil {
			e := gz.Close()
			if err == nil {
				err = e
			}
		}
		if err == nil {
			err = out.Sync()
		}
		ce := out.Close()
		if err != nil {
			return err
		}
		if ce != nil {
			return ce
		}
		event("export", "New flat snapshot digest "+digest.String()+"; source registry identity remains "+cfg.Digest)
		return nil
	})
}
