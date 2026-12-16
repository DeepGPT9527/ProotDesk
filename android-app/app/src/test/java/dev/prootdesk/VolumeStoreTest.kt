package dev.prootdesk

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class VolumeStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun store(home: File, fail: Boolean = false): VolumeStore = VolumeStore(home) { args ->
        assertEquals("volume-init", args[0])
        val dest = File(args[3]); dest.mkdirs()
        if (fail) throw IOException("fixture initialization failure")
        File(dest, "initial").writeText("copied fixture")
    }
    @Test fun legacyMissingMountFieldRetainsDataBinding() {
        val s = store(temp.newFolder())
        assertEquals(listOf(VolumeMount("legacy-1", "/data")), s.readMounts(JSONObject(), "legacy-1"))
        assertTrue(s.readMounts(JSONObject().put("mounts", JSONArray()), "new-1").isEmpty())
    }
    @Test fun newVolumesHaveIndependentIdsAndDefinitionsOutsidePayload() = runBlocking {
        val home = temp.newFolder(); val s = store(home)
        val p = s.prepare(listOf(MountRequest("/app/config"), MountRequest("/var/lib/mysql")), temp.newFolder(), "test")
        assertEquals(2, p.mounts.size); assertNotEquals(p.mounts[0].sourceId, p.mounts[1].sourceId)
        p.mounts.forEach { m ->
            assertEquals("copied fixture", File(s.directory(m.sourceId), "initial").readText())
            assertFalse(File(s.directory(m.sourceId), "volume.json").exists())
            assertTrue(File(home, "volume-meta/${m.sourceId}.json").exists())
        }
    }
    @Test fun reusingVolumeDoesNotReinitializeOrOverwriteData() = runBlocking {
        val home = temp.newFolder(); val s = store(home)
        val first = s.prepare(listOf(MountRequest("/database")), temp.newFolder(), "first")
        val id = first.mounts.single().sourceId
        File(s.directory(id), "initial").writeText("user data")
        val second = s.prepare(listOf(MountRequest("/elsewhere", id)), temp.newFolder(), "second")
        assertTrue(second.created.isEmpty()); assertEquals(id, second.mounts.single().sourceId)
        assertEquals("user data", File(s.directory(id), "initial").readText())
    }
    @Test fun failedInitializationRemovesOnlyNewVolume() = runBlocking {
        val home = temp.newFolder(); val old = store(home).prepare(listOf(MountRequest("/old")), temp.newFolder(), "old")
        val oldId = old.mounts.single().sourceId
        assertTrue(runCatching { store(home, true).prepare(listOf(MountRequest("/old", oldId), MountRequest("/new")), temp.newFolder(), "new") }.isFailure)
        assertTrue(File(home, "volumes/$oldId/initial").isFile)
        assertEquals(1, File(home, "volumes").listFiles()!!.size)
    }
    @Test fun rollbackPreservesVolumeWhileNativeCoreMayStillWriteTarget() = runBlocking {
        val home = temp.newFolder(); var destination: File? = null
        val s = VolumeStore(home, isTargetIdle = { false }, core = { args ->
            val dest = File(args[3]); destination = dest; dest.mkdirs(); File(dest, "partial").writeText("in progress")
            throw IOException("fixture core cleanup failure")
        })
        val failure = runCatching { s.prepare(listOf(MountRequest("/data")), temp.newFolder(), "test") }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure!!.suppressed.isNotEmpty())
        assertEquals("in progress", File(destination, "partial").readText())
    }

    @Test fun missingExistingVolumeIsNotSilentlyReplaced() = runBlocking {
        val home = temp.newFolder(); val s = store(home)
        assertTrue(runCatching { s.prepare(listOf(MountRequest("/database", "missing-1")), temp.newFolder(), "test") }.isFailure)
        assertFalse(File(home, "volumes/missing-1").exists())
    }
    @Test fun mountedDataMustBeReusedInsteadOfCopyingHiddenRootfs() = runBlocking {
        val home = temp.newFolder(); val s = store(home)
        val old = s.prepare(listOf(MountRequest("/app/data")), temp.newFolder(), "old")
        assertTrue(runCatching { s.prepare(listOf(MountRequest("/app/data")), temp.newFolder(), "new", old.mounts) }.isFailure)
        val empty = s.prepare(listOf(MountRequest("/app/data", copyInitial = false)), temp.newFolder(), "new", old.mounts)
        assertTrue(s.directory(empty.mounts.single().sourceId).listFiles()!!.isEmpty())
        assertTrue(s.directory(old.mounts.single().sourceId).isDirectory)
    }
    @Test fun currentAndBackupReferencesProtectVolumeFromDeletion() = runBlocking {
        val home = temp.newFolder(); val s = store(home); val p = s.prepare(listOf(MountRequest("/data")), temp.newFolder(), "test")
        val id = p.mounts.single().sourceId
        val containers = File(home, "containers").apply { mkdirs() }; val c = File(containers, "container-1").apply { mkdirs() }
        File(c, "meta.json").writeText(JSONObject().put("mounts", JSONArray()).toString())
        File(c, "meta.prev.json").writeText(JSONObject().put("mounts", s.json(p.mounts)).toString())
        assertTrue(runCatching { s.remove(id, containers) }.isFailure)
        assertEquals(1, s.records(containers).single().references)
        SafeFiles.deleteTree(c)
        assertTrue(s.directory(id).isDirectory)
        s.remove(id, containers); assertFalse(File(home, "volumes/$id").exists())
    }
    @Test fun corruptReferenceMetadataFailsClosed() = runBlocking {
        val home = temp.newFolder(); val s = store(home); val p = s.prepare(listOf(MountRequest("/data")), temp.newFolder(), "test")
        val id = p.mounts.single().sourceId
        val containers = temp.newFolder(); val c = File(containers, "container-1").apply { mkdirs() }
        File(c, "meta.json").writeText("not valid json")
        assertTrue(runCatching { s.remove(id, containers) }.isFailure)
        assertTrue(s.directory(id).isDirectory)
    }
    @Test fun symlinkVolumeIsNotAcceptedAsExistingDirectory() = runBlocking {
        val home = temp.newFolder(); val s = store(home); val outside = temp.newFolder()
        Files.createSymbolicLink(File(home, "volumes/link-1").toPath(), outside.toPath())
        assertTrue(runCatching { s.prepare(listOf(MountRequest("/data", "link-1")), temp.newFolder(), "test") }.isFailure)
    }
}
