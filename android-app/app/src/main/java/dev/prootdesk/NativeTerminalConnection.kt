package dev.prootdesk

import java.util.Base64

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Each PTY has its own FIFO. Waiting for one shell must not block another. */
internal class TerminalChannel(
    private val scope: CoroutineScope,
    private val writeProtected: suspend (String, String) -> Unit = { _, _ -> throw ProtectedTerminalInputRefused() },
    private val write: suspend (String, String) -> Unit,
) {
    val binding = TerminalBinding()
    private val queues = mutableMapOf<String, TerminalInputQueue>()
    private var closed = false

    @Synchronized fun isIdle() = queues.values.all { it.isIdle() }

    @Synchronized private fun queue(id: String, epoch: Long): TerminalInputQueue {
        check(!closed) { "终端输入通道已关闭" }
        binding.requireCurrent(id, epoch)
        queues.entries.removeAll { (other, queue) ->
            if (other != id && queue.isIdle()) { queue.close(); true } else false
        }
        return queues.getOrPut(id) {
            check(queues.size < 32) { "终端输入通道繁忙，请稍后再试" }
            val queue = TerminalInputQueue()
            scope.launch {
                queue.consumeRequest { request ->
                    binding.requireCurrent(request.sessionId, request.generation)
                    if (request.protectedLine) writeProtected(request.sessionId, request.text)
                    else write(request.sessionId, request.text)
                }
            }
            queue
        }
    }

    suspend fun send(id: String, text: String, epoch: Long) {
        sendQueued(queue(id, epoch).submit(id, text, epoch))
    }

    suspend fun sendProtected(id: String, text: String, epoch: Long) {
        require(validProtectedTerminalLine(text))
        sendQueued(queue(id, epoch).submit(id, text, epoch, protectedLine = true))
    }

    private suspend fun sendQueued(request: CompletableDeferred<Unit>) {
        try {
            request.await()
        } catch (e: CancellationException) {
            request.cancel(e)
            throw e
        }
    }

    @Synchronized fun close() {
        closed = true
        queues.values.forEach { it.close() }
        queues.clear()
    }
}

internal fun preferredTerminalSession(rows: List<TerminalSessionRecord>, previous: String? = null): TerminalSessionRecord? {
    fun TerminalSessionRecord.live() = state == "OPENING" || state == "RUNNING"
    return rows.firstOrNull { it.id == previous && it.live() } ?: rows.firstOrNull { it.live() } ?: rows.lastOrNull()
}

/** A recreated page can reattach, but only an explicit fresh visit can launch a default shell. */
internal data class TerminalEntry(val sessionId: String?, val launchDefault: Boolean)

internal fun terminalEntry(rows: List<TerminalSessionRecord>, restored: String?, previous: String?,
    fresh: Boolean, running: Boolean): TerminalEntry {
    val selected = rows.firstOrNull { it.id == restored } ?: preferredTerminalSession(rows, previous)
    return TerminalEntry(selected?.id, fresh && running && restored == null && selected == null)
}

/** A manual scroll after submission takes precedence over a late receipt. */
internal data class TerminalFollow(val pausedAt: Long? = null, val revision: Long = 0) {
    val enabled get() = pausedAt == null
    fun hasNewOutput(after: Long) = pausedAt != null && after > pausedAt
    fun manual(enable: Boolean, after: Long) = TerminalFollow(if (enable) null else pausedAt ?: after, revision + 1)
    fun confirmed(submittedAt: Long, input: String): TerminalFollow =
        if (submittedAt == revision && input.endsWith('\r')) copy(pausedAt = null) else this
}

internal fun acquireTerminalChannelSafely(acquire: () -> TerminalChannel): Result<TerminalChannel> = runCatching(acquire)

internal class NativeTerminalUiState(private val engine: Engine) {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val drafts = TerminalDrafts()
    val connections = mutableMapOf<String, NativeTerminalConnection>()
    private val channels = linkedMapOf<String, TerminalChannel>()
    private var closed = false
    @Synchronized fun channel(containerId: String): TerminalChannel {
        check(!closed) { "终端输入通道已关闭" }
        channels.entries.removeAll { (id, channel) ->
            if (id != containerId && id !in engine.containers.value.map { it.id } && channel.isIdle()) {
                channel.close(); true
            } else false
        }
        channels[containerId]?.let { return it }
        if (channels.size >= 32) {
            val idle = channels.entries.firstOrNull { it.value.isIdle() }
                ?: error("终端输入通道繁忙，请稍后再打开新容器终端")
            idle.value.close(); channels.remove(idle.key)
        }
        return TerminalChannel(scope, engine::sendProtectedTerminalLine) { id, text -> engine.sendTerminalInput(id, text) }
            .also { channels[containerId] = it }
    }
    @Synchronized fun connection(id: String): NativeTerminalConnection {
        val valid = engine.terminalSessions.value
        val ids = valid.map { it.id }.toSet()
        connections.keys.removeAll { it !in ids }
        drafts.retain(ids)
        connections[id]?.let { return it }
        if (connections.size >= 32) {
            val expired = valid.firstOrNull { it.state in setOf("CLOSED", "ERROR") && it.id in connections }?.id
                ?: error("终端历史缓冲已满；请关闭一个已结束会话")
            connections.remove(expired)
        }
        return NativeTerminalConnection().also { connections[id] = it }
    }
    @Synchronized fun close() {
        if (closed) return
        closed = true
        channels.values.forEach { it.close() }; scope.cancel(); connections.clear(); channels.clear(); drafts.engineClosing()
    }
}

