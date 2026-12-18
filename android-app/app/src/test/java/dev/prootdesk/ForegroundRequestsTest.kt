package dev.prootdesk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ForegroundRequestsTest {
    private val gate = ForegroundRequests()
    private val events = mutableListOf<String>()
    private fun sync(active: Boolean) = gate.sync(active, { events.add("start") }, { events.add("stop") })

    @Test fun fastCompletionWaitsForPromotion() {
        sync(true)
        sync(false)
        assertEquals(listOf("start"), events)
        gate.promoted { events.add("stop") }
        assertEquals(listOf("start", "stop"), events)
    }

    @Test fun renewedWorkCancelsPendingStop() {
        sync(true)
        sync(false)
        sync(true)
        gate.promoted { events.add("stop") }
        assertEquals(listOf("start"), events)
        sync(false)
        assertEquals(listOf("start", "stop"), events)
    }

    @Test fun deniedStartAllowsRetry() {
        assertThrows(IllegalStateException::class.java) {
            gate.sync(true, { error("denied") }, {})
        }
        sync(true)
        assertEquals(listOf("start"), events)
    }
}
