package dev.prootdesk

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal fun mcpJson(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    pairs.forEach { (k, v) -> put(k, mcpValue(v)) }
}
internal fun mcpValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is Enum<*> -> value.name
    is List<*> -> JSONArray(value.map(::mcpValue))
    is Map<*, *> -> JSONObject().apply { value.forEach { (k, v) -> put(k.toString(), mcpValue(v)) } }
    else -> value
}
internal fun mcpString(max: Int = 8192, nullable: Boolean = false) = McpArguments.string(max, nullable)
internal fun mcpInt(min: Long = 0, max: Long = Int.MAX_VALUE.toLong()) = mcpJson("type" to "integer", "minimum" to min, "maximum" to max)
internal fun mcpBool() = mcpJson("type" to "boolean")
internal fun mcpArray(item: JSONObject, max: Int = 128, nullable: Boolean = false) = mcpJson("type" to if (nullable) JSONArray(listOf("array", "null")) else "array", "items" to item, "maxItems" to max)
internal fun mcpObject(fields: Map<String, JSONObject>, required: List<String> = emptyList(), additional: Boolean = false) =
    mcpJson("type" to "object", "properties" to fields, "required" to required, "additionalProperties" to additional)
private fun JSONObject.text(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
private fun JSONObject.strings(key: String): List<String>? = if (!has(key) || isNull(key)) null else getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) } }
private fun JSONObject.environment(key: String): Map<String, String> = getJSONObject(key).let { j -> j.keys().asSequence().associateWith { j.getString(it) } }
private fun mountSchema() = mcpObject(mapOf(
    "target" to mcpString(4096), "sourceId" to mcpString(64), "copyInitial" to mcpBool(),
    "sourceKind" to mcpJson("type" to "string", "enum" to listOf("VOLUME", "WORKSPACE")), "sourcePath" to mcpString(4096),
    "kind" to mcpJson("type" to "string", "enum" to listOf("DIRECTORY", "FILE"))), listOf("target"))
private fun JSONObject.mounts(): List<MountRequest> = optJSONArray("mounts")?.let { a -> (0 until a.length()).map {
    val j = a.getJSONObject(it)
    MountRequest(j.getString("target"), j.optString("sourceId"), j.optBoolean("copyInitial", true),
        MountSource.valueOf(j.optString("sourceKind", "VOLUME")), j.optString("sourcePath"), MountKind.valueOf(j.optString("kind", "DIRECTORY")))
} }.orEmpty()
private fun defaultJson(d: ImageDefaults) = mcpJson("entrypoint" to d.entrypoint, "cmd" to d.cmd, "env" to d.env,
    "workdir" to d.workdir, "ports" to d.ports, "volumeTargets" to d.volumeTargets, "rootfsBytes" to d.rootfsBytes)
private fun mountJson(m: VolumeMount) = mcpJson("sourceId" to m.sourceId, "target" to m.target, "sourceKind" to m.sourceKind,
    "sourcePath" to m.sourcePath, "kind" to m.kind)

