package dev.prootdesk

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

class StorageAuditTest {
    @get:Rule val temp = TemporaryFolder()
    private data class Fixture(val home: File, val store: VolumeStore, val id: String, val containers: File, val c: File) {
        val meta get() = File(c, "meta.json")
        val value get() = File(home, "volumes/$id/value")
    }
    private fun fixture(): Fixture = runBlocking {
        val home = temp.newFolder(); val store = VolumeStore(home) { error("No core operation expected") }
        val id = store.prepare(listOf(MountRequest("/data", copyInitial = false)), home, "fixture").mounts.single().sourceId
        File(home, "volumes/$id/value").writeText("original volume")
        val containers = File(home, "containers").apply { mkdirs() }; val c = File(containers, "container-1").apply { mkdirs() }
        File(c, "meta.json").writeText(JSONObject().put("schemaVersion", 3).put("mounts", JSONArray().put(VolumeMount(id, "/data").json())).toString())
        Fixture(home, store, id, containers, c)
    }
    private fun protected(f: Fixture) { assertTrue(runCatching { f.store.remove(f.id, f.containers) }.isFailure); assertEquals("original volume", f.value.readText()) }
    @Test fun currentDirectoryLinkBrokenLinkAndMissingMetadataFailClosed() {
        for (kind in listOf("directory", "link", "broken", "missing")) {
            val f = fixture(); Files.delete(f.meta.toPath())
            when (kind) {
                "directory" -> f.meta.mkdir()
                "link" -> { val outside = temp.newFile(); outside.writeText("{\"mounts\":[]}"); Files.createSymbolicLink(f.meta.toPath(), outside.toPath()) }
                "broken" -> Files.createSymbolicLink(f.meta.toPath(), File(f.home, "absent").toPath())
            }
            protected(f)
        }
    }
    @Test fun optionalPreviousMetadataOnlyAcceptsTrueAbsenceNotWrongTypes() {
        for (kind in listOf("directory", "link", "broken")) {
            val f = fixture(); f.meta.writeText("{\"schemaVersion\":3,\"mounts\":[]}")
            val previous = File(f.c, "meta.prev.json")
            when (kind) {
                "directory" -> previous.mkdir()
                "link" -> Files.createSymbolicLink(previous.toPath(), f.meta.toPath())
                "broken" -> Files.createSymbolicLink(previous.toPath(), File(f.home, "absent").toPath())
            }
            protected(f)
        }
        val f = fixture(); f.meta.writeText("{\"schemaVersion\":3,\"mounts\":[]}")
        f.store.remove(f.id, f.containers); assertFalse(f.value.exists())
    }
    @Test fun newSchemaMissingNullWrongTypeAndUnknownVersionsFailClosed() {
        for (text in listOf("{\"schemaVersion\":3}", "{\"schemaVersion\":3,\"mounts\":null}",
            "{\"schemaVersion\":3,\"mounts\":{}}", "{\"schemaVersion\":4,\"mounts\":[]}", "{\"schemaVersion\":99,\"mounts\":[]}")) {
            val f = fixture(); f.meta.writeText(text)
            assertTrue(runCatching { f.store.readMounts(JSONObject(text), "container-1") }.isFailure)
            protected(f)
        }
    }
    @Test fun genuineLegacyAndHistoricalSchemaTwoRemainRuntimeCompatibleButAuditIsConservative() {
        val f = fixture()
        assertEquals(listOf(VolumeMount("legacy", "/data")), f.store.readMounts(JSONObject(), "legacy"))
        assertEquals(listOf(VolumeMount("legacy", "/data")), f.store.readMounts(JSONObject().put("schemaVersion", 2), "legacy"))
        f.meta.writeText("{\"schemaVersion\":2}"); protected(f)
        f.meta.writeText("{}"); assertEquals(listOf(VolumeMount("container-1", "/data")), f.store.allReferences(f.containers))
    }
    @Test fun unreadableCurrentMetadataNeverBecomesEmptyReferences() {
        val f = fixture(); val original = Files.getPosixFilePermissions(f.meta.toPath())
        try {
            Files.setPosixFilePermissions(f.meta.toPath(), PosixFilePermissions.fromString("---------"))
            if (!Files.isReadable(f.meta.toPath())) protected(f)
            else assertTrue(f.store.allReferences(f.containers).any { it.sourceId == f.id })
        } finally { Files.setPosixFilePermissions(f.meta.toPath(), original) }
    }
    @Test fun unlistableMissingAndLinkedContainerRootsAreNotEmptyInventories() {
        val f = fixture(); val original = Files.getPosixFilePermissions(f.containers.toPath())
        try {
            Files.setPosixFilePermissions(f.containers.toPath(), PosixFilePermissions.fromString("---------"))
            if (f.containers.listFiles() == null) protected(f)
        } finally { Files.setPosixFilePermissions(f.containers.toPath(), original) }
        assertTrue(runCatching { f.store.remove(f.id, File(f.home, "missing-root")) }.isFailure)
        val alias = File(f.home, "alias"); Files.createSymbolicLink(alias.toPath(), f.containers.toPath())
        assertTrue(runCatching { f.store.remove(f.id, alias) }.isFailure); assertEquals("original volume", f.value.readText())
    }
    @Test fun nonDirectoryOrLinkedContainerObjectsCannotHideReferences() {
        for (link in listOf(false, true)) {
            val f = fixture(); val bad = File(f.containers, "unreadable-container")
            if (link) Files.createSymbolicLink(bad.toPath(), f.c.toPath()) else bad.writeText("not a directory")
            protected(f)
        }
    }
    @Test fun volumeAndDefinitionRootsRejectExistingAndBrokenSymlinksWithoutCreatingOutsideTargets() {
        for (name in listOf("volumes", "volume-meta")) for (broken in listOf(false, true)) {
            val home = temp.newFolder(); val outside = if (broken) File(temp.newFolder(), "never-create") else temp.newFolder()
            Files.createSymbolicLink(File(home, name).toPath(), outside.toPath())
            assertTrue(runCatching { VolumeStore(home) { error("No core") } }.isFailure)
            if (broken) assertFalse(outside.exists()) else assertTrue(outside.isDirectory)
        }
    }
    @Test fun replacingVolumeRootWithAnotherDirectoryOrLinkDoesNotDeleteEitherPayload() {
        for (link in listOf(false, true)) {
            val f = fixture(); val root = File(f.home, "volumes"); val oldRoot = File(f.home, "retained-original-volumes")
            Files.move(root.toPath(), oldRoot.toPath())
            val replacement = if (link) temp.newFolder() else root.apply { mkdirs() }
            File(replacement, "${f.id}/value").apply { parentFile!!.mkdirs(); writeText("other payload") }
            if (link) Files.createSymbolicLink(root.toPath(), replacement.toPath())
            assertTrue(runCatching { f.store.remove(f.id, f.containers) }.isFailure)
            assertTrue(runCatching { f.store.directory(f.id) }.isFailure); assertTrue(runCatching { f.store.records(f.containers) }.isFailure)
            assertEquals("original volume", File(oldRoot, "${f.id}/value").readText())
            assertEquals("other payload", File(replacement, "${f.id}/value").readText())
        }
    }
    @Test fun replacingDefinitionRootRejectsAllOperationsBeforeDeletingVolume() {
        val f = fixture(); val root = File(f.home, "volume-meta"); val original = File(f.home, "original-definitions")
        Files.move(root.toPath(), original.toPath()); root.mkdir()
        assertTrue(runCatching { f.store.records(f.containers) }.isFailure); protected(f)
        assertTrue(runCatching { f.store.rollback(listOf(f.id)) }.isFailure); assertEquals("original volume", f.value.readText())
    }
    @Test fun workspaceRootRejectsBrokenLinksAndReplacementInodes() {
        val home = temp.newFolder(); val outside = File(temp.newFolder(), "never-create")
        Files.createSymbolicLink(File(home, "mapping-root").toPath(), outside.toPath())
        assertTrue(runCatching { WorkspaceStore(home) { error("No core") } }.isFailure); assertFalse(outside.exists())
        val fresh = temp.newFolder(); val workspace = WorkspaceStore(fresh) { error("No core") }
        val original = File(fresh, "saved-root"); Files.move(workspace.root.toPath(), original.toPath()); workspace.root.mkdir()
        assertTrue(runCatching { workspace.createEmpty("new", MountKind.FILE) }.isFailure)
        assertFalse(File(workspace.root, "new").exists())
    }
}
