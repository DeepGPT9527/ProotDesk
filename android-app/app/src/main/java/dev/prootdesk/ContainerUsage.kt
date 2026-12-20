package dev.prootdesk

import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException

internal data class ProcIdentity(val pid: Int, val startTime: Long)
internal data class ProcStat(
    val identity: ProcIdentity,
    val ppid: Int,
    val state: Char,
    val ticks: Long,
    val rssPages: Long,
) {
    val active get() = state !in "ZXx"
}

internal data class ContainerUsage(val cpuPercent: Double?, val rssBytes: Long, val processCount: Int)

internal object ProcStatParser {
    private val spaces = Regex("\\s+")

    /** Field 2 (comm) may itself contain spaces, newlines and parentheses. Never retain it. */
    fun stat(text: String): ProcStat? {
        val open = text.indexOf(" (")
        val close = text.lastIndexOf(") ")
        if (open <= 0 || close < open + 2) return null
        val pid = text.substring(0, open).toIntOrNull()?.takeIf { it > 0 } ?: return null
        val fields = text.substring(close + 2).trim().split(spaces, limit = 23)
        if (fields.size < 22) return null
        // Indices start with state (field 3). Only use this process's own user and system ticks.
        val state = fields[0].singleOrNull()?.takeIf { it in "RSDZTtXxKWPI" } ?: return null
        val parent = fields[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val user = fields[11].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val system = fields[12].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val start = fields[19].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val rss = fields[21].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (user > Long.MAX_VALUE - system) return null
        return ProcStat(ProcIdentity(pid, start), parent, state, user + system, rss)
    }
}

/** A sampler belongs to one uninterrupted foreground visit. Call only on an IO dispatcher. */
internal class ProcUsageSampler(
    private val procRoot: File = File("/proc"),
    private val appPid: () -> Int = { AndroidProcess.myPid() },
    private val nowNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val clockTicks: () -> Long = { Os.sysconf(OsConstants._SC_CLK_TCK) },
    private val pageSize: () -> Long = { Os.sysconf(OsConstants._SC_PAGESIZE) },
) {
    private data class Sample(
        val at: Long,
        val roots: Set<ProcIdentity>,
        val ticks: Map<ProcIdentity, Long>,
    )
    private var previous: Sample? = null

    /** Read both the Engine generation and the procfs identity on each side of the scan. */
    fun sample(supervisors: () -> Map<Process, Int>): ContainerUsage? {
        val old = previous
        previous = null
        try {
            val hz = clockTicks().takeIf { it > 0 } ?: return null
            val bytesPerPage = pageSize().takeIf { it > 0 } ?: return null
            val owner = appPid().takeIf { it > 0 } ?: return null
            val before = supervisors().toMap()
            if (before.isEmpty() || before.keys.any { !it.isAlive }) return null
            val pids = before.values.toSet()
            if (pids.size != before.size || pids.any { it <= 0 || it == owner }) return null
            val roots = pids.map { pid -> root(pid, owner) ?: return null }.toSet()
            val children = mutableMapOf<Int, MutableList<ProcStat>>()
            for (entry in procRoot.list() ?: return null) {
                val pid = entry.toIntOrNull() ?: continue
                if (pid <= 0 || pid in pids || pid == owner) continue
                // Other Android UIDs can be invisible. Never open cmdline, environ, or task lists.
                val stat = readStat(pid) ?: continue
                if (stat.active) children.getOrPut(stat.ppid) { mutableListOf() }.add(stat)
            }
            val pending = java.util.ArrayDeque<ProcIdentity>()
            for (root in roots) {
                if (children[root.pid].isNullOrEmpty()) return null
                pending.add(root)
            }
            val ticks = mutableMapOf<ProcIdentity, Long>()
            var pages = 0L
            while (pending.isNotEmpty()) {
                val parent = pending.removeFirst()
                for (child in children.remove(parent.pid).orEmpty()) {
                    if (child.identity.startTime < parent.startTime) return null
                    if (ticks.put(child.identity, child.ticks) != null) return null
                    pages = Math.addExact(pages, child.rssPages)
                    pending.add(child.identity)
                }
            }
            if (roots.any { root(it.pid, owner) != it }) return null
            val after = supervisors()
            if (before != after || before.keys.any { !it.isAlive }) return null
            val current = Sample(nowNanos(), roots, ticks)
            val usage = ContainerUsage(cpu(old, current, hz), Math.multiplyExact(pages, bytesPerPage), ticks.size)
            previous = current
            return usage
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
    }

    private fun root(pid: Int, owner: Int): ProcIdentity? =
        readStat(pid)?.takeIf { it.active && it.ppid == owner }?.identity

    private fun readStat(pid: Int): ProcStat? = try {
        ProcStatParser.stat(File(procRoot, "$pid/stat").readText())?.takeIf { it.identity.pid == pid }
    } catch (_: java.io.IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun cpu(old: Sample?, current: Sample, hz: Long): Double? {
        if (old == null || old.roots != current.roots || current.at <= old.at) return null
        var delta = 0.0
        var matched = false
        for ((id, value) in current.ticks) {
            val previousTicks = old.ticks[id] ?: continue
            if (previousTicks > value) return null
            delta += (value - previousTicks).toDouble()
            matched = true
        }
        if (!matched) return null
        return delta * 100.0 * 1_000_000_000.0 / (current.at - old.at) / hz
    }
}

internal fun formatUsageCpu(value: Double): String = String.format(Locale.getDefault(), "%.1f%%", value)
