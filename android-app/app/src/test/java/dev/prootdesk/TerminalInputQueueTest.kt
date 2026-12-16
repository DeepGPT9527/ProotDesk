package dev.prootdesk

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TerminalInputQueueTest {
    @Test fun queuePreservesSourceOrderAndDoesNotReportSuccessBeforeWrite() = runBlocking {
        val queue = TerminalInputQueue()
        val gate = CompletableDeferred<Unit>()
        val sent = mutableListOf<Pair<String, String>>()
        val one = queue.submit("session-a", "first")
        val two = queue.submit("session-b", "second")
        val worker = launch { queue.consume { id, text -> gate.await(); sent.add(id to text) } }
        yield(); assertFalse(one.isCompleted); assertFalse(two.isCompleted)
        gate.complete(Unit); one.await(); two.await()
        assertEquals(listOf("session-a" to "first", "session-b" to "second"), sent)
        queue.close(); worker.join()
    }
    @Test fun failedInputIsNotRetriedAndLaterRequestHasItsOwnResult() = runBlocking {
        val queue = TerminalInputQueue()
        var writes = 0
        val rejected = queue.submit("one", "secret input")
        val accepted = queue.submit("two", "second")
        val worker = launch { queue.consume { _, _ -> writes++; if (writes == 1) error("unknown result") } }
        assertTrue(runCatching { rejected.await() }.isFailure)
        accepted.await(); assertEquals(2, writes)
        queue.close(); worker.join()
    }
    @Test fun closingPageOwnerDrainsUnsentInputWithoutReplayAndReleasesIdleSlot() = runBlocking {
        val queue = TerminalInputQueue(1)
        val pending = queue.submit("session", "command", 4)
        assertFalse(queue.isIdle())
        queue.close()
        assertTrue(runCatching { pending.await() }.isFailure)
        assertTrue(queue.isIdle())
        var writes = 0
        val worker = launch { queue.consumeBound { _, _, _ -> writes++ } }
        worker.join(); assertEquals(0, writes)
        assertTrue(runCatching { queue.submit("session", "command", 4).await() }.isFailure)
    }
    @Test fun cancellingOwnerDuringInFlightAckLeavesUnknownResultAndNeverReplays() = runBlocking {
        val queue = TerminalInputQueue()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var writes = 0
        val pending = queue.submit("session", "sensitive command", 12)
        val worker = launch { queue.consumeBound { _, _, _ -> writes++; entered.complete(Unit); gate.await() } }
        entered.await(); assertFalse(queue.isIdle())
        worker.cancelAndJoin()
        assertTrue(runCatching { pending.await() }.isFailure)
        assertEquals(1, writes); assertTrue(queue.isIdle())
        val secondWorker = launch { queue.consumeBound { _, _, _ -> writes++ } }
        secondWorker.join(); assertEquals(1, writes)
    }
    @Test fun fullOrClosedQueueExplicitlyRejectsUnsentInput() = runBlocking {
        val queue = TerminalInputQueue(1)
        val pending = queue.submit("one", "first")
        val full = queue.submit("two", "second")
        assertTrue(runCatching { full.await() }.isFailure)
        queue.close()
        assertTrue(runCatching { pending.await() }.isFailure)
        assertTrue(runCatching { queue.submit("one", "closed").await() }.isFailure)
    }
}