/** All effects go through existing Engine public APIs; no raw Engine metadata/host path/URI writes. */
class McpEngineTools(private val engine: Engine, private val transfers: McpTransferStore, private val onActivityChange: () -> Unit = {}) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opened = ConcurrentHashMap.newKeySet<String>()
    fun cancelTransfers() {
        try { transfers.closeAll() }
        catch (_: Exception) { runCatching { engine.clientEvent("MCP transfer cleanup incomplete", true) } }
        finally { runCatching(onActivityChange) }
    }
    val activeTransfers: Int get() = transfers.activeJobs()
    private fun background(id: String, action: suspend () -> String?) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { val imageId = withTimeout(300_000) { action() }; transfers.complete(id, imageId) }
            catch (failure: Exception) {
                // A staging file can itself be unwritable after the original failure.
                val cancelled = failure !is TimeoutCancellationException &&
                    (failure is CancellationException || !currentCoroutineContext().isActive)
                val cleanupFailed = runCatching { transfers.failed(id, failure) }.isFailure ||
                    (cancelled && failure.suppressed.isNotEmpty())
                runCatching {
                    if (cleanupFailed) engine.clientEvent("MCP transfer cleanup incomplete", true)
                    if (cancelled) engine.clientEvent("MCP archive transfer cancelled")
                    else engine.clientEvent("MCP archive transfer failed", true)
                }
                if (failure is CancellationException) throw failure
            }
            finally { runCatching(onActivityChange) }
        }
        try { transfers.attachJob(id, job) }
        catch (e: Exception) { job.cancel(); throw e }
        job.start(); runCatching(onActivityChange)
    }
    private fun tool(name: String, feature: McpFeature, operation: McpOperation, description: String,
        fields: Map<String, JSONObject> = emptyMap(), required: List<String> = emptyList(), destructive: Boolean = false,
        action: suspend (JSONObject) -> Any?): McpTool {
        // Every WRITE requires an explicit acknowledgement. This does not replace Engine-specific data-risk acknowledgement.
        val write = operation == McpOperation.WRITE
        val schema = mcpObject(fields + if (write) mapOf("acknowledged" to mcpBool()) else emptyMap(), required + if (write) listOf("acknowledged") else emptyList())
        return McpTool(name, description + if (write) " Requires READ_WRITE and acknowledged=true; cancellation cannot undo committed writes." else "",
            feature, operation, schema, destructive) { args ->
                if (write) requireOperation(args.getBoolean("acknowledged"), OperationProblem.ACKNOWLEDGEMENT) { "Explicit acknowledgement required" }
                action(args)
            }
    }
    private val id = mapOf("id" to mcpString(64))
    private val sid = mapOf("sessionId" to mcpString(64))
    private val path = id + ("path" to mcpString(4096))
    private fun read(name: String, feature: McpFeature, description: String, fields: Map<String, JSONObject> = emptyMap(),
        required: List<String> = emptyList(), action: suspend (JSONObject) -> Any?) = tool(name, feature, McpOperation.READ, description, fields, required, action = action)
    private fun write(name: String, feature: McpFeature, description: String, fields: Map<String, JSONObject> = emptyMap(),
        required: List<String> = emptyList(), destructive: Boolean = false, action: suspend (JSONObject) -> Any?) =
        tool(name, feature, McpOperation.WRITE, description, fields, required, destructive, action)
    val tools: List<McpTool> = listOf(
        read("images_list", McpFeature.IMAGES_LIST, "List committed ARM64 images") { _ -> engine.images.value.map {
            mcpJson("id" to it.id, "reference" to it.reference, "digest" to it.digest, "canConfirmArchive" to it.canConfirmArchive)
        }.let(::JSONArray) },
        read("image_defaults", McpFeature.IMAGE_DEFAULTS, "Read image ENTRYPOINT/CMD, Env and Workdir defaults (may contain environment secrets). PRoot supports these defaults; CMD overrides preserve ENTRYPOINT. ports are metadata, not Docker -p forwarding", id, listOf("id")) { defaultJson(engine.imageDefaults(it.getString("id"))) },
        write("image_remove", McpFeature.IMAGE_REMOVE, "Delete an unreferenced image", id, listOf("id"), true) { engine.removeImage(it.getString("id")) },
        write("image_refresh_metadata", McpFeature.IMAGE_REFRESH,
            "Refresh image metadata. Only if the user confirms a legacy Docker or OCI archive import and images_list reports canConfirmArchive=true, pass its exact digest as confirmedArchiveDigest to mark the image permanently for offline refresh. A registry error alone never proves archive origin.",
            id + ("confirmedArchiveDigest" to mcpString(71).put("minLength", 71)), listOf("id")) {
            engine.refreshImageMetadata(it.getString("id"), it.text("confirmedArchiveDigest"))
        },
        read("containers_list", McpFeature.CONTAINERS_LIST, "List container lifecycle state") { _ -> JSONArray(engine.containers.value.map {
            mcpJson("id" to it.id, "name" to it.name, "imageId" to it.imageId, "image" to it.image, "state" to it.state,
                "exitCode" to it.exitCode, "error" to it.error,
                "upgradeFromId" to it.upgradeFromId, "supersededById" to it.supersededById, "defaultOpenPort" to it.defaultOpenPort)
        }) },
        write("container_create", McpFeature.CONTAINER_CREATE, "Asynchronously create a stopped PRoot container. Returns taskId immediately; inspect container_create_tasks for containerId/state and use container_create_cancel to request cancellation. Supports CMD/Env/Workdir, preserves image ENTRYPOINT and supports application-managed bind mappings and persistent volumes; settings apply at next start. Shared phone network; ports are metadata, not Docker -p forwarding: configure the app to listen on an unused phone port", mapOf(
            "imageId" to mcpString(64), "name" to mcpString(128), "cmd" to mcpArray(mcpString(), nullable = true),
            "env" to mcpObject(emptyMap(), additional = true), "workdir" to mcpString(4096, true),
            "ports" to mcpArray(mcpString(32), nullable = true), "mounts" to mcpArray(mountSchema())), listOf("imageId", "name")) {
            mcpJson("taskId" to engine.launchContainerCreate(it.getString("imageId"), it.getString("name"), it.strings("cmd"),
                if (it.has("env")) it.environment("env") else emptyMap(), it.text("workdir"), it.strings("ports"), it.mounts()))
        },
        read("container_create_tasks", McpFeature.CONTAINER_CREATE, "Read up to 100 recent asynchronous container creation tasks. Optional taskId returns a list with that retained task, even outside the recent window, or an empty list if absent. CANCELLING waits for core cleanup; CLEANUP_PENDING/INTERRUPTED means inspect containerId and local logs before retrying; no automatic replay or deletion",
            mapOf("taskId" to mcpString(64)), action = { args ->
            val rows = if (args.has("taskId")) listOfNotNull(engine.containerCreateTask(args.getString("taskId")))
                else engine.createTasks.value
            JSONArray(rows.map { task -> mcpJson("id" to task.id, "containerId" to task.containerId,
                "imageId" to task.imageId, "state" to task.state, "stage" to task.stage, "message" to task.message,
                "createdAt" to task.createdAt, "updatedAt" to task.updatedAt) })
        }),
        write("container_create_cancel", McpFeature.CONTAINER_CREATE, "Request cancellation of an asynchronous container creation and wait for the core process/IO cleanup. This cannot undo a committed container", mapOf(
            "taskId" to mcpString(64)), listOf("taskId"), true) { args ->
            engine.cancelContainerCreate(args.getString("taskId")); Unit
        },
        write("container_start", McpFeature.CONTAINER_START, "Start PRoot container process with saved CMD/Env/Workdir and mounts. Shares phone network and Android kernel; root identity is simulated, not Android privilege elevation. No Docker privileged mode, seccomp or cgroup controls; use a real Docker host if required", id, listOf("id")) { engine.start(it.getString("id")) },
        write("container_stop", McpFeature.CONTAINER_STOP, "Stop container and its sessions", id, listOf("id"), true) { engine.stop(it.getString("id")) },
        write("container_restart", McpFeature.CONTAINER_RESTART, "Stop then start container", id, listOf("id"), true) { engine.restart(it.getString("id")) },
        write("container_remove", McpFeature.CONTAINER_REMOVE, "Stop and delete container rootfs; retained volumes/mapping sources are not deleted", id, listOf("id"), true) { engine.removeContainer(it.getString("id")) },
        read("container_defaults", McpFeature.CONTAINER_DEFAULTS, "Read effective image ENTRYPOINT/CMD, Env and Workdir defaults (may contain environment secrets); PRoot applies overrides at process start, and ports metadata does not create forwarding", id, listOf("id")) { defaultJson(engine.containerDefaults(it.getString("id"))) },
        read("container_config_read", McpFeature.CONTAINER_CONFIG_READ, "Read saved CMD/Env/Workdir, ports metadata and application-managed mounts, not raw Engine metadata or a running-process snapshot. Saved process configuration applies at next start; ports do not provide network isolation or Docker -p forwarding", id, listOf("id")) {
            val j = engine.editable(it.getString("id"))
            mcpJson("name" to j.optString("name"), "cmd" to if (j.isNull("cmd")) null else j.optJSONArray("cmd"),
                "env" to (j.optJSONObject("env") ?: JSONObject()), "workdir" to j.optString("workdir"),
                "ports" to if (j.isNull("portsOverride")) null else j.optJSONArray("portsOverride"),
                "mounts" to engine.configuredMounts(it.getString("id")).map(::mountJson))
        },
        write("container_config_write", McpFeature.CONTAINER_CONFIG_WRITE, "Replace full saved CMD/Env/Workdir, ports and mounts via atomic Engine editor. CMD preserves image ENTRYPOINT; Env merges over image defaults; blank Workdir inherits. Supports only application-managed file/directory bind mappings and persistent volumes. Changes apply at next process start; stopped stays stopped, restart=true acknowledges interrupting/restarting a running container. No Android App restart needed. ports only list/open the app, not Docker -p forwarding; change the app listener via CMD/Env/config to an unused phone port", id + mapOf(
            "cmd" to mcpArray(mcpString(), nullable = true), "env" to mcpObject(emptyMap(), additional = true), "workdir" to mcpString(4096),
            "ports" to mcpArray(mcpString(32), nullable = true), "mounts" to mcpArray(mountSchema()), "restart" to mcpBool(), "name" to mcpString(128, true)),
            listOf("id", "cmd", "env", "workdir", "ports", "mounts", "restart"), true) {
            engine.editAndRestart(it.getString("id"), it.strings("cmd"), it.environment("env"), it.getString("workdir"),
                it.strings("ports"), it.mounts(), it.getBoolean("restart"), it.text("name"))
        },
        write("container_default_open_port", McpFeature.CONTAINER_OPEN_PORT, "Set local container app-opening TCP port only (browser shortcut). Does not start a listener, forward ports, create a network namespace, or change MCP settings. Configure the application itself to listen on an unused phone port; PRoot shares the phone network", id + ("port" to mcpString(32, true)), listOf("id", "port")) { engine.setDefaultOpenPort(it.getString("id"), it.text("port")) },
        read("volumes_list", McpFeature.VOLUMES_LIST, "List persistent application-managed PRoot volumes and reference counts; mounted via PRoot bind translation, not Docker kernel mounts or arbitrary Android host paths") { _ -> JSONArray(engine.auditedVolumes().map { mcpJson("id" to it.id, "name" to it.name, "references" to it.references) }) },
        write("volume_remove", McpFeature.VOLUME_REMOVE, "Delete unused volume; Engine verifies references", id, listOf("id"), true) { engine.removeVolume(it.getString("id")) },
        read("mounts_list", McpFeature.MOUNTS_LIST, "Read saved PRoot file/directory bind mapping and volume source identifiers; no arbitrary Android host paths. Mount changes apply at next container process start", id, listOf("id")) { JSONArray(engine.configuredMounts(it.getString("id")).map(::mountJson)) },
        read("mapping_sources_list", McpFeature.MAPPING_LIST, "List application-managed mapping root relative directory", mapOf("path" to mcpString(4096))) { args ->
            JSONArray(engine.listMappingSources(args.optString("path", ".")).take(1000).map { mcpJson("path" to it.path, "kind" to it.kind, "bytes" to it.bytes) })
        },
        write("mapping_source_create", McpFeature.MAPPING_CREATE, "Create empty application-managed relative source, never Android hostPath/URI", mapOf("path" to mcpString(4096),
            "kind" to mcpJson("type" to "string", "enum" to listOf("DIRECTORY", "FILE"))), listOf("path", "kind")) {
            mcpJson("path" to engine.createMappingSource(it.getString("path"), MountKind.valueOf(it.getString("kind"))))
        },
        read("pull_tasks_list", McpFeature.PULLS_LIST, "Read pull queue state") { _ -> JSONArray(engine.pullTasks.value.map { it.json() }) },
        write("pull_enqueue", McpFeature.PULL_ENQUEUE, "Submit asynchronous image pull; submission survives request completion/revoke. Use pull_pause/remove to stop", mapOf("reference" to mcpString(1024)), listOf("reference")) { mcpJson("taskId" to engine.enqueuePull(it.getString("reference"))) },
        write("pull_pause", McpFeature.PULL_PAUSE, "Pause task and close its transfer IO", id, listOf("id")) { engine.pausePull(it.getString("id")) },
        write("pull_resume", McpFeature.PULL_RESUME, "Resume existing task asynchronously", id, listOf("id")) { engine.resumePull(it.getString("id")) },
        write("pull_remove", McpFeature.PULL_REMOVE, "Remove task only; never deletes completed image or downloaded cache", id, listOf("id"), true) { engine.removePull(it.getString("id")) },
        read("upgrade_tasks_list", McpFeature.UPGRADES_LIST, "Read container upgrade state") { _ -> JSONArray(engine.upgradeTasks.value.map {
            mcpJson("id" to it.id, "containerId" to it.containerId, "state" to it.state, "message" to it.message, "reference" to it.reference,
                "imageId" to it.imageId, "candidateId" to it.candidateId, "createdAt" to it.createdAt, "updatedAt" to it.updatedAt)
        }) },
        write("upgrade_enqueue", McpFeature.UPGRADE_ENQUEUE, "Submit asynchronous stopped-local-data-copy upgrade; acknowledge external/unmounted data risk explicitly. Submission survives revoke", id + mapOf(
            "acknowledgedDataRisk" to mcpBool(), "reference" to mcpString(1024, true), "imageId" to mcpString(64, true)), listOf("id", "acknowledgedDataRisk"), true) {
            mcpJson("taskId" to engine.enqueueUpgrade(it.getString("id"), it.getBoolean("acknowledgedDataRisk"), it.text("reference"), it.text("imageId")))
        },
        write("upgrade_rollback", McpFeature.UPGRADE_ROLLBACK, "Explicit process switch to retained old container; does NOT roll back shared database/volume contents", id, listOf("id"), true) { mcpJson("id" to engine.rollbackUpgrade(it.getString("id"))) },
        read("logs_journal", McpFeature.LOGS_JOURNAL, "Read sanitized Engine/client journal; logs may still contain application secrets", mapOf("limit" to mcpInt(1, 400))) { JSONArray(engine.logEntries.value.takeLast(it.optInt("limit", 100)).map { row -> row.json() }) },
        read("logs_container", McpFeature.LOGS_CONTAINER, "Read bounded container output; may contain application secrets", id, listOf("id")) { mcpJson("text" to engine.logs(it.getString("id"))) },
        read("logs_task", McpFeature.LOGS_TASK, "Read bounded Engine task log; may contain application secrets") { mcpJson("text" to engine.taskLog.value.takeLast(32768)) },
        read("download_settings_read", McpFeature.DOWNLOAD_READ, "Read image mirrors and IP family settings only; NEVER MCP/token/permissions") { mcpJson(
            "mirrors" to engine.mirrorSources.value, "ipv4" to engine.ipFamilies.value.ipv4, "ipv6" to engine.ipFamilies.value.ipv6) },
        write("download_mirrors_write", McpFeature.DOWNLOAD_MIRRORS, "Set HTTPS download mirrors only; cannot change MCP security settings", mapOf("mirrors" to mcpArray(mcpString(1024), 8)), listOf("mirrors")) { engine.setMirrorSources(it.strings("mirrors")!!) },
        write("download_ip_families_write", McpFeature.DOWNLOAD_FAMILIES, "Set image-download IPv4/IPv6 policy only", mapOf("ipv4" to mcpBool(), "ipv6" to mcpBool()), listOf("ipv4", "ipv6")) { engine.setIpFamilies(it.getBoolean("ipv4"), it.getBoolean("ipv6")) },
        read("terminals_list", McpFeature.TERMINALS_LIST, "Read terminal session state; READ_ONLY cannot open/send/resize/close/exec") { _ -> JSONArray(engine.terminalSessions.value.map {
            mcpJson("id" to it.id, "containerId" to it.containerId, "state" to it.state, "exitCode" to it.exitCode, "error" to it.error, "outputSequence" to it.outputSequence)
        }) },
        read("terminal_read", McpFeature.TERMINAL_READ, "Read bounded terminal output; sequence is raw-byte offset, response sequence is next cursor", sid + mapOf("afterSequence" to mcpInt(0, Long.MAX_VALUE), "maxBytes" to mcpInt(1, 65536)), listOf("sessionId")) {
            engine.readTerminalOutput(it.getString("sessionId"), it.optLong("afterSequence", 0), it.optInt("maxBytes", 65536)).let { o ->
                mcpJson("sequence" to o.sequence, "dataBase64" to o.dataBase64, "trimmed" to o.trimmed, "closed" to o.closed)
            }
        },
        write("terminal_open", McpFeature.TERMINAL_OPEN, "Open interactive PRoot container shell. Root identity is simulated, not Android root or Docker privileged mode; seccomp/cgroup controls are not provided. Use a real Docker host for kernel-level requirements. WRITE grants arbitrary container commands; other toggles are NOT a shell sandbox", id + mapOf(
            "shell" to mcpString(4096), "rows" to mcpInt(1, 500), "cols" to mcpInt(1, 500)), listOf("id")) {
            val session = engine.openTerminal(it.getString("id"), it.optString("shell", "/bin/sh"), it.optInt("rows", 24), it.optInt("cols", 80))
            opened.add(session)
            try { currentCoroutineContext().ensureActive() }
            catch (e: CancellationException) {
                withContext(NonCancellable) { runCatching { engine.closeTerminal(session) }.onSuccess { opened.remove(session) } }
                throw e
            }
            mcpJson("sessionId" to session)
        },
        write("terminal_send", McpFeature.TERMINAL_SEND, "Send input, including arbitrary shell commands; never logged by MCP", sid + ("input" to mcpString(65536)), listOf("sessionId", "input")) { engine.sendTerminalInput(it.getString("sessionId"), it.getString("input")) },
        write("terminal_resize", McpFeature.TERMINAL_RESIZE, "Change terminal dimensions", sid + mapOf("rows" to mcpInt(1, 500), "cols" to mcpInt(1, 500)), listOf("sessionId", "rows", "cols")) { engine.resizeTerminal(it.getString("sessionId"), it.getInt("rows"), it.getInt("cols")) },
        write("terminal_close", McpFeature.TERMINAL_CLOSE, "Close terminal session and IO", sid, listOf("sessionId"), true) { engine.closeTerminal(it.getString("sessionId")); opened.remove(it.getString("sessionId")); Unit },
        write("terminal_exec", McpFeature.TERMINAL_EXEC, "Execute arbitrary PRoot container argv, bounded output/time. Shares phone network; no independent network namespace or Docker -p forwarding. Configure the application listener on an unused phone port. Root is simulated, not Android elevation; Docker privileged/seccomp/cgroup features are not provided. WRITE is not a security sandbox", id + ("command" to mcpArray(mcpString(), 128)), listOf("id", "command")) { mcpJson("text" to engine.exec(it.getString("id"), it.strings("command")!!)) },
        read("files_list", McpFeature.FILES_LIST, "List a container directory in pages of 1..$FILE_LIST_MAX_LIMIT entries (default $FILE_LIST_DEFAULT_LIMIT). Pass nextOffset as offset until null. skippedNonUtf8 counts omitted names across the directory, excluded from total. Backend protects mounts/symlinks/host paths.",
            path + mapOf("offset" to mcpInt().put("default", 0),
                "limit" to mcpInt(1, FILE_LIST_MAX_LIMIT.toLong()).put("default", FILE_LIST_DEFAULT_LIMIT)), listOf("id")) {
            engine.listContainerFiles(it.getString("id"), it.optString("path", "/"), it.optInt("offset", 0), it.optInt("limit", FILE_LIST_DEFAULT_LIMIT)).let { listing -> mcpJson(
                "path" to listing.path, "total" to listing.total, "skippedNonUtf8" to listing.skippedNonUtf8, "nextOffset" to listing.nextOffset,
                "entries" to listing.entries.map { e -> mcpJson("name" to e.name, "path" to e.path, "kind" to e.kind, "size" to e.size,
                    "mode" to e.mode, "modifiedMs" to e.modifiedMs, "mounted" to e.mounted) }) }
        },
        read("file_read", McpFeature.FILE_READ, "Read bounded base64/UTF8 container file, full SHA256 and truncation flag; never Android URI", path + ("maxBytes" to mcpInt(1, 262144)), listOf("id", "path")) {
            engine.readContainerFile(it.getString("id"), it.getString("path"), it.optInt("maxBytes", 262144)).let { f -> mcpJson(
                "dataBase64" to f.dataBase64, "text" to f.text, "size" to f.size, "sha256" to f.sha256, "truncated" to f.truncated) }
        },
        write("file_write", McpFeature.FILE_WRITE, "Write <=256KiB base64 into container via Engine; no Android URI/hostPath. Overwrite is explicit, optional expectedSha256 optimistic check", path + mapOf(
            "dataBase64" to mcpString(349528), "overwrite" to mcpBool(), "expectedSha256" to mcpString(64, true)), listOf("id", "path", "dataBase64"), true) {
            val encoded = it.getString("dataBase64"); require(encoded.length <= 349528)
            val bytes = Base64.getDecoder().decode(encoded); require(bytes.size <= 262144)
            requireOperation(it.text("expectedSha256") == null || it.optBoolean("overwrite", false),
                OperationProblem.REPLACE_REQUIRED) { "expectedSha256 requires explicit replacement" }
            engine.writeContainerFile(it.getString("id"), it.getString("path"), bytes, it.optBoolean("overwrite", false), it.text("expectedSha256"))
        },
        write("file_mkdir", McpFeature.FILE_MKDIR, "Create container directory through Engine", path, listOf("id", "path")) { engine.createContainerDirectory(it.getString("id"), it.getString("path")) },
        write("file_rename", McpFeature.FILE_RENAME, "Rename container path without overwriting destination", id + mapOf("from" to mcpString(4096), "to" to mcpString(4096)), listOf("id", "from", "to"), true) { engine.renameContainerPath(it.getString("id"), it.getString("from"), it.getString("to")) },
        write("file_delete", McpFeature.FILE_DELETE, "Delete container path; recursive=false by default. Mounted-source mutation policy remains enforced by Engine", path + ("recursive" to mcpBool()), listOf("id", "path"), true) { engine.deleteContainerPath(it.getString("id"), it.getString("path"), it.optBoolean("recursive", false)) }
    ) + listOf(
        write("transfer_upload_begin", McpFeature.TRANSFER_UPLOAD_BEGIN, "Begin private archive upload; <=512MiB per file, 1GiB aggregate, four handles, 15min idle TTL", mapOf(
            "size" to mcpInt(0, MCP_TRANSFER_MAX), "sha256" to mcpString(64)), listOf("size", "sha256")) {
            transfers.beginUpload(it.getLong("size"), it.getString("sha256"))
        },
        write("transfer_upload_append", McpFeature.TRANSFER_UPLOAD_APPEND, "Append <=256KiB base64 at exact current byte offset; duplicate/replayed offsets rejected", mapOf(
            "transferId" to mcpString(64), "offset" to mcpInt(0, MCP_TRANSFER_MAX), "dataBase64" to mcpString(349528)), listOf("transferId", "offset", "dataBase64")) {
            transfers.append(it.getString("transferId"), it.getLong("offset"), it.getString("dataBase64"))
        },
        read("transfer_status", McpFeature.TRANSFER_STATUS, "Poll transfer state, stage, stageBytes, nullable stageTotalBytes, digest and resulting imageId or containerId. Check state for completion", mapOf("transferId" to mcpString(64)), listOf("transferId")) {
            transfers.status(it.getString("transferId"))
        },
        read("transfer_read", McpFeature.TRANSFER_READ, "Read completed export archive as <=256KiB base64; download cannot expose incomplete archive", mapOf(
            "transferId" to mcpString(64), "offset" to mcpInt(0, MCP_TRANSFER_MAX), "maxBytes" to mcpInt(1, MCP_TRANSFER_CHUNK.toLong())), listOf("transferId", "offset")) {
            transfers.read(it.getString("transferId"), it.getLong("offset"), it.optInt("maxBytes", MCP_TRANSFER_CHUNK))
        },
        write("transfer_remove", McpFeature.TRANSFER_REMOVE, "Cancel archive job, close its stream and remove only private transfer temp; cannot undo a committed image import or container restore", mapOf("transferId" to mcpString(64)), listOf("transferId"), true) {
            transfers.remove(it.getString("transferId")); Unit
        },
        read("container_backup", McpFeature.CONTAINER_BACKUP,
            "Back up a stopped container, root filesystem, configuration and all mounts to a new private download handle. " +
                "Unencrypted and may contain secrets. Stop other containers sharing the data. Limit 512 MiB. " +
                "Poll transfer_status until READY, then download with transfer_read.", id, listOf("id")) {
            val container = it.getString("id")
            val handle = transfers.beginExport().getString("transferId")
            val output = transfers.exportOutput(handle)
            transfers.report(handle, ContainerTransferProgress("pack", 0))
            background(handle) {
                engine.backupContainerStream(container, output) { event -> transfers.report(handle, event) }
                null
            }
            transfers.status(handle)
        },
        write("container_restore", McpFeature.CONTAINER_RESTORE,
            "Restore a trusted, complete SHA-256 verified upload as a new stopped container with independent data. " +
                "Poll transfer_status until DONE for containerId. A cancelled request cannot undo publication.",
            mapOf("transferId" to mcpString(64), "name" to mcpString(128)), listOf("transferId", "name")) {
            val name = it.getString("name").trim()
            require(name.isNotEmpty() && name.none { ch -> ch.isISOControl() })
            val handle = it.getString("transferId")
            engine.requireRestoreNameAvailable(name)
            val sealed = transfers.sealForImportWithSize(handle, requireNonEmpty = true)
            transfers.report(handle, ContainerTransferProgress("read", 0, sealed.size))
            background(handle) {
                engine.restoreContainerStream(sealed.stream, sealed.size, name,
                    onProgress = { event -> transfers.report(handle, event) },
                    onPublished = { container -> transfers.complete(handle, containerId = container) })
                null
            }
            transfers.status(handle)
        },
        write("image_import", McpFeature.IMAGE_IMPORT, "Seal complete size/SHA256-verified upload and start asynchronous Engine import. For a single image omit reference. Otherwise select an existing Docker RepoTag or OCI tag/digest. Read transfer_status for DONE/FAILED; never supplies Android URI", mapOf(
            "transferId" to mcpString(64), "reference" to mcpString(1024, true)), listOf("transferId")) {
            val handle = it.getString("transferId"); val input = transfers.sealForImport(handle); val reference = it.text("reference")
            background(handle) { input.use { stream -> engine.importImageStream(stream, reference) } }
            transfers.status(handle)
        },
        read("image_export", McpFeature.IMAGE_EXPORT, "Start asynchronous image export through Engine lock into bounded private archive. Does not mutate image/rootfs; enable transfer_status/read separately", id + mapOf(
            "format" to mcpJson("type" to "string", "enum" to listOf("docker", "oci"))), listOf("id")) {
            val handle = transfers.beginExport().getString("transferId"); val imageId = it.getString("id"); val format = it.optString("format", "docker")
            val output = transfers.exportOutput(handle)
            background(handle) { output.use { stream -> engine.exportImageStream(imageId, stream, format) }; null }
            transfers.status(handle)
        },
        write("mapping_source_import", McpFeature.MAPPING_IMPORT, "Import sealed upload into application-managed mapping relative file; Engine enforces no-overwrite and closes stream. No hostPath/URI", mapOf(
            "transferId" to mcpString(64), "path" to mcpString(4096)), listOf("transferId", "path")) {
            val handle = it.getString("transferId"); val input = transfers.sealForImport(handle); val relative = it.getString("path")
            background(handle) { input.use { stream -> engine.importMappingFileStream(stream, relative) }; null }
            transfers.status(handle)
        }
    )
    /** Close only sessions created by MCP, not sessions created by local UI. Keep failures tracked for subsequent cleanup. */
    suspend fun closeOwnedTerminals() = withContext(Dispatchers.IO) {
        opened.toList().forEach { session ->
            try { withTimeout(2500) { engine.closeTerminal(session) }; opened.remove(session) }
            catch (e: CancellationException) { if (!currentCoroutineContext().isActive) throw e }
            catch (_: Exception) { engine.clientEvent("MCP terminal cleanup incomplete", true) }
        }
    }
}
