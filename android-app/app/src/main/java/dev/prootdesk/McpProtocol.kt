package dev.prootdesk

import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

const val MCP_MAX_BODY = 1_048_576
const val MCP_CALL_TIMEOUT_MS = 30_000L

data class McpHttpRequest(val method: String, val path: String, val headers: Map<String, String>, val remote: String = "127.0.0.1")
data class McpHttpResult(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

/** No DNS resolution of untrusted Host. LAN admits numeric addresses actually assigned to this device. */
class McpHttpGuard(private val store: McpAccessStore, private val localAddresses: () -> Set<String> = {
    NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.map { it.hostAddress.orEmpty().substringBefore('%') }.toSet()
}) {
    fun check(request: McpHttpRequest): McpHttpResult? {
        val h = request.headers.mapKeys { it.key.lowercase() }
        if (request.method == "OPTIONS") {
            // Browser preflight carries no Bearer header. It grants no RPC access and consumes no body.
            siteError(h)?.let { return it }
            if (request.path != "/mcp" || h["origin"] == null || h["access-control-request-method"] != "POST") return reject(403, "Preflight rejected")
            val requested = h["access-control-request-headers"].orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (requested.any { it !in setOf("authorization", "content-type", "accept", "mcp-protocol-version") }) return reject(403, "Preflight rejected")
            return McpHttpResult(204, headers = mapOf("Access-Control-Allow-Origin" to h.getValue("origin"), "Vary" to "Origin",
                "Access-Control-Allow-Methods" to "POST", "Access-Control-Allow-Headers" to "Authorization, Content-Type, Accept, MCP-Protocol-Version"))
        }
        if (!store.authenticates(h["authorization"])) return reject(401, "Unauthorized", mapOf("WWW-Authenticate" to "Bearer"))
        siteError(h)?.let { return it }
        if (request.path != "/mcp") return reject(404, "Not found")
        if (request.method != "POST") return reject(405, "POST only; SSE is not supported", mapOf("Allow" to "POST"))
        if (h["transfer-encoding"] != null) return reject(400, "Chunked requests are not supported")
        if (h["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json") return reject(415, "application/json required")
        val accept = h["accept"]
        if (accept != null && accept.split(',').none { it.substringBefore(';').trim() in setOf("application/json", "*/*") }) return reject(406, "application/json required")
        val length = h["content-length"]?.toLongOrNull() ?: return reject(411, "Content-Length required")
        if (length !in 1..MCP_MAX_BODY.toLong()) return reject(if (length > MCP_MAX_BODY) 413 else 400, "Body limit exceeded")
        h["mcp-protocol-version"]?.let { if (it !in McpDispatcher.versions) return reject(400, "Unsupported protocol version") }
        return null
    }
    private fun siteError(h: Map<String, String>): McpHttpResult? {
        val settings = store.currentSettings()
        val host = h["host"] ?: return reject(403, "Host rejected")
        val authority = runCatching { URI("http://$host") }.getOrNull()
        val hostname = authority?.host?.removeSurrounding("[", "]")?.lowercase()
        if (authority == null || authority.userInfo != null || authority.rawPath.orEmpty().isNotEmpty() || authority.query != null ||
            authority.fragment != null || authority.port != settings.port || hostname == null) return reject(403, "Host rejected")
        val loopback = hostname == "localhost" || hostname == "127.0.0.1"
        val numeric = hostname.matches(Regex("[0-9.]+")) || hostname.contains(':')
        if (!loopback) {
            if (!settings.lan || !numeric) return reject(403, "Host rejected")
            val assigned = try { localAddresses() }
            catch (_: Exception) { return reject(503, "Network unavailable. Retry after reconnecting.") }
            if (hostname !in assigned) return reject(403, "Host rejected")
        }
        val origin = h["origin"]
        if (origin != null && (origin == "null" || runCatching { McpAccessStore.normalizeOrigin(origin) }.getOrNull() !in settings.origins))
            return reject(403, "Origin rejected")
        return null
    }
    private fun reject(status: Int, message: String, headers: Map<String, String> = emptyMap()) = McpHttpResult(status,
        JSONObject().put("error", message).toString(), headers)
}

internal const val RESTORE_NAME_HINT = "A container with this name already exists. Choose a different name."
internal const val MAPPING_RECOVERY_HINT =
    "A mapping source is missing, has the wrong type or uses a symbolic link. Restore the original file or directory, " +
        "or stop the container and repair the mapping in More > Edit configuration."

internal fun Throwable.hasMappingFailure(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is MappingSourceUnavailable }

data class McpTool(
    val name: String, val description: String, val feature: McpFeature, val operation: McpOperation,
    val schema: JSONObject, val destructive: Boolean = false,
    val action: suspend (JSONObject) -> Any?,
) {
    fun descriptor(): JSONObject = JSONObject().put("name", name).put("description", description).put("inputSchema", schema)
        .put("annotations", JSONObject().put("readOnlyHint", operation == McpOperation.READ)
            .put("destructiveHint", destructive)
            // Export preserves the image but allocates a fresh transfer and quota on every call.
            .put("idempotentHint", operation == McpOperation.READ && feature != McpFeature.IMAGE_EXPORT && feature != McpFeature.CONTAINER_BACKUP)
            .put("openWorldHint", true))
}

/** Strict subset used by every advertised schema. Reject unknown keys, wrong scalar types and oversized values before actions. */
object McpArguments {
    fun validate(value: Any?, schema: JSONObject, depth: Int = 0) {
        require(depth <= 8) { "Arguments too deep" }
        if (value === JSONObject.NULL && schema.optBoolean("nullable")) return
        when (val type = schema.opt("type")) {
            is JSONArray -> {
                require(type.length() == 2 && type.optString(1) == "null") { "Unsupported schema union" }
                if (value === JSONObject.NULL) return
                val copy = JSONObject(schema.toString()).put("type", type.getString(0))
                validate(value, copy, depth)
                return
            }
        }
        when (schema.optString("type")) {
            "object" -> {
                require(value is JSONObject) { "Expected object" }
                val properties = schema.getJSONObject("properties")
                if (!schema.optBoolean("additionalProperties", false)) value.keys().forEach { require(properties.has(it)) { "Unknown argument" } }
                schema.optJSONArray("required")?.let { a -> (0 until a.length()).forEach { require(value.has(a.getString(it))) { "Missing argument" } } }
                value.keys().forEach { key -> if (properties.has(key)) validate(value.get(key), properties.getJSONObject(key), depth + 1)
                    else { require(value.get(key) is String && value.getString(key).length <= 8192) { "Invalid map value" } } }
                require(value.length() <= 128) { "Too many fields" }
            }
            "string" -> require(value is String && value.length <= schema.optInt("maxLength", 8192) &&
                value.length >= schema.optInt("minLength", 0) && !value.contains('\u0000')) { "Invalid string argument" }
            "integer" -> require(value is Number && value.toDouble().isFinite() && value.toDouble() == value.toLong().toDouble() &&
                value.toLong() >= schema.optLong("minimum", 0) && value.toLong() <= schema.optLong("maximum", Int.MAX_VALUE.toLong())) { "Invalid integer argument" }
            "boolean" -> require(value is Boolean) { "Expected boolean" }
            "array" -> {
                require(value is JSONArray && value.length() <= schema.optInt("maxItems", 128)) { "Invalid array" }
                (0 until value.length()).forEach { validate(value.get(it), schema.getJSONObject("items"), depth + 1) }
            }
            else -> error("Unsupported schema")
        }
        schema.optJSONArray("enum")?.let { a -> require((0 until a.length()).any { a.get(it) == value }) { "Invalid enum argument" } }
    }
    fun string(max: Int = 8192, nullable: Boolean = false): JSONObject = JSONObject().put("type", "string").put("maxLength", max).put("nullable", nullable).apply {
        if (nullable) put("type", JSONArray(listOf("string", "null"))) // Replaced by schema helper below for validation.
    }
}

/** Stateless JSON-RPC transport: initialize each request independently; no session ID or SSE stream. */
class McpDispatcher(
    private val store: McpAccessStore, val tools: List<McpTool>,
    private val timeoutMs: Long = MCP_CALL_TIMEOUT_MS,
    private val serverVersion: String = "unknown",
    private val onActivityChange: () -> Unit = {},
    private val audit: (String) -> Unit = {},
) {
    // A cancelled Job may finish before handle() unwinds, or outlive an interrupted
    // runBlocking caller. Quiescence requires both the job and its registration to finish.
    private val calls = mutableMapOf<Job, CompletableDeferred<Unit>>()
    private val byName = tools.associateBy { it.name }
    val activeCalls: Int get() = synchronized(calls) { calls.size }
    private var accepting = true
    fun pauseAdmission() {
        val snapshot = synchronized(calls) { accepting = false; calls.keys.toList() }
        cancelCalls(snapshot)
    }
    fun resumeAdmission() { synchronized(calls) { accepting = true } }
    suspend fun awaitQuiescence(timeout: Long): Boolean = withTimeoutOrNull(timeout) {
        synchronized(calls) { calls.values.toList() }.joinAll()
        activeCalls == 0
    } == true
    init { require(byName.size == tools.size); store.onChanged { cancelInFlight() } }
    fun cancelInFlight() = cancelCalls(synchronized(calls) { calls.keys.toList() })
    private fun cancelCalls(snapshot: List<Job>) { snapshot.forEach { it.cancel(CancellationException("Local MCP policy changed or server stopped")) } }
    /** Body supplier is invoked only AFTER authentication/Origin/Host/length checks and concurrency admission. */
    fun handle(request: McpHttpRequest, guard: McpHttpGuard, body: () -> ByteArray): McpHttpResult {
        guard.check(request)?.let { return it }
        val generation = store.generation()
        val finished = CompletableDeferred<Unit>()
        val job = synchronized(calls) {
            if (!accepting) return McpHttpResult(503, JSONObject().put("error", "MCP is stopping or policy cleanup is in progress").toString())
            if (calls.size >= 4) return McpHttpResult(429, JSONObject().put("error", "MCP busy").toString(), mapOf("Retry-After" to "1"))
            Job().also { calls[it] = finished }
        }
        runCatching(onActivityChange)
        var responseId: Any? = null
        try {
            return runBlocking(job + Dispatchers.IO) {
                withTimeout(timeoutMs) {
                    val bytes = runInterruptible { body() }
                    require(bytes.size <= MCP_MAX_BODY) { "Body too large" }
                    ensureActive()
                    if (store.generation() != generation || !store.authenticates(request.headers.entries.firstOrNull { it.key.equals("authorization", true) }?.value)) return@withTimeout McpHttpResult(401)
                    val text = runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
                        ?: return@withTimeout rpcError(400, null, -32700, "Invalid UTF-8")
                    if (text.trimStart().startsWith('[')) return@withTimeout rpcError(400, null, -32600, "Batch requests are not supported")
                    val rpc = runCatching { McpStrictJson.objectValue(text) }.getOrNull() ?: return@withTimeout rpcError(400, null, -32700, "Parse error")
                    responseId = rpc.opt("id")
                    dispatch(rpc, generation)
                }
            }
        } catch (_: TimeoutCancellationException) { return rpcError(200, responseId, -32001, "Request timed out; submitted writes may already be committed") }
        catch (_: CancellationException) { return rpcError(200, responseId, -32002, "Request cancelled; submitted writes may already be committed") }
        catch (_: Exception) { return rpcError(400, null, -32600, "Invalid request") }
        finally {
            job.invokeOnCompletion {
                synchronized(calls) { calls.remove(job) }
                finished.complete(Unit)
                runCatching(onActivityChange)
            }
            job.complete()
        }
    }
    private suspend fun dispatch(rpc: JSONObject, generation: Long): McpHttpResult {
        val id = rpc.opt("id")
        if (rpc.optString("jsonrpc") != "2.0" || rpc.opt("method") !is String || (rpc.has("id") && id !is String && id !is Number && id !== JSONObject.NULL))
            return rpcError(400, null, -32600, "Invalid Request")
        if (!rpc.has("id")) {
            return if (rpc.getString("method") == "notifications/initialized" || rpc.getString("method") == "notifications/cancelled") McpHttpResult(202)
            else rpcError(400, null, -32600, "Only initialized/cancelled notifications supported")
        }
        val params = rpc.opt("params")
        if (params != null && params !is JSONObject) return rpcError(200, id, -32602, "Invalid params")
        val p = params as? JSONObject ?: JSONObject()
        val result = when (rpc.getString("method")) {
            "initialize" -> {
                if (p.opt("protocolVersion") !is String || p.opt("capabilities") !is JSONObject || p.opt("clientInfo") !is JSONObject)
                    return rpcError(200, id, -32602, "Invalid initialization parameters")
                val requested = p.getString("protocolVersion")
                JSONObject().put("protocolVersion", if (requested in versions) requested else versions.first())
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "ProotDesk").put("version", serverVersion))
                    .put("instructions", "ProotDesk runs Linux ARM64 userspace with PRoot on Android, not a Docker daemon or VM; Docker image compatibility is not guaranteed. " +
                        "Containers share the phone network and Android kernel: no independent network namespace, bridge/NAT or Docker -p port forwarding. " +
                        "Configure the application itself to listen on an unused phone port via its command, environment or config file; ports metadata and default-open-port only help list/open the application, not change its listener. " +
                        "Image ENTRYPOINT/CMD, Env and Workdir are supported; CMD overrides preserve ENTRYPOINT. Application-managed file/directory bind mappings and persistent volumes are supported, not arbitrary Android host paths. " +
                        "CMD/Env/Workdir/mount changes apply when the container process next starts; editing a running container requires an explicit stop/restart acknowledgement. " +
                        "PRoot root is simulated identity, not Android root or privilege elevation; Docker privileged mode, kernel capabilities, seccomp and cgroup resource controls are not provided. Use a suitable real Docker host for workloads requiring them. " +
                        "Local UI alone controls MCP service, authentication and per-tool permissions; inspect tools/list after local permission changes. " +
                        "Terminal write access permits arbitrary container commands and is not a shell sandbox. Cancellation cannot undo committed writes.")
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                if (p.keys().asSequence().any { it != "_meta" } || (p.has("_meta") && p.opt("_meta") !is JSONObject))
                    return rpcError(200, id, -32602, "Unsupported tools/list parameters")
                JSONObject().put("tools", JSONArray(tools.filter { store.permits(it.feature, it.operation) }.map { it.descriptor() }))
            }
            "tools/call" -> {
                if (p.keys().asSequence().any { it !in setOf("name", "arguments", "_meta") } || p.opt("name") !is String)
                    return rpcError(200, id, -32602, "Invalid tool call")
                val tool = byName[p.getString("name")] ?: return rpcError(200, id, -32602, "Tool unavailable")
                if (!store.permits(tool.feature, tool.operation)) return rpcError(200, id, -32602, "Tool unavailable or not permitted")
                val arguments = p.opt("arguments") ?: JSONObject()
                try { McpArguments.validate(arguments, tool.schema) } catch (_: Exception) {
                    val message = if (tool.feature == McpFeature.FILES_LIST)
                        "Invalid files_list arguments. Require id, optional path, integer offset >= 0 and integer limit 1..$FILE_LIST_MAX_LIMIT (default $FILE_LIST_DEFAULT_LIMIT)."
                    else "Invalid tool arguments"
                    return rpcError(200, id, -32602, message)
                }
                currentCoroutineContext().ensureActive()
                if (store.generation() != generation || !store.permits(tool.feature, tool.operation))
                    return rpcError(200, id, -32602, "Permission changed")
                try {
                    // Audit only fixed registered tool names/status; never body, credentials or exception messages.
                    runCatching { audit("MCP ${tool.name} started") }
                    val output = tool.action(arguments as JSONObject)
                    runCatching { audit("MCP ${tool.name} completed") }
                    JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", when (output) {
                        null, Unit -> JSONObject().put("ok", true).toString()
                        is JSONObject, is JSONArray -> output.toString()
                        else -> JSONObject().put("result", output).toString()
                    }))).put("isError", false)
                } catch (e: CancellationException) { throw e }
                catch (failure: Exception) {
                    runCatching { audit("MCP ${tool.name} failed") }
                    val detail = when {
                        tool.name == "terminal_open" && failure is ShellUnavailable -> failure.problem.description
                        failure is RestoreNameConflict -> RESTORE_NAME_HINT
                        failure.hasMappingFailure() -> MAPPING_RECOVERY_HINT
                        else -> "Engine operation failed; inspect local UI logs. No success is asserted; committed writes cannot be undone by cancellation."
                    }
                    JSONObject().put("isError", true).put("content", JSONArray().put(JSONObject().put("type", "text")
                        .put("text", detail)))
                }
            }
            else -> return rpcError(200, id, -32601, "Method not found")
        }
        return McpHttpResult(200, JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result).toString())
    }
    companion object {
        val versions = listOf("2025-03-26", "2024-11-05")
        fun rpcError(status: Int, id: Any?, code: Int, message: String) = McpHttpResult(status,
            JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("error", JSONObject().put("code", code).put("message", message)).toString())
    }
}
