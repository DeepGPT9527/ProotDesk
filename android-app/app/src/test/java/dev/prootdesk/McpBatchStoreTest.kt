package dev.prootdesk

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpBatchStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun settingsFile() = File(temp.newFolder(), "settings.json")
    private val batch = mapOf(
        McpFeature.IMAGES_LIST to McpPermission.READ_ONLY,
        McpFeature.CONTAINERS_LIST to McpPermission.READ_ONLY,
        McpFeature.FILE_WRITE to McpPermission.OFF,
    )

    @Test fun commitPublishesAllChangesOnceOutsideLockAndPreservesOtherSettings() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.configureListener(19108, true)
        store.setBrowserOrigins(setOf("https://fixture.example"))
        store.setToken("batch-fixture")
        store.setAutoStartOnOpen(true)
        store.setServiceEnabled(true)
        store.setPermission(McpFeature.FILE_WRITE, McpPermission.READ_WRITE)
        store.setPermission(McpFeature.LOGS_TASK, McpPermission.READ_ONLY)
        val before = store.currentSettings()
        val epoch = store.generation()
        val expected = before.copy(permissions = before.permissions + batch)
        var callbacks = 0
        store.onChanged { listenerChanged ->
            callbacks++
            assertFalse(listenerChanged)
            assertFalse(Thread.holdsLock(store))
            assertEquals(epoch + 1, store.generation())
            assertEquals(expected, store.settings.value)
            val reloaded = McpAccessStore(file)
            // Loading expands omitted permissions to explicit OFF entries.
            val expanded = McpFeature.entries.associateWith { expected.permissions[it] ?: McpPermission.OFF }
            assertEquals(expected.copy(permissions = expanded), reloaded.currentSettings())
            assertEquals("batch-fixture", reloaded.tokenForLocalCopy())
        }
        assertTrue(store.applyPermissions(before, batch))
        assertEquals(1, callbacks)
        assertEquals(epoch + 1, store.generation())
        assertFalse(store.permits(McpFeature.FILE_WRITE, McpOperation.WRITE))
    }

    @Test fun emptyAndEffectiveNoOpsDoNotPersistNotifyOrAdvanceGeneration() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_ONLY)
        val before = store.currentSettings()
        val epoch = store.generation()
        store.onChanged { fail("Unexpected notification") }
        // Any attempted save would fail, including a write of byte-identical settings.
        assertTrue(File(file.parentFile, "settings.json.tmp").mkdir())
        assertFalse(store.applyPermissions(before, emptyMap()))
        assertFalse(store.applyPermissions(before, mapOf(
            McpFeature.IMAGES_LIST to McpPermission.READ_ONLY,
            McpFeature.FILE_READ to McpPermission.OFF,
        )))
        assertSame(before, store.settings.value)
        assertEquals(epoch, store.generation())
    }

    @Test fun stalePreviewCannotOverwriteAnInterveningPreferenceOrPermissionChange() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        val original = store.currentSettings()
        store.setAutoStartOnOpen(true)
        val autoStarted = store.currentSettings()
        store.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_WRITE)
        val latest = store.currentSettings()
        val epoch = store.generation()
        val disk = file.readBytes()
        store.onChanged { fail("Unexpected notification") }
        for (stale in listOf(original, autoStarted, latest.copy(autoStartOnOpen = false))) {
            assertThrows(IllegalStateException::class.java) { store.applyPermissions(stale, batch) }
        }
        assertSame(latest, store.currentSettings())
        assertEquals(epoch, store.generation())
        assertArrayEquals(disk, file.readBytes())
    }

    @Test fun failedCommitNeverPublishesTransientPermissions() = runBlocking {
        val file = settingsFile()
        val store = McpAccessStore(file)
        val before = store.currentSettings()
        val disk = file.readBytes()
        val epoch = store.generation()
        val observed = mutableListOf<McpLocalSettings>()
        val observer = launch(Dispatchers.Unconfined) { store.settings.collect { observed.add(it) } }
        try {
            store.onChanged { fail("Unexpected notification") }
            assertTrue(File(file.parentFile, "settings.json.tmp").mkdir())
            assertThrows(IOException::class.java) { store.applyPermissions(before, batch) }
            assertEquals(listOf(before), observed)
            assertSame(before, store.currentSettings())
            assertEquals(epoch, store.generation())
            assertArrayEquals(disk, file.readBytes())
            assertFalse(McpAccessStore(file).permits(McpFeature.IMAGES_LIST, McpOperation.READ))
        } finally { observer.cancelAndJoin() }
    }
}
