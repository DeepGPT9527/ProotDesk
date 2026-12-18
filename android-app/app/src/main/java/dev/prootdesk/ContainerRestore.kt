package dev.prootdesk

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID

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
internal suspend fun VolumeStore.restorePayloads(
    root: File, mounts: List<VolumeMount>, name: String, created: MutableList<String>,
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
    // Install the outermost mapping first so /dir and /dir/file still share one tree.
    for (index in mounts.indices.sortedBy { mounts[it].sourcePath.length }) {
        val old = mounts[index]
        val payload = File(root, index.toString())
        val restored = if (old.sourceKind == MountSource.VOLUME) {
            volumes[old.sourceId]?.copy(target = old.target) ?: run {
                if (old.target == "/") require(!payload.list().isNullOrEmpty()) { "系统卷为空" }
                val prepared = prepare(listOf(MountRequest(old.target, copyInitial = old.target == "/")), root, name, restoring = true)
                created.addAll(prepared.created)
                val fresh = prepared.mounts.single()
                val dest = directory(fresh.sourceId)
                Files.delete(dest.toPath())
                Files.move(payload.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
                volumes[old.sourceId] = fresh
                fresh
            }
        } else {
            val path = old.sourcePath
            val parent = paths.keys.firstOrNull { it == "." || path == it || path.startsWith("$it/") }
            val relative = if (parent == null) {
                val fresh = "restore-" + UUID.randomUUID()
                Files.move(payload.toPath(), workspace.path(fresh).toPath())
                created.add("workspace:$fresh")
                paths[path] = fresh
                fresh
            } else {
                val suffix = if (path == parent) "" else "/" + path.removePrefix("$parent/")
                paths.getValue(parent) + suffix
            }
            workspace.existing(relative, old.kind)
            old.copy(sourcePath = relative)
        }
        result[index] = restored
    }
    return result.requireNoNulls().toList()
}
