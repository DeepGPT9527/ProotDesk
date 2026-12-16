package dev.prootdesk

/** Remembers completed task IDs separately from image/runtime metadata. */
internal class PullCompletionTracker(
    initial: Set<String>,
    private val save: (Set<String>) -> Unit,
) {
    private val observed = initial.toMutableSet()
    private var initialized = false

    fun observe(tasks: List<PullTask>, enabled: Boolean): List<PullTask> {
        val completed = tasks.filter { it.state == PullState.DONE }
        val fresh = completed.filter { it.id !in observed }
        if (fresh.isNotEmpty()) {
            val next = observed + fresh.map { it.id }
            save(next) // Never publish a prompt before its deduplication state is saved.
            observed.addAll(next)
        }
        val notify = initialized && enabled
        initialized = true // Existing history at app open is never replayed.
        return if (notify) fresh else emptyList()
    }
}
