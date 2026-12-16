package dev.prootdesk

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSearchTest {
    private val containers = listOf(
        ContainerRecord("abc123", "Web UI", "img-1", "ghcr.io/acme/web:stable"),
        ContainerRecord("def456", "Database", "img-2", "postgres:16"),
    )
    private val images = listOf(
        ImageRecord("img-1", "ghcr.io/acme/web:stable", "sha256:web"),
        ImageRecord("img-2", "docker.io/library/postgres:16", "sha256:postgres"),
    )

    @Test fun imageSortingKeepsUnknownSizesLastAndUsesStableIdsForTies() {
        val rows = listOf(
            images[0].copy(id = "z", defaults = ImageDefaults(rootfsBytes = 50)),
            images[1].copy(id = "a", defaults = ImageDefaults(rootfsBytes = 50)),
            images[0].copy(id = "unknown", defaults = ImageDefaults(rootfsBytes = null)),
            images[1].copy(id = "large", defaults = ImageDefaults(rootfsBytes = 100)),
        )
        assertEquals(listOf("a", "large", "unknown", "z"), sortHomeImages(rows, HomeImageSort.NAME_ASC).map { it.id })
        assertEquals(listOf("a", "z", "large", "unknown"), sortHomeImages(rows, HomeImageSort.ROOTFS_ASC).map { it.id })
        assertEquals(listOf("large", "a", "z", "unknown"), sortHomeImages(rows, HomeImageSort.ROOTFS_DESC).map { it.id })
    }

    @Test fun runningContainersComeFirstWithStableNameAndIdOrder() {
        val stopped = containers[0].copy(id = "stopped", name = "A", state = Status.STOPPED)
        val runningZ = stopped.copy(id = "run-z", name = "Z", state = Status.RUNNING)
        val runningA = stopped.copy(id = "run-a", name = "a", state = Status.RUNNING)
        val runningTie = runningA.copy(id = "run-b", name = "A")
        val failed = stopped.copy(id = "failed", name = "B", state = Status.ERROR)
        val input = listOf(stopped, runningZ, failed, runningTie, runningA)
        val expected = listOf(runningA, runningTie, runningZ, stopped, failed)
        assertEquals(expected, sortHomeContainers(input))
        assertEquals(expected, sortHomeContainers(input.reversed()))
        val started = stopped.copy(state = Status.RUNNING)
        assertEquals(listOf(runningA, runningTie, started, runningZ, failed),
            sortHomeContainers(input.map { if (it.id == stopped.id) started else it }))
    }

    @Test fun blankQueryKeepsAllItems() {
        assertEquals(containers, filterHomeContainers(containers, "   "))
        assertEquals(images, filterHomeImages(images, ""))
    }

    @Test fun containerSearchMatchesNameReferenceAndIdCaseInsensitively() {
        assertEquals(listOf(containers[0]), filterHomeContainers(containers, "web ui"))
        assertEquals(listOf(containers[0]), filterHomeContainers(containers, "GHCR.IO/ACME/WEB:STABLE"))
        assertEquals(listOf(containers[1]), filterHomeContainers(containers, "DEF456"))
    }

    @Test fun trimmedQueryPreservesMatchingOrderAndDoesNotMatchUnrelatedFields() {
        val ordered = listOf(containers[1], containers[0])
        assertEquals(ordered, filterHomeContainers(ordered, "  e  "))
        assertEquals(listOf(containers[0]), filterHomeContainers(ordered, "  ABC123  "))
        assertEquals(emptyList<ContainerRecord>(), filterHomeContainers(ordered, "missing-container"))
        assertEquals(emptyList<ContainerRecord>(), filterHomeContainers(ordered, "img-1"))
        assertEquals(emptyList<ImageRecord>(), filterHomeImages(images, "missing-digest"))
    }

    @Test fun imageSearchMatchesReferenceDigestAndId() {
        assertEquals(listOf(images[0]), filterHomeImages(images, "ghcr.io/acme"))
        assertEquals(listOf(images[1]), filterHomeImages(images, "POSTGRES:16"))
        assertEquals(listOf(images[0]), filterHomeImages(images, "sha256:web"))
        assertEquals(listOf(images[0]), filterHomeImages(images, "img-1"))
        assertEquals(emptyList<ImageRecord>(), filterHomeImages(images, "missing:tag"))
    }

    @Test fun containerStatusFiltersComposeWithSearchAndPreserveOrder() {
        val rows = listOf(
            containers[0].copy(state = Status.RUNNING),
            containers[1].copy(state = Status.ERROR),
            containers[0].copy(id = "third", name = "Web staging", state = Status.STARTING),
            containers[1].copy(id = "fourth", name = "DB old", state = Status.STOPPED),
            containers[0].copy(id = "fifth", name = "Web stopping", state = Status.STOPPING),
        )
        assertEquals(listOf(rows[0]), filterHomeContainers(rows, "web", HomeContainerFilter.RUNNING))
        assertEquals(listOf(rows[1]), filterHomeContainers(rows, "", HomeContainerFilter.ERROR))
        assertEquals(listOf(rows[2], rows[4]), filterHomeContainers(rows, "web", HomeContainerFilter.TRANSITIONAL))
        assertEquals(listOf(rows[3]), filterHomeContainers(rows, "", HomeContainerFilter.STOPPED))
        assertEquals(rows, filterHomeContainers(rows, "", HomeContainerFilter.ALL))
    }

    @Test fun imageUsageFiltersUseContainerImageIdsAndComposeWithQuery() {
        assertEquals(listOf(images[0]), filterHomeImages(images, "", HomeImageFilter.USED, setOf("img-1")))
        assertEquals(listOf(images[1]), filterHomeImages(images, "", HomeImageFilter.UNUSED, setOf("img-1")))
        assertEquals(listOf(images[0]), filterHomeImages(images, "web", HomeImageFilter.USED, setOf("img-1")))
        assertEquals(emptyList<ImageRecord>(), filterHomeImages(images, "web", HomeImageFilter.UNUSED, setOf("img-1")))
    }
}
