package dev.prootdesk

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** Every individual capability defaults OFF; WRITE-only capabilities cannot run in READ_ONLY. */
enum class McpPermission { OFF, READ_ONLY, READ_WRITE }
enum class McpOperation { READ, WRITE }
enum class McpFeature {
    IMAGES_LIST, IMAGE_DEFAULTS, IMAGE_REMOVE, IMAGE_REFRESH, IMAGE_IMPORT, IMAGE_EXPORT,
    CONTAINERS_LIST, CONTAINER_CREATE, CONTAINER_START, CONTAINER_STOP, CONTAINER_RESTART, CONTAINER_REMOVE,
    CONTAINER_BACKUP, CONTAINER_RESTORE,
    CONTAINER_DEFAULTS, CONTAINER_CONFIG_READ, CONTAINER_CONFIG_WRITE, CONTAINER_OPEN_PORT,
    VOLUMES_LIST, VOLUME_REMOVE, MOUNTS_LIST, MAPPING_LIST, MAPPING_CREATE, MAPPING_IMPORT,
    PULLS_LIST, PULL_ENQUEUE, PULL_PAUSE, PULL_RESUME, PULL_REMOVE,
    UPGRADES_LIST, UPGRADE_ENQUEUE, UPGRADE_ROLLBACK,
    LOGS_JOURNAL, LOGS_CONTAINER, LOGS_TASK, DOWNLOAD_READ, DOWNLOAD_MIRRORS, DOWNLOAD_FAMILIES,
    TERMINALS_LIST, TERMINAL_READ, TERMINAL_OPEN, TERMINAL_SEND, TERMINAL_RESIZE, TERMINAL_CLOSE, TERMINAL_EXEC,
    FILES_LIST, FILE_READ, FILE_WRITE, FILE_MKDIR, FILE_RENAME, FILE_DELETE,
    TRANSFER_UPLOAD_BEGIN, TRANSFER_UPLOAD_APPEND, TRANSFER_STATUS, TRANSFER_READ, TRANSFER_REMOVE
}
/** No password and revoked access are distinct persisted choices. */
enum class McpAuthMode { NONE, TOKEN, REVOKED }
data class McpLocalSettings(
    val port: Int = 9108, val lan: Boolean = false, val origins: Set<String> = emptySet(),
    val permissions: Map<McpFeature, McpPermission> = emptyMap(),
    val enabled: Boolean = false,
    val authMode: McpAuthMode = McpAuthMode.NONE,
    val autoStartOnOpen: Boolean = false,
) {
    fun permits(feature: McpFeature, operation: McpOperation): Boolean = when (permissions[feature] ?: McpPermission.OFF) {
        McpPermission.OFF -> false
        McpPermission.READ_ONLY -> operation == McpOperation.READ
        McpPermission.READ_WRITE -> true
    }
}

internal class McpStalePreview : IllegalStateException("MCP settings changed. Review the permission preview again.")

