package dev.prootdesk

import java.io.File
import java.nio.file.Files

/** Removes only a clone's uniquely named temp dir, after Engine confirms its core process is reaped. */
internal object CloneStagingCleanup {
    fun removeFor(containerRoot: File, containerId: String, creating: Boolean = false) {
        require(containerId.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "无效容器ID" }
        val requestedRoot = containerRoot.absoluteFile
        require(Files.isDirectory(requestedRoot.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(requestedRoot.toPath())) { "容器根目录不可安全访问" }
        val root = requestedRoot.canonicalFile
        require(Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(root.toPath())) { "容器根目录不可安全访问" }
        val target = if (creating) ".creating-$containerId" else containerId
        val prefix = ".staging-clone-$target-"
        val entries = root.listFiles() ?: error("无法枚举容器暂存目录")
        entries.filter { it.name.startsWith(prefix) }.forEach { candidate ->
            require(candidate.absoluteFile.parentFile == root) { "clone暂存目录越界" }
            if (Files.isSymbolicLink(candidate.toPath())) Files.delete(candidate.toPath())
            else SafeFiles.deleteTree(candidate)
        }
    }
}
