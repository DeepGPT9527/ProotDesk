# Image archives and safe path operations · 0.0.3

## Commands

```sh
core image-import <archive> <newObject> [reference]
core image-export <imageObject> <newArchive> [docker|oci]
core copy-path <sourceFileOrDirectory> <newDestination>
core mount-init <objectDir> <guestAbsolutePath> <newHostPath> <file|directory>
```

Existing `pull`, `clone`, `metadata-refresh`, `volume-init`, `verify` and Config fields
remain compatible. These local commands do not access registries or change a
running container. stdout remains JSONL with `stage` / `message`; `complete` follows
successful publication. Errors return a nonzero exit code.

Every destination must be new, including when the existing entry is a symlink.
Objects/files are staged in the destination filesystem, then committed with
`renameat2(RENAME_NOREPLACE)`. Source image objects/config/rootfs are not rewritten.
Destination ancestor symlinks are rejected. A directory fsync failure after commit
is a durability warning, not a false claim that publication was rolled back.

## Refreshing a legacy archive

Use **Images → Confirm source** only after confirming that the saved reference
and digest belong to an imported Docker or OCI archive. New imports record
`importedArchive=true` and new pulls record `false`. Older records without
the field may be ambiguous. A failed registry request cannot establish origin.

For a verified unmarked ARM64 archive, `core metadata-refresh <imageDir> --confirm-archive <digest>`
checks the complete saved digest and atomically updates the existing config
with the origin and recomputed size. Future refreshes stay offline.
The app also checks local download and pull history before allowing confirmation.
See [MCP](MCP.md) for the optional argument.

## Import

Supports Docker-save tar and OCI image-layout tar. Gzip is detected from content,
not the filename. Outer gzip is fully consumed to verify its CRC/trailer.

### Selection is explicit

- Docker-save: one manifest descriptor is accepted by default. Multiple images
  require a reference which matches exactly one existing RepoTag (canonical Docker
  name equivalence is accepted). An absent reference or a match to two images is
  rejected, not treated as “choose the first”. A single untagged image can be given
  an explicit reference. Multiple aliases for one descriptor do not mean multiple
  root filesystems; no arbitrary first alias is invented as registry identity.
- OCI: one root descriptor is accepted by default. Multiple root descriptors need
  an unambiguous ref-name annotation or root manifest digest selection. Nested
  multi-platform indexes select exactly one **actual linux/arm64 config**; zero or
  multiple matching images are rejected. Repeated identical descriptors are
  deduplicated; conflicting repeated descriptors and index cycles/depth overflow
  are rejected. OCI artifacts are not silently interpreted as image configs.
- Modern Docker-save can also carry an auxiliary OCI layout. If `manifest.json`
  exists, the Docker compatibility manifest is authoritative; its config/layers
  are never mixed with the auxiliary index.
- Missing config/platform metadata is not guessed. Only linux/arm64, image config
  with RootFS type `layers`, and matching layer/DiffID counts are accepted.

### Integrity and guest-root safety

The outer tar is unpacked into private staging. Only regular files/directories are
accepted: no outer symlinks, hardlinks, devices or FIFOs. Absolute paths, any `..`
component, duplicate canonical names and overly deep paths are rejected. Common
content-addressed Docker config filenames are checked against config bytes.

OCI manifest/config/layer descriptors are checked against full SHA256 and size.
Inline descriptor Data is supported only after size/SHA256 verification. External
URLs never cause network requests; missing blobs cause failure.

Every layer is parsed and expansion-limited **before** mutate.Extract can clean
its names. Compressed bytes and config DiffIDs are not trusted by filename alone;
actual decompressed bytes must match the saved SHA256 DiffID. This avoids accepting
an invalid `a/../../escape` which a flattening library might normalize away.

Validated disk layers go through the same `mutate.Extract` flatten/whiteout logic
and existing safe guest-root `extract`. Guest symlinks remain link text; absolute
links are guest-root paths, never permission to walk/read/write the host target.
The flattening library treats symlinks as non-directory shadows, so child entries
under such a path may be ignored, consistently with its existing behavior.

