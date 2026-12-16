package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class PullCompletionTrackerTest {
    private fun task(id: String, state: PullState = PullState.DONE) =
        PullTask(id, "alpine:latest", state, "complete", "ready", imageDigest = "sha256:abc")

    @Test fun suppressesHistoryAndNotifiesEachNewCompletionOnce() {
        var persisted = emptySet<String>()
        val tracker = PullCompletionTracker(persisted) { persisted = it }
        assertTrue(tracker.observe(listOf(task("old")), true).isEmpty())
        val batch = listOf(task("old"), task("one"), task("two"), task("failed", PullState.FAILED))
        assertEquals(listOf("one", "two"), tracker.observe(batch, true).map { it.id })
        assertTrue(tracker.observe(batch, true).isEmpty())
        assertEquals(setOf("old", "one", "two"), persisted)
        val recreated = PullCompletionTracker(persisted) { persisted = it }
        assertTrue(recreated.observe(batch, true).isEmpty())
    }

    @Test fun disabledPreferenceDoesNotReplayCompletionsWhenEnabled() {
        val tracker = PullCompletionTracker(emptySet()) {}
        tracker.observe(emptyList(), true)
        assertTrue(tracker.observe(listOf(task("off")), false).isEmpty())
        assertTrue(tracker.observe(listOf(task("off")), true).isEmpty())
        assertEquals(listOf("new"), tracker.observe(listOf(task("new"), task("off")), true).map { it.id })
    }

    @Test fun failedDeduplicationSaveDoesNotConsumeTheCompletion() {
        var fail = false
        val tracker = PullCompletionTracker(emptySet()) { if (fail) error("disk failure") }
        tracker.observe(emptyList(), true)
        fail = true
        assertTrue(runCatching { tracker.observe(listOf(task("new")), true) }.isFailure)
        fail = false
        assertEquals(listOf("new"), tracker.observe(listOf(task("new")), true).map { it.id })
    }

    @Test fun selectsExactCommittedObjectEvenWhenTagsAndDigestsRepeat() {
        val correct = ImageRecord("task-id", "alpine:latest", "sha256:abc")
        val duplicate = correct.copy(id = "older-image")
        val wrongDigest = correct.copy(digest = "sha256:other")
        assertEquals(correct, completedPullImage(task("task-id"), listOf(duplicate, correct)))
        assertNull(completedPullImage(task("task-id"), listOf(duplicate, wrongDigest)))
        assertNull(completedPullImage(task("task-id"), emptyList()))
    }
}
