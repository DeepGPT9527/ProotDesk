package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real Engine rows/files; no container process or Android service is launched. */
class UpgradeTaskDeletionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private val engines = mutableListOf<Engine>()

    private class TestContext(private val home: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = File(home, "native").path }
        override fun getFilesDir(): File = home
        override fun getCacheDir(): File = File(home, "cache").apply { mkdirs() }
        override fun getApplicationInfo(): ApplicationInfo = info
        override fun getApplicationContext(): Context = this
    }

    @Before fun setup() { home = temp.newFolder("home") }
    @After fun teardown() = runBlocking { engines.forEach { it.shutdown() } }

    private fun newEngine(service: (Context) -> Unit = {}): Engine =
        Engine(TestContext(home), { error("Record deletion must not launch a process") }, service).also { engines.add(it) }

    private fun seed(id: String, state: String = "FAILED"): File = File(home, "upgrade-tasks/$id.json").apply {
        parentFile!!.mkdirs()
        writeText(JSONObject().put("id", id).put("containerId", "old").put("state", state)
            .put("message", "fixture").put("reference", "fixture:latest").put("imageId", "image")
            .put("candidateId", "candidate").put("createdAt", 123L).put("updatedAt", 456L).toString())
    }

    @Test(timeout = 15000) fun terminalDeletionPersistsAcrossEngineReloadAndKeepsRelatedResources() = runBlocking {
        val done = seed("done", "DONE")
        val failed = seed("failed")
        val keepTask = seed("keep")
        val keepJson = keepTask.readText()
        val resources = listOf(
            "containers/old/rootfs/data", "containers/candidate/rootfs/data",
            "volumes/old/data", "volumes/candidate/data", "volume-meta/old.json",
            "mapping-root/data.backup-fixture/file", "mapping-root/data/file", "images/image/rootfs/data",
        ).map { path -> File(home, path).apply { parentFile!!.mkdirs(); writeText(path) } }
        val engine = newEngine()
        engine.deleteUpgradeTask("done")
        engine.deleteUpgradeTask("failed")
        assertFalse(done.exists())
        assertFalse(failed.exists())
        assertEquals(listOf("keep"), engine.upgradeTasks.value.map { it.id })
        assertEquals(listOf("keep"), newEngine().upgradeTasks.value.map { it.id })
        assertEquals(keepJson, keepTask.readText())
        resources.forEach { assertEquals(it.relativeTo(home).invariantSeparatorsPath, it.readText()) }
    }

    @Test(timeout = 15000) fun missingAndUnsafeIdsFailWithoutChangingRowsOrFiles() = runBlocking {
        val keep = seed("keep")
        val before = keep.readText()
        val outside = File(home, "outside.json").apply { writeText("outside") }
        val engine = newEngine()
        val rows = engine.upgradeTasks.value
        assertTrue(runCatching { engine.deleteUpgradeTask("missing") }.exceptionOrNull()!!.message.orEmpty().contains("不存在"))
        assertTrue(runCatching { engine.deleteUpgradeTask("../outside") }.isFailure)
        assertEquals(rows, engine.upgradeTasks.value)
        assertEquals(before, keep.readText())
        assertEquals("outside", outside.readText())
    }

    @Test(timeout = 15000) fun unsafePersistenceFailureLeavesVisibleRowAndResourcesForRetry() = runBlocking {
        val record = seed("failed")
        val original = record.readText()
        val engine = newEngine()
        val rows = engine.upgradeTasks.value
        check(record.delete())
        check(record.mkdir())
        val keep = File(record, "resource").apply { writeText("keep") }
        val failure = runCatching { engine.deleteUpgradeTask("failed") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.message.orEmpty().contains("安全普通文件"))
        assertEquals(rows, engine.upgradeTasks.value)
        assertEquals("keep", keep.readText())
        check(keep.delete())
        check(record.delete())
        record.writeText(original)
        engine.deleteUpgradeTask("failed")
        assertTrue(engine.upgradeTasks.value.isEmpty())
        assertTrue(newEngine().upgradeTasks.value.isEmpty())
    }

    @Test(timeout = 15000) fun concurrentDeletesHaveOneSuccessAndCannotRecreateTheRecord() = runBlocking {
        val record = seed("failed")
        val engine = newEngine()
        val results = coroutineScope {
            List(2) { async(Dispatchers.IO) { runCatching { engine.deleteUpgradeTask("failed") } } }.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.isFailure })
        assertFalse(record.exists())
        assertTrue(engine.upgradeTasks.value.isEmpty())
        assertTrue(newEngine().upgradeTasks.value.isEmpty())
    }

    @Test(timeout = 15000) fun queuedActiveRunCannotBeDeletedButOlderRecordFromSameContainerCan(): Unit = runBlocking {
        seed("previous", "DONE")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val engine = newEngine {
            // The first refresh is synchronous in enqueueUpgrade. Gate the worker's
            // transferActivity callback so the test can observe its queued state.
            if (calls.incrementAndGet() == 2) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "fixture service gate timed out" }
            }
        }
        try {
            val id = engine.enqueueUpgrade("old", true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals("QUEUE", engine.upgradeTasks.value.first { it.id == id }.state)
            assertTrue(runCatching { engine.deleteUpgradeTask(id) }.isFailure)
            assertTrue(File(home, "upgrade-tasks/$id.json").isFile)
            engine.deleteUpgradeTask("previous")
            assertEquals(id, engine.upgradeTasks.value.single().id)
            release.countDown()
            withTimeout(5000) { engine.upgradeTasks.first { rows -> rows.singleOrNull()?.state == "FAILED" } }
        } finally { release.countDown() }
    }

    @Test(timeout = 15000) fun terminalActiveCompletionRejectsDeletionUntilCleanupThenCannotResurrect() = runBlocking {
        val finalizing = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var engine: Engine
        engine = newEngine {
            // R11 may publish service state at several legitimate lifecycle
            // points. Gate the first service call that observes terminal FAILED,
            // rather than relying on a call count.
            if (engine.upgradeTasks.value.singleOrNull()?.state == "FAILED") {
                finalizing.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "fixture finalization gate timed out" }
            }
        }
        try {
            val id = engine.enqueueUpgrade("missing-container", true)
            assertTrue(finalizing.await(5, TimeUnit.SECONDS))
            assertEquals("FAILED", engine.upgradeTasks.value.single().state)
            val record = File(home, "upgrade-tasks/$id.json")
            val before = record.readText()
            val failure = runCatching { engine.deleteUpgradeTask(id) }.exceptionOrNull()
            assertTrue(failure!!.message.orEmpty().contains("收尾"))
            assertEquals(before, record.readText())
            assertEquals(id, engine.upgradeTasks.value.single().id)
            val deleting = async(Dispatchers.IO) {
                withTimeout(5000) {
                    while (true) {
                        val result = runCatching { engine.deleteUpgradeTask(id) }
                        if (result.isSuccess) break
                        check(result.exceptionOrNull()!!.message.orEmpty().contains("收尾"))
                        delay(10)
                    }
                }
            }
            release.countDown()
            deleting.await()
            assertFalse(record.exists())
            assertTrue(engine.upgradeTasks.value.isEmpty())
            assertTrue(newEngine().upgradeTasks.value.isEmpty())
        } finally { release.countDown() }
    }
}
