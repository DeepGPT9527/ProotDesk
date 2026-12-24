package dev.prootdesk

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject

const val MCP_TRANSFER_CHUNK = 262144
const val MCP_TRANSFER_MAX = 536870912L
const val MCP_TRANSFER_QUOTA = 1073741824L
const val MCP_TRANSFER_TTL_MS = 15 * 60 * 1000L

internal class TransferUnavailable : IllegalStateException("Transfer unavailable")

/** Only random in-memory handles address this private store; callers never supply a filename, Android URI or hostPath. */
class McpTransferStore(private val root: File, private val onJobChange: () -> Unit = {}, private val now: () -> Long = System::currentTimeMillis) {
    private val jobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
    private class Transfer(val id: String, val file: File, val direction: String, val expectedSize: Long, val expectedSha: String?, var touched: Long) {
        var state = if (direction == "upload") "UPLOADING" else "EXPORTING"
        var size = 0L
        var sha256: String? = null
        var imageId: String? = null
        var containerId: String? = null
        var progress: ContainerTransferProgress? = null
        var failure: String? = null
        var job: Job? = null
        var reserved = expectedSize
        var stream: java.io.Closeable? = null
        val digest = MessageDigest.getInstance("SHA-256")
    }
    private val rows = LinkedHashMap<String, Transfer>()
    init {
        root.mkdirs(); require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Unsafe MCP transfer directory" }
        // No transfers survive App restart. Sweep only generated filenames in MCP's own private directory, never follow symlinks.
        root.listFiles().orEmpty().filter { it.name.matches(Regex("[a-f0-9-]{36}\\.part")) }.forEach {
            require(it.parentFile?.canonicalFile == root.canonicalFile)
            if (!Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(it.toPath())
        }
    }
    private fun row(id: String): Transfer = rows[id]?.also { it.touched = now() } ?: throw TransferUnavailable()
    private fun new(direction: String, size: Long, sha: String?): Transfer {
        expire()
        requireOperation(size in 0..MCP_TRANSFER_MAX && rows.values.sumOf { it.reserved } + size <= MCP_TRANSFER_QUOTA, OperationProblem.QUOTA) { "Transfer quota exceeded" }
        // Retain FAILED for status polling until the slot is needed by a new request.
        if (rows.size >= 4) rows.values.firstOrNull { it.state == "FAILED" && it.reserved == 0L }?.let { remove(it.id) }
        requireOperation(rows.size < 4, OperationProblem.HANDLE_LIMIT) { "Transfer handle limit" }
        val id = UUID.randomUUID().toString()
        val file = File(root, "$id.part")
        Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close()
        file.setReadable(false, false); file.setReadable(true, true); file.setWritable(false, false); file.setWritable(true, true)
        return Transfer(id, file, direction, size, sha, now()).also { rows[id] = it }
    }
    @Synchronized fun beginUpload(size: Long, sha256: String): JSONObject {
        requireOperation(sha256.matches(Regex("[a-f0-9]{64}")), OperationProblem.INVALID_DIGEST) { "Lowercase SHA256 required" }
        return json(new("upload", size, sha256))
    }
    @Synchronized fun append(id: String, offset: Long, dataBase64: String): JSONObject {
        require(dataBase64.length <= 349528)
        val data = Base64.getDecoder().decode(dataBase64)
        require(data.size in 1..MCP_TRANSFER_CHUNK)
        val r = row(id)
        requireOperation(r.state == "UPLOADING" && offset == r.size && r.size + data.size <= r.expectedSize,
            OperationProblem.UPLOAD_OFFSET) { "Offset mismatch or upload sealed; query status before retrying" }
        return staging(r) {
            require(Files.isRegularFile(r.file.toPath(), LinkOption.NOFOLLOW_LINKS) && r.file.length() == r.size)
            Files.newOutputStream(r.file.toPath(), StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { it.write(data) }
            r.digest.update(data); r.size += data.size
            json(r)
        }
    }
    // Invalid offsets and incomplete uploads are retryable. Once staging I/O or final
    // verification fails, the partial archive and digest must never be reused.
    private inline fun <T> staging(r: Transfer, action: () -> T): T = try { action() }
    catch (e: Exception) {
        runCatching { failed(r.id, e) }.onFailure { e.addSuppressed(it) }
        throw e
    }
    internal data class SealedUpload(val stream: InputStream, val size: Long)

    /** Verify full declared size and incremental digest before any Engine import effect. */
    @Synchronized fun sealForImport(id: String): InputStream = sealForImportWithSize(id).stream

    @Synchronized internal fun sealForImportWithSize(id: String, requireNonEmpty: Boolean = false): SealedUpload {
        val r = row(id)
        requireOperation(r.direction == "upload" && r.state == "UPLOADING", OperationProblem.UPLOAD_OFFSET) { "Upload unavailable or sealed" }
        requireOperation(r.size == r.expectedSize, OperationProblem.UPLOAD_INCOMPLETE) { "Upload incomplete" }
        if (requireNonEmpty) require(r.size > 0)
        val stream = staging(r) {
            val hash = r.digest.digest().joinToString("") { "%02x".format(it) }
            requireOperation(MessageDigest.isEqual(hash.toByteArray(), r.expectedSha!!.toByteArray()), OperationProblem.DIGEST_MISMATCH) { "Transfer digest mismatch" }
            require(Files.isRegularFile(r.file.toPath(), LinkOption.NOFOLLOW_LINKS) && r.file.length() == r.size)
            Files.newInputStream(r.file.toPath()).also { r.stream = it; r.sha256 = hash; r.state = "IMPORTING" }
        }
        return SealedUpload(stream, r.size)
    }
    @Synchronized fun beginExport(): JSONObject = json(new("download", MCP_TRANSFER_MAX, null))
    /** Bounded output implements quota even if Engine attempts to produce an oversized archive. */
    @Synchronized fun exportOutput(id: String): OutputStream {
        val r = row(id); require(r.direction == "download" && r.state == "EXPORTING")
        val raw = staging(r) { Files.newOutputStream(r.file.toPath(), StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING) }
        return object : OutputStream() {
            override fun write(value: Int) { write(byteArrayOf(value.toByte()), 0, 1) }
            override fun write(bytes: ByteArray, off: Int, len: Int) = synchronized(this@McpTransferStore) {
                require(r.state == "EXPORTING")
                if (r.size + len > MCP_TRANSFER_MAX) throw ArchiveSizeExceeded()
                raw.write(bytes, off, len); r.digest.update(bytes, off, len); r.size += len; r.touched = now()
            }
            override fun flush() = raw.flush()
            override fun close() = raw.close()
        }.also { r.stream = it }
    }
    @Synchronized fun attachJob(id: String, job: Job) {
        row(id).job = job; jobs.add(job)
        job.invokeOnCompletion { jobs.remove(job); runCatching(onJobChange) }
    }
    @Synchronized internal fun report(id: String, event: ContainerTransferProgress) {
        val r = rows[id] ?: return
        if (r.state != "EXPORTING" && r.state != "IMPORTING") return
        val stages = if (r.direction == "download") listOf("pack", "write") else listOf("read", "unpack", "publish")
        val old = r.progress
        if (event.bytes < 0 || event.stage !in stages) return
        if (old != null && (stages.indexOf(old.stage) > stages.indexOf(event.stage) ||
                (old.stage == event.stage && old.bytes > event.bytes))) return
        r.progress = event
    }

    @Synchronized fun complete(id: String, imageId: String? = null, containerId: String? = null) {
        val r = rows[id] ?: return
        if (r.state != "EXPORTING" && r.state != "IMPORTING") return
        r.stream = null; r.job = null; r.touched = now(); r.imageId = imageId; r.containerId = containerId
        if (r.direction == "download") { r.sha256 = r.digest.digest().joinToString("") { "%02x".format(it) }; r.state = "READY" }
        else {
            r.state = "DONE"
            // The import already committed. A cleanup error must not suggest retrying it.
            runCatching { releaseStaging(r) }
        }
    }
    private fun releaseStaging(r: Transfer) {
        Files.deleteIfExists(r.file.toPath())
        r.reserved = 0L
    }
    @Synchronized fun failed(id: String, cause: Exception? = null) {
        val r = rows[id] ?: return
        if (r.state == "DONE" || r.state == "READY") return
        r.state = "FAILED"; r.touched = now()
        // No raw exception text, host paths or archive entries are returned to clients.
        r.failure = cause?.mcpHint() ?: when {
            cause != null && fileErrorHint(cause) == R.string.files_space -> "Free up storage on the device before retrying."
            cause != null && fileErrorHint(cause) == R.string.files_denied -> "Check read and write access before retrying."
            r.progress?.stage == "publish" -> "Check the container name, available storage and active workspace mappings."
            r.progress?.stage == "unpack" -> "Check the ProotDesk container backup format and available storage."
            else -> "Check transfer size, digest, available storage and app logs."
        }
        runCatching { r.stream?.close() }
        r.stream = null; r.job = null
        releaseStaging(r)
    }
    @Synchronized fun status(id: String): JSONObject = json(row(id))
    @Synchronized fun read(id: String, offset: Long, maxBytes: Int): JSONObject {
        require(offset >= 0 && maxBytes in 1..MCP_TRANSFER_CHUNK)
        val r = row(id)
        requireOperation(r.direction == "download" && r.state == "READY" && offset <= r.size,
            OperationProblem.DOWNLOAD_OFFSET) { "Download not ready or offset invalid" }
        require(Files.isRegularFile(r.file.toPath(), LinkOption.NOFOLLOW_LINKS))
        val bytes = ByteArray(minOf(maxBytes.toLong(), r.size - offset).toInt())
        RandomAccessFile(r.file, "r").use { it.seek(offset); it.readFully(bytes) }
        return JSONObject().put("transferId", id).put("offset", offset).put("nextOffset", offset + bytes.size)
            .put("dataBase64", Base64.getEncoder().encodeToString(bytes)).put("eof", offset + bytes.size == r.size)
    }
    @Synchronized fun remove(id: String) {
        val r = rows.remove(id) ?: return
        r.state = "CANCELLED"; r.job?.cancel(); runCatching { r.stream?.close() }; Files.deleteIfExists(r.file.toPath())
    }
    // One undeletable file must not leave the other handles or jobs usable after a policy change.
    private fun removeAll(ids: List<String>) {
        var first: Exception? = null
        for (id in ids) {
            try { remove(id) } catch (failure: Exception) { if (first == null) first = failure }
        }
        first?.let { throw it }
    }
    @Synchronized fun expire() { removeAll(rows.values.filter { now() - it.touched > MCP_TRANSFER_TTL_MS }.map { it.id }) }
    @Synchronized fun closeAll() { removeAll(rows.keys.toList()) }
    fun activeJobs(): Int = jobs.count { !it.isCompleted }
    private fun json(r: Transfer) = JSONObject().put("transferId", r.id).put("direction", r.direction).put("state", r.state)
        .put("size", r.size).put("expectedSize", if (r.direction == "upload") r.expectedSize else JSONObject.NULL)
        .put("sha256", r.sha256 ?: JSONObject.NULL).put("imageId", r.imageId ?: JSONObject.NULL)
        .put("containerId", r.containerId ?: JSONObject.NULL).put("error", r.failure ?: JSONObject.NULL)
        .put("stage", r.progress?.stage ?: JSONObject.NULL)
        .put("stageBytes", r.progress?.bytes ?: JSONObject.NULL)
        .put("stageTotalBytes", r.progress?.totalBytes ?: JSONObject.NULL)
        .put("maxChunkBytes", MCP_TRANSFER_CHUNK).put("expiresAfterIdleMs", MCP_TRANSFER_TTL_MS)
}
