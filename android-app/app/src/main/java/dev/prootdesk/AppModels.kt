package dev.prootdesk

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.Paths

private fun jsonStrings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }
internal fun writeSyncedJson(file: File, value: JSONObject) {
    check(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "Invalid temporary metadata" }
    file.outputStream().use { output ->
        output.write(value.toString(2).toByteArray(Charsets.UTF_8))
        output.fd.sync()
    }
}

internal fun atomicJson(file: File, value: JSONObject) {
    val tmp = File(file.parentFile, file.name + ".tmp")
    writeSyncedJson(tmp, value)
    check(tmp.renameTo(file)) { "Cannot commit ${file.name}" }
}

data class ImageDefaults(
    val entrypoint: List<String> = emptyList(), val cmd: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(), val workdir: String = "/",
    val ports: List<String> = emptyList(), val volumeTargets: List<String> = emptyList(), val rootfsBytes: Long? = null,
) {
    companion object {
        fun from(j: JSONObject): ImageDefaults {
            val env = linkedMapOf<String, String>()
            jsonStrings(j.optJSONArray("env")).forEach { if (it.contains('=')) env[it.substringBefore('=')] = it.substringAfter('=') }
            return ImageDefaults(jsonStrings(j.optJSONArray("entrypoint")), jsonStrings(j.optJSONArray("cmd")), env,
                j.optString("workingDir").ifBlank { "/" }, jsonStrings(j.optJSONArray("exposedPorts")),
                jsonStrings(j.optJSONArray("volumes")), j.optLong("rootfsBytes", -1).takeIf { it >= 0 })
        }
    }
}

enum class MountSource { VOLUME, WORKSPACE }
enum class MountKind { DIRECTORY, FILE }
data class MountRequest(val target: String, val sourceId: String = "", val copyInitial: Boolean = true,
    val sourceKind: MountSource = MountSource.VOLUME, val sourcePath: String = "", val kind: MountKind = MountKind.DIRECTORY,
    val volumeName: String = "")
data class VolumeMount(val sourceId: String, val target: String,
    val sourceKind: MountSource = MountSource.VOLUME, val sourcePath: String = "", val kind: MountKind = MountKind.DIRECTORY) {
    fun request() = MountRequest(target, sourceId, false, sourceKind, sourcePath, kind)
    fun json(): JSONObject = JSONObject().put("source", sourceId).put("target", target).apply {
        if (sourceKind == MountSource.WORKSPACE) put("sourceKind", "workspace").put("sourcePath", sourcePath).put("kind", kind.name.lowercase())
    }
    companion object {
        fun from(j: JSONObject): VolumeMount {
            val source = when (j.optString("sourceKind", "volume")) { "volume" -> MountSource.VOLUME; "workspace" -> MountSource.WORKSPACE; else -> error("无效挂载来源类型") }
            val kind = when (j.optString("kind", "directory")) { "directory" -> MountKind.DIRECTORY; "file" -> MountKind.FILE; else -> error("无效挂载类型") }
            val id = if (source == MountSource.VOLUME) j.getString("source").also { require(it.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "无效已保存数据卷 ID" } } else j.optString("source")
            return VolumeMount(id, MountRules.target(j.getString("target")), source,
                if (source == MountSource.WORKSPACE) MountRules.workspacePath(j.getString("sourcePath")) else "", kind)
        }
    }
}
data class VolumeRecord(val id: String, val name: String, val references: Int)

