package dev.prootdesk

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerUsageTest {
    @get:Rule val proc = TemporaryFolder()

    private class Supervisor : Process() {
        var active = true
        override fun isAlive() = active
        override fun getOutputStream(): java.io.OutputStream = error("unused")
        override fun getInputStream(): java.io.InputStream = error("unused")
        override fun getErrorStream(): java.io.InputStream = error("unused")
        override fun waitFor(): Int = error("unused")
        override fun exitValue(): Int = error("unused")
        override fun destroy() { active = false }
    }

    private val main = Supervisor()
    private val shell = Supervisor()
    private var owners = mapOf<Process, Int>(main to 100)
    private var now = 1_000_000_000L
    private var hz = 100L
    private var pageSize = 4096L
    private fun sampler() = ProcUsageSampler(proc.root, { 42 }, { now }, { hz }, { pageSize })
    private fun stat(pid: Int, ppid: Int, state: Char = 'S', user: Long = 0, system: Long = 0,
        start: Long = pid.toLong(), pages: Long = 1): String {
        val fields = MutableList(25) { "0" }
        fields[1] = pid.toString()
        fields[2] = "(name) with spaces (and\na newline))"
        fields[3] = state.toString()
        fields[4] = ppid.toString()
        fields[14] = user.toString()
        fields[15] = system.toString()
        fields[16] = "9000" // cutime must not be counted.
        fields[22] = start.toString()
        fields[23] = "70000"
        fields[24] = pages.toString()
        return fields.drop(1).joinToString(" ") + "\n"
    }
    private fun put(pid: Int, ppid: Int, state: Char = 'S', user: Long = 0, system: Long = 0,
        start: Long = pid.toLong(), pages: Long = 1) {
        File(proc.root, "$pid").mkdirs()
        File(proc.root, "$pid/stat").writeText(stat(pid, ppid, state, user, system, start, pages))
    }

    @Test fun parsesFinalParenthesisAndUsesOnlyOwnTimeAndResidentPages() {
        val line = stat(101, 100, 'R', 11, 20, 50, 12)
        assertEquals(ProcStat(ProcIdentity(101, 50), 100, 'R', 31, 12), ProcStatParser.stat(line))
        for (malformed in listOf("22 bad", "1 (truncated) R 0", stat(-1, 10), stat(100, 1, user = -1),
                stat(100, 1, user = Long.MAX_VALUE, system = 1), stat(100, 1, pages = -2))) {
            assertNull(ProcStatParser.stat(malformed))
        }
    }

    @Test fun mainAndSessionDescendantsExcludeSupervisorsUnrelatedAndDeadProcesses() {
        owners = mapOf(main to 100, shell to 200)
        put(100, 42, pages = 200)
        put(101, 100, pages = 2)
        put(102, 101, pages = 3)
        put(103, 102, 'Z', pages = 50)
        put(104, 103, pages = 50)
        put(105, 101, 'X', pages = 60)
        put(200, 42, pages = 300)
        put(201, 200, pages = 4)
        put(301, 42, pages = 500)
        put(302, 301, pages = 700)
        pageSize = 16384
        val sample = sampler().sample { owners }
        assertEquals(ContainerUsage(null, 9L * 16384, 3), sample)
    }

    @Test fun multipleCoresCanExceedOneHundredAndSystemTicksCount() {
        put(100, 42)
        put(101, 100, user = 10)
        put(102, 101, system = 10)
        val sampler = sampler()
        assertNull(checkNotNull(sampler.sample { owners }).cpuPercent)
        now += 2_000_000_000L
        put(101, 100, user = 210)
        put(102, 101, system = 110)
        assertEquals(150.0, sampler.sample { owners }!!.cpuPercent!!, 0.001)
    }

    @Test fun pidReuseAndReplacedRootsNeverBorrowOldTicks() {
        put(100, 42)
        put(101, 100, user = 10)
        val sampler = sampler()
        sampler.sample { owners }
        now += 2_000_000_000L
        put(101, 100, user = 500, start = 201)
        assertNull(checkNotNull(sampler.sample { owners }).cpuPercent)
        now += 2_000_000_000L
        put(100, 42, start = 200)
        assertNull(checkNotNull(sampler.sample { owners }).cpuPercent)
        now += 2_000_000_000L
        put(101, 100, user = 510, start = 201)
        assertEquals(5.0, sampler.sample { owners }!!.cpuPercent!!, 0.001)
    }

    @Test fun discardedEngineGenerationAndDeadSupervisorClearCpuBaseline() {
        put(100, 42)
        put(101, 100)
        val sampler = sampler()
        sampler.sample { owners }
        var calls = 0
        assertNull(sampler.sample { if (++calls == 1) owners else mapOf(shell to 100) })
        assertEquals(2, calls)
        now += 1_000_000_000L
        assertNull(checkNotNull(sampler.sample { owners }).cpuPercent)
        calls = 0
        assertNull(sampler.sample {
            if (++calls == 2) main.active = false
            owners
        })
        assertEquals(2, calls)
    }

    @Test fun missingChildrenInvalidParentOrInsufficientProcAccessYieldUnknown() {
        val sampler = sampler()
        assertNull(sampler.sample { owners })
        put(100, 42)
        assertNull(sampler.sample { owners })
        put(101, 100)
        put(100, 1000)
        assertNull(sampler.sample { owners })
        put(100, 42, 'Z')
        assertNull(sampler.sample { owners })
        put(100, 42)
        assertNull(sampler.sample { throw SecurityException() })
        hz = -1
        assertNull(sampler.sample { owners })
        hz = 100
        pageSize = 0
        assertNull(sampler.sample { owners })
    }

    @Test fun invalidChildStartTimeAndOverflowCannotProducePlausibleNumbers() {
        put(100, 42)
        put(101, 100, start = 99)
        val sampler = sampler()
        assertNull(sampler.sample { owners })
        put(101, 100, pages = Long.MAX_VALUE)
        assertNull(sampler.sample { owners })
        put(102, 100)
        assertNull(sampler.sample { owners })
    }
}
