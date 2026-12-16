package dev.prootdesk

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/** Delete owned trees without following guest links, including read-only image directories. */
object SafeFiles {
    private fun ownerAccess(directory: Path) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return
        // NOFOLLOW belongs on the attribute view too: a guest link must never chmod its host target.
        val view = Files.getFileAttributeView(directory, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: throw IOException("目录文件系统不支持安全权限修复：$directory")
        val permissions = view.readAttributes().permissions().toMutableSet()
        if (permissions.addAll(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))) {
            try { view.setPermissions(permissions) }
            catch (error: java.nio.file.AccessDeniedException) {
                // Some Unix/JDK NOFOLLOW chmod implementations open the directory for
                // reading first, so mode 000 rejects that operation even for its owner.
                // Repair only the same owned, non-link directory in a stopped tree.
                val before = view.readAttributes()
                if (!before.isDirectory || before.isSymbolicLink || before.permissions().contains(PosixFilePermission.OWNER_READ)) throw error
                val direct = Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) ?: throw error
                val current = direct.readAttributes()
                if (Files.isSymbolicLink(directory) || current.fileKey() != before.fileKey()) throw error
                direct.setPermissions(permissions)
                if (Files.isSymbolicLink(directory) || view.readAttributes().fileKey() != before.fileKey()) throw IOException("删除期间目录身份发生改变：$directory", error)
            }
        }
    }
    fun deleteTree(root: File) {
        val path = root.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        ownerAccess(path)
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                ownerAccess(dir)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                // A 000 directory may fail before preVisitDirectory; repair once, then descend.
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                    ownerAccess(file)
                    deleteTree(file.toFile())
                    return FileVisitResult.CONTINUE
                }
                throw exc
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
