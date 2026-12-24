package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

internal class MappingSourceUnavailable(message: String) : IllegalArgumentException(message)

data class WorkspaceEntry(val path: String, val kind: MountKind, val bytes: Long?)

/** App-private mapping root. API callers serialize writes with Engine's volumeMutex. */
class WorkspaceStore(home: File, private val isTargetIdle: (File) -> Boolean = { true },
    private val core: suspend (List<String>) -> Unit) {
    val root = File(home.canonicalFile, "mapping-root").also {
        if (!Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(it.toPath())
        require(Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)) { "映射根目录不可用" }
    }
    private val rootKey = Files.readAttributes(root.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    private fun checkRoot() {
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "映射根目录已改变或变成链接" }
        require(rootKey == null || Files.readAttributes(root.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey() == rootKey) { "映射根目录身份已改变，请人工检查" }
    }
    fun path(relative: String): File {
        checkRoot()
        val normalized = MountRules.workspacePath(relative)
        require(!normalized.contains(':')) { "映射来源名称不能含冒号（运行时绑定分隔符）" }
        var current = root
        if (normalized == ".") return current
        val components = normalized.split('/')
        components.forEachIndexed { index, name ->
            current = File(current, name)
            if (Files.exists(current.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current.toPath())) throw MappingSourceUnavailable("来源路径不能经过符号链接：$normalized")
                if (index < components.lastIndex && !Files.isDirectory(current.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw MappingSourceUnavailable("来源父路径不是目录")
                }
            }
        }
        return current
    }
    private fun parents(file: File) {
        val rel = root.toPath().relativize(file.parentFile!!.toPath())
        var current = root.toPath()
        rel.forEach { part ->
            current = current.resolve(part)
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(current, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            require(Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) { "来源父路径不是安全目录" }
        }
    }
    fun existing(relative: String, kind: MountKind): File {
        val file = path(relative)
        val valid = if (kind == MountKind.FILE) Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) else Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!valid) throw MappingSourceUnavailable("映射来源不存在或类型不匹配：${MountRules.workspacePath(relative)}")
        return file
    }
    fun createEmpty(relative: String, kind: MountKind): File {
        val file = path(relative)
        requireOperation(!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS), OperationProblem.MAPPING_EXISTS) { "映射来源已存在，不覆盖" }
        parents(file)
        if (kind == MountKind.FILE) Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        else Files.createDirectory(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        return file
    }
    suspend fun prepare(request: MountRequest, sourceObject: File): Pair<VolumeMount, Boolean> {
        val relative = MountRules.workspacePath(request.sourcePath)
        val file = path(relative)
        var created = false
        try {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (request.copyInitial) {
                    parents(file)
                    created = true
                    core(listOf("mount-init", sourceObject.canonicalPath, MountRules.target(request.target), file.canonicalPath, request.kind.name.lowercase()))
                } else {
                    createEmpty(relative, request.kind)
                    created = true
                }
            }
            existing(relative, request.kind)
            return VolumeMount("", MountRules.target(request.target), MountSource.WORKSPACE, relative, request.kind) to created
        } catch (e: Exception) {
            if (created) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { removeCreated(relative) }.onFailure(e::addSuppressed)
            }
            throw e
        }
    }
    fun removeCreated(relative: String) {
        val target = path(relative)
        check(isTargetIdle(target)) { "workspace映射目标仍有核心进程/IO在收尾；保留路径等待人工检查" }
        SafeFiles.deleteTree(target)
    }
    suspend fun copyFrom(source: File, relative: String, kind: MountKind): File {
        val dest = path(relative)
        requireOperation(!Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS), OperationProblem.MAPPING_EXISTS) { "映射来源已存在，不覆盖" }
        parents(dest)
        core(listOf("copy-path", source.canonicalPath, dest.canonicalPath))
        return existing(relative, kind)
    }
    fun rename(relative: String, destination: String, kind: MountKind) {
        require(MountRules.workspacePath(relative) != "." && MountRules.workspacePath(destination) != ".") { "不能改名映射根目录" }
        val source = existing(relative, kind); val dest = path(destination)
        require(!Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) { "备份目标已存在，不覆盖" }
        parents(dest)
        Files.move(source.toPath(), dest.toPath())
        existing(destination, kind)
    }
    fun entries(directory: String = "."): List<WorkspaceEntry> {
        val folder = existing(directory, MountKind.DIRECTORY)
        return folder.listFiles().orEmpty().mapNotNull { file ->
            when {
                Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS) -> WorkspaceEntry(root.toPath().relativize(file.toPath()).toString(), MountKind.DIRECTORY, null)
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) -> WorkspaceEntry(root.toPath().relativize(file.toPath()).toString(), MountKind.FILE, file.length())
                else -> null
            }
        }.sortedWith(compareBy({ it.kind == MountKind.FILE }, { it.path }))
    }
}