internal object TerminalShell {
    val presets = listOf("/bin/sh", "/bin/bash", "/bin/ash")
    fun resolve(preset: String, custom: Boolean, path: String): String {
        require(preset in presets) { "请选择 Shell 预设" }
        val shell = if (custom) path else preset
        require(shell.startsWith('/') && shell.length <= 4096 && shell.length > 1 &&
            shell.none { it == '\u0000' || it == '\n' || it == '\r' || it == '\\' } &&
            shell.split('/').none { it == ".." }) { "Shell 须为容器内绝对路径，不能含 NUL、换行或上级路径" }
        return shell
    }
}

internal class TerminalBinding {
    // Attachment happens after composition. A silent PTY may never trigger an output refresh.
    private val _boundSession = MutableStateFlow<String?>(null)
    val boundSession = _boundSession.asStateFlow()
    val sessionId get() = boundSession.value
    var generation = 0L; private set
    fun select(id: String?) { generation++; _boundSession.value = id }
    fun isCurrent(id: String, epoch: Long) = sessionId == id && generation == epoch
    fun requireCurrent(id: String, epoch: Long) {
        check(isCurrent(id, epoch)) { "会话已切换；排队输入未发送" }
    }
}

internal enum class TerminalNotice {
    WAITING, ACCEPTED, UNKNOWN, UNKNOWN_EDITED, ENGINE_CLOSED, UNAVAILABLE, COMPOSING, SINGLE_LINE, TOO_LONG,
    KEY_UNAVAILABLE, KEY_ACCEPTED, KEY_UNKNOWN,
}

/** Keep the editor attached to the IME even while a previous line awaits its receipt. */
internal data class TerminalInputState(val editable: Boolean, val sending: Boolean) {
    fun canSend(text: String) = editable && !sending && text.isNotEmpty()
}

internal object TerminalTextInput {
    fun problem(text: String): TerminalNotice? = when {
        text.any { it.code < 32 || it.code == 127 } -> TerminalNotice.SINGLE_LINE
        text.toByteArray(Charsets.UTF_8).size > 65535 -> TerminalNotice.TOO_LONG
        else -> null
    }

    fun validate(text: String) {
        require(problem(text) == null) { "Invalid terminal line" }
    }
}

/** Renderer cursor is session-local and advances only after a complete valid chunk is consumed. */
internal class NativeTerminalConnection {
    val protectedReceipt = ProtectedTerminalReceipt()
    val buffer = BasicTerminalBuffer()
    var after = 0L; private set
    private var ended = false
    /** False skips rendering on idle polls. A gap or first EOF still needs a refresh. */
    fun accept(output: TerminalOutput): Boolean {
        val bytes = Base64.getDecoder().decode(output.dataBase64)
        require(output.sequence >= after && output.sequence - bytes.size >= after) { "终端输出顺序异常" }
        val start = output.sequence - bytes.size
        require(start == after || output.trimmed) { "终端输出缺失但未标记截断" }
        if (ended) { require(bytes.isEmpty() && output.closed); return false }
        if (bytes.isEmpty() && !output.trimmed && !output.closed) return false
        if (output.trimmed) buffer.outputGap()
        buffer.append(bytes, end = output.closed && bytes.isEmpty())
        after = output.sequence
        if (output.closed && bytes.isEmpty()) ended = true
        return true
    }
}

/** No global draft: late ACK/failure is applied only to its original session and revision.
 * The Engine owns the store across page recreation. Delivery is independent of visible notices.
 * No input body is copied into output or into metadata logs.
 */
