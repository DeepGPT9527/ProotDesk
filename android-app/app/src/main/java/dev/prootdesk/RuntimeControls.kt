package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible

/** Each generation has its own stop channel. A PID is never used for signalling. */
internal class RuntimeControls(private val home: File, private val scope: CoroutineScope) {
    private val channels = ConcurrentHashMap<Process, File>()
    private val requests = ConcurrentHashMap<Process, Deferred<Unit>>()

    fun launch(id: String, start: (File) -> Process): Process {
        val controls = File(home, "runtime/$id").apply { mkdirs() }
        val control = File(controls, "process-${UUID.randomUUID()}.control")
        Files.newOutputStream(control.toPath(), CREATE_NEW).use { }
        try {
            return start(control).also { channels[it] = control }
        } catch (e: Exception) {
            control.delete()
            throw e
        }
    }

    fun stop(process: Process): Deferred<Unit>? {
        val control = channels[process] ?: return null
        // A stalled write is shared. A failed write must not poison later attempts.
        return requests.compute(process) { _, previous ->
            previous?.takeUnless { it.isCancelled } ?: scope.async(Dispatchers.IO) {
                runInterruptible {
                    Files.newOutputStream(control.toPath(), WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
                        .use { it.write("stop\n".toByteArray()) }
                }
            }
        }
    }

    fun release(process: Process) {
        requests.remove(process)
        channels.remove(process)?.let {
            it.delete()
            File(it.path + ".pid").delete()
        }
    }

    fun supervisors(processes: Collection<Process>): Map<Process, Int> {
        val result = mutableMapOf<Process, Int>()
        for (process in processes) {
            if (!process.isAlive) continue
            val control = channels[process] ?: return emptyMap()
            val marker = File(control.path + ".pid").toPath()
            val pid = try {
                if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return emptyMap()
                Files.newInputStream(marker, READ, NOFOLLOW_LINKS).use { input ->
                    val data = ByteArray(12)
                    val n = input.read(data)
                    if (n !in 1..10 || input.read() != -1) return emptyMap()
                    String(data, 0, n, Charsets.US_ASCII).takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()
                }
            } catch (_: Exception) { null }
            if (pid == null || pid <= 0 || !process.isAlive || pid in result.values) return emptyMap()
            result[process] = pid
        }
        return result
    }
}

// Drain the pipe even after a storage failure. Closing it would send SIGPIPE to the guest.
internal fun drainRuntimeOutput(input: java.io.InputStream, append: (ByteArray, Int) -> Unit, warn: () -> Unit) {
    val bytes = ByteArray(4096)
    var writable = true
    while (true) {
        val count = input.read(bytes)
        if (count < 0) return
        if (writable) try {
            append(bytes, count)
        } catch (_: Exception) {
            writable = false
            runCatching(warn)
        }
    }
}