object MountRules {
    fun target(raw: String): String {
        val text = raw.trim()
        require(text.startsWith('/') && !text.contains('\u0000') && text.split('/').none { it == ".." }) { "挂载目标须为容器内绝对目录，不能包含 .." }
        val value = Paths.get(text).normalize().toString().trimEnd('/')
        require(value.isNotEmpty() && value != "/") { "不能覆盖容器根目录，请挂载具体数据目录，例如 /data" }
        require(listOf("/proc", "/sys", "/dev").none { value == it || value.startsWith("$it/") }) { "不能覆盖系统设备或进程目录" }
        return value
    }
    fun workspacePath(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty() && !text.startsWith('/') && !text.contains('\\') && !text.contains('\u0000') && text.split('/').none { it == ".." }) { "来源路径应相对映射根目录，不能包含 .. 或绝对路径" }
        return Paths.get(text).normalize().toString().ifBlank { "." }
    }
    fun validate(mounts: List<MountRequest>) {
        val targets = mounts.map { target(it.target) }
        mounts.forEach {
            require(it.volumeName.length <= 64 && it.volumeName.none { ch -> ch.isISOControl() }) { "卷名称不能超过 64 个字符或含控制字符" }
            if (it.sourceKind == MountSource.VOLUME) {
                require(it.sourceId.isEmpty() || it.sourceId.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "无效数据卷 ID" }
                require(it.sourcePath.isEmpty() && it.kind == MountKind.DIRECTORY) { "旧数据卷是目录；文件请选择映射根来源" }
            } else {
                require(it.sourceId.isEmpty()) { "映射根来源不能同时指定数据卷 ID" }
                val path = workspacePath(it.sourcePath)
                require(it.kind != MountKind.FILE || path != ".") { "文件来源不能是映射根目录本身" }
            }
        }
        targets.forEachIndexed { i, value -> targets.take(i).forEach { other ->
            require(value != other && !value.startsWith("$other/") && !other.startsWith("$value/")) { "挂载目录不能重复或相互覆盖" }
        } }
    }
}

object ConfigEdits {
    fun ports(text: String): List<String> = text.split(Regex("[,\\s]+" )).filter { it.isNotBlank() }.map {
        val match = Regex("^([0-9]{1,5})(?:/(tcp|udp))?$", RegexOption.IGNORE_CASE).matchEntire(it)
        require(match != null) { "端口格式应为 8080/tcp 或 53/udp" }
        val number = match.groupValues[1].toInt(); require(number in 1..65535) { "端口须在 1–65535 范围内" }
        "$number/${match.groupValues[2].lowercase().ifBlank { "tcp" }}"
    }.distinct()
    fun envOverrides(defaults: Map<String, String>, entered: Map<String, String>): Map<String, String> = entered.filter { (k, v) -> defaults[k] != v }
    fun cmdOverride(defaults: List<String>, entered: List<String>): List<String>? = entered.takeUnless { it == defaults }
    fun workdirOverride(default: String, entered: String): String = entered.trim().takeUnless { it == default }.orEmpty()
}

data class IpFamilies(val ipv4: Boolean = true, val ipv6: Boolean = false)
class DownloadSettings(private val home: File) {
    private val file = File(home, "download-settings.json")
    // A bad file must neither prevent Engine startup nor be replaced with defaults
    // by a later, unrelated download setting change.
    private fun readSettings(): JSONObject {
        return try {
            if (java.nio.file.Files.notExists(file.toPath())) return JSONObject()
            val json = JSONObject(file.readText())
            if (json.has("mirrors")) {
                val sources = json.getJSONArray("mirrors")
                require(sources.length() <= 8)
                for (i in 0 until sources.length()) normalize(sources.get(i) as String)
            }
            for (key in listOf("ipv4", "ipv6")) require(!json.has(key) || json.get(key) is Boolean)
            json
        } catch (failure: Exception) {
            throw IllegalStateException("Download settings could not be read. Existing settings were not replaced.", failure)
        }
    }
    private fun families(json: JSONObject) = IpFamilies(json.optBoolean("ipv4", true), json.optBoolean("ipv6", false))
        .let { if (it.ipv4 || it.ipv6) it else IpFamilies() }
    private val initial = try { readSettings() } catch (_: IllegalStateException) { JSONObject() }
    val mirrors = MutableStateFlow(jsonStrings(initial.optJSONArray("mirrors")))
    val ipFamilies = MutableStateFlow(families(initial))
    private fun persist(sources: List<String>? = null, protocols: IpFamilies? = null) {
        val json = readSettings()
        val nextMirrors = sources ?: jsonStrings(json.optJSONArray("mirrors"))
        val nextFamilies = protocols ?: families(json)
        json.put("mirrors", JSONArray(nextMirrors)).put("ipv4", nextFamilies.ipv4).put("ipv6", nextFamilies.ipv6)
        atomicJson(file, json)
        mirrors.value = nextMirrors
        ipFamilies.value = nextFamilies
    }
    @Synchronized fun setMirrors(values: List<String>) {
        val clean = values.filter { it.isNotBlank() }.map { normalize(it) }.distinct()
        require(clean.size <= 8) { "最多配置 8 个镜像加速源" }
        persist(sources = clean)
    }
    @Synchronized fun setIpFamilies(ipv4: Boolean, ipv6: Boolean) {
        require(ipv4 || ipv6) { "至少启用一种下载连接协议" }
        persist(protocols = IpFamilies(ipv4, ipv6))
    }
    companion object {
        fun normalize(raw: String): String {
            val text = raw.trim().trimEnd('/')
            val uri = URI(if (text.contains("://")) text else "https://$text")
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null && uri.path.orEmpty().isEmpty()) { "请输入 HTTPS 镜像加速域名，可带端口，不含账户、路径或查询参数" }
            require(uri.port == -1 || uri.port in 1..65535) { "无效镜像站端口" }
            return uri.rawAuthority.lowercase()
        }
    }
}