/** App-private MCP-only settings. Never reads Engine inventories or Android authentication/profile data. */
class McpAccessStore(private val file: File? = null) {
    private var token: String? = null
    private var epoch = 0L
    private val changes = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val mutable = MutableStateFlow(McpLocalSettings())
    val settings: StateFlow<McpLocalSettings> get() = mutable
    init {
        val saved = file?.takeUnless { java.nio.file.Files.notExists(it.toPath()) }?.let { source ->
            try {
                check(source.isFile)
                JSONObject(source.readText())
            } catch (e: Exception) {
                // A read/parse failure must never silently replace an existing credential.
                throw IllegalStateException("MCP settings could not be read; existing credentials were not replaced", e)
            }
        }
        if (saved != null) {
            val permissions = McpFeature.entries.associateWith { f -> runCatching {
                McpPermission.valueOf(saved.optJSONObject("permissions")?.optString(f.name) ?: "OFF")
            }.getOrDefault(McpPermission.OFF) }
            val origins = saved.optJSONArray("origins")?.let { a -> (0 until a.length()).mapNotNull {
                runCatching { normalizeOrigin(a.getString(it)) }.getOrNull()
            }.toSet() }.orEmpty()
            val revoked = saved.optBoolean("revoked", false)
            val legacy = !saved.has("authMode")
            val savedToken = (saved.opt("token") as? String)?.takeIf { it.isNotEmpty() && isValidToken(it) }
            val mode = if (legacy) {
                if (revoked) McpAuthMode.REVOKED else McpAuthMode.TOKEN
            } else {
                val explicit = runCatching { McpAuthMode.valueOf(saved.getString("authMode")) }.getOrElse {
                    throw IllegalStateException("MCP authentication mode could not be read; existing settings were not replaced", it)
                }
                check(!saved.has("revoked") || saved.opt("revoked") == (explicit == McpAuthMode.REVOKED)) {
                    "MCP authentication mode conflicts with revocation; existing settings were not replaced"
                }
                explicit
            }
            // Legacy protected stores never silently migrate to passwordless access.
            // Modern TOKEN corruption is an error, not a reason to disable authentication.
            token = when (mode) {
                McpAuthMode.TOKEN -> savedToken ?: if (legacy) newToken() else
                    throw IllegalStateException("MCP token could not be read; existing settings were not replaced")
                McpAuthMode.NONE -> {
                    check(!saved.has("token") || saved.isNull("token") || saved.opt("token") == "") {
                        "Passwordless MCP settings contain a conflicting token; existing settings were not replaced"
                    }
                    null
                }
                McpAuthMode.REVOKED -> {
                    if (!legacy) check(!saved.has("token") || saved.isNull("token") || saved.opt("token") == "") {
                        "Revoked MCP settings contain a conflicting token; existing settings were not replaced"
                    }
                    null
                }
            }
            mutable.value = McpLocalSettings(saved.optInt("port", 9108).takeIf { it in 1024..65535 } ?: 9108,
                saved.optBoolean("lan", false), origins, permissions,
                enabled = saved.optBoolean("enabled", false) && mode != McpAuthMode.REVOKED, authMode = mode,
                autoStartOnOpen = (if (saved.has("autoStartOnOpen")) saved.getBoolean("autoStartOnOpen") else saved.optBoolean("enabled", false)) && mode != McpAuthMode.REVOKED)
            if (legacy || !saved.has("autoStartOnOpen")) persist()
        } else { persist() }
    }
    private fun newToken(): String = generateToken()
    @Synchronized private fun persist(s: McpLocalSettings = mutable.value, credential: String? = token) {
        file?.let { target ->
            target.parentFile?.mkdirs()
            val json = JSONObject().put("port", s.port).put("lan", s.lan)
                .put("origins", org.json.JSONArray(s.origins.toList()))
                .put("permissions", JSONObject(s.permissions.mapKeys { it.key.name }.mapValues { it.value.name }))
                .put("token", credential ?: JSONObject.NULL).put("authMode", s.authMode.name)
                .put("revoked", s.authMode == McpAuthMode.REVOKED).put("enabled", s.enabled)
                .put("autoStartOnOpen", s.autoStartOnOpen)
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.outputStream().use { output -> output.write(json.toString().toByteArray(Charsets.UTF_8)); output.fd.sync() }
            temp.setReadable(false, false); temp.setReadable(true, true)
            temp.setWritable(false, false); temp.setWritable(true, true)
            check(temp.renameTo(target)) { "MCP settings commit failed" }
        }
    }
    fun onChanged(callback: (listenerChanged: Boolean) -> Unit) { changes.add(callback) }
    @Synchronized fun generation(): Long = epoch
    @Synchronized fun currentSettings(): McpLocalSettings = mutable.value
    @Synchronized fun permits(feature: McpFeature, operation: McpOperation): Boolean = mutable.value.permits(feature, operation)
    @Synchronized fun hasToken(): Boolean = token != null
    @Synchronized fun canStart(): Boolean = mutable.value.authMode != McpAuthMode.REVOKED
    /** For the local UI clipboard only. Do not pass to RPC, journals or diagnostics. */
    @Synchronized fun tokenForLocalCopy(): String? = token
    @Synchronized fun authenticates(authorization: String?): Boolean {
        when (mutable.value.authMode) {
            McpAuthMode.NONE -> return true
            McpAuthMode.REVOKED -> return false
            McpAuthMode.TOKEN -> Unit
        }
        val expected = token ?: return false
        if (authorization == null || !authorization.startsWith("Bearer ")) return false
        val supplied = authorization.removePrefix("Bearer ")
        // Compare fixed-length SHA-256 digests with constant-time MessageDigest equality.
        val digest = MessageDigest.getInstance("SHA-256")
        return MessageDigest.isEqual(digest.digest(expected.toByteArray(Charsets.US_ASCII)), digest.digest(supplied.toByteArray(Charsets.US_ASCII)))
    }
    private fun update(listener: Boolean, notify: Boolean = true, replacementToken: String? = null,
        change: (McpLocalSettings) -> McpLocalSettings) {
        synchronized(this) {
            val next = change(mutable.value)
            val credential = if (next.authMode == McpAuthMode.TOKEN) replacementToken ?: token else null
            // Compose observes settings directly, outside this lock. Never expose a
            // temporary grant or discard drafts if the file cannot be committed.
            persist(next, credential)
            token = credential
            if (notify) epoch++
            mutable.value = next
        }
        // Do not invoke host callbacks while holding the credential lock (start/stop uses a separate lock).
        if (notify) changes.forEach { it(listener) }
    }
    fun setPermission(feature: McpFeature, permission: McpPermission) = update(false) {
        it.copy(permissions = it.permissions + (feature to permission))
    }
    /** Commit a local preview once, without exposing uncommitted grants through settings. */
    internal fun applyPermissions(expected: McpLocalSettings, changes: Map<McpFeature, McpPermission>): Boolean {
        synchronized(this) {
            val current = mutable.value
            if (current != expected) throw McpStalePreview()
            val delta = changes.filter { (feature, permission) ->
                (current.permissions[feature] ?: McpPermission.OFF) != permission
            }
            if (delta.isEmpty()) return false
            val next = current.copy(permissions = current.permissions + delta)
            persist(next)
            epoch++
            mutable.value = next
        }
        this.changes.forEach { it(false) }
        return true
    }

