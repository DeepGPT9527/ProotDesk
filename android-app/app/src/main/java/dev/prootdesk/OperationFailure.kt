package dev.prootdesk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun operationFailure(
    failure: Exception,
    fallback: String,
    record: (String) -> Unit,
): String {
    if (failure is CancellationException) throw failure
    val message = failure.message?.takeIf { it.isNotBlank() }?.let { JournalStore.sanitize(it) } ?: fallback
    try {
        withContext(Dispatchers.IO) { record("$fallback：${failure.javaClass.simpleName}") }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // A failed journal write must not replace the original UI error.
    }
    return message
}
