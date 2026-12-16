package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Pure JVM failure injection: no Android runtime, native process, or network. */
class PullFailureInjectionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun blockSnapshot(home: File, id: String): File =
        File(home, "pull-tasks/$id.json.tmp").also { check(it.mkdir()) }

    private fun snapshot(home: File, id: String) =
        JSONObject(File(home, "pull-tasks/$id.json").readText())

    @Test fun failedCreationDoesNotPublishAGhostTask() {
        val home = temp.newFolder()
        val store = PullTaskStore(home)
        blockSnapshot(home, "new")

        val failure = runCatching { store.create("new", "fixture:new") }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertNull(store.getOrNull("new"))
        assertFalse(File(home, "pull-tasks/new.json").exists())
    }

    @Test fun failedProgressCommitRetainsPreviousMemoryAndDiskUntilRunnerFinalizes() {
        val home = temp.newFolder()
        val store = PullTaskStore(home)
        store.create("task", "fixture:tag")
        val before = store.get("task")
        val diskBefore = snapshot(home, "task").toString()
        blockSnapshot(home, "task")

        val failure = runCatching {
            store.event("task", JSONObject().put("stage", "extract").put("message", "not committed"))
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(before, store.get("task"))
        assertEquals(diskBefore, snapshot(home, "task").toString())
    }

    @Test fun runnerFallbackAfterFailedFinalSnapshotIsVisibleRetryableAndExplicitlyVolatile() {
        val home = temp.newFolder()
        val store = PullTaskStore(home)
        store.create("task", "fixture:tag")
        val pin = "sha256:" + "a".repeat(64)
        store.event("task", JSONObject().put("stage", "download").put("imageDigest", pin)
            .put("layers", JSONArray().put(JSONObject().put("digest", pin).put("size", 100).put("downloaded", 37))))
        store.create("other", "fixture:other")
        val before = store.get("task")
        val blocker = blockSnapshot(home, "task")

        val failure = runCatching { store.finish("task", false, "ordinary pull failure") }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(PullState.RUNNING, store.get("task").state)
        assertTrue(runCatching { store.begin("task") }.isFailure)

        // Engine calls this only after the runner's persistent finalization failed.
        store.failedInMemory("task", "snapshot failed token=do-not-publish")
        val recovered = store.get("task")
        assertEquals(PullState.FAILED, recovered.state)
        assertTrue(recovered.message.contains("仅本次会话"))
        assertTrue(recovered.message.contains("未保存"))
        assertFalse(recovered.message.contains("do-not-publish"))
        assertEquals(before.reference, recovered.reference)
        assertEquals(before.imageDigest, recovered.imageDigest)
        assertEquals(before.layers, recovered.layers)
        assertEquals(before.createdAt, recovered.createdAt)
        assertEquals(listOf("other", "task"), store.tasks.value.map { it.id })
        assertEquals(PullState.RUNNING, store.get("other").state)
        assertEquals("RUNNING", snapshot(home, "task").getString("state"))
        assertEquals(PullState.INTERRUPTED, PullTaskStore(home).get("task").state)

        // Storage has to recover before a retry can be durably accepted.
        assertTrue(runCatching { store.begin("task") }.exceptionOrNull() is IOException)
        assertEquals(PullState.FAILED, store.get("task").state)
        Files.delete(blocker.toPath())
        store.begin("task")
        assertEquals(PullState.RUNNING, store.get("task").state)
        store.finish("task", false, "retry failure saved")
        assertEquals(PullState.FAILED, PullTaskStore(home).get("task").state)
    }

    @Test fun runnerFallbackDoesNotOverwriteOtherTerminalStatesOrReviveRemovedTasks() {
        val store = PullTaskStore(temp.newFolder())
        store.create("done", "fixture:done"); store.finish("done", true, "ready")
        store.create("paused", "fixture:paused"); store.paused("paused")
        store.create("interrupted", "fixture:interrupted"); store.interrupted("interrupted")
        store.create("failed", "fixture:failed"); store.finish("failed", false, "original failure")
        store.create("removed", "fixture:removed"); store.remove("removed")
        val before = store.tasks.value

        listOf("done", "paused", "interrupted", "failed", "removed", "missing").forEach {
            store.failedInMemory(it, "late runner failure")
        }

        assertEquals(before, store.tasks.value)
        assertNull(store.getOrNull("removed"))
    }

    @Test fun journalWriteFailureRetainsSanitizedMemoryEntryWithoutThrowing() {
        val home = temp.newFolder()
        val journal = JournalStore(home)
        val logPath = File(home, "logs/engine-client.jsonl")
        assertTrue(logPath.mkdir())

        journal.append(LogSource.PULL, "pull failed password=do-not-publish", "ERROR", "task")
        journal.append(LogSource.CLIENT, "operation failed while reporting pull failure", "ERROR")

        assertEquals(2, journal.entries.value.size)
        assertEquals(LogSource.PULL, journal.entries.value.first().source)
        assertFalse(journal.entries.value.first().message.contains("do-not-publish"))
        assertTrue(logPath.isDirectory)
        assertTrue(JournalStore(home).entries.value.isEmpty())
    }
}