enum class LogSource { ENGINE, CLIENT, PULL }
data class LogEntry(val at: Long, val level: String, val source: LogSource, val scope: String?, val message: String) {
    fun json() = JSONObject().put("at", at).put("level", level).put("source", source.name).put("scope", scope ?: "").put("message", message)
}
class JournalStore(home: File) {
    private val file = File(home, "logs/engine-client.jsonl")
    val entries = MutableStateFlow(load())
    private fun load(): List<LogEntry> = runCatching {
        file.parentFile!!.mkdirs()
        if (!file.isFile) return@runCatching emptyList()
        val bytes = RandomAccessFile(file, "r").use { f ->
            val length = minOf(f.length(), 524288).toInt(); f.seek(f.length() - length)
            ByteArray(length).also { f.readFully(it) }
        }
        bytes.toString(Charsets.UTF_8).lineSequence().mapNotNull { line -> runCatching {
            val j = JSONObject(line)
            LogEntry(j.getLong("at"), j.getString("level"), LogSource.valueOf(j.getString("source")),
                j.optString("scope").takeIf { it.isNotEmpty() }, sanitize(j.getString("message")).take(8192))
        }.getOrNull() }.toList().takeLast(400)
    }.getOrDefault(emptyList())
    @Synchronized fun append(source: LogSource, message: String, level: String = "INFO", scope: String? = null) {
        val row = LogEntry(System.currentTimeMillis(), level, source, scope, sanitize(message).take(8192))
        entries.value = (entries.value + row).takeLast(400)
        runCatching {
            // Storage may have become available again after startup.
            if (!file.parentFile!!.isDirectory) file.parentFile!!.mkdirs()
            val data = (row.json().toString() + "\n").toByteArray()
            if (file.length() + data.size > 1048576) {
                val tail = RandomAccessFile(file, "r").use { f ->
                    val n = minOf(f.length(), 524288).toInt(); f.seek(f.length() - n); ByteArray(n).also { f.readFully(it) }
                }
                val start = tail.indexOf('\n'.code.toByte()).let { if (it >= 0) it + 1 else tail.size }
                file.writeBytes(tail.copyOfRange(start, tail.size))
            }
            file.appendBytes(data)
        }
    }
    companion object {
        private const val credentialKey = "(?:token|password|passwd|secret|api[_-]?key|authorization)"
        private val userInfo = Regex("""(?i)(https?://)[^/\s@]+@""")
        private val authorization = Regex("""(?i)(authorization["']?(?:\s*[:=]\s*|\s+))(?:basic|bearer)\s+[^\s,"'}]+""")
        private val bearer = Regex("""(?i)(bearer\s+)[A-Za-z0-9._~+/=-]+""")
        // Match the whole value, including escaped quotes or a value truncated by log rotation.
        private val credential = Regex(
            """(?i)($credentialKey["']?\s*[:=]\s*|--?$credentialKey\s+)(?:"(?:[^"\\]++|\\.)*+"?|'(?:[^'\\]++|\\.)*+'?|[^\s,"'}]+)"""
        )

        fun sanitize(raw: String): String = raw
            .replace(userInfo, "$1[redacted]@")
            .replace(authorization, "$1[redacted]")
            .replace(bearer, "$1[redacted]")
            .replace(credential, "$1[redacted]")
    }
}
