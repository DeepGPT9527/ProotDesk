package dev.prootdesk

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal suspend fun awaitProcessExit(p: Process): Int {
    while (p.isAlive) delay(20)
    return p.exitValue() // Never call an unbounded waitFor during cleanup.
}

/** Launches native children and owns per-process stop and pipe cleanup. */
internal class ProcessRuntime(
    private val context: Context,
    private val scope: CoroutineScope,
    private val downloadSettings: DownloadSettings,
    launch: ((ProcessBuilder) -> Process)?,
) {
    private val home = context.filesDir
    // Controlled JVM launchers keep their Process fixture semantics. Real runtime
    // children always use the native owner; Android's destroyForcibly may fall
    // back to destroy, and either method can block while closing a pipe reader.
    private val useRuntimeSupervisor = launch == null
    private val launch: (ProcessBuilder) -> Process = launch ?: { it.start() }
    val native = File(context.applicationInfo.nativeLibraryDir)
    private val ioClosers = ConcurrentHashMap<Process, Deferred<Unit>>()
    private val terminationLocks = ConcurrentHashMap<Process, Mutex>()
    private val runtimeControls = RuntimeControls(home, scope)

    fun supervisors(processes: Collection<Process>) = runtimeControls.supervisors(processes)

    fun ioClosed(p: Process) = ioClosers[p]?.isCompleted != false
    fun forgetIo(p: Process) {
        ioClosers.remove(p)
        terminationLocks.remove(p)
    }

    fun launchCore(args: List<String>, env: Map<String, String>) =
        launch(builder(listOf(File(native, "libcore.so").path) + args, env))

    private fun baseEnv(): Map<String, String> {
        val compat = File(home, "compatlib").apply { mkdirs() }
        synchronized(this) {
            val talloc = File(compat, "libtalloc.so.2")
            if (!talloc.exists()) File(native, "libtalloc.so").copyTo(talloc)
        }
        return mapOf("PROOT_TMP_DIR" to context.cacheDir.path, "PROOT_NO_SECCOMP" to "1",
            "PROOT_LOADER" to File(native, "libproot-loader.so").path,
            "PROOT_LOADER_32" to File(native, "libproot-loader32.so").path,
            "LD_LIBRARY_PATH" to "${compat.path}:${native.path}", "PROOTDESK_DNS" to "223.5.5.5")
    }

    private fun builder(argv: List<String>, env: Map<String, String> = emptyMap()) = ProcessBuilder(argv).redirectErrorStream(true).apply {
        environment().clear(); environment().putAll(env); environment().putAll(baseEnv())
        if (argv.firstOrNull()?.endsWith("libcore.so") == true) {
            environment()["PROOTDESK_MIRRORS"] = JSONArray(downloadSettings.mirrors.value).toString()
            environment()["PROOTDESK_CACHE"] = File(home, "download-cache").path
            val families = downloadSettings.ipFamilies.value
            environment()["PROOTDESK_IPV4"] = if (families.ipv4) "1" else "0"
            environment()["PROOTDESK_IPV6"] = if (families.ipv6) "1" else "0"
        }
    }

    fun launchRuntime(id: String, args: List<String>, env: Map<String, String>): Process {
        if (!useRuntimeSupervisor) return launch(builder(args, env))
        return runtimeControls.launch(id) { control ->
            launch(builder(listOf(File(native, "libcore.so").path, "process-run", control.path, "--") + args, env))
        }
    }

    fun requestRuntimeStop(p: Process) = runtimeControls.stop(p)
    fun releaseRuntime(p: Process) {
        forgetIo(p)
        runtimeControls.release(p)
    }

    fun remaining(deadline: Long): Long = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1)
    suspend fun closeProcessIo(p: Process) {
        val closing = ioClosers.computeIfAbsent(p) {
            scope.async(Dispatchers.IO) {
                runInterruptible {
                    // Close raw process streams, not a BufferedReader monitor that
                    // may be held by the blocked reader on another thread.
                    runCatching { p.inputStream.close() }
                    runCatching { p.errorStream.close() }
                    runCatching { p.outputStream.close() }
                }
            }
        }
        check(withTimeoutOrNull(400) { closing.join(); true } == true) { "关闭进程IO未完成" }
    }

    suspend fun drainReader(p: Process, reader: Job?, eofWaitMs: Long = 150) {
        if (reader == null) return
        if (withTimeoutOrNull(eofWaitMs) { reader.join(); true } != true) {
            closeProcessIo(p)
            // Closing a held descriptor can itself deliver EOF. Preserve the pending
            // exec result before resorting to cancellation of a stuck reader.
            if (withTimeoutOrNull(150) { reader.join(); true } == true) return
            reader.cancel()
            check(withTimeoutOrNull(450) { reader.join(); true } == true) { "进程已结束，但读取IO尚未收尾" }
        }
    }

    suspend fun terminate(p: Process, deadline: Long = System.nanoTime() + 2_500_000_000L) {
        check(withTimeoutOrNull(remaining(deadline)) {
            terminationLocks.computeIfAbsent(p) { Mutex() }.withLock {
                val request = requestRuntimeStop(p)
                if (request != null) {
                    // Never destroy the supervisor: its exit is the kernel-backed
                    // confirmation that its complete descendant tree was reaped.
                    request.await()
                    while (p.isAlive) delay(10)
                } else {
                    // Core operations and controlled JVM fixtures retain the old
                    // bounded Process fallback. No real runtime takes this path.
                    suspend fun signal(force: Boolean) {
                        val sending = scope.async(Dispatchers.IO) { runInterruptible { if (force) p.destroyForcibly() else p.destroy(); Unit } }
                        if (withTimeoutOrNull(250) { sending.await(); true } != true) sending.cancel()
                    }
                    suspend fun exitedWithin(ms: Long): Boolean {
                        val end = minOf(deadline, System.nanoTime() + ms * 1_000_000L)
                        while (p.isAlive && System.nanoTime() < end) delay(10)
                        return !p.isAlive
                    }
                    if (p.isAlive) {
                        signal(false)
                        if (!exitedWithin(200)) { signal(true); exitedWithin(600) }
                    }
                }
                check(!p.isAlive) { "进程强制停止未确认；不会报告已停止或删除" }
                p.exitValue()
            }
            true
        } == true) { "进程树停止/回收未确认；保留运行归属，可重试停止" }
    }
}
