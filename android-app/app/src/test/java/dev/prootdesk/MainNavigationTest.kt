package dev.prootdesk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MainNavigationTest {
    private fun container(id: String, name: String, state: Status = Status.STOPPED) =
        ContainerRecord(id, name, "image-$id", "registry.example/$name:latest", state)

    @Test fun filePickerIncludesStoppedRunningAndErrorContainersWithoutChangingOrder() {
        val stopped = container("stopped-id", "stopped")
        val running = container("running-id", "running", Status.RUNNING)
        val failed = container("failed-id", "failed", Status.ERROR)
        val starting = container("starting-id", "starting", Status.STARTING)
        val stopping = container("stopping-id", "stopping", Status.STOPPING)
        assertEquals(listOf(stopped, failed, running),
            MainFileNavigation.candidates(listOf(starting, stopped, failed, stopping, running)))
    }

    @Test fun filePickerSearchMatchesNameReferenceAndIdWithTrimAndCaseFolding() {
        val first = container("one-id", "示例 Web")
        val second = container("two-id", "database")
        val rows = listOf(second, first)
        assertEquals(rows, MainFileNavigation.candidates(rows, "   "))
        assertEquals(listOf(first), MainFileNavigation.candidates(rows, " 示例 WEB "))
        assertEquals(listOf(second), MainFileNavigation.candidates(rows, "REGISTRY.EXAMPLE/DATABASE"))
        assertEquals(listOf(first), MainFileNavigation.candidates(rows, " ONE-ID "))
        assertEquals(emptyList<ContainerRecord>(), MainFileNavigation.candidates(rows, "not-present"))
    }

    @Test fun filePickerResolutionRequiresExactIdAndUsesTheLatestInventory() {
        val original = container("target-id", "same-name")
        val another = container("other-id", "same-name")
        val latest = original.copy(name = "renamed")
        assertSame(latest, MainFileNavigation.resolve(listOf(another, latest), original.id))
        assertNull(MainFileNavigation.resolve(listOf(another), original.id))
        assertNull(MainFileNavigation.resolve(listOf(latest), "same-name"))
        assertNull(MainFileNavigation.resolve(listOf(latest.copy(state = Status.STARTING)), original.id))
        assertNull(MainFileNavigation.resolve(listOf(latest.copy(state = Status.STOPPING)), original.id))
    }
}
