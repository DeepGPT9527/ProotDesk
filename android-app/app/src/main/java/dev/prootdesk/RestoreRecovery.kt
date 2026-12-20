package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal data class RestoreReview(
    val id: String, val state: State, val removable: List<String> = emptyList(),
    val retained: Int = 0, val snapshot: String = "",
) {
    enum class State { TEMP, UNPUBLISHED, PUBLISHED, BLOCKED }
}

private fun File.attributes() = Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
private fun File.absent() = Files.notExists(toPath(), NOFOLLOW_LINKS)

/**
 * Publication moves stage out of the private transaction directory in one rename.
 * Plan every destination before moving the first payload. No paths from the archive
 * or user-supplied filenames are used to derive cleanup targets.
 */
internal class RestoreTransaction(home: File, val id: String) {
    init { require(UUID.fromString(id).toString() == id) }
    // Android can alias /data/user/0 to /data/data. Resolve only the OS-provided
    // filesDir so the core can still reject links in every managed child path.
    private val appFiles = home.canonicalFile
    val work = File(appFiles, "transfers/restore-$id")
    val stage = File(work, "stage")
    private val record = File(work, "plan.json")
    private val owner = File(appFiles, "containers")
    private val target = File(owner, id)
    private fun managed() {
        check(work.parentFile!!.attributes().isDirectory && work.attributes().isDirectory)
    }
    fun begin() {
        val transfers = work.parentFile!!
        if (transfers.absent()) {
            try { Files.createDirectory(transfers.toPath()) }
            catch (_: java.nio.file.FileAlreadyExistsException) { /* Another transfer won. */ }
        }
        check(transfers.attributes().isDirectory)
        Files.createDirectory(work.toPath())
    }
    fun source(index: Int, workspace: Boolean): String {
        require(index in 0 until 512)
        return if (workspace) "workspace:restore-$id-$index" else "restore-$id-$index"
    }

    fun prepare(store: VolumeStore, sources: Map<Int, VolumeMount>) {
        managed()
        check(record.absent() && target.absent())
        Files.createDirectory(stage.toPath())
        val entries = JSONArray()
        for ((index, mount) in sources) {
            val mapping = mount.sourceKind == MountSource.WORKSPACE
            val key = source(index, mapping)
            check(destination(store, key).absent())
            val payload = File(work, "payload/mounts/$index")
            entries.put(JSONObject().put("index", index).put("mapping", mapping)
                .put("identity", payload.attributes().fileKey()?.toString().orEmpty()))
        }
        val data = JSONObject().put("version", 1).put("id", id).put("sources", entries)
            .put("stage", stage.attributes().fileKey()?.toString().orEmpty())
        val tmp = File(work, "plan.tmp")
        tmp.outputStream().use { it.write(data.toString().toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), record.toPath(), ATOMIC_MOVE)
    }

    private fun destination(store: VolumeStore, key: String) =
        if (key.startsWith("workspace:")) store.workspace.path(key.substringAfter(':')) else store.restorePath(key)

    // Use the same checks for preview and approval. Never infer ownership from a name alone.
    fun review(store: VolumeStore): RestoreReview {
        managed()
        check(owner.attributes().isDirectory)
        if (record.absent()) return RestoreReview(id, RestoreReview.State.TEMP)
        check(record.attributes().isRegularFile && record.length() in 1..262144)
        val raw = record.readText()
        val plan = JSONObject(raw)
        check(plan.getInt("version") == 1 && plan.getString("id") == id)
        // After the rename even a subsequently removed/edited container must keep its sources.
        if (stage.absent() || !target.absent()) {
            check(stage.absent())
            return RestoreReview(id, RestoreReview.State.PUBLISHED, snapshot = raw)
        }
        val attrs = stage.attributes()
        check(attrs.isDirectory && attrs.fileKey()?.toString() == plan.getString("stage"))
        val sources = plan.getJSONArray("sources")
        check(sources.length() <= 512)
        val refs = store.allReferences(owner)
        val removable = mutableListOf<String>()
        val indices = mutableSetOf<Int>()
        var retained = 0
        for (i in 0 until sources.length()) {
            val entry = sources.getJSONObject(i)
            val index = entry.getInt("index")
            check(indices.add(index))
            val mapping = entry.getBoolean("mapping")
            val key = source(index, mapping)
            val file = destination(store, key)
            if (file.absent()) continue
            val identity = file.attributes()
            val mount = if (mapping) VolumeMount("", "/data", MountSource.WORKSPACE, key.substringAfter(':'))
                else VolumeMount(key, "/data")
            if (identity.isSymbolicLink || identity.fileKey()?.toString() != entry.getString("identity") ||
                refs.any { mount.overlaps(it) }) retained++
            else removable.add(key)
        }
        return RestoreReview(id, RestoreReview.State.UNPUBLISHED, removable, retained, raw)
    }

    /** Caller holds the volume, runtime and inventory locks and has checked active core targets. */
    fun cleanup(store: VolumeStore, approved: RestoreReview) {
        check(review(store) == approved)
        store.rollback(approved.removable)
        SafeFiles.deleteTree(work)
    }
}

internal fun pendingRestores(home: File, store: VolumeStore, active: Set<String>): List<RestoreReview> {
    val root = File(home, "transfers")
    if (root.absent()) return emptyList()
    if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return listOf(RestoreReview("", RestoreReview.State.BLOCKED))
    val names = root.list() ?: return listOf(RestoreReview("", RestoreReview.State.BLOCKED))
    return names.filter { it.startsWith("restore-") }.sorted().mapNotNull { name ->
        val id = name.removePrefix("restore-")
        if (id in active) return@mapNotNull null
        try { RestoreTransaction(home, id).review(store) }
        catch (_: Exception) { RestoreReview(id, RestoreReview.State.BLOCKED) }
    }
}
