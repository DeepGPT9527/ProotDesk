package dev.prootdesk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/** A request, its entries and its error belong to one visit to one directory. */
internal class BrowserDirectory(val path: String) {
    var revision by mutableIntStateOf(0)
        private set
    var listing by mutableStateOf<ContainerFileListing?>(null)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var loadingMore by mutableStateOf(false)
        private set

    fun refresh() {
        revision++
        listing = null
        failure = null
        loading = true
        loadingMore = false
    }

    suspend fun load(more: Boolean = false, fetch: suspend (String, Int) -> ContainerFileListing): Boolean {
        val before = listing
        if (more && (loading || loadingMore)) return false
        val offset = if (more) before?.nextOffset ?: return false else 0
        val request = revision
        if (more) loadingMore = true else loading = true
        failure = null
        try {
            val page = fetch(path, offset)
            if (request != revision) return false
            if (page.path != path) throw BrowserFileFailure(R.string.files_changed)
            listing = if (more) checkNotNull(before).appendPage(page) else page
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            if (request == revision) failure = fileErrorHint(e)
            return false
        } finally {
            if (request == revision) {
                if (more) loadingMore = false else loading = false
            }
        }
    }
}