    fun configureListener(port: Int, lan: Boolean) = update(true) {
        require(port in 1024..65535) { "Port must be 1024–65535" }
        it.copy(port = port, lan = lan, enabled = false)
    }
    fun setBrowserOrigins(origins: Set<String>) = update(false) {
        require(origins.size <= 16); it.copy(origins = origins.map(::normalizeOrigin).toSet())
    }
    /** Local UI only. Empty explicitly selects passwordless access; a replacement invalidates prior admission. */
    fun setToken(value: String) = update(false, replacementToken = value) {
        require(isValidToken(value)) { "Token must contain only ASCII bearer-token characters, or be empty" }
        it.copy(authMode = if (value.isEmpty()) McpAuthMode.NONE else McpAuthMode.TOKEN)
    }
    fun rotateToken() = setToken(newToken())
    fun revokeToken() = update(true) { it.copy(enabled = false, autoStartOnOpen = false, authMode = McpAuthMode.REVOKED) }
    /** Explicit local preference: attempt a start on foreground app open, independently of listener state. */
    fun setAutoStartOnOpen(autoStart: Boolean) = update(false, notify = false) {
        require(!autoStart || it.authMode != McpAuthMode.REVOKED) { "Revoked access cannot auto-start the listener" }
        it.copy(autoStartOnOpen = autoStart)
    }
    /** Persist both manual stop choices in one commit, independently of subsequent listener cleanup. */
    internal fun saveManualStop() = update(false, notify = false) {
        it.copy(enabled = false, autoStartOnOpen = false)
    }
    /** Last service choice retained for compatibility; never controls automatic start. */
    fun setServiceEnabled(enabled: Boolean) = update(false, notify = false) {
        require(!enabled || it.authMode != McpAuthMode.REVOKED) { "Revoked access cannot enable the listener" }
        it.copy(enabled = enabled)
    }
    companion object {
        fun generateToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        fun isValidToken(value: String): Boolean = value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._~+/=-" }
        fun normalizeOrigin(text: String): String {
            val uri = URI(text.trim())
            require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
                uri.rawPath.orEmpty().isEmpty() && uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535)) {
                "Origin must be an exact http(s) scheme://host[:port], without path or credentials"
            }
            return "${uri.scheme}://${uri.rawAuthority.lowercase()}"
        }
    }
}