An additional streaming metadata pass preserves modes (including sticky/set bits)
and nanosecond mtimes for supported files/directories/symlinks. The old extractor
materializes hardlinks as independent files; import preserves their resolved source
mode/mtime, but does not promise original inode sharing. UID/GID are not chowned,
and no root privileges are claimed. Device/FIFO entries in image layers retain the
old rootless extractor's omission behavior. Unsupported tar entry types fail.

The committed object contains `rootfs/` and `config.json`. Env, Entrypoint, Cmd,
WorkingDir, EXPOSE and VOLUME declarations come from the selected config; rootfsBytes
is measured from the resulting local tree. Existing target objects are never
replaced. Source archive changes observed during reading reject the transaction.

### Limits

- 8 GiB outer regular-file payload, individual blob size and image expansion budget.
- 500,000 entries and 256 path/directory levels; hardlink expansion remains bounded
  by the existing safe extractor's logical-byte accounting.
- 10 MiB per metadata JSON/config, up to 1,000 image descriptors, up to 10,000 layers
  for the selected image; nested OCI depth 16 and graph at most 10,000 unique nodes.
- Container tar/header/trailer bytes are bounded separately above payload size.

There must be space for private archive contents plus the resulting rootfs. Pure
scratch/empty rootfs images are rejected by the existing object verification model.
Actual unsupported filesystem permissions/metadata operations return an error;
private staging cleanup handles opaque directory modes without following links.

## Export: a new flat snapshot, not registry reconstruction

Default format is `docker`; `oci` emits a standard image-layout tar. Names ending in
`.gz` or `.tgz` wrap the output tar in gzip; other filenames produce plain tar.
The image itself is a single gzip-compressed layer in both output formats.

Export reads the current Config and existing flat rootfs. It preserves Env,
Entrypoint, Cmd, WorkingDir, EXPOSE and VOLUME declarations. A no-follow FD walk emits
file/directory modes, symlink targets and nanosecond mtimes. It never dereferences a
host symlink. Internal regular-file hardlinks become standard tar hardlink records.
Tar UID/GID reflect observed source stat values, but export does not chown the source
or grant privileges. A source file changing during its copy causes failure.

The archive gets a **new snapshot manifest/config/DiffID**. The lost original
registry layer boundaries, compressed bytes/history and registry digest cannot be
reconstructed from a flat rootfs. Export therefore does not assign the old registry
digest to the snapshot or rewrite the source Config.digest. Standard config Labels
record source image/digest and `flat-rootfs` snapshot provenance. Source short-name
spelling is preserved on our roundtrip when consistent with saved RepoTags.

On import, Config.digest identifies the validated archive manifest (OCI) or the
reconstructed Docker-save manifest, not a claimed original registry identity.
Metadata-refresh of an imported flat snapshot can fail if that new digest is not
available from any registry; it must not guess latest to conceal that distinction.

Output inside the source image object is rejected. Export requires a readable,
stable source tree; it is not a kernel filesystem snapshot/freeze of active writes.
Temporary compressed-layer storage stays inside the destination's private staging
directory, alongside the staged archive. Export does not require TMPDIR or a
writable system temporary directory; cleanup follows the private staging lifecycle.
ACLs, xattrs, capabilities, original ownership, sockets and arbitrary device files
are not fully reconstructed; unsupported source types fail rather than read them.

### Android F-02: writable export scratch and verification

`mkdir /tmp/.image-export-*: permission denied` comes from the former
`os.MkdirTemp("", ...)` layer workspace, not from Docker/OCI serialization. An empty
base uses `os.TempDir()`. This project's static `GOOS=linux GOARCH=arm64` helper uses
TMPDIR or falls back to `/tmp`, even when run by Android outside proot. This is
separate from Go's `GOOS=android` fallback `/data/local/tmp`; neither fallback is
app-private storage that an Android app can assume writable. The workspace now
uses the already-created 0700 destination staging directory; the archive and layer
scratch stay on the destination filesystem. The output parent must be a writable,
canonical app-private directory. No global TMPDIR change or `/tmp` permission
change is needed. SAF/shared-storage destinations still require the caller's
existing app-private staging/copy flow.

