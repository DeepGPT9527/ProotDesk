package dev.prootdesk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Base64

/** sequence is a byte offset, not a chunk number: small reads cannot skip bytes. */
data class TerminalSessionRecord(val id: String, val containerId: String, val state: String,
    val exitCode: Int? = null, val error: String? = null, val outputSequence: Long = 0,
    val inputSubmittedBytes: Long = 0, val inputAcceptedBytes: Long = 0,
    val lastInputAt: Long? = null, val lastOutputAt: Long? = null)
data class TerminalOutput(val sequence: Long, val dataBase64: String, val trimmed: Boolean, val closed: Boolean)

internal class TerminalStore(private val capacity: Int = 1024 * 1024, private val maxSessions: Int = 32) {
    private class Buffer(val capacity: Int) {
        val bytes = ByteArray(capacity)
        var end = 0L
        var closed = false
        fun append(data: ByteArray) {
            // Retain only the newest capacity bytes, even for oversized native chunks.
            val first = maxOf(0, data.size - capacity)
            for (i in first until data.size) bytes[((end + i) % capacity).toInt()] = data[i]
            end = Math.addExact(end, data.size.toLong())
        }
        fun read(after: Long, maxBytes: Int): TerminalOutput {
            require(after >= 0 && after <= end) { "无效终端输出游标" }
            require(maxBytes in 1..1048576) { "终端读取上限须在1–1048576字节" }
            val oldest = maxOf(0L, end - capacity)
            val start = maxOf(after, oldest)
            val size = minOf(end - start, maxBytes.toLong()).toInt()
            val result = ByteArray(size) { bytes[((start + it) % capacity).toInt()] }
            return TerminalOutput(start + size, Base64.getEncoder().encodeToString(result), after < oldest, closed)
        }
    }
    private val buffers = linkedMapOf<String, Buffer>()
    private val rows = MutableStateFlow<List<TerminalSessionRecord>>(emptyList())
    val sessions: StateFlow<List<TerminalSessionRecord>> get() = rows
    init { require(capacity in 1..1048576 && maxSessions > 0) }
    @Synchronized fun create(id: String, containerId: String) {
        require(id !in buffers)
        while (buffers.size >= maxSessions) {
            val expired = rows.value.firstOrNull { buffers[it.id]?.closed == true } ?: error("终端会话已达上限，请关闭现有终端")
            buffers.remove(expired.id); rows.value = rows.value.filterNot { it.id == expired.id }
        }
        buffers[id] = Buffer(capacity)
        rows.value = rows.value + TerminalSessionRecord(id, containerId, "OPENING")
    }
    @Synchronized fun update(id: String, state: String, exitCode: Int? = null, error: String? = null, closed: Boolean = false) {
        val buffer = buffers[id] ?: error("终端会话不存在")
        if (closed) buffer.closed = true
        rows.value = rows.value.map { if (it.id == id) it.copy(state = state, exitCode = exitCode, error = error, outputSequence = buffer.end) else it }
    }
    @Synchronized fun append(id: String, data: ByteArray) {
        val buffer = buffers[id] ?: return
        if (buffer.closed) return
        buffer.append(data)
        rows.value = rows.value.map { if (it.id == id) it.copy(outputSequence = buffer.end,
            lastOutputAt = if (data.isNotEmpty()) System.currentTimeMillis() else it.lastOutputAt) else it }
    }
    @Synchronized fun inputSubmitted(id: String, bytes: Int) {
        require(bytes >= 0)
        val row = row(id); check(buffers[id]?.closed == false) { "终端已关闭" }
        rows.value = rows.value.map { if (it.id == id) row.copy(
            inputSubmittedBytes = Math.addExact(row.inputSubmittedBytes, bytes.toLong()), lastInputAt = System.currentTimeMillis()) else it }
    }
    @Synchronized fun inputAccepted(id: String, bytes: Int) {
        require(bytes >= 0)
        val row = row(id)
        val accepted = Math.addExact(row.inputAcceptedBytes, bytes.toLong())
        check(accepted <= row.inputSubmittedBytes) { "PTY输入确认字节数超过提交量" }
        rows.value = rows.value.map { if (it.id == id) row.copy(inputAcceptedBytes = accepted) else it }
    }
    @Synchronized fun read(id: String, after: Long, maxBytes: Int) = (buffers[id] ?: error("终端会话不存在")).read(after, maxBytes)
    @Synchronized fun row(id: String) = rows.value.firstOrNull { it.id == id } ?: error("终端会话不存在")
}
