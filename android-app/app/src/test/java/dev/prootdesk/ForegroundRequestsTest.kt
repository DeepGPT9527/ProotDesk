package dev.prootdesk

import java.io.IOException
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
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

    @Test fun timedOutPromotionAllowsRetryAndLateEventsCannotAcknowledgeTheNewRequest() {
        var now = 0L
        val requests = ForegroundRequests { now }
        fun request() = requests.request(true, { id -> events.add("start $id") }, { fail("Unexpected stop") })!!
        val first = request()
        assertThrows(TimeoutException::class.java) { first.awaitPromotion(0) }
        assertSame(first, request())
        now += ForegroundRequests.PROMOTION_TIMEOUT_MS
        requests.sync(false, { fail("Unexpected restart") }, { fail("Stopped before promotion") })
        val second = request()
        assertNotSame(first, second)
        requests.promoted(first.id) { fail("Late stop") }
        requests.failed(first.id)
        assertThrows(TimeoutException::class.java) { second.awaitPromotion(0) }
        assertThrows(IllegalStateException::class.java) { first.awaitPromotion(0) }
        requests.promoted(second.id) { fail("Unexpected stop") }
        second.awaitPromotion(0)
        assertEquals(listOf("start 1", "start 2"), events)
    }

    @Test fun failedPromotionReleasesWaiterAndNextCommandCanRetryImmediately() {
        val request = gate.request(true, { events.add("start") }, {})!!
        gate.failed(request.id)
        assertThrows(IllegalStateException::class.java) { request.awaitPromotion(0) }
        val retry = gate.request(true, { events.add("start") }, {})!!
        gate.promoted(retry.id) { fail("Still active") }
        retry.awaitPromotion(0)
        assertEquals(listOf("start", "start"), events)
    }

    @Test fun notificationAndLoggingFailuresNeverBlockForegroundRetry() {
        var reject = true
        var detailsFail = true
        val notification = ForegroundNotification(
            initial = { if (reject) throw SecurityException("private"); events.add("promoted") },
            details = { if (detailsFail) throw IOException("private"); events.add("details") },
            report = { events.add(it); throw IOException("log unavailable") },
        )
        assertFalse(notification.promote())
        notification.refresh()
        reject = false
        assertTrue(notification.promote())
        notification.refresh()
        detailsFail = false
        assertTrue(notification.promote())
        notification.refresh()
        assertEquals(listOf("Foreground notification promotion failed", "promoted",
            "Foreground notification update failed", "details"), events)
    }
}
