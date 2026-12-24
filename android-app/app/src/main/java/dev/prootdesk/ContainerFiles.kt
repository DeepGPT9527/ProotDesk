package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.ArrayDeque

// Keep these bounds in sync with core-go/files_ops.go (fs-list).
internal const val FILE_LIST_DEFAULT_LIMIT = 100
internal const val FILE_LIST_MAX_LIMIT = 500

// Public DTOs contain guest paths only; never expose resolved Android host paths.
data class ContainerFileEntry(val name: String, val path: String, val kind: String, val size: Long,
    val mode: String, val modifiedMs: Long, val mounted: Boolean, internal val identity: String = "")
data class ContainerFileListing(val path: String, val entries: List<ContainerFileEntry>, val total: Int, val nextOffset: Int?, val skippedNonUtf8: Int = 0)
data class FileReadResult(val dataBase64: String, val text: String?, val size: Long, val sha256: String, val truncated: Boolean)

internal fun ContainerFileListing.appendPage(page: ContainerFileListing): ContainerFileListing {
    if (page.path != path || page.total != total || page.skippedNonUtf8 != skippedNonUtf8) {
        throw BrowserFileFailure(R.string.files_changed)
    }
    val paths = entries.mapTo(HashSet()) { it.path }
    if (page.entries.any { !paths.add(it.path) }) throw BrowserFileFailure(R.string.files_changed)
    return page.copy(entries = entries + page.entries)
}

internal data class FileMount(val source: File, val target: String, val kind: MountKind)
/** Snapshot constructed only under Engine's container/volume locks from validated sources. */
internal class ContainerNamespace(val rootfs: File, val mounts: List<FileMount>) {
    init {
        require(Files.isDirectory(rootfs.toPath(), LinkOption.NOFOLLOW_LINKS)) { "容器 rootfs 不是安全目录" }
        require(rootfs.canonicalFile == rootfs.absoluteFile) { "rootfs 路径必须已规范化" }
        mounts.forEach {
            require(it.source.canonicalFile == it.source.absoluteFile)
            require(if (it.kind == MountKind.FILE) Files.isRegularFile(it.source.toPath(), LinkOption.NOFOLLOW_LINKS)
                else Files.isDirectory(it.source.toPath(), LinkOption.NOFOLLOW_LINKS)) { "映射来源类型不匹配" }
            require(guestPath(it.target) == it.target && it.target != "/")
        }
    }
    fun json(): JSONObject = JSONObject().put("rootfs", rootfs.path).put("mounts", JSONArray().apply {
        mounts.forEach { put(JSONObject().put("source", it.source.path).put("target", it.target).put("kind", it.kind.name.lowercase())) }
    })
    companion object {
        fun guestPath(raw: String): String {
            requireOperation(raw.startsWith("/") && raw.length <= 4096 && !raw.contains('\u0000') && !raw.contains('\\'), OperationProblem.INVALID_PATH) { "文件路径必须是容器内绝对路径" }
            val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
            requireOperation(parts.none { it == ".." || it.contains('\n') || it.contains('\r') }, OperationProblem.INVALID_PATH) { "文件路径不能包含上级路径或换行" }
            val path = "/" + parts.joinToString("/")
            requireOperation(listOf("/dev", "/proc", "/sys").none { path == it || path.startsWith("$it/") }, OperationProblem.PROTECTED_PATH) { "系统虚拟路径不受文件管理器支持" }
            return path
        }
    }
    private fun resolveHost(guest: String): File {
        val mount = mounts.filter { guest == it.target || guest.startsWith("${it.target}/") }.maxByOrNull { it.target.length }
        if (mount != null) {
            require(mount.kind != MountKind.FILE || guest == mount.target) { "文件映射不是目录" }
            val suffix = guest.removePrefix(mount.target).trimStart('/')
            return if (suffix.isEmpty()) mount.source else File(mount.source, suffix)
        }
        return if (guest == "/") rootfs else File(rootfs, guest.removePrefix("/"))
    }
    /** Shell check follows links in the GUEST namespace, not File.canonicalFile.
     * An absolute /bin/busybox link is resolved beneath rootfs/mounts, never /bin on Android. */
    fun requireShell(raw: String): String {
        val requested = guestPath(raw)
        var todo = ArrayDeque(requested.removePrefix("/").split('/').filter { it.isNotEmpty() })
        val resolved = mutableListOf<String>(); var links = 0
        while (todo.isNotEmpty()) {
            val component = todo.removeFirst()
            if (component == "." || component.isEmpty()) continue
            if (component == "..") { require(resolved.isNotEmpty()) { "shell 链接超出容器根" }; resolved.removeAt(resolved.lastIndex); continue }
            val guest = guestPath("/" + (resolved + component).joinToString("/"))
            val host = resolveHost(guest)
            val attrs = try { Files.readAttributes(host.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
            catch (e: java.nio.file.NoSuchFileException) {
                if (todo.isNotEmpty() && mounts.any { it.target.startsWith("$guest/") }) { resolved.add(component); continue }
                throw ShellUnavailable(ShellProblem.MISSING, e)
            }
            catch (e: Exception) { throw IllegalArgumentException("容器没有可用 shell $requested；不会自动安装软件包", e) }
            if (attrs.isSymbolicLink) {
                require(++links <= 40) { "shell 链接循环" }
                val target = Files.readSymbolicLink(host.toPath()).toString()
                require(!target.contains('\u0000') && !target.contains('\\'))
                if (target.startsWith('/')) resolved.clear()
                todo = ArrayDeque(target.split('/').filter { it.isNotEmpty() } + todo.toList())
            } else {
                if (todo.isNotEmpty()) require(attrs.isDirectory) { "shell 路径中有非目录" }
                else {
                    if (!attrs.isRegularFile) throw ShellUnavailable(ShellProblem.NOT_EXECUTABLE)
                    val permissions = Files.getPosixFilePermissions(host.toPath(), LinkOption.NOFOLLOW_LINKS)
                    if (permissions.none { it in setOf(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE) }) {
                        throw ShellUnavailable(ShellProblem.NOT_EXECUTABLE)
                    }
                }
                resolved.add(component)
            }
        }
        require(resolved.isNotEmpty()) { "shell 不能是根目录" }
        return requested
    }
    fun requireMutation(raw: String, protectMountRoots: Boolean = true): String {
        val path = guestPath(raw)
        requireOperation(path != "/" && (!protectMountRoots || mounts.none { it.target == path }), OperationProblem.PROTECTED_PATH) { "不能修改根目录或映射根" }
        return path
    }
}

// Stable reasons for the two known pre-launch failures. Never expose host paths to MCP.
internal enum class ShellProblem(val description: String) {
    MISSING("The requested shell was not found in this container. Choose an installed shell."),
    NOT_EXECUTABLE("The requested shell is not an executable file. Choose an executable shell."),
}
internal class ShellUnavailable(val problem: ShellProblem, cause: Throwable? = null) :
    IllegalArgumentException(problem.description, cause)