The output file is 0600, synced and closed before no-replace atomic publication.
Handled failures remove private layer/output staging and leave no partial final
archive; an existing destination remains unchanged. Abrupt process termination or
power loss is not a handled failure and does not guarantee removal of staging.
Free space must cover the compressed layer and staged archive at the same time.

Run on the box (no registry pull or device writes):

```sh
cd /workspace/prootdocker/core-go
../tools/go/bin/go test -count=1 -v -run \
  '^TestImageArchive(ExportWithUnavailableTempDir|ExportFailureCleansPrivateStaging|ExportImportRoundTripAndIndependentReaders)$' .
```

This covers Docker and OCI with TMPDIR pointing to a file, a missing directory or
a permission-denied directory. It checks readable nonempty 0600 output, archive
byte size/SHA256, independent standard readers, config/layer digest and DiffID,
rootfs content, local reimport and failure cleanup/no-overwrite. The permission
cases explicitly skip when the test process can bypass permissions; the box's
ordinary user exercises them without skipping.
The existing roundtrip also covers `.tar`, `.tar.gz` and `.tgz` for both formats.

For an already exported archive, record `stat -c %s "$archive"`,
`sha256sum "$archive"` and `tar -tf "$archive"` (or `tar -tzf` for outer gzip).
Docker-save must contain `manifest.json`, its referenced config and layer; OCI
must contain `oci-layout`, `index.json` and the referenced SHA256 blobs. Listing
alone is insufficient: import into a **new** object using
`core image-import "$archive" "$newObject"`, then check
`core verify "$newObject/rootfs"`, actual payload files and Config metadata. The archive-file
SHA256 is a transfer checksum and differs from the snapshot manifest digest.
These are box/native-core checks, not a claim that a rebuilt APK has passed F-02
on a physical Android device.

## copy-path

Copies a real host file/directory, or preserves a top-level symlink as a symlink.
Both all source ancestors and every child are opened with openat/O_NOFOLLOW.
Ancestors use O_PATH for legal search-only access (Android /data is not required to
be readable); only selected source directories being listed use O_RDONLY. Directory
FDs anchor source traversal, and regular files are checked again after copying.
Publication uses ordinary absolute paths in trusted app-private parents plus the
same renameat2 NOREPLACE scheme as the previously ARM-tested atomicDir. Parent and
stage inode identities are checked; this is not an adversarial shared-namespace
isolation guarantee. After publication, the prepared root's mode/atime/mtime are
re-applied if a
cross-parent rename updated directory mtime (observed on Android/F2FS), only after
checking the new target is still the same inode. Retiming failure reports that the
target is **already published**, not that no target exists. No /proc/self/fd path or
capability/root workaround is used.

Files/directories keep mode, mtime (and observed atime where supported); symlink text
and timestamps are retained without following the link. Internal hardlinks share a
new destination inode only when the filesystem supports real links, never the
original source inode. Android EPERM/EACCES, cross-device/unsupported link errors,
or link2symlink emulation trigger safe regular-file materialization instead; bytes,
mode and mtime are retained, `copy-warning` explicitly says inode sharing is lost.
A symlink to a transient staging path is never retained as a successful hardlink.
There is no chown/permission pretending, no xattr/ACL promise, and no source deletion.

A destination inside/equal to the source is rejected to avoid recursive self-backup.
Cross-device descendant transitions, excessive byte/file/depth use, sockets, device
nodes and FIFOs are rejected. New parent directories are private 0700. Actual read
permissions are respected; this is not root-bypass functionality.

