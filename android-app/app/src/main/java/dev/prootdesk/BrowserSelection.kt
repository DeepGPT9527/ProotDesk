package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject

/** Selection is limited to a single directory and a bounded number of visible entries. */
internal object BrowserSelection {
    const val MAX_ITEMS = 64

    fun toggle(current: List<ContainerFileEntry>, entry: ContainerFileEntry): List<ContainerFileEntry>? {
        val existing = current.indexOfFirst { it.path == entry.path }
        if (existing >= 0) return current.toMutableList().also { it.removeAt(existing) }
        if (current.size >= MAX_ITEMS) return null
        return current + entry
    }

    fun selectPage(current: List<ContainerFileEntry>, page: List<ContainerFileEntry>): List<ContainerFileEntry>? {
        val merged = LinkedHashMap<String, ContainerFileEntry>()
        current.forEach { merged[it.path] = it }
        page.forEach { merged[it.path] = it }
        if (merged.size > MAX_ITEMS) return null
        return merged.values.toList()
    }

    fun directoryCount(entries: List<ContainerFileEntry>) = entries.count { it.kind == "directory" }
}

internal enum class BatchAction(val label: Int) {
    COPY(R.string.files_copy),
    MOVE(R.string.files_move),
    ARCHIVE(R.string.files_archive),
    DELETE(R.string.files_delete_selected),
}

internal class BatchFileFailure(val completed: Int, val hint: Int) :
    IllegalStateException("Container batch operation incomplete")

internal fun selectionRequest(
    namespace: ContainerNamespace,
    entries: List<ContainerFileEntry>,
    action: BatchAction,
    target: String,
    confirmedDelete: Boolean,
): JSONObject {
    require(entries.size in 1..BrowserSelection.MAX_ITEMS)
    val parent = ContainerFileUiInput.parent(entries.first().path)
    val paths = HashSet<String>()
    val rows = JSONArray()
    val identity = Regex("[0-9a-f]{64}")
    entries.forEach { entry ->
        require(namespace.requireMutation(entry.path) == entry.path && paths.add(entry.path))
        require(ContainerFileUiInput.parent(entry.path) == parent && entry.name == entry.path.substringAfterLast('/'))
        if (!identity.matches(entry.identity)) throw BrowserFileFailure(R.string.files_changed)
        rows.put(JSONObject().put("path", entry.path).put("name", entry.name).put("kind", entry.kind)
            .put("size", entry.size).put("mode", entry.mode).put("modifiedMs", entry.modifiedMs).put("mounted", entry.mounted)
            .put("identity", entry.identity))
    }
    val destination = when (action) {
        BatchAction.DELETE -> {
            require(confirmedDelete && target.isEmpty())
            ""
        }
        BatchAction.ARCHIVE -> namespace.requireMutation(target)
        BatchAction.COPY, BatchAction.MOVE -> ContainerNamespace.guestPath(target)
    }
    if (action != BatchAction.DELETE) {
        require(entries.none { it.path == destination || destination.startsWith(it.path + "/") }) { "无效的逻辑路径" }
    }
    return JSONObject().put("action", action.name.lowercase()).put("entries", rows)
        .put("target", destination).put("recursive", action == BatchAction.DELETE && BrowserSelection.directoryCount(entries) > 0)
}
