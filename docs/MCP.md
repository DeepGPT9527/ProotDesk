# ProotDesk MCP · 0.0.4

[中文入门](../README.md#mcp-本机服务) · [English quick start](../README.en.md#local-mcp-server) · [Terminal](TERMINAL.md)

## Local setup

A fresh installation has **the listener, start-on-open and all tool permissions disabled**. Authentication defaults to **NONE**. No token is required in that mode. Set up access on the phone before turning on the service.

1. Open **Settings → MCP** or tap the MCP status in the top bar. The adjacent power button toggles the listener. The status reflects the actual listener and cleanup state. A saved preference alone does not mean the server is reachable.
2. Keep `127.0.0.1:9108` for a client on the phone. LAN mode requires separate confirmation to bind `0.0.0.0`. HTTP is plaintext. Use a trusted network or an encrypted VPN. No public tunnel or automatic client configuration is provided.
3. Set a bearer token or explicitly choose passwordless access. An empty saved value selects no password. Generating a random token only fills the draft until you save. Existing configured tokens persist across upgrades. Saving a replacement invalidates the previous token.
4. In **Tool permissions**, grant only what the client needs, then start the listener. To verify a read-only connection, enable just `containers_list` and refresh `tools/list` in the client.

**Start on app open** is an independent preference, off by default. Manually starting the service leaves this preference unchanged. A manual stop or revocation clears it. A bind or port change stops the current listener but preserves the preference. Start manually to use the new address immediately, or reopen the app with the preference enabled. A failed restore preserves the preference for another attempt. Older settings without `autoStartOnOpen` migrate the old `enabled` value unless revoked. Android may terminate the service. There is no device-boot startup.

### Recovering from a settings or service error

- If settings cannot be read, check app storage and select **Retry loading settings**. Existing credentials stay in place.
- If a save fails, the previous settings remain in effect. The open screen keeps your port, browser origins and token draft. Fix the reported issue and save again. Leaving the page or dismissing the token editor discards the token draft. A failed permission save keeps the preview open unless another change requires a fresh review. If revocation failed, stop the listener immediately and retry revocation after checking storage.
- If a manual stop cannot save its preference, the listener closes and the running app blocks automatic restart on rotation. Select **Retry saving stop preference** before the app process exits. The previous start-on-open choice may still apply after a process restart.
- If the port is busy, save an unused port and start again. If Android rejects or delays foreground promotion, bring ProotDesk to the foreground, check background restrictions and retry. The listener waits up to four seconds for confirmation from the service before admitting calls. On failure it closes without recording a successful start. Android still controls process lifetime and notification visibility.
- If network interface enumeration fails, LAN requests return HTTP 503 before reading the body. Retry after reconnecting. Local loopback requests do not require interface enumeration.

## Permission presets

ProotDesk 0.0.4 retains the 0.0.3 tool and permission set with **58 tools** (23 READ, 35 WRITE), **56 saved permissions** and **10 groups**. When you upgrade from 0.0.2, [container backup and restore](#container-backup-and-restore) remain disabled even if you had granted all 56 earlier tools. Clear search to see **Set all** or a **Group** action. Search expands matching groups and hides bulk actions. Review the scope, before and after counts and the number of write tools before confirming. A stale preview requires a new review.

| Preset | Across all groups | Within one group |
| --- | --- | --- |
| Disable all | No tools granted | Disable only the selected group |
| Allow reads only | 23 READ allowed, 35 WRITE disabled | Keep only READ operations in that group |
| Allow all | All 58 tools granted | Grant all supported operations in that group |

**Allow reads only** includes container backup and archive download. A backup may expose credentials, the entire root filesystem and every mounted file. Review the selected tools before confirming.

Read-only rows offer OFF and READ_ONLY. Write-only rows offer OFF and READ_WRITE. The shared container creation row offers all three levels. READ_ONLY on a write-only tool from an older configuration grants no access. A stopped, revoked or cleaning listener cannot accept calls even when tools are granted. Disabling the listener preserves tool grants. Changes interrupt requests and trigger cleanup of MCP-owned terminals. See [Cancellation](#cancellation-is-not-rollback).

**localhost means the phone running ProotDesk. A cloud Agent's localhost is a different machine and cannot reach the phone.** Supply your own reachable network/VPN and address if needed. Browser mixed-content/private-network policies may independently prevent a connection.

Each `terminal_open` or `terminal_exec` request checks the configured mounts before launching a process. If another container deletes a mapped file, even unrelated commands can fail while the container remains running. Restore the source at the same path with the expected type and retry. ProotDesk does not recreate deleted data during this check. A missing source, changed type or symbolic link also produces a repair hint in `files_list`, `container_config_write`, `container_start` and backup status without disclosing the source path. Stop the container and open **More → Edit configuration** to select another existing source of the same type or detach the broken mapping.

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

### Handling tool failures

The [round 16 follow-up build](TODO-ROUND4.md#第十六轮真机反馈修复) adds the hints below. This is a local development change after 0.0.4. The tools, permissions and JSON schema are unchanged. Use `result.isError` for synchronous tool failures. For background work, check the task or transfer state even when submission succeeded. Human-readable hints can change. Unknown failures retain a generic message.

| Condition | Recovery |
| --- | --- |
| A file changed or `expectedSha256` no longer matches | Call `file_read`, compare the current contents and full `sha256`, and review any changes before approving replacement. A truncated preview is incomplete. Never remove the digest check to force a retry. |
| A volume or image is referenced | Check `volumes_list`, `mounts_list` and `containers_list`. Previous saved configurations can retain a volume. Stopping a container keeps its references. |
| A mapping source exists | Check `mapping_sources_list` and choose an unused path. For a failed mapping import, upload again. |
| A container is running or was replaced by an upgrade | Confirm interruption before using `restart=true` for edits. For an upgrade, inspect `supersededById` and the candidate before requesting an explicit rollback. |
| A chunk was rejected or the upload is incomplete | Check `transfer_status`. While `UPLOADING`, use `size` as the next raw byte offset. Finish at `expectedSize`. For downloads, wait for `READY` before reading. |
| Full upload digest mismatch or incorrect image selection | Read `transfer_status.error`. Check the original bytes, digest and [archive selection](IMAGE-ARCHIVES.md#selection-is-explicit). Start a fresh upload after `FAILED`. |
| Transfer handle expired or was removed | Check the destination and any committed results before submitting another transfer. |

In the follow-up build, normal creation stages and clean cancellations use `INFO`. Pending cleanup, persistence warnings and download retries use `WARN`. Failed creation and transfer errors use `ERROR`. A cancelled transfer cannot undo committed work. Check the final task state and the destination before retrying.

### Download settings

Grant only the relevant download tool permissions. Read the current values with `download_settings_read` before changing them. Keep the original mirror order and both IP flags for restoration. Each write requires `acknowledged:true`.

| Tool | Example arguments | Effect |
| --- | --- | --- |
| `download_mirrors_write` | `{"mirrors":["mirror.example:443"],"acknowledged":true}` | Replaces the ordered list of up to eight HTTPS hosts. An empty array clears the list. The IP policy stays unchanged. |
| `download_ip_families_write` | `{"ipv4":true,"ipv6":true,"acknowledged":true}` | Enables at least one IP family. The mirror list stays unchanged. |

Use an isolated development profile for testing and avoid starting downloads while test values are active. Restore both original values and read them back. A failed write leaves the current in-memory settings and the saved file intact. On startup, a malformed download settings file falls back to the default IPv4 policy and no mirrors in memory. Subsequent writes fail until the file becomes readable and valid. These tools cannot modify MCP authentication or permissions.

### Cancellation is not rollback

Local stop, revocation, token/origin/permission changes pause admission, cancel in-flight call jobs, close archive streams/jobs and best-effort close terminals created by MCP (not local UI-created sessions). Stop and revocation close the listener. A permission change can keep it bound while cleanup temporarily pauses new calls. ProotDesk invalidates all transfer handles even if one staging file cannot be deleted. Storage failures can leave temporary files behind. Failures are recorded with fixed local messages and are not reported as successful shutdown of Engine resources. `McpHost.isRunning()` includes listener/cleanup/in-flight call/archive activity for foreground-service integration.

**Already committed writes cannot be undone.** Asynchronous Engine pull, creation and upgrade submissions are accepted transactions and can continue after request completion/revocation. Inspect local task state and use separately authorised pull control tools or the local UI. Imported images that have already committed remain installed. Closing an HTTP connection is not a transaction rollback guarantee. File/PTY cleanup continues to use Engine's process/IO tracking.

## Tool groups

| Group | READ tools | WRITE tools |
|---|---|---|
| Images | `images_list`, `image_defaults`, `image_export` | `image_remove`, `image_refresh_metadata`, `image_import` |
| Containers | `containers_list`, `container_defaults`, `container_config_read`, `container_create_tasks`, `container_backup` | `container_restore`, `container_create`, `container_create_cancel`, `container_start`, `container_stop`, `container_restart`, `container_remove`, `container_config_write`, `container_default_open_port` |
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

`terminal_exec` runs inside one MCP request with a 30-second server timeout. Package installation can exceed this limit and leave some files on disk before the package manager records a successful install. For longer work, use `terminal_open`, send the command once with `terminal_send`, and poll `terminal_read` until the command finishes. Verify the exit status and the package manager's installed state. Keep that session open while its child processes are needed. See the [Alpine device test](ROUND14-REPORT.md#追加实测--alpine-数据库服务).

`terminal_open` defaults to `/bin/sh`, 24 rows and 80 columns. `terminal_open` and `terminal_resize` accept 1–500 for each dimension. `terminal_send` forwards the supplied text as UTF-8 (up to 65,536 bytes). Include `\r` for an Enter key when needed. Acknowledgement only confirms a PTY write. Check the result before resending any input with an unknown outcome. See [the PTY protocol](TERMINAL.md).

`terminal_read` takes `sessionId`, `afterSequence` (default 0), `maxBytes` (≤65536). `sequence` is a raw-byte offset. Use the returned sequence as the next cursor. Preserve it even after a partial chunk read. `trimmed` means old bytes were evicted. Output is base64.

`files_list` requires `id` and accepts a container `path` (default `/`), a nonnegative integer `offset` (default `0`) and an integer `limit` from `1` to `500` (default `100`). Invalid pagination arguments return JSON-RPC `-32602` before the directory is read. Each page includes `total`, `nextOffset` and `skippedNonUtf8`. Names with invalid UTF-8 are omitted before pagination and excluded from `total`. The skipped count covers the entire directory and repeats on every page. Pass `nextOffset` as the next `offset` until it is `null`. An offset at or beyond `total` returns an empty page. Entries contain name/path/kind/size/octal mode/modifiedMs/mounted. `file_read` returns base64, optional valid UTF-8 text, full file size/SHA256 and truncation, with `maxBytes` ≤262144. `file_write` accepts ≤256KiB base64, `overwrite:false` by default and optional `expectedSha256` optimistic checking. Rename never overwrites. Deletion defaults to nonrecursive. Every filesystem operation goes through the Engine, which enforces container path, mount and symlink checks. No root host-filesystem API, `hostPath`, or arbitrary Android URI is exposed. Local SAF import/export remains available through the local UI only.

### Container backup and restore

These tools use the [ProotDesk container archive](CONTAINER-BACKUP.md). Docker and OCI image archives use the separate image tools. Use a trusted connection and protect the unencrypted archive.

1. Stop the source and other containers using its data. Enable `container_backup`, `transfer_status` and `transfer_read` for reads. Call `container_backup` with `{"id":"source-id"}`. Keep the returned `transferId` and poll `transfer_status` with `{"transferId":"download-id"}` until `READY` or `FAILED`.
2. At `READY`, call `transfer_read` with `{"transferId":"download-id","offset":0}`. Decode each `dataBase64` chunk and follow `nextOffset` until `eof`. Verify the total size and SHA-256. Use `transfer_remove` with `acknowledged:true` to release the handle when finished.
3. For restore enable `transfer_upload_begin`, `transfer_upload_append` and `container_restore` for writes, plus `transfer_status` for reads. Upload the archive using the steps below. Pass the new upload handle to `container_restore` with `{"transferId":"upload-id","name":"restored-copy","acknowledged":true}`. Choose an unused name. If the initial name check fails while the transfer is still `UPLOADING`, retry with another name.
4. Poll the upload handle until `DONE` or `FAILED`. On success, `containerId` identifies the new stopped container. Check the independent mounts and data before starting it. On failure, read the sanitized `error`. After an interruption near publication, check the container list before retrying. Removing a handle cannot undo a committed restore.

Backup reports `pack → write`. Restore reports `read → unpack → publish`. Polling may skip short stages. `stageBytes` counts compressed bytes in the current stage and resets on transition. Calculate a percentage only when `stageTotalBytes` is positive. Packing has no known total and publication has no byte percentage. A stage reaching 100% does not establish success. Use `state` for completion. The handle fields `size` and `expectedSize` retain their transfer meanings. Progress is polled, with no SSE or restart resume.

### Private chunk archive transfer

Transfers use random private handles. The client sends or receives data in chunks.

For `image_import`, `reference` selects an image in the archive. For a single Docker image or a single OCI index entry, omit it or supply the matching reference. For multiple entries, select an existing Docker RepoTag or an OCI tag or root descriptor digest. Supplying a new tag can cause the import to fail. If the upload was already sealed, remove the failed handle and upload again. See [archive selection](IMAGE-ARCHIVES.md#selection-is-explicit).

1. For upload, enable `transfer_upload_begin`/`transfer_upload_append` WRITE, `transfer_status` READ and the chosen `image_import`, `container_restore` or `mapping_source_import` WRITE. Begin with exact `size` and lowercase full archive `sha256`.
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

Round 14 adds fault injection for failed saves, foreground promotion delays and rejection, invalid transfer cleanup, network and journal failures, interrupted child processes and both download writes. See the [stability record](STABILITY.md) and [device checklist](TODO-ROUND4.md) for current results.

The [round 14 device report](ROUND14-REPORT.md) covers development APKs labeled 0.0.2 (`dev.prootdesk.beta`). It records a complete backup and restore over MCP on a 4 KiB page Android device. The restored instance retained its own writes after a restart. An incomplete archive with a valid upload digest failed during unpacking without publishing a container or new mounts.

The first round 14 device run exercised 43 of 58 tools. One of six successful `terminal_close` requests left a session in `ERROR` with exit code 0. After the [terminal fix](TERMINAL.md), all 11 explicit closes and 3 container stops on the device left sessions in `CLOSED` with the expected final output. Check the final state with `terminals_list` and read the last output with `terminal_read`.

The follow-up run on the fixed build successfully called all 58 tools, including a complete container backup and restore, a local image upgrade with independent mount data, and rollback. The two download settings writes used the existing values and verified them on readback. Changes to live download policy still need an isolated device.

The [round 15 device check](ROUND15-REPORT.md#真机-mcp-复测--2026-12-21) used the later 0.0.3 development build. It verified selected tools for Alpine creation, file operations, backup, restore, mount isolation and PTY sessions. All 58 tools were visible. The on-device clone and batch file dialogs, protected input and WebView rendering require separate UI checks.

The [round 16 device check](ROUND16-REPORT.md) covered all 58 tools on the first local 0.0.4 development build after the engine refactor, before the follow-up changes to error messages and log levels. Both download settings were written back unchanged. Docker and OCI round trips, container backup and restore, switching to another local image, rollback and eight terminal sessions passed.

The round 14–16 results apply only to those development APKs. Verify foreground-service behavior, device-specific networking and real container execution separately on a device with the 0.0.4 release APK and disposable data.

### Refreshing imported images

For new Docker and OCI archive imports, `image_refresh_metadata` uses the saved `importedArchive` flag to recalculate the local root filesystem size offline. It preserves the digest and launch settings. Registry pulls still refresh against the pinned digest.

Starting with 0.0.3, new registry pulls store `importedArchive=false`. Earlier pulls and imports can both lack this flag. An absent flag, a name like `imported:latest` or a `MANIFEST_UNKNOWN` response cannot establish the source.

For an older image, check `images_list`. The field `canConfirmArchive=true` means that the source is unknown and confirmation is available. Only continue if the user independently confirms that this exact image came from a Docker or OCI archive. On the Images tab, use **Confirm source** on its card and verify the reference and digest. Alternatively, call `image_refresh_metadata` with the image ID, `acknowledged=true` and `confirmedArchiveDigest` equal to the full saved `sha256:…` value. Existing write authorization is required. The app rechecks the saved digest, origin flag, pull history and download metadata. Omit the optional argument for ordinary refreshes. If the origin is unclear, keep the image and containers intact and reimport a known archive under a separate name.

The core CLI accepts `metadata-refresh <imageDir> --confirm-archive <digest>` for a verified unmarked ARM64 import. The CLI cannot inspect the app's pull history. The refresh lock protects the digest and flag check. A single atomic config replacement records `importedArchive=true` and the new size. Subsequent refreshes stay offline. This persistent change does not rewrite container settings or root filesystem data.
