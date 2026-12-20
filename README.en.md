# ProotDesk

[简体中文](README.md) · [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Third-party notices](THIRD_PARTY_NOTICES.md)

ProotDesk runs Linux userspace on Android without root. Pull `linux/arm64` images, create writable containers with PRoot, and manage them through the terminal, files, logs or an optional local MCP server.

**0.0.4 · Android 8.0+ · ARM64 · version code 22 · `dev.prootdesk`**

[Download signed APK](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.4/ProotDesk-0.0.4-final-arm64-release.apk) · [Release and all assets](https://github.com/DeepGPT9527/ProotDesk/releases/tag/v0.0.4) · [Test report](docs/VALIDATION-0.0.4.md) · [Report an issue](https://github.com/DeepGPT9527/ProotDesk/issues)

Starting with 0.0.1, GitHub releases use the project signing certificate. Android may reject an in-place upgrade from a self-signed beta or debug build. Back up data outside the app and verify recovery first. Uninstalling removes private app data. See the [device checklist](docs/NATIVE-VALIDATION-0.0.4.md) for outstanding upgrade checks.

## Verify downloads

Download the signed APK, matching source archive, manifest and [SHA256SUMS](https://github.com/DeepGPT9527/ProotDesk/releases/download/v0.0.4/SHA256SUMS) to one directory. Run `sha256sum -c SHA256SUMS`. This excludes GitHub’s auto-generated source archives. Run `apksigner verify --verbose --print-certs` on the APK and compare its certificate fingerprint with `signing.certificateSHA256` in the manifest. Keep the verified fingerprint for future updates.

> PRoot shares the phone's kernel and network. It offers no security sandbox. Only run trusted images and start with disposable data.

## Screenshots

These previews show an earlier simulated environment with sample containers, images and tasks. The current interface may differ.

[![Light top row with containers, image pull, configuration, terminal and files. Dark bottom row with settings, downloads, volumes, the local MCP server and bulk permission review.](docs/screenshots/overview-en.png)](docs/screenshots/overview-en.png)

## Your first container

1. In **Images**, pull `alpine:latest` and wait for completion. You can also import a Docker-save or OCI image archive through Android's document picker.
2. Create a container from the image. Name it `demo`, set **Cmd · JSON argv** to `["/bin/sleep", "3600"]`, leave mounts empty and save.
3. Start `demo` in **Containers**. The example keeps the main process alive for about an hour. Open its terminal, use the default `/bin/sh` and send `cat /etc/os-release` to see the distribution details.
4. Use **Files** to browse `demo` and **Logs** to view the main process's output. Stop the container when finished. Closing the terminal page leaves the container running until its main process exits.

Cmd is an argument array appended to the image's fixed Entrypoint. A blank value inherits the image default. `[]` appends no arguments. Saving changes to a running container requires confirmation to restart. Images without a shell may still run their own executables.

## Features and limits

- **Images.** Pause, resume and retry pulls. Downloads use digest checks and a shared cache. Transfers restart when the server lacks Range support. Removing a task preserves the image and cache. Allow space for extracted images, container copies, archives and upgrades. No automatic cache quota is enforced. [Downloader](docs/DOWNLOADER.md) · [Image archives](docs/IMAGE-ARCHIVES.md)
- **Network.** Containers share phone ports. Configure each service to listen on an unused port, preferably TCP 1024 or higher. **Open** visits `http://127.0.0.1:PORT` and can remember the selected port. It does not set up NAT, port forwarding or a listener. The IPv4 and IPv6 settings apply only to new image download connections. IPv4 starts enabled and IPv6 disabled. The Android core uses `PROOTDESK_DNS=223.5.5.5`. [Network and proxies](docs/NETWORK.md)
- **Terminal.** Sessions start in a native color transcript. Switch to xterm.js for full-screen programs and automatic resizing. Ordinary input is visible. Use protected native single-line input for supported password prompts. The PTY must confirm canonical mode with echo disabled before protected input is sent. It is unavailable in interactive mode. [Terminal](docs/TERMINAL.md)
- **App and background work.** Choose system language, Simplified Chinese or English in Settings. Some screens still include Chinese text. Tap the circled question marks for help. Android may stop foreground services or restrict notifications. Android background restrictions may delay or prevent [opt-in startup, restart and daily actions](docs/AUTOMATION.md). The app has no CPU or memory limits, Docker daemon or API, Dockerfile builds or Docker Compose.

## Resource usage and recovery

Open **More → Resource usage** on a running container for CPU, resident memory and live process estimates. Sampling pauses in the background. Container backup and restore continue across rotation and app switching while the process lives. If Android stops the process, review pending tasks before retrying. An unexpected exit may leave a local incident summary for the next launch. Preview the diagnostic export and choose which details to share. [Backup and restore](docs/CONTAINER-BACKUP.md) · [Resource usage](docs/RESOURCE-USAGE.md) · [Diagnostics](docs/DIAGNOSTICS.md)

## Backup and upgrades

Stop the container and any other containers writing to the same data. Use the container menu to back up its writable filesystem, configuration and mounted data. Select Restore on the Containers page and enter a new name. The restored container starts in the stopped state with separate copies of its data. Keep the unencrypted archive private.

Version 0.0.4 adds [stopped-container cloning](docs/CONTAINER-BACKUP.md) with mounted data. The file browser can batch copy, move, archive and delete up to 64 entries in one directory. [Storage management](docs/RESOURCE-USAGE.md) reports app-private file usage and offers checked removal of eligible completed image layers. The [round 15 device checks](docs/ROUND15-REPORT.md) covered a 0.0.3 (21) beta build only.

**An exported image is a flattened snapshot of the image root filesystem.** It omits writable container changes and mounted data. Original registry layers and digests are not preserved. Uninstalling or clearing app data removes private storage.

- **Back up first.** Mount the application's actual data paths using named volumes or app-managed mappings. Workdir does not determine persistence. Applications may use paths other than `/data`. Stop writes, use application-specific database exports and keep a verified copy of important files and configuration outside ProotDesk. [Files](docs/FILES.md)
- **Updating the APK.** Check the package ID, signing certificate and version code. Locally built debug APKs usually have a different signing key. If Android rejects the update, keep the original installation and verify your backups before making any changes.
- **Upgrading a container.** Select a registry reference or a local image. Upgrades stop the old instance and copy eligible local mounts. Active shared volumes, overlapping mappings or the entire mapping root `.` can prevent copying. Upgrades from internal build 0.2 may still share data. Rollback does not merge new writes or restore external services. Unmounted changes do not migrate. Retain independent backups and verify the new instance before removing the old one. [Upgrade and rollback](docs/UPGRADES.md)

## Local MCP server

**The listener, automatic startup and all tool permissions start disabled.** Authentication defaults to no password. Keep `http://127.0.0.1:9108/mcp` for clients on the phone. Configure a token and select the required tools before starting the service. LAN mode uses plaintext HTTP. In passwordless mode, reachable clients may invoke granted tools.

Under **Settings → MCP → Tool permissions**, version 0.0.4 keeps the same 56 permissions for 58 tools in 10 groups as 0.0.3. When upgrading from 0.0.2, container backup and restore permissions default to off even if you enabled all earlier tools. Container creation, creation status and cancellation share one permission. Clear search to apply a preset globally or to a single group.

| Global preset | Tools granted |
| --- | --- |
| Disable all | None |
| Allow reads only | 23 read tools including full container backup, all 35 write tools disabled |
| Allow all | All 58 tools, including command execution and file writes |

Container backups include the writable root filesystem, configuration and mounted data. Archives are unencrypted. The app displays progress by stage and MCP clients can poll `transfer_status`. Read tools can expose sensitive information. Permission changes interrupt in-flight requests and initiate cleanup of MCP-created terminals. Committed writes cannot be undone. A manual start leaves the separate start-on-open preference unchanged. A manual stop or revocation clears it. [Client setup and complete tool reference](docs/MCP.md)

## Build from source

Use Linux, JDK 17, Android SDK Platform 34, Build-Tools 34 and the Go 1.26 toolchain. Set `ANDROID_HOME` or configure `sdk.dir` in `android-app/local.properties`. Initial dependency resolution requires network access. The source tree includes pinned ARM64 runtime files. Run `python3 scripts/fetch_runtime.py --check` at the repository root for an offline integrity check. Upstream may remove older PRoot packages. Building does not require downloading them again.

```sh
cd core-go
go test ./...
go vet ./...
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -mod=readonly -trimpath -buildvcs=false -ldflags='-s -w' \
  -o ../android-app/app/src/main/jniLibs/arm64-v8a/libcore.so .
cd ../android-app
./gradlew testDebugUnitTest assembleRelease
./gradlew assembleDebug
```

The unsigned release output is `android-app/app/build/outputs/apk/release/app-release-unsigned.apk`. The optional last command creates `android-app/app/build/outputs/apk/debug/app-debug.apk` for local testing. Build the Go core and Android app together. See [Contributing](CONTRIBUTING.md) for verification limits, storage layout and core commands.

## License and acknowledgements

Original ProotDesk code is licensed under the [MIT License](LICENSE). Copyright (c) 2026 ProotDesk contributors. Third-party programs, libraries, fonts and icons retain their individual licenses. See [third-party notices](THIRD_PARTY_NOTICES.md), [runtime sources and checksums](docs/runtime-dependencies.json) and [upstream materials](third_party/).

RurimaGUI inspired the compact interface. The technical approach draws on pocket-docker. Only the public architecture notes in the [Droid-Containers README](https://github.com/nesror/Droid-Containers) were consulted. Its restricted code, icons, branding and store templates were not reused.
