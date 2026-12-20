package dev.prootdesk

import java.io.File
import java.nio.file.Files
import org.json.JSONObject

/** Local-only facts; independent of pull history and never inferred from directory timestamps. */
internal data class ImageLocalMetadata(
    val addedAt: Long? = null, val downloadBytes: Long? = null, val readable: Boolean = true,
) {
    // Lack of pull evidence only allows a user prompt. It never proves archive origin.
    fun canConfirmArchive(config: JSONObject, hasPullTask: Boolean): Boolean =
        readable && !hasPullTask && downloadBytes == null && !config.has("importedArchive") &&
            config.optString("platform") == "linux/arm64" && config.optString("digest").matches(imageDigest)

    companion object {
        private val imageDigest = Regex("sha256:[a-f0-9]{64}")
        private const val FILE = ".local-image.json"
        private fun json(directory: File): JSONObject {
            val path = File(directory, FILE)
            require(!Files.isSymbolicLink(path.toPath())) { "镜像本地元数据不可为符号链接" }
            if (Files.notExists(path.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return JSONObject()
            require(path.isFile && path.length() <= 65536) { "镜像本地元数据无效" }
            return JSONObject(path.readText())
        }
        private fun decode(j: JSONObject) = ImageLocalMetadata(
            j.optLong("addedAt", -1).takeIf { it > 0 },
            j.optLong("downloadBytes", -1).takeIf { it >= 0 },
            readable = !j.has("downloadBytes") || j.optLong("downloadBytes", -1) >= 0)
        fun read(directory: File): ImageLocalMetadata =
            runCatching { decode(json(directory)) }.getOrDefault(ImageLocalMetadata(readable = false))

        /** Call only after the Engine has verified the committed image. Existing addition time is immutable. */
        fun record(directory: File, downloadBytes: Long? = null, now: Long? = System.currentTimeMillis()) {
            require((now == null || now > 0) && (downloadBytes == null || downloadBytes >= 0))
            val j = json(directory) // Preserve unknown fields, and leave corrupt bytes intact on failure.
            val old = decode(j)
            if (old.addedAt == null && now != null) j.put("addedAt", now)
            if (old.downloadBytes == null && downloadBytes != null) j.put("downloadBytes", downloadBytes)
            val temp = File.createTempFile(".image-local-", ".json", directory)
            try {
                temp.writeText(j.toString())
                check(temp.renameTo(File(directory, FILE))) { "保存镜像本地元数据失败" }
            } finally { temp.delete() }
        }
    }
}
