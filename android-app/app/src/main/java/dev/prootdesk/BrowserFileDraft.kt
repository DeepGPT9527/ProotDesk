package dev.prootdesk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

internal data class BrowserWrite(val path: String, val text: String, val hash: String)

internal class FileEditDraft(val session: String) {
    val original = mutableStateOf<FileReadResult?>(null)
    val text = mutableStateOf("")
    var saving by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    fun dirty() = original.value?.let { !it.truncated && it.text != null && it.text != text.value } == true

    suspend fun read(load: suspend () -> FileReadResult) {
        if (original.value != null || saving) return
        failure = null
        try {
            val result = load()
            original.value = result
            text.value = result.text.orEmpty()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            failure = fileErrorHint(e)
        }
    }

    fun request(path: String): BrowserWrite? {
        val source = original.value ?: return null
        return if (dirty() && !saving) BrowserWrite(path, text.value, source.sha256) else null
    }

    /** Keep the initial hash until the engine confirms this exact write, even across a retry. */
    suspend fun save(
        request: BrowserWrite,
        onFailure: suspend (Exception) -> Unit = {},
        write: suspend (BrowserWrite) -> Unit,
    ): Boolean {
        if (request != this.request(request.path)) return false
        saving = true
        failure = null
        try {
            write(request)
            original.value = null
            text.value = ""
            return true
        } catch (cancel: CancellationException) {
            failure = R.string.files_save_interrupted
            throw cancel
        } catch (e: Exception) {
            failure = fileErrorHint(e)
            onFailure(e)
            return false
        } finally {
            saving = false
        }
    }
}