Pass canonical paths. Android `/storage/...` or Termux `/data/data/...` aliases may
contain symlink ancestors and are deliberately not implicitly followed. A caller
can first copy a SAF-selected archive into an app-private canonical staging file,
or resolve a trusted UI path explicitly before invoking the CLI. Do not use this
host-path command to resolve guest container paths.

## mount-init: explicit file/directory initialization

`directory` reuses the unchanged volume-init guest-root behavior. `file` safely
resolves the guest path using the image/stopped-object rootfs, including guest
absolute and relative symlinks. An existing regular file is copied atomically to
a new host path with the safe copy helper. A missing resolved file creates an
explicit 0600 empty regular file. Existing type mismatches fail; no extension-based
heuristic treats `123.json` as a directory. The directory mode can create an
explicitly empty directory even if its guest name ends with `.json`.

Guest paths must be absolute, non-root and contain no parent traversal. A guest
symlink to an apparent host absolute path is still rooted inside guest space; host
content is never read. Destination within the original rootfs is rejected. Existing
mapping host paths are never overwritten. No running container is stopped/modified.

## Historical 0.3 evidence (box main, Go 1.26.0)

Final mtime-corrected revision: Linux race **103 PASS / 0 FAIL / 2 default SKIP**,
8.017s; full suite with forced fixture hardlink denial **103 PASS / 0 FAIL / 2 SKIP**,
5.126s; vet and stripped ARM64 builds pass. The superseded net build
had a real ARM result of 67 PASS / 16 FAIL / 2 SKIP: Android blocked fixture hardlinks
and search-only ancestors/proc-path publication. Androidfix then reached real ARM
101 PASS / 1 FAIL / 2 SKIP, with only root mtime changing across rename. Both failures
are retained, not relabelled as success. The new publisher restores prepared root
metadata after a same-inode publication check; its simulated rename-mtime regression
passes on Linux. New mtimefix ARM execution remains the parent's pending validation.

Fixtures materialize unsupported hardlink aliases and continue all copy/archive
functional tests rather than skip the feature. A separate capability test reports
actual inode sharing. Forced EPERM and link2symlink product helper tests verify real
independent bytes/mode/mtime; execute-only ancestors exercise actual copy, import,
export and mount-init. Standard tar hardlink records import without any host link
syscall. Actual mounted-device transitions were not mounted for testing; the dev
boundary gate and proc symlink non-traversal exist without requesting privileges.

Tests include Docker/OCI × tar/tar.gz/tgz roundtrips, independent tarball/layout
library readers with compressed/config/DiffID validation, current Config and exact
mode/mtime/symlink checks, hardlink snapshot records, explicit multi-image selection,
nested OCI linux/arm64 selection, raw-layer traversal, outer links/duplicates,
config DiffID lies, OCI blob SHA/size corruption, gzip CRC failure, no overwrite,
copy limits/no-follow/independent hardlinks, opaque staging cleanup and mount-init
explicit type/guest-root cases. No existing user files were uploaded.

Real public nginx test-object CLI roundtrip (not a fake image): source registry
platform digest `sha256:d9c353d322c3c8bf7247f2c432e5dedc82792bd6c361589cf6b4b9aef5eae29c`,
2,126 rootfs items, 62,687,857 logical bytes. Docker and OCI imports match the full
source tree's type/mode/mtime/symlink/content fingerprints and all Config fields
except the intentionally new digest. Source object/config unchanged.

- Docker gzip archive 28,609,102 bytes, snapshot digest
  `sha256:3660aa357c0de0dc442934b89ff4f3b98d1e518db79bb5a0404dd82eb51a2f71`.
- OCI gzip archive 28,610,373 bytes, snapshot digest
  `sha256:47c2668cccb745cb54f710ecd7e4b76c99c47672ef05897eee2eaf1b62e8ad28`.

Evidence under remote `/tmp/prootdesk-core-go-tests/03-public-1Cq9A2/` and
`03-net-final-race.jsonl`. Interoperability was verified with go-containerregistry's
independent standard archive readers; no Docker daemon/container execution was
performed or claimed. New ARM execution remains the parent integration step.
