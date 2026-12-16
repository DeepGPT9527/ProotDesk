package dev.prootdesk

/** Entry selection for the existing Engine-backed container file browser. */
internal object MainFileNavigation {
    fun candidates(containers: List<ContainerRecord>, query: String = ""): List<ContainerRecord> {
        val needle = query.trim()
        return containers.filter { container ->
            available(container) && (needle.isEmpty() ||
                listOf(container.name, container.image, container.id).any { it.contains(needle, ignoreCase = true) })
        }
    }

    /** Resolve against the latest inventory on click; never keep a stale picker snapshot as authority. */
    fun resolve(containers: List<ContainerRecord>, id: String): ContainerRecord? =
        containers.firstOrNull { it.id == id && available(it) }

    private fun available(container: ContainerRecord): Boolean =
        container.state != Status.STARTING && container.state != Status.STOPPING
}
