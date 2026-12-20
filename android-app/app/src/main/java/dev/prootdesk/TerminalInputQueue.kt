package dev.prootdesk

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One bounded FIFO for terminal input and control keys. Never retries writes. */
internal class TerminalInputQueue(capacity: Int = 32) {
    internal data class Request(val sessionId: String, val text: String, val generation: Long, val protectedLine: Boolean, val result: CompletableDeferred<Unit>)
    private val requests = Channel<Request>(capacity)
    private val outstanding = AtomicInteger(0)
    fun isIdle() = outstanding.get() == 0
    fun submit(sessionId: String, text: String, generation: Long = 0, protectedLine: Boolean = false): CompletableDeferred<Unit> {
        require(text.toByteArray(Charsets.UTF_8).size <= 65536) { "单次终端输入过长" }
        val result = CompletableDeferred<Unit>()
        outstanding.incrementAndGet()
        if (!requests.trySend(Request(sessionId, text, generation, protectedLine, result)).isSuccess) {
            outstanding.decrementAndGet()
            result.completeExceptionally(IllegalStateException("终端输入队列已满或关闭；本次输入未发送"))
        }
        return result
    }
    suspend fun consume(write: suspend (String, String) -> Unit) = consumeBound { id, text, _ -> write(id, text) }
    suspend fun consumeBound(write: suspend (String, String, Long) -> Unit) = consumeRequest { request ->
        check(!request.protectedLine)
        write(request.sessionId, request.text, request.generation)
    }
    suspend fun consumeRequest(write: suspend (Request) -> Unit) {
        try {
            for (request in requests) {
                try {
                    if (!request.result.isCancelled) {
                        write(request)
                        request.result.complete(Unit)
                    }
                } catch (e: Exception) {
                    // A cancelled write alone must not stop the worker. Owner cancellation still drains the queue.
                    if (e is CancellationException) {
                        request.result.completeExceptionally(IllegalStateException("终端输入中断，结果未知", e))
                        currentCoroutineContext().ensureActive()
                    } else request.result.completeExceptionally(e)
                } finally { outstanding.decrementAndGet() }
            }
        } finally { close() }
    }
    fun close() {
        requests.close()
        while (true) {
            val pending = requests.tryReceive().getOrNull() ?: break
            pending.result.completeExceptionally(IllegalStateException("终端会话队列已关闭；排队输入未发送"))
            outstanding.decrementAndGet()
        }
    }
}
