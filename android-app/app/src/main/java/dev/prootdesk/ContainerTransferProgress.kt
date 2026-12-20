package dev.prootdesk

import org.json.JSONObject

/** Bytes of compressed archive data for one stage, never a sum of unrelated work. */
internal data class ContainerTransferProgress(val stage: String, val bytes: Long, val totalBytes: Long? = null)

internal fun JSONObject.archiveProgress(stage: String): ContainerTransferProgress? {
    if (optString("type") != "progress" || optString("stage") != stage) return null
    val bytes = optLong("bytes", -1)
    if (bytes < 0) return null
    return ContainerTransferProgress(stage, bytes, optLong("totalBytes", -1).takeIf { it > 0 && it >= bytes })
}

internal class ArchiveSizeExceeded : IllegalArgumentException("Archive exceeds the transfer limit")
