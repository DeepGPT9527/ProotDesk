# ProotDesk MCP · 0.0.1

[中文入门](../README.md#mcp-本机服务) · [English quick start](../README.en.md#local-mcp-server) · [Terminal](TERMINAL.md)

## Local setup

A fresh installation has **the listener, start-on-open and all tool permissions disabled**. Authentication defaults to **NONE**. No token is required in that mode. Set up access on the phone before turning on the service.

1. Open **Settings → MCP** or tap the MCP status in the top bar. The adjacent power button toggles the listener. The status reflects the actual listener and cleanup state. A saved preference alone does not mean the server is reachable.
2. Keep `127.0.0.1:9108` for a client on the phone. LAN mode requires separate confirmation to bind `0.0.0.0`. HTTP is plaintext. Use a trusted network or an encrypted VPN. No public tunnel or automatic client configuration is provided.
3. Set a bearer token or explicitly choose passwordless access. An empty saved value selects no password. Generating a random token only fills the draft until you save. Existing configured tokens persist across upgrades. Saving a replacement invalidates the previous token.
4. In **Tool permissions**, grant only what the client needs, then start the listener. To verify a read-only connection, enable just `containers_list` and refresh `tools/list` in the client.

**Start on app open** is an independent preference, off by default. Manually starting the service leaves this preference unchanged. A manual stop or revocation clears it. A bind or port change stops the current listener but preserves the preference. Start manually to use the new address immediately, or reopen the app with the preference enabled. A failed restore preserves the preference for another attempt. Older settings without `autoStartOnOpen` migrate the old `enabled` value unless revoked. Android may terminate the service. There is no device-boot startup.

## Permission presets

The **56 tools** use **54 saved permissions** in **10 groups**. Clear search to see **Set all** or a **Group** action. Search expands matching groups and hides bulk actions. Review the scope, before and after counts and the number of write tools before confirming. A stale preview requires a new review.

| Preset | Across all groups | Within one group |
| --- | --- | --- |
| Disable all | No tools granted | Disable only the selected group |
| Allow reads only | 22 READ allowed, 34 WRITE disabled | Keep only READ operations in that group |
| Allow all | All 56 tools granted | Grant all supported operations in that group |

Read-only rows offer OFF and READ_ONLY. Write-only rows offer OFF and READ_WRITE. The shared container creation row offers all three levels. READ_ONLY on a write-only tool from an older configuration grants no access. A stopped, revoked or cleaning listener cannot accept calls even when tools are granted. Disabling the listener preserves tool grants. Changes interrupt requests and trigger cleanup of MCP-owned terminals. See [Cancellation](#cancellation-is-not-rollback).

**localhost means the phone running ProotDesk. A cloud Agent's localhost is a different machine and cannot reach the phone.** Supply your own reachable network/VPN and address if needed. Browser mixed-content/private-network policies may independently prevent a connection.

The `terminal_open`, `terminal_send` and `terminal_exec` permissions allow arbitrary container commands. Other switches cannot restrict the commands executed by a shell. Commands can access/change data visible through the container and its mounts. PRoot is not a hostile-code isolation boundary. Config environment variables, files, terminal output and logs may contain application secrets. Only grant these capabilities to trusted Agents.

## PRoot capabilities and Docker differences

`initialize.instructions` and the relevant tool descriptions explain these boundaries before an Agent acts. ProotDesk runs Linux ARM64 userspace with PRoot under the Android application's permissions, sharing the Android kernel. Workloads requiring Docker or VM isolation may not run even when an image archive imports successfully.

| Area | Implemented behavior | Configuration / alternative |
|---|---|---|
| Network | Shares the phone network. No independent network namespace, bridge/NAT or Docker `-p` port forwarding. Containers can conflict on the same phone port. | Configure the application itself to listen on an unused phone port via its supported command, Env or configuration file. Choose a listener address appropriate to the intended phone/LAN reachability. Firewall and network restrictions still apply. |
| `ports` / default-open-port | Image/override port metadata is used for listing and local app-opening choices. `container_default_open_port` sets a browser shortcut. Neither configures the application's socket or creates forwarding. | First configure and start the application listener, then choose its actual TCP port for the local shortcut. This is separate from the MCP listener port. |
| ENTRYPOINT / CMD / Env / Workdir | Image defaults and container overrides are supported. A CMD override preserves image ENTRYPOINT. Env merges over image defaults (runtime control variables remain reserved). Blank Workdir inherits the image working directory. | Use `image_defaults`, `container_config_read` and `container_config_write` to inspect/save supported settings. Process settings apply at next container process start. Editing a running container requires explicit `restart:true`. A stopped container stays stopped until manually started. Only the container process needs to restart. |
| Bind / volume | Application-managed directory/file mappings and persistent volumes are translated into PRoot binds. Arbitrary Android `hostPath`/URI mounting is not exposed. | Use mapping/volume tools and source identifiers, then save the container mounts and restart its process for changes to apply. Local SAF imports content into managed storage. |
| Root / isolation | PRoot `-0` simulates root identity inside userspace. It does not grant Android root, additional kernel capabilities or hostile-code isolation. No Docker privileged mode, seccomp policy or cgroup CPU/memory controls are provided. | Use a suitable real Docker host when a workload requires those kernel facilities. MCP permissions and terminal acknowledgements cannot create them. |

## Minimal client configuration

Use the appropriate Streamable HTTP configuration format for your client. For clients supporting this format, the local configuration can look like this.

```json
{
  "mcpServers": {
    "prootdesk": {
      "type": "http",
      "url": "http://127.0.0.1:9108/mcp"
    }
  }
}
```

The example uses the default no-password mode. When a token is configured, add `"headers": {"Authorization":"Bearer <COPY_TOKEN_LOCALLY>"}` to that server configuration. In no-password mode the server does not validate an Authorization value, even if an old client continues sending one.

For another device replace the URL with the phone's explicitly enabled numeric LAN/VPN address. Do not paste real tokens into source, logs, issues or chat. The endpoint rejects requests containing query parameters, including `?token=`.

## Authentication and local security administration

- The MCP-only store is under the App's private files directory (`mcp/settings.json`). It does not read Android authentication/profile data or container inventory to configure permissions.
- The persisted modes are **NONE**, **TOKEN**, and **REVOKED**. Fresh stores use NONE and create no token. Requests need no Authorization header. TOKEN checks the configured value before reading a request body and again before dispatch. REVOKED denies every RPC and cannot start/restore the listener until a local authentication setting is saved again. Empty token and revoked access are not interchangeable.
- Existing legacy protected settings migrate to TOKEN without replacing valid credentials. Missing/invalid unrevoked legacy credentials retain the repair-once behavior. Legacy revocation remains REVOKED even if a stale token or enabled flag remains. Unreadable/malformed settings, unknown modern modes, missing/invalid modern TOKEN credentials, and conflicting NONE/token settings are not silently overwritten or downgraded to NONE. Token-file writes sync before rename.
- Nonempty tokens are validated and persisted exactly, without trimming or application-level length bounds. Only ASCII letters, digits and `._~+/=-` are accepted. HTTP libraries, clients and proxies retain their own total-header limits. Optional random generation uses **32 cryptographically random bytes**, base64url encoded. TOKEN comparisons use fixed-size SHA-256 digests and constant-time `MessageDigest.isEqual`.
- Authentication-mode changes, token editing/copy/random generation, revocation, bind/port, permissions and browser Origin whitelist are **local UI-only**. There is no remote security-settings tool. `download_*_write` changes only image download settings, never MCP settings. Engine configuration tools write only container configuration through Engine APIs.
- The MCP traffic journal records tool names and started/completed/failed status. It omits Authorization, request bodies, terminal input, uploaded bytes and exception messages. Explicitly permitted log/config/file read tools can still return application-sensitive data. That is the requested resource, not traffic logging.
- Host/Origin checks, tool permissions, write acknowledgements and resource bounds apply in every authentication mode. In NONE, any client able to reach the selected listener can invoke the locally permitted tools. LAN binding remains a separate local choice. No authentication setting grants tool permissions.
- Default policy rejects all browser `Origin` headers, including `null`. A local user can explicitly add exact `http(s)://host[:port]` Origins. No wildcard, credential, path, query or fragment is permitted. Non-browser clients may omit Origin.
- HTTP Host/DNS-rebinding defence admits only `localhost:<port>` / `127.0.0.1:<port>`, or, after explicit LAN selection, a numeric address actually assigned to this device. It never resolves arbitrary Host names. Unknown Hosts and Origins are rejected before body consumption.
- Browser CORS `OPTIONS` preflight returns `204` only for an explicitly allowed Origin, valid Host, POST and approved header names. It carries no token, consumes no body and grants no RPC or Engine access. The subsequent POST follows the selected authentication mode and the same local permissions. No credentialed wildcard CORS is emitted. No `Access-Control-Allow-Private-Network` bypass is provided.

Changing authentication cancels in-flight MCP resources. Switching to NONE means clients no longer need credentials. Revocation stops the server and persists across app restarts. Re-enable access by locally saving a token or an empty no-password value, then start the listener manually.

## HTTP / JSON-RPC contract

- Use `POST /mcp` with JSON-RPC **2.0**, `Content-Type: application/json` and an explicit `Content-Length`. If sending Accept, include `application/json`. Streamable HTTP clients usually send `application/json, text/event-stream`.
- `initialize` negotiates `2025-03-26` and `2024-11-05`. For an unknown proposed version the server returns supported `2025-03-26`. The client must decide whether it supports it. An unknown `MCP-Protocol-Version` HTTP header is rejected. `serverInfo.version` is supplied by the Android host from generated `BuildConfig.VERSION_NAME`, derived from the artifact's real Gradle version configuration, rather than a separate protocol version literal. Pure JVM fixtures can inject a test version. A dispatcher without a host version reports `unknown`. Verify the installed version separately.
- `notifications/initialized` returns **202 with an empty body**. `ping`, `tools/list`, `tools/call` return ordinary JSON responses. Unknown methods produce `-32601`, invalid arguments `-32602`, malformed JSON `-32700`, timeouts/cancellation `-32001` / `-32002`.
- `tools/list` returns one unpaginated result. Omit `params`, send `{}`, or supply an object-valued `_meta` in `params`. A `cursor`, any other parameter or a non-object `_meta` returns `-32602`.
- Send one complete JSON object with no JavaScript-like unquoted/single-quoted syntax, duplicate keys, trailing input, invalid UTF-8 or JSON-RPC batches. Tool calls require an id. Every tool has a strict input schema (`additionalProperties:false`) and `readOnlyHint` / `destructiveHint` annotations. Tools unavailable under current local permissions are hidden from `tools/list`. Every call rechecks permissions. There is no capability snapshot that can override a later revocation.
- The transport is **stateless**. No `Mcp-Session-Id` is issued or required. No retained initialization session, SSE stream, subscription, resumable event id or server notification delivery exists. Send independent requests using the selected authentication mode. `listChanged:false`. Refresh `tools/list` after local permission changes. `notifications/cancelled` is acknowledged with 202 but does not identify another stateless call. Per-call timeout and local stop/revoke provide best-effort interruption, alongside explicit task/transfer stop tools. A client disconnect is not proactively observed while Engine is executing. Cancellation is bounded by the per-call timeout or a local policy/stop action.
- **GET SSE is unsupported and returns 405 (`Allow: POST`) after the selected authentication and site checks.** DELETE is also unsupported. Do not configure SSE-only clients.
- Requests support up to **1 MiB** per body, JSON depth ≤32 and schema depth ≤8. Chunked transfer encoding, forms and multipart uploads are unsupported.
- At most **8 socket workers** with no queued handler backlog, **4 admitted requests**, **5-second socket read timeout**, **30-second per-call coroutine timeout**. Further admitted requests return 429. During local cleanup admission returns 503. Connections close after each response so an unread rejected body cannot be interpreted as a pipelined request. Blocking body reads are cancellable best-effort and additionally bounded by socket timeout. Engine APIs keep their own bounded cleanup/locks.
- All WRITE tools require `acknowledged:true`. Destructive tools advertise `destructiveHint:true`. `upgrade_enqueue` additionally requires `acknowledgedDataRisk:true`. This preserves, rather than substitutes for, Engine preconditions, locks, audit, no-overwrite checks, stop-before-edit and data-risk acknowledgement.

### Cancellation is not rollback

Local stop, revocation, token/origin/permission changes pause admission, cancel in-flight call jobs, close archive streams/jobs and best-effort close terminals created by MCP (not local UI-created sessions). Stop and revocation close the listener. A permission change can keep it bound while cleanup temporarily pauses new calls. Failures are recorded with fixed local messages and are not reported as successful shutdown of Engine resources. `McpHost.isRunning()` includes listener/cleanup/in-flight call/archive activity for foreground-service integration.

**Already committed writes cannot be undone.** Asynchronous Engine pull, creation and upgrade submissions are accepted transactions and can continue after request completion/revocation. Inspect local task state and use separately authorised pull control tools or the local UI. Imported images that have already committed remain installed. Closing an HTTP connection is not a transaction rollback guarantee. File/PTY cleanup continues to use Engine's process/IO tracking.

## Tool groups

| Group | READ tools | WRITE tools |
|---|---|---|
| Images | `images_list`, `image_defaults`, `image_export` | `image_remove`, `image_refresh_metadata`, `image_import` |
| Containers | `containers_list`, `container_defaults`, `container_config_read`, `container_create_tasks` | `container_create`, `container_create_cancel`, `container_start`, `container_stop`, `container_restart`, `container_remove`, `container_config_write`, `container_default_open_port` |
| Volumes / mounts / mapping | `volumes_list`, `mounts_list`, `mapping_sources_list` | `volume_remove`, `mapping_source_create`, `mapping_source_import` |
| Pulls | `pull_tasks_list` | `pull_enqueue`, `pull_pause`, `pull_resume`, `pull_remove` |
| Upgrade | `upgrade_tasks_list` | `upgrade_enqueue`, `upgrade_rollback` |
| Logs | `logs_journal`, `logs_container`, `logs_task` | — |
| Image download settings | `download_settings_read` | `download_mirrors_write`, `download_ip_families_write` |
| Terminals | `terminals_list`, `terminal_read` | `terminal_open`, `terminal_send`, `terminal_resize`, `terminal_close`, `terminal_exec` |
| Container files | `files_list`, `file_read` | `file_write`, `file_mkdir`, `file_rename`, `file_delete` |
| Private transfer handles | `transfer_status`, `transfer_read` | `transfer_upload_begin`, `transfer_upload_append`, `transfer_remove` |

`container_create`, `container_create_tasks` and `container_create_cancel` share `CONTAINER_CREATE`. Read access exposes only task status. Write access also allows submission and cancellation. Creation returns a `taskId` immediately. Match it to `id` in the task list and inspect `state` and `containerId`. A completed creation produces a stopped container. Cancellation takes `taskId` and cannot undo a committed container. Wait for `CANCELLING` to finish. For `CLEANUP_PENDING` or `INTERRUPTED`, inspect the container and local logs before retrying. No automatic replay occurs.

After local review, a task may appear as `ARCHIVED`. This records the user's acknowledgement and preserves the last stage. It does not certify creation, trigger a retry or delete container data. Use `container_create_tasks` with `taskId` to look up a retained record outside the 100-item window. As new tasks arrive, archived records can age out with other terminal records. An empty result gives no information about whether a container exists.

`container_config_write` replaces editable overrides through `Engine.editAndRestart`. Null `cmd` or `ports` preserves the image default. Supply `env`, `workdir`, `mounts` and `restart` explicitly. The `name` field is optional. Saving a stopped container never silently starts it. `container_default_open_port` only changes that container's local app-opening port, not MCP settings. Mapping paths are relative to the application-managed mapping root, never arbitrary Android host paths. Volumes cannot be removed while referenced. Rollback switches the process to the retained old container but does not undo shared database/volume contents.

### Terminal and file limits

`terminal_open` defaults to `/bin/sh`, 24 rows and 80 columns. `terminal_open` and `terminal_resize` accept 1–500 for each dimension. `terminal_send` forwards the supplied text as UTF-8 (up to 65,536 bytes). Include `\r` for an Enter key when needed. Acknowledgement only confirms a PTY write. Check the result before resending any input with an unknown outcome. See [the PTY protocol](TERMINAL.md).

`terminal_read` takes `sessionId`, `afterSequence` (default 0), `maxBytes` (≤65536). `sequence` is a raw-byte offset. Use the returned sequence as the next cursor. Preserve it even after a partial chunk read. `trimmed` means old bytes were evicted. Output is base64.

`files_list` requires `id` and accepts a container `path` (default `/`), a nonnegative integer `offset` (default `0`) and an integer `limit` from `1` to `500` (default `100`). Invalid pagination arguments return JSON-RPC `-32602` before the directory is read. Each page includes `total`, `nextOffset` and `skippedNonUtf8`. Names with invalid UTF-8 are omitted before pagination and excluded from `total`. The skipped count covers the entire directory and repeats on every page. Pass `nextOffset` as the next `offset` until it is `null`. An offset at or beyond `total` returns an empty page. Entries contain name/path/kind/size/octal mode/modifiedMs/mounted. `file_read` returns base64, optional valid UTF-8 text, full file size/SHA256 and truncation, with `maxBytes` ≤262144. `file_write` accepts ≤256KiB base64, `overwrite:false` by default and optional `expectedSha256` optimistic checking. Rename never overwrites. Deletion defaults to nonrecursive. Every filesystem operation goes through the Engine, which enforces container path, mount and symlink checks. No root host-filesystem API, `hostPath`, or arbitrary Android URI is exposed. Local SAF import/export remains available through the local UI only.

### Private chunk archive transfer

Transfers use random private handles. The client sends or receives data in chunks.

1. For upload, enable `transfer_upload_begin`/`transfer_upload_append` WRITE, `transfer_status` READ and the chosen `image_import` or `mapping_source_import` WRITE. Begin with exact `size` and lowercase full archive `sha256`.
2. Append `dataBase64` chunks ≤256KiB at the exact current raw byte offset. A duplicate/replayed offset is rejected. After an ambiguous network outcome query status before retrying. The declared size cannot be exceeded.
3. Import seals only after exact full size and SHA256 verification, then starts a bounded **5-minute asynchronous Engine stream job**. Query `transfer_status` to follow `IMPORTING` → `DONE` or `FAILED`. Image success includes `imageId`. Return of a handle is not import success.
4. For export, enable `image_export`, `transfer_status` and `transfer_read` READ independently. Each `image_export(id,format=docker|oci)` call reserves a **new** handle. Query its status until `READY` before reading the archive. Then read ≤256KiB chunks using `offset` and returned `nextOffset`. Check full `sha256` after download.
5. Optionally enable `transfer_remove` WRITE to cancel/delete that handle. Stop/revoke removes all handles. Imported images already committed cannot be undone by deleting the handle.

An invalid offset or incomplete upload can be corrected on the same handle. Staging I/O errors and final digest mismatches mark the transfer `FAILED`. Cleanup removes the temporary file and releases the reservation. Query `transfer_status` while the failed record is available. A failed record can expire after 15 minutes of inactivity. When all four slots are occupied, a new request can reclaim a failed slot whose reservation has been released. If the upload reaches `FAILED`, start a fresh upload. Handles and temporary files do not survive app restart.

MCP staging allows **512 MiB per archive**, **1 GiB in total** and **four handles** with a **15-minute idle timeout**. An export reserves the full per-file maximum up front. Two exports can exhaust the reservation even if their output is smaller. The Engine may need extra temporary disk for a complete export archive or imported rootfs. Check free space and use the local system document picker for large transfers. MCP does not accept Android URIs or host paths.

## Integration APIs / dependency

- `McpSettings` and the main-screen `McpTopBarControl` share the local host. Both observe the existing host's actual listener/cleanup flows. `McpUiState` is display-only and reuses `McpLocalSettings.permits`. It changes no persisted defaults, migration, authentication or authorization enforcement.
- `McpHost.get(context, engine)`, `host.start()` / `host.stop()` are non-suspending local calls. The UI runs start/config writes on IO. The foreground App calls `host.restoreIfEnabled()` once per composition lifetime. Only `autoStartOnOpen` triggers a restore attempt. The legacy `enabled` field records the last service choice for compatibility. Updating the automatic startup preference does not cancel an active listener. `host.running` / `host.cleaningUp` are `StateFlow<Boolean>`. `McpHost.isRunning()` does not instantiate and includes listener, cleanup, in-flight calls and async archive jobs. State/call/job transitions sync `ContainerService`. This state contributes to the foreground-service lifetime policy. No MCP remote service-management method exists.
- `McpEngineTools` uses only public Engine APIs, including `importImageStream(InputStream,reference?)`, `exportImageStream(id,OutputStream,format)` and `importMappingFileStream(InputStream,path)`. The Engine owns stream closure and cancellation/process/service tracking. There are no fake SAF URIs or direct Engine metadata writes.
- The HTTP transport uses **`org.nanohttpd:nanohttpd:2.3.1` under BSD-3-Clause** ([upstream](https://github.com/NanoHttpd/nanohttpd), [artifact](https://repo.maven.apache.org/maven2/org/nanohttpd/nanohttpd/2.3.1/)). Existing coroutines/Android/org.json dependencies are reused. NanoHTTPD's default unbounded per-connection thread runner is replaced by `McpBoundedRunner`. Body/form parsing/temp upload handling is not used.

## Verification boundary

Unit and integration tests use temporary stores, synthetic Engine objects and ephemeral loopback listeners. They exercise the tool registry, authorization matrix, lifecycle, permission previews, batch persistence, JSON-RPC validation, cancellation and transfer limits. See [Contributing](../CONTRIBUTING.md) for test commands.

Historical test totals belong to the versions in which they were measured. Local JVM tests do not establish Android foreground-service behavior, device-specific networking, real container execution or acceptance of this candidate. Verify those separately on a device with disposable data.

### Refreshing imported images

For new Docker and OCI archive imports, `image_refresh_metadata` uses the saved `importedArchive` flag to recalculate the local root filesystem size offline. It preserves the digest and launch settings. Registry pulls still refresh against the pinned digest.

Earlier imports lack this flag and may return `MANIFEST_UNKNOWN` if the registry has no matching manifest. Keep the original image and containers. To use offline refresh, import the archive under a separate name.
