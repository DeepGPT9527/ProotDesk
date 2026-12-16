package dev.prootdesk

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Removes only the existing task JSON; callers publish rows after this succeeds. */
internal class UpgradeTaskStore(
    private val root: File,
    private val deleteRecord: (File) -> Boolean = { it.delete() },
) {
    fun remove(task: UpgradeTask, active: Boolean) {
        UpgradeTaskPolicy.requireDeletable(task, active)
        require(task.id.matches(Regex("[A-Za-z0-9-]{1,64}"))) { "Invalid object ID" }
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "升级记录目录不安全" }
        val file = File(root, "${task.id}.json")
        // Only NoSuchFileException proves absence; unreadable files must remain visible as errors.
        val info = attributes(file) ?: return
        require(info.isRegularFile) { "升级记录不是安全普通文件" }
        if (!deleteRecord(file) || attributes(file) != null) {
            throw IOException("删除升级记录失败；记录仍保留，请重试")
        }
    }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }
}
