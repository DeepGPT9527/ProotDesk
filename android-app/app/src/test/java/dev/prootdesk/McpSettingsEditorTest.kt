package dev.prootdesk

import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.URISyntaxException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpSettingsEditorTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedWriteNeverPublishesDraftOrDropsInputAndCanBeRetried() = runBlocking {
        val file = File(temp.root, "settings.json")
        val access = McpAccessStore(file)
        access.setToken("existing-fixture")
        val before = access.currentSettings()
        val original = file.readBytes()
        val epoch = access.generation()
        val observed = mutableListOf<McpLocalSettings>()
        val watcher = launch(Dispatchers.Unconfined) { access.settings.collect { observed += it } }
        val editor = McpSettingsEditor(before).apply {
            port = "19108"
            origins = "https://example.invalid"
            tokenDraft = "replacement-fixture"
        }
        val blocked = File(temp.root, "settings.json.tmp")
        assertTrue(blocked.mkdir())
        val saves = linkedMapOf<McpSetting, () -> Unit>(
            McpSetting.LISTENER to { access.configureListener(editor.port.toInt(), true) },
            McpSetting.ORIGINS to { access.setBrowserOrigins(setOf(editor.origins)) },
            McpSetting.AUTO_START to { access.setAutoStartOnOpen(true) },
            McpSetting.PERMISSIONS to { access.setPermission(McpFeature.FILE_READ, McpPermission.READ_ONLY) },
            McpSetting.REVOKE to { access.revokeToken() },
            McpSetting.TOKEN to { access.setToken(editor.tokenDraft) },
        )
        try {
            for ((setting, save) in saves) {
                val messages = mutableListOf<Int>()
                editor.perform(this, setting, { messages += it }, { fail("Save should have failed") }, save)!!.join()
                assertFalse(editor.busy)
                assertEquals(listOf(setting.failure(IOException())), messages)
                assertEquals(messages.single(), editor.failureFor(setting))
                assertEquals("19108", editor.port)
                assertEquals("https://example.invalid", editor.origins)
                assertEquals("replacement-fixture", editor.tokenDraft)
                assertTrue(access.authenticates("Bearer existing-fixture"))
                assertArrayEquals(original, file.readBytes())
                assertEquals(epoch, access.generation())
                assertEquals(listOf(before), observed)
            }
        } finally { watcher.cancelAndJoin() }
        assertTrue(blocked.delete())
        for ((setting, save) in saves) {
            editor.perform(this, setting, { fail("Retry failed") }, save = save)!!.join()
            assertNull(editor.failureFor(setting))
            assertFalse(editor.busy)
        }
        assertEquals("", editor.tokenDraft)
        val restored = McpAccessStore(file)
        assertTrue(restored.authenticates("Bearer replacement-fixture"))
        assertEquals(19108, restored.currentSettings().port)
        assertEquals(setOf(editor.origins), restored.currentSettings().origins)
        assertTrue(restored.permits(McpFeature.FILE_READ, McpOperation.READ))
    }

    @Test fun permissionPreviewSurvivesStorageFailureButRequiresReviewAfterAChange() = runBlocking {
        val file = File(temp.root, "settings.json")
        val store = McpAccessStore(file)
        val before = store.currentSettings()
        val plan = McpPermissionPlan(before, "Files", permissionRows(listOf(McpFakeFixture().tool)), McpPermission.READ_ONLY)
        val editor = McpSettingsEditor(before).apply { preview = plan }
        val blocker = File(temp.root, "settings.json.tmp")
        assertTrue(blocker.mkdir())
        suspend fun apply() {
            editor.perform(this, McpSetting.PERMISSIONS, {}) {
                store.applyPermissions(plan.expected, plan.changes)
            }!!.join()
        }
        apply()
        assertSame(plan, editor.preview)
        assertFalse(editor.busy)
        assertEquals(R.string.mcp_permission_save_failed, editor.failureFor(McpSetting.PERMISSIONS))
        assertTrue(blocker.delete())
        store.setAutoStartOnOpen(true)
        apply()
        assertNull(editor.preview)
        assertEquals(R.string.mcp_preview_changed, editor.failureFor(McpSetting.PERMISSIONS))
        assertFalse(store.permits(McpFeature.FILE_READ, McpOperation.READ))
    }

    @Test(timeout = 10000) fun concurrentClickIsIgnoredAndCancellationRestoresControls() = runBlocking {
        val editor = McpSettingsEditor(McpLocalSettings()).apply { tokenDraft = "unsaved-fixture" }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = editor.perform(this, McpSetting.TOKEN, { fail("Do not report cancellation as a save failure") }) {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }!!
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(editor.busy)
            assertNull(editor.perform(this, McpSetting.TOKEN, {}) { fail("Duplicate submission") })
            first.cancel()
        } finally { release.countDown() }
        first.join()
        assertFalse(editor.busy)
        assertEquals("unsaved-fixture", editor.tokenDraft)
        assertNull(editor.failureFor(McpSetting.TOKEN))
    }

    @Test fun validationAndServiceFailuresSelectSafeLocalMessages() {
        assertEquals(R.string.mcp_port_invalid, McpSetting.LISTENER.failure(NumberFormatException("private")))
        assertEquals(R.string.mcp_origins_invalid, McpSetting.ORIGINS.failure(URISyntaxException("private", "invalid")))
        assertEquals(R.string.mcp_token_invalid, McpSetting.TOKEN.failure(IllegalArgumentException("private")))
        assertEquals(R.string.mcp_port_busy, McpSetting.START.failure(BindException("private")))
        assertEquals(R.string.mcp_foreground_denied, McpSetting.START.failure(McpForegroundRejected(SecurityException("private"))))
        assertEquals(R.string.mcp_stop_save_failed, McpSetting.STOP.failure(IOException("private")))
    }
}
