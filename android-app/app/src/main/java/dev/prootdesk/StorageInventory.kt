package dev.prootdesk

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal data class StorageEntry(val label: String, val bytes: Long)
internal data class StorageGroup(val key: String, val bytes: Long, val entries: List<StorageEntry> = emptyList())
internal data class CacheBlob(val digest: String, val bytes: Long, val modified: FileTime, val key: Any)
internal data class CacheDirectory(val cacheKey: Any, val sha256Key: Any)
internal data class CachePreview(val files: List<CacheBlob>, val directory: CacheDirectory? = null) {
    val bytes = files.fold(0L) { total, file -> total.plusSize(file.bytes) }
}
internal data class StorageReport(
    val availableBytes: Long,
    val groups: List<StorageGroup>,
    val cleanup: CachePreview,
    val incomplete: Boolean,
) {
    val appBytes = groups.fold(0L) { total, group -> total.plusSize(group.bytes) }
}

private fun Long.plusSize(size: Long) = this + size.coerceIn(0, Long.MAX_VALUE - this)
internal class CacheBusy : IllegalStateException()
internal class CacheChanged : IllegalStateException()

internal object StorageInventory {
    private val directories = linkedMapOf("containers" to "containers", "images" to "images",
        "volumes" to "volumes", "mappings" to "mapping-root", "cache" to "download-cache")
    private val digest = Regex("[0-9a-f]{64}")

    /** Walk without following links, including links at the top of a category. */
    fun scan(home: File, availableBytes: Long, tasks: List<PullTask>, checkActive: () -> Unit = {}): StorageReport {
        val seen = HashSet<Any>()
        var incomplete = false
        fun measure(path: Path): Long {
            var bytes = 0L
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    if (attrs.isRegularFile && attrs.size() > 0 && attrs.fileKey()?.let { seen.add(it) } != false) {
                        bytes = bytes.plusSize(attrs.size())
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    incomplete = true
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) incomplete = true
                    return FileVisitResult.CONTINUE
                }
            })
            return bytes
        }
        val roots = home.listFiles() ?: throw IOException()
        val groups = directories.map { (key, directory) ->
            val root = File(home, directory)
            val children = when {
                Files.notExists(root.toPath(), NOFOLLOW_LINKS) -> emptyArray()
                !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) -> { incomplete = true; emptyArray() }
                else -> root.listFiles() ?: run { incomplete = true; emptyArray() }
            }
            val entries = children.sortedBy { it.name }.map { StorageEntry(it.name, measure(it.toPath())) }
                .sortedByDescending { it.bytes }
            StorageGroup(key, entries.fold(0L) { sum, entry -> sum.plusSize(entry.bytes) }, entries)
        }
        val other = roots.filterNot { it.name in directories.values }
            .fold(0L) { total, file -> total.plusSize(measure(file.toPath())) }
        return StorageReport(availableBytes.coerceAtLeast(0), groups + StorageGroup("other", other),
            preview(home, tasks), incomplete)
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: IOException) { null }

    private fun directoryIdentity(root: Path): CacheDirectory? {
        fun key(path: Path) = attributes(path)?.takeIf { it.isDirectory }?.fileKey()
        return CacheDirectory(key(root.parent) ?: return null, key(root) ?: return null)
    }

    private fun blob(root: Path, name: String): CacheBlob? {
        if (!digest.matches(name) || !Files.notExists(root.resolve("$name.part"), NOFOLLOW_LINKS)) return null
        val attrs = attributes(root.resolve(name))?.takeIf { it.isRegularFile } ?: return null
        // Without an identity key, a same-size replacement can look identical.
        return CacheBlob(name, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey() ?: return null)
    }

    /** Native .lock files are persistent inodes. Keep .part files and complete layers of resumable tasks. */
    fun preview(home: File, tasks: List<PullTask>): CachePreview {
        val protected = tasks.asSequence().filter { it.state != PullState.DONE }
            .flatMap { it.layers.asSequence() }.map { it.digest.removePrefix("sha256:") }.toHashSet()
        val root = File(home, "download-cache/sha256").toPath()
        val identity = directoryIdentity(root) ?: return CachePreview(emptyList())
        val blobs = root.toFile().list().orEmpty().mapNotNull { name ->
            if (name in protected) null else blob(root, name)
        }
        if (directoryIdentity(root) != identity) return CachePreview(emptyList())
        return CachePreview(blobs.sortedBy { it.digest }, identity)
    }

    /** Engine gates new pulls until deletion finishes. API 26 has no portable
     * directory-relative unlink outside SecureDirectoryStream. Providers without
     * that interface fail closed. A same-name inode replacement between the
     * final relative identity check and deleteFile remains a very small race. */
    fun clear(home: File, tasks: List<PullTask>, expected: CachePreview,
        beforeIdentityCheck: (String) -> Unit = {}, beforeDelete: (String) -> Unit = {}): Long {
        val current = preview(home, tasks)
        if (current != expected) throw CacheChanged()
        val root = File(home, "download-cache/sha256").toPath()
        if (directoryIdentity(root) != current.directory) throw CacheChanged()
        Files.newDirectoryStream(root).use { opened ->
            val directory = opened as? SecureDirectoryStream<Path> ?: throw CacheChanged()
            val handleView = directory.getFileAttributeView(BasicFileAttributeView::class.java) ?: throw CacheChanged()
            if (handleView.readAttributes().fileKey() != current.directory?.sha256Key) throw CacheChanged()
            current.files.forEach { candidate ->
                beforeIdentityCheck(candidate.digest)
                if (directoryIdentity(root) != current.directory) throw CacheChanged()
                val name = root.fileSystem.getPath(candidate.digest)
                val blobView = directory.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                    ?: throw CacheChanged()
                val attrs = try { blobView.readAttributes() } catch (_: NoSuchFileException) { throw CacheChanged() }
                val partView = directory.getFileAttributeView(root.fileSystem.getPath(candidate.digest + ".part"),
                    BasicFileAttributeView::class.java, NOFOLLOW_LINKS) ?: throw CacheChanged()
                val partExists = try { partView.readAttributes(); true } catch (_: NoSuchFileException) { false }
                if (partExists || !attrs.isRegularFile || attrs.fileKey() != candidate.key || attrs.size() != candidate.bytes ||
                    attrs.lastModifiedTime() != candidate.modified || directoryIdentity(root) != current.directory ||
                    handleView.readAttributes().fileKey() != current.directory?.sha256Key) throw CacheChanged()
                // Deliberately after all path and handle checks. Replacing the path
                // after this point cannot redirect deletion away from this handle.
                beforeDelete(candidate.digest)
                directory.deleteFile(name)
            }
        }
        return current.bytes
    }
}
