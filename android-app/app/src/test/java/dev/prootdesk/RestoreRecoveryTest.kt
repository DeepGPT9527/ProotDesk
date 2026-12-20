package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.UUID

class RestoreRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val home get() = folder.root
    private val store by lazy { VolumeStore(home) { error("No core during recovery") } }
    private fun transaction(): RestoreTransaction {
        File(home, "containers").mkdirs()
        return RestoreTransaction(home, UUID.randomUUID().toString()).also { it.begin() }
    }
    private fun pending() = pendingRestores(home, store, emptySet()).single()
    private fun stage(tx: RestoreTransaction): List<VolumeMount> {
        val payload = File(tx.work, "payload/mounts").apply { mkdirs() }
        File(payload, "0").mkdir()
        File(payload, "0/item").writeText("volume")
        File(payload, "1").mkdir()
        File(payload, "1/item").writeText("mapping")
        val old = listOf(VolumeMount("old", "/vol"), VolumeMount("", "/dir", MountSource.WORKSPACE, "data"))
        return store.restorePayloads(payload, old, "copy", mutableListOf(), tx)
    }

    @Test fun rejectsLinkedTransferDirectoryEvenUnderAnAliasedAppHome() {
        val app = folder.newFolder()
        val alias = File(home, "0")
        val outside = folder.newFolder()
        Files.createSymbolicLink(alias.toPath(), app.toPath())
        Files.createSymbolicLink(File(app, "transfers").toPath(), outside.toPath())
        val tx = RestoreTransaction(alias, UUID.randomUUID().toString())
        assertTrue(runCatching { tx.begin() }.isFailure)
        assertTrue(outside.list()!!.isEmpty())
    }

    @Test fun onlyShowsInterruptedRestoresAndPreservesUntrackedTransfers() {
        val tx = transaction()
        val unrelated = File(tx.work.parentFile, "old-download").apply { writeText("keep") }
        assertTrue(pendingRestores(home, store, setOf(tx.id)).isEmpty())
        assertEquals(RestoreReview.State.TEMP, pending().state)
        tx.cleanup(store, pending())
        assertFalse(tx.work.exists())
        assertEquals("keep", unrelated.readText())
    }

    @Test fun cleansUnpublishedSourcesAndPrivateStageAfterRestart() {
        val tx = transaction()
        val paths = stage(tx).map { store.source(it) }
        val row = pending()
        assertEquals(RestoreReview.State.UNPUBLISHED, row.state)
        assertEquals(2, row.removable.size)
        RestoreTransaction(home, tx.id).cleanup(VolumeStore(home) {}, row)
        assertTrue(paths.none { it.exists() })
        assertFalse(tx.work.exists())
        assertTrue(File(home, "volume-meta").list()!!.isEmpty())
    }

    @Test fun rechecksPreviousAndStagedReferencesBeforeCleanup() {
        val tx = transaction()
        val mounts = stage(tx)
        val stale = pending()
        fun config(dir: String, name: String, list: List<VolumeMount>) {
            File(home, "containers/$dir").mkdirs()
            File(home, "containers/$dir/$name").writeText(JSONObject().put("schemaVersion", 3)
                .put("mounts", store.json(list)).toString())
        }
        config("other", "meta.json", emptyList())
        config("other", "meta.prev.json", listOf(mounts[0]))
        config(".creating-next", "meta.json", listOf(mounts[1].copy(sourcePath = mounts[1].sourcePath + "/item", kind = MountKind.FILE)))
        assertTrue(runCatching { tx.cleanup(store, stale) }.isFailure)
        assertEquals(2, pending().retained)
        tx.cleanup(store, pending())
        assertEquals("volume", File(store.source(mounts[0]), "item").readText())
        assertEquals("mapping", File(store.source(mounts[1]), "item").readText())
    }

    @Test fun committedRestoreNeverRollsBackEvenAfterContainerRemoval() {
        val tx = transaction()
        val paths = stage(tx).map { store.source(it) }
        val target = File(home, "containers/${tx.id}")
        Files.move(tx.stage.toPath(), target.toPath())
        assertEquals(RestoreReview.State.PUBLISHED, pending().state)
        assertTrue(target.delete())
        tx.cleanup(store, pending())
        assertTrue(paths.all { File(it, "item").exists() })
    }

    @Test fun replacementLinkAndDamagedPlanAreNeverFollowed() {
        val tx = transaction()
        val mounts = stage(tx)
        val old = pending()
        val file = store.source(mounts[1])
        val safe = folder.newFolder()
        val keep = File(safe, "value").apply { writeText("keep") }
        Files.move(file.toPath(), File(safe, "original").toPath())
        Files.createSymbolicLink(file.toPath(), safe.toPath())
        assertEquals(RestoreReview.State.BLOCKED, pending().state)
        assertTrue(runCatching { tx.cleanup(store, old) }.isFailure)
        Files.delete(file.toPath())
        file.mkdir()
        assertEquals(1, pending().retained)
        File(tx.work, "plan.json").writeText("{")
        assertEquals(RestoreReview.State.BLOCKED, pending().state)
        assertTrue(runCatching { tx.cleanup(store, old) }.isFailure)
        assertEquals("keep", keep.readText())
        assertTrue(file.exists())
        assertTrue(store.source(mounts[0]).exists())
    }
}