internal class TerminalDrafts {
    enum class Delivery { IDLE, SENDING, ACCEPTED, UNKNOWN }
    data class Draft(
        val text: String = "",
        val revision: Long = 0,
        val delivery: Delivery = Delivery.IDLE,
        val notice: TerminalNotice? = null,
        val keyUncertain: Boolean = false,
        val unconfirmed: String? = null,
    ) {
        val sending get() = delivery == Delivery.SENDING
    }
    data class Submission(val sessionId: String, val text: String, val revision: Long, val generation: Long, val serial: Long)
    private val drafts = mutableMapOf<String, Draft>()
    private val pending = mutableMapOf<String, Submission>()
    private val _changes = MutableStateFlow(0L)
    val changes = _changes.asStateFlow()
    private fun changed() { _changes.value = _changes.value + 1 }
    private var serial = 0L
    @Synchronized fun retain(ids: Set<String>) {
        val before = drafts.size
        drafts.keys.removeAll { it !in ids && it !in pending }
        if (drafts.size != before) changed()
    }
    @Synchronized fun engineClosing() {
        val uncertain = drafts.filterValues { it.sending || it.delivery == Delivery.UNKNOWN || it.keyUncertain }
            .mapValues { (_, draft) -> Draft(revision = draft.revision + 1, delivery = Delivery.UNKNOWN,
                notice = TerminalNotice.ENGINE_CLOSED) }
        drafts.clear(); pending.clear(); drafts.putAll(uncertain); changed()
    }
    @Synchronized fun get(id: String) = drafts[id] ?: Draft()
    @Synchronized fun edit(id: String, text: String) { val old = get(id); drafts[id] = old.copy(text = text, revision = old.revision + 1, notice = null); changed() }
    @Synchronized fun begin(id: String, generation: Long): Submission {
        val old = get(id); check(!old.sending) { "该会话仍在等待输入确认" }
        val request = Submission(id, old.text, old.revision, generation, ++serial)
        // Keep the submitted line in pending, so typing during the ACK starts a fresh line.
        pending[id] = request
        drafts[id] = old.copy(text = "", delivery = Delivery.SENDING, notice = TerminalNotice.WAITING)
        changed()
        return request
    }
    @Synchronized fun finish(request: Submission, accepted: Boolean) {
        if (pending[request.sessionId] != request) return
        pending.remove(request.sessionId)
        val old = get(request.sessionId)
        val edited = old.revision != request.revision
        drafts[request.sessionId] = old.copy(
            text = if (!accepted && !edited) request.text else old.text,
            delivery = if (accepted) Delivery.ACCEPTED else Delivery.UNKNOWN,
            unconfirmed = if (accepted) null else request.text,
            notice = when {
                !accepted && edited -> TerminalNotice.UNKNOWN_EDITED
                !accepted -> TerminalNotice.UNKNOWN
                old.notice != TerminalNotice.WAITING -> old.notice
                else -> TerminalNotice.ACCEPTED
            },
        )
        changed()
    }
    @Synchronized fun notice(id: String, notice: TerminalNotice) {
        val draft = get(id)
        drafts[id] = draft.copy(notice = notice, keyUncertain = draft.keyUncertain || notice == TerminalNotice.KEY_UNKNOWN)
        changed()
    }
    @Synchronized fun dismissNotice(id: String) {
        drafts[id] = get(id).copy(notice = null)
        changed()
    }
}

/** Engine-owned, per-session state. Never store the protected line in a draft or receipt. */
internal class ProtectedTerminalReceipt {
    enum class Status { IDLE, PENDING, ACCEPTED, REFUSED, UNKNOWN }
    private val current = MutableStateFlow(Status.IDLE)
    val status = current.asStateFlow()

    fun begin(): Boolean {
        val old = current.value
        return old != Status.PENDING && current.compareAndSet(old, Status.PENDING)
    }

    fun finish(result: Status) {
        require(result == Status.ACCEPTED || result == Status.REFUSED || result == Status.UNKNOWN)
        current.compareAndSet(Status.PENDING, result)
    }

    fun dismiss(result: Status) {
        if (result != Status.PENDING) current.compareAndSet(result, Status.IDLE)
    }
}

internal class ProtectedTerminalInputRefused : IllegalStateException("PTY refused protected input")

/** CR is added by the sender and must fit Linux's canonical line buffer. */
internal fun validProtectedTerminalLine(value: String) = value.isNotEmpty() && value.length <= 4095 &&
    value.none { it.isISOControl() } && value.toByteArray().size <= 4095

internal data class TerminalGrid(val rows: Int, val cols: Int)

/** Estimate visible character cells and clamp them to the Engine's PTY ioctl limits. */
internal fun terminalGridSize(widthPx: Int, heightPx: Int, density: Float, fontScale: Float): TerminalGrid {
    require(density.isFinite() && density > 0f && fontScale.isFinite() && fontScale > 0f)
    val scale = fontScale.coerceIn(0.8f, 2.0f)
    val widthDp = widthPx / density
    val heightDp = heightPx / density
    val cols = ((widthDp - 20f).coerceAtLeast(8f) / (8.2f * scale)).toInt().coerceIn(1, 1000)
    val rows = ((heightDp - 12f).coerceAtLeast(18f) / (18f * scale)).toInt().coerceIn(1, 1000)
    return TerminalGrid(rows, cols)
}
