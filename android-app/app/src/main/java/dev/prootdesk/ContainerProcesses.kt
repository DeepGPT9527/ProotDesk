package dev.prootdesk

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*

/** Associates main processes, execs and PTYs with a container. Registration is serialized by its lock. */
internal class ContainerProcesses(
    private val catalog: EngineInventory,
    private val runtime: ProcessRuntime,
) {
    private val processes = ConcurrentHashMap<String, Process>()
    private val sessions = ConcurrentHashMap<String, MutableSet<Process>>()
    private val execReaders = ConcurrentHashMap<Process, Job>()
    internal fun execProcessCount(): Int = sessions.values.sumOf { it.size }
    fun isContainerActive(id: String) = processes[id]?.isAlive == true || sessions[id]?.any { it.isAlive } == true
    fun argv(id: String, override: List<String>? = null): Pair<List<String>, Map<String, String>> {
        val d = catalog.dir(id); val c = catalog.config(d); val m = catalog.meta(id)
        val overrides = linkedMapOf<String, String>()
        m.optJSONObject("env")?.let { j -> j.keys().forEach { key -> overrides[key] = j.getString(key) } }
        val env = RuntimeRules.environment(metadataStrings(c.optJSONArray("env")), overrides)
        val command = override ?: RuntimeRules.command(metadataStrings(c.optJSONArray("entrypoint")), metadataStrings(c.optJSONArray("cmd")),
            if (m.has("cmd")) metadataStrings(m.getJSONArray("cmd")) else null)
        require(command.isNotEmpty() && command.all { !it.contains('\u0000') }) { "Image has no valid command" }
        val cwd = RuntimeRules.workdir(c.optString("workingDir"), m.optString("workdir"))
        val runtimeDir = File(catalog.home, "runtime/$id").apply { mkdirs() }
        val dns = File(runtimeDir, "resolv.conf").apply { writeText("nameserver 223.5.5.5\nnameserver 8.8.8.8\n") }
        val binds = catalog.volumeStore.readMounts(m, id).flatMap { mount -> listOf("-b", "${catalog.volumeStore.source(mount).canonicalPath}:${mount.target}") }
        val args = listOf(File(runtime.native, "libproot.so").path, "--link2symlink", "-0", "--kill-on-exit", "-r", File(d, "rootfs").canonicalPath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${dns.path}:/etc/resolv.conf") + binds + listOf("-w", cwd) + command
        return args to env
    }

    internal fun usageSupervisors(id: String): Map<Process, Int> {
        val main = processes[id]?.takeIf { it.isAlive } ?: return emptyMap()
        return runtime.supervisors(listOf(main) + sessions[id].orEmpty())
    }

    fun main(id: String) = processes[id]
    fun hasProcesses(id: String) = processes[id] != null || !sessions[id].isNullOrEmpty()
    fun ids() = processes.keys + sessions.keys
    val count get() = processes.size + execProcessCount()

    fun registerMain(id: String, process: Process) { processes[id] = process }
    fun removeMain(id: String, process: Process) = processes.remove(id, process)
    fun sessionProcesses(id: String) = sessions[id].orEmpty()
    fun reader(process: Process) = execReaders[process]

    fun registerSession(id: String, process: Process, reader: Job) {
        sessions.computeIfAbsent(id) { ConcurrentHashMap.newKeySet() }.add(process)
        execReaders[process] = reader
    }

    fun releaseSession(id: String, process: Process) {
        sessions[id]?.remove(process)
        execReaders.remove(process)
        runtime.releaseRuntime(process)
    }

    fun pruneSessions(id: String) {
        sessions[id]?.let { if (it.isEmpty()) sessions.remove(id, it) }
    }
}
