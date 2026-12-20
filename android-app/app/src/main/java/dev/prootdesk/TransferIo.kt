package dev.prootdesk

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*

/** Tracks stream ownership and pending close operations independently of container locks. */
internal class TransferIo(private val scope: CoroutineScope, private val service: () -> Unit) {
    private val pendingTransfers = ConcurrentHashMap.newKeySet<Job>()
    private val transferJobs = ConcurrentHashMap<Job, List<Deferred<Unit>>>()
    // A completed Job can wake joiners before its completion callbacks run.
    // Never retain a false busy flag while we wait for the removal callback.
    val idle get() = pendingTransfers.none { !it.isCompleted }
    val pendingCount get() = pendingTransfers.count { !it.isCompleted }

    suspend fun copyStreams(input: InputStream, output: OutputStream, maxBytes: Long,
        report: ((Long) -> Unit)? = null) {
        val copying = scope.async(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext()[Job]!!
            runInterruptible {
                val bytes = ByteArray(65536); var total = 0L
                var lastReport = System.nanoTime()
                report?.invoke(0)
                while (true) {
                    if (!job.isActive) throw CancellationException("传输已停止")
                    val count = input.read(bytes); if (count < 0) break
                    total += count; require(total <= maxBytes) { "传输文件超出大小上限" }; output.write(bytes, 0, count)
                    if (report != null && System.nanoTime() - lastReport >= 250_000_000L) {
                        report(total)
                        lastReport = System.nanoTime()
                    }
                }
                output.flush()
                report?.invoke(total)
            }
        }
        // Each endpoint closes exactly once. A blocked provider must not hold the
        // other stream open, even if shutdown races cancellation.
        val endpoints = listOf<AutoCloseable>(input, output).map { stream ->
            scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { stream.close() }
        }
        transferJobs[copying] = endpoints
        copying.start()
        var failure: Throwable? = null
        try {
            copying.await()
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            withContext<Unit>(NonCancellable) {
                copying.cancel()
                endpoints.forEach { it.start() }
                val jobs = listOf(copying) + endpoints
                try {
                    if (withTimeoutOrNull(1000) { jobs.joinAll(); true } != true) {
                        jobs.filterNot { it.isCompleted }.forEach { job ->
                            pendingTransfers.add(job)
                            job.invokeOnCompletion { pendingTransfers.remove(job); service() }
                        }
                        error("文件传输IO未确认关闭；不报告已完成")
                    }
                    endpoints.awaitAll()
                } catch (e: Throwable) {
                    if (failure == null) throw e
                    if (e !== failure) failure.addSuppressed(e)
                } finally {
                    transferJobs.remove(copying)
                }
            }
        }
    }

    suspend fun closeOwnedTransfer(stream: AutoCloseable) = withContext(NonCancellable) {
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val closing = worker.async { runInterruptible { stream.close() } }
        pendingTransfers.add(closing)
        closing.invokeOnCompletion { pendingTransfers.remove(closing); worker.cancel(); service() }
        check(withTimeoutOrNull(1000) { closing.await(); true } == true) { "外部传输流关闭尚未确认" }
    }
    suspend fun <T> ownedTransfer(stream: AutoCloseable, action: suspend (() -> Unit) -> T): T {
        var claimed = false; var failure: Throwable? = null
        try { return action { claimed = true } }
        catch (e: Throwable) { failure = e; throw e }
        finally {
            if (!claimed) try { closeOwnedTransfer(stream) }
            catch (e: Throwable) { if (failure == null) throw e else failure.addSuppressed(e) }
        }
    }
    suspend fun streamToTemp(input: InputStream, temp: File, maxBytes: Long,
        report: ((Long) -> Unit)? = null) {
        val output = try { Files.newOutputStream(temp.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE) }
        catch (e: Exception) { runCatching { closeOwnedTransfer(input) }.onFailure { e.addSuppressed(it) }; throw e }
        copyStreams(input, output, maxBytes, report)
    }

    suspend fun shutdown() {
        val activeTransfers = transferJobs.entries.toList()
        activeTransfers.forEach { it.key.cancel() }
        val closingTransfers = activeTransfers.flatMap { it.value }
        closingTransfers.forEach { it.start() }
        val transferring = pendingTransfers.toList() + activeTransfers.map { it.key } + closingTransfers
        check(withTimeoutOrNull(3000) { transferring.joinAll(); true } == true) { "传输IO仍在收尾" }
        transferring.forEach { pendingTransfers.remove(it) }
    }
}
