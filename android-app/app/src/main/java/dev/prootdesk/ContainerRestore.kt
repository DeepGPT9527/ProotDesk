package dev.prootdesk

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

internal class RestoreNameConflict : IllegalArgumentException("容器名称已存在")

/** Only launch settings are portable. Never adopt live IDs, exit state or upgrade links. */
internal fun restoredSettings(meta: JSONObject, config: JSONObject, name: String, imageId: String): JSONObject {
    require(config.get("image") is String && config.getString("image").isNotBlank())
    require(config.optString("platform").let { it.isBlank() || it == "linux/arm64" })
    require(meta.get("name") is String && meta.get("imageId") is String)
    fun strings(json: JSONObject, key: String): List<String> {
        if (json.isNull(key)) return emptyList()
        val array = json.getJSONArray(key)
        return List(array.length()) { (array.get(it) as String).also { s -> require('\u0000' !in s) } }
    }
    for (key in listOf("cmd", "entrypoint", "exposedPorts", "volumes")) strings(config, key)
    val env = if (meta.isNull("env")) JSONObject() else meta.getJSONObject("env")
    RuntimeRules.environment(strings(config, "env"), env.keys().asSequence().associateWith { env.get(it) as String })
    val workdir = meta.optString("workdir")
    RuntimeRules.workdir(config.optString("workingDir"), workdir)
    return JSONObject().put("schemaVersion", 3).put("imageId", imageId).put("name", name)
        .put("env", env).put("workdir", workdir).apply {
            strings(meta, "cmd")
            if (!meta.isNull("cmd")) put("cmd", meta.getJSONArray("cmd"))
            if (!meta.isNull("portsOverride")) {
                ConfigEdits.ports(strings(meta, "portsOverride").joinToString(" "))
                put("portsOverride", meta.getJSONArray("portsOverride"))
            }
            if (!meta.isNull("defaultOpenPort")) {
                val port = meta.getString("defaultOpenPort")
                require((port.removeSuffix("/tcp").toIntOrNull() ?: 0) in 1..65535)
                put("defaultOpenPort", port)
            }
        }
}

/** Called with the volume lock. Move only fresh payloads, preserving aliases within this backup. */
internal fun VolumeStore.restorePayloads(
    root: File, mounts: List<VolumeMount>, name: String, created: MutableList<String>, transaction: RestoreTransaction,
): List<VolumeMount> {
    require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) && root.list()?.size == mounts.size) {
        "备份挂载数量不匹配"
    }
    mounts.forEachIndexed { index, mount ->
        val path = File(root, index.toString()).toPath()
        require(if (mount.kind == MountKind.FILE) Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            else Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "备份挂载类型不匹配" }
    }
    val volumes = mutableMapOf<String, VolumeMount>()
    val paths = mutableMapOf<String, String>()
    val result = arrayOfNulls<VolumeMount>(mounts.size)
    val sources = linkedMapOf<Int, VolumeMount>()
    // Resolve aliases first so a single durable plan covers every move.
    for (index in mounts.indices.sortedBy { mounts[it].sourcePath.length }) {
        val old = mounts[index]
        result[index] = if (old.sourceKind == MountSource.VOLUME) {
            volumes.getOrPut(old.sourceId) {
                sources[index] = old
                VolumeMount(transaction.source(index, false), old.target)
            }.copy(target = old.target)
        } else {
            val path = old.sourcePath
            val parent = paths.keys.firstOrNull { it == "." || path == it || path.startsWith("$it/") }
            val relative = if (parent == null) {
                sources[index] = old
                transaction.source(index, true).substringAfter(':').also { paths[path] = it }
            } else {
                val suffix = if (path == parent) "" else "/" + path.removePrefix("$parent/")
                paths.getValue(parent) + suffix
            }
            old.copy(sourcePath = relative)
        }
    }
    transaction.prepare(this, sources)
    for ((index, old) in sources) {
        val mapping = old.sourceKind == MountSource.WORKSPACE
        val key = transaction.source(index, mapping)
        val dest = if (mapping) workspace.path(key.substringAfter(':')) else restorePath(key)
        check(Files.notExists(dest.toPath(), LinkOption.NOFOLLOW_LINKS))
        Files.move(File(root, index.toString()).toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        created.add(key)
        if (!mapping) labelRestoredVolume(key, "$name:${old.target}")
    }
    result.requireNoNulls().forEach { source(it) }
    return result.requireNoNulls().toList()
}
