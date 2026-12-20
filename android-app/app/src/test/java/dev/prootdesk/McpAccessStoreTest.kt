package dev.prootdesk

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpAccessStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun settingsFile() = File(temp.newFolder(), "settings.json")
    private val custom = "local-fixture-token_0123456789"

    @Test fun existingFullAccessLeavesBackupAndRestoreOffUntilGrantedSeparately() {
        val file = settingsFile()
        val oldGrants = JSONObject()
        val backup = McpFeature.CONTAINER_BACKUP
        val restore = McpFeature.CONTAINER_RESTORE
        for (feature in McpFeature.entries) {
            if (feature != backup && feature != restore) oldGrants.put(feature.name, "READ_WRITE")
        }
        file.writeText(JSONObject().put("authMode", "NONE").put("permissions", oldGrants).toString())
        val upgraded = McpAccessStore(file)
        assertTrue(upgraded.permits(McpFeature.IMAGE_EXPORT, McpOperation.READ))
        assertTrue(upgraded.permits(McpFeature.IMAGE_IMPORT, McpOperation.WRITE))
        assertEquals(McpPermission.OFF, upgraded.currentSettings().permissions[backup])
        assertEquals(McpPermission.OFF, upgraded.currentSettings().permissions[restore])

        upgraded.setPermission(backup, McpPermission.READ_ONLY)
        val reloaded = McpAccessStore(file)
        assertTrue(reloaded.permits(backup, McpOperation.READ))
        assertFalse(reloaded.permits(restore, McpOperation.WRITE))
        reloaded.setPermission(backup, McpPermission.OFF)
        reloaded.setPermission(restore, McpPermission.READ_WRITE)
        val restoreOnly = McpAccessStore(file)
        assertFalse(restoreOnly.permits(backup, McpOperation.READ))
        assertTrue(restoreOnly.permits(restore, McpOperation.WRITE))
    }

    @Test fun autoStartMigratesLegacyEnabledAndPreservesConnectionAndCredential() {
        val file = settingsFile()
        file.writeText(JSONObject().put("authMode", "TOKEN").put("token", custom).put("enabled", true)
            .put("port", 19108).put("lan", true).put("origins", org.json.JSONArray(listOf("https://fixture.example")))
            .put("permissions", JSONObject().put("FILE_READ", "READ_ONLY")).toString())
        val store = McpAccessStore(file)
        assertTrue(store.currentSettings().autoStartOnOpen)
        assertEquals(custom, store.tokenForLocalCopy())
        assertEquals(19108, store.currentSettings().port)
        assertTrue(store.currentSettings().lan)
        assertEquals(setOf("https://fixture.example"), store.currentSettings().origins)
        assertTrue(store.permits(McpFeature.FILE_READ, McpOperation.READ))
        assertTrue(JSONObject(file.readText()).getBoolean("autoStartOnOpen"))
        store.setAutoStartOnOpen(false)
        assertTrue(store.currentSettings().enabled)
        assertFalse(McpAccessStore(file).currentSettings().autoStartOnOpen)
        assertEquals(custom, McpAccessStore(file).tokenForLocalCopy())
    }
    @Test fun explicitAutoStartIsIndependentOfLastServiceChoiceAndDoesNotInvalidateAuth() {
        val file = settingsFile(); val store = McpAccessStore(file)
        assertFalse(store.currentSettings().autoStartOnOpen)
        val epoch = store.generation(); var notifications = 0
        store.onChanged { notifications++ }
        store.setServiceEnabled(true)
        assertFalse(store.currentSettings().autoStartOnOpen)
        store.setAutoStartOnOpen(true)
        store.setServiceEnabled(false)
        assertTrue(store.currentSettings().autoStartOnOpen)
        assertFalse(store.currentSettings().enabled)
        assertEquals(epoch, store.generation()); assertEquals(0, notifications)
        store.configureListener(19108, true)
        assertTrue(store.currentSettings().autoStartOnOpen)
        store.revokeToken()
        assertFalse(store.currentSettings().autoStartOnOpen)
    }

    @Test fun freshStoreIsPasswordlessAndPersistsThatChoice() {
        val file = settingsFile()
        val first = McpAccessStore(file)
        assertFalse(first.hasToken())
        assertTrue(first.canStart())
        assertTrue(first.authenticates(null))
        assertEquals(McpAuthMode.NONE, first.currentSettings().authMode)
        assertFalse(first.currentSettings().enabled)
        val saved = JSONObject(file.readText())
        assertEquals("NONE", saved.getString("authMode"))
        assertFalse(saved.getBoolean("revoked"))
        repeat(5) {
            val reload = McpAccessStore(file)
            assertNull(reload.tokenForLocalCopy())
            assertEquals(McpAuthMode.NONE, reload.currentSettings().authMode)
            assertTrue(reload.authenticates(null))
        }
    }
    @Test fun generatedTokenSurvivesRepeatedProcessReloads() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.rotateToken()
        val first = store.tokenForLocalCopy()!!
        repeat(5) {
            val reloaded = McpAccessStore(file)
            assertEquals(first, reloaded.tokenForLocalCopy())
            assertTrue(reloaded.authenticates("Bearer $first"))
            assertFalse(reloaded.authenticates(null))
            assertFalse(reloaded.currentSettings().enabled)
        }
    }
    @Test fun missingLegacyTokenIsGeneratedAndCommittedOnlyOnce() {
        val file = settingsFile()
        file.writeText("""{"port":9108,"revoked":false}""")
        val first = McpAccessStore(file).tokenForLocalCopy()!!
        assertEquals(first, JSONObject(file.readText()).getString("token"))
        assertEquals("TOKEN", JSONObject(file.readText()).getString("authMode"))
        repeat(3) { assertEquals(first, McpAccessStore(file).tokenForLocalCopy()) }
    }
    @Test fun invalidLegacyTokenIsRepairedOnceWithoutChangingPermissions() {
        val file = settingsFile()
        file.writeText("""{"token":"bad token","revoked":false,"permissions":{"FILE_READ":"READ_ONLY"}}""")
        val repaired = McpAccessStore(file)
        val token = repaired.tokenForLocalCopy()
        assertNotNull(token)
        assertNotEquals("bad token", token)
        assertEquals(token, McpAccessStore(file).tokenForLocalCopy())
        assertTrue(repaired.permits(McpFeature.FILE_READ, McpOperation.READ))
        assertFalse(repaired.authenticates(null))
    }
    @Test fun existingLegacyTokenAndRememberedStartArePreservedOnUpgrade() {
        val file = settingsFile()
        file.writeText(JSONObject().put("token", custom).put("revoked", false).put("enabled", true).toString())
        val store = McpAccessStore(file)
        assertEquals(custom, store.tokenForLocalCopy())
        assertEquals(McpAuthMode.TOKEN, store.currentSettings().authMode)
        assertTrue(store.currentSettings().enabled)
        assertTrue(store.currentSettings().autoStartOnOpen)
        assertTrue(JSONObject(file.readText()).getBoolean("autoStartOnOpen"))
        assertFalse(store.authenticates(null))
        assertEquals(custom, McpAccessStore(file).tokenForLocalCopy())
    }
    @Test fun automaticStartPreferencePersistsIndependentlyFromListenerChoice() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        val epoch = store.generation()
        store.setServiceEnabled(true)
        store.setAutoStartOnOpen(true)
        store.setServiceEnabled(false)
        assertFalse(store.currentSettings().enabled)
        assertTrue(store.currentSettings().autoStartOnOpen)
        store.setServiceEnabled(true)
        store.setAutoStartOnOpen(false)
        assertTrue(store.currentSettings().enabled)
        assertFalse(store.currentSettings().autoStartOnOpen)
        assertEquals(epoch, store.generation())
        val reloaded = McpAccessStore(file).currentSettings()
        assertTrue(reloaded.enabled)
        assertFalse(reloaded.autoStartOnOpen)
    }
    @Test fun customTokenPersistsAndImmediatelyInvalidatesOldAuthorization() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken("prior-fixture-token")
        val original = store.tokenForLocalCopy()
        store.setToken(custom)
        assertFalse(store.authenticates("Bearer $original"))
        assertFalse(store.authenticates(null))
        assertTrue(store.authenticates("Bearer $custom"))
        assertEquals(custom, McpAccessStore(file).tokenForLocalCopy())
        assertTrue(McpAccessStore(file).authenticates("Bearer $custom"))
    }
    @Test fun customTokenHasNoMinimumOrMaximumLengthAndReloadsExactly() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        for (value in listOf("a", "Z".repeat(121), "x".repeat(16_384), "Fixture._~+/=-0123456789")) {
            store.setToken(value)
            assertEquals(value, store.tokenForLocalCopy())
            assertTrue(store.authenticates("Bearer $value"))
            assertFalse(store.authenticates(null))
            assertEquals(value, McpAccessStore(file).tokenForLocalCopy())
        }
    }
    @Test fun emptyTokenSelectsPasswordlessWithoutForgettingListenerChoice() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken(custom)
        store.setServiceEnabled(true)
        var changes = 0
        store.onChanged { listener -> assertFalse(listener); changes++ }
        val epoch = store.generation()
        store.setToken("")
        assertEquals(epoch + 1, store.generation())
        assertEquals(1, changes)
        val reload = McpAccessStore(file)
        assertNull(reload.tokenForLocalCopy())
        assertTrue(reload.currentSettings().enabled)
        assertEquals(McpAuthMode.NONE, reload.currentSettings().authMode)
        assertTrue(reload.authenticates(null))
        assertTrue(reload.authenticates("Bearer any-old-client-value"))
        assertFalse(JSONObject(file.readText()).getBoolean("revoked"))
    }
    @Test fun invalidCharactersDoNotMutateCredentialFileOrEpoch() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken(custom)
        val original = file.readText()
        val epoch = store.generation()
        for (bad in listOf(" ", " "+custom, custom+" ", custom+"\r\nX: y", custom+"\t", custom+"中", custom+"\u0000")) {
            assertTrue(runCatching { store.setToken(bad) }.isFailure)
            assertEquals(original, file.readText())
            assertEquals(epoch, store.generation())
        }
    }
    @Test fun rotatingTokenCommitsTheNewCredential() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken(custom)
        store.rotateToken()
        assertNotEquals(custom, store.tokenForLocalCopy())
        assertEquals(store.tokenForLocalCopy(), McpAccessStore(file).tokenForLocalCopy())
        assertFalse(store.authenticates("Bearer $custom"))
    }
    @Test fun generatingDraftDoesNotChangeSavedAuthentication() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        val before = file.readText()
        val epoch = store.generation()
        val draft = McpAccessStore.generateToken()
        assertTrue(draft.isNotEmpty())
        assertTrue(McpAccessStore.isValidToken(draft))
        assertEquals(before, file.readText())
        assertEquals(epoch, store.generation())
        assertTrue(store.authenticates(null))
    }
    @Test fun corruptSavedSettingsAreNotSilentlyOverwritten() {
        val file = settingsFile()
        file.writeText("{\"token\":")
        val before = file.readBytes()
        assertTrue(runCatching { McpAccessStore(file) }.isFailure)
        assertArrayEquals(before, file.readBytes())
    }
    @Test fun corruptModernTokenCannotDowngradeToPasswordlessOrReplaceFile() {
        for (token in listOf(JSONObject.NULL, "", "bad token")) {
            val file = settingsFile()
            file.writeText(JSONObject().put("authMode", "TOKEN").put("token", token).put("enabled", true).toString())
            val before = file.readBytes()
            assertTrue(runCatching { McpAccessStore(file) }.isFailure)
            assertArrayEquals(before, file.readBytes())
        }
    }
    @Test fun unknownModeOrConflictingPasswordlessTokenPreservesFile() {
        for (mode in listOf("UNKNOWN", "NONE")) {
            val file = settingsFile()
            file.writeText(JSONObject().put("authMode", mode).put("token", custom).toString())
            val before = file.readBytes()
            assertTrue(runCatching { McpAccessStore(file) }.isFailure)
            assertArrayEquals(before, file.readBytes())
        }
    }
    @Test fun serviceChoicePersistsWithoutInvalidatingAuthorizationOrNotifyingHost() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        var changes = 0
        store.onChanged { changes++ }
        val epoch = store.generation()
        store.setServiceEnabled(true)
        assertEquals(0, changes)
        assertEquals(epoch, store.generation())
        assertTrue(McpAccessStore(file).currentSettings().enabled)
        assertTrue(McpAccessStore(file).authenticates(null))
        store.setServiceEnabled(false)
        assertFalse(McpAccessStore(file).currentSettings().enabled)
    }
    @Test fun revokeDisablesRestoreAndCannotBecomePasswordlessAfterReload() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setServiceEnabled(true)
        store.revokeToken()
        val json = JSONObject(file.readText()).put("token", custom).put("enabled", true).apply { remove("authMode") }
        file.writeText(json.toString())
        val reload = McpAccessStore(file)
        assertFalse(reload.hasToken())
        assertFalse(reload.canStart())
        assertFalse(reload.currentSettings().enabled)
        assertEquals(McpAuthMode.REVOKED, reload.currentSettings().authMode)
        assertFalse(reload.authenticates(null))
        assertFalse(reload.authenticates("Bearer $custom"))
        assertTrue(runCatching { reload.setServiceEnabled(true) }.isFailure)
    }
    @Test fun conflictingModernModeRevocationAndTokenNeverOverwriteTheFile() {
        val cases = listOf(
            JSONObject().put("authMode", "NONE").put("revoked", true),
            JSONObject().put("authMode", "REVOKED").put("revoked", false),
            JSONObject().put("authMode", "REVOKED").put("revoked", true).put("token", custom),
            JSONObject().put("authMode", "UNKNOWN").put("revoked", true),
            JSONObject().put("authMode", "TOKEN").put("revoked", true)
        ) + listOf(JSONObject.NULL, "", "bad token", custom).map {
            JSONObject().put("authMode", "TOKEN").put("revoked", true).put("token", it)
        }
        for (json in cases) {
            val file = settingsFile()
            file.writeText(json.put("enabled", true).toString())
            val before = file.readBytes()
            assertTrue(runCatching { McpAccessStore(file) }.isFailure)
            assertArrayEquals(before, file.readBytes())
        }
    }
    @Test fun legacyRevocationStaysDeniedUntilLocalSettingsAreSaved() {
        val file = settingsFile()
        file.writeText(JSONObject().put("revoked", true).put("token", custom).put("enabled", true).toString())
        val store = McpAccessStore(file)
        assertFalse(store.authenticates(null))
        assertFalse(store.canStart())
        assertFalse(store.currentSettings().enabled)
        store.setToken("")
        assertTrue(store.canStart())
        assertTrue(store.authenticates(null))
        assertTrue(McpAccessStore(file).authenticates(null))
    }
    @Test fun listenerChangeClearsRememberedStartAndKeepsCredential() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken(custom)
        store.setServiceEnabled(true)
        store.configureListener(19108, true)
        val reload = McpAccessStore(file)
        assertFalse(reload.currentSettings().enabled)
        assertTrue(reload.currentSettings().lan)
        assertEquals(19108, reload.currentSettings().port)
        assertEquals(custom, reload.tokenForLocalCopy())
    }
    @Test fun failedCustomTokenCommitRollsBackInMemoryCredentialAndEpoch() {
        val file = settingsFile()
        val store = McpAccessStore(file)
        store.setToken(custom)
        val epoch = store.generation()
        File(file.parentFile, "settings.json.tmp").mkdir()
        assertTrue(runCatching { store.setToken("") }.isFailure)
        assertEquals(custom, store.tokenForLocalCopy())
        assertEquals(McpAuthMode.TOKEN, store.currentSettings().authMode)
        assertFalse(store.authenticates(null))
        assertEquals(epoch, store.generation())
        assertEquals(custom, McpAccessStore(file).tokenForLocalCopy())
    }
}
