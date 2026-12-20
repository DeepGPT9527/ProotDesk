package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.net.TestUri
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class EngineTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private val builders = CopyOnWriteArrayList<ProcessBuilder>()
    private val all = CopyOnWriteArrayList<P>()
    private val exportEntered = CountDownLatch(1)
    private var exportGate: P? = null
    private var failImport = false
    private var failExport = false
    private val uri = TestUri()
    private val imageBytes = "owned fixture image bytes".toByteArray()
    private class C(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    private var unpackError: String? = null
    private class P(exit: Int? = null, private val event: String = "fixture core") : Process() {
        private val done = CountDownLatch(1); private var code = 0
        init { if (exit != null) finish(exit) }
        fun finish(exit: Int) { code = exit; done.countDown() }
        override fun getInputStream(): InputStream = ByteArrayInputStream("$event\n".toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive() = done.count > 0
        override fun destroy() = finish(143)
        override fun destroyForcibly(): Process { finish(137); return this }
    }
    private fun image(dest: File, ref: String) {
        File(dest, "rootfs/etc").mkdirs(); File(dest, "rootfs/etc/config").writeText("image default config")
        File(dest, "config.json").writeText(JSONObject().put("image", ref).put("platform", "linux/arm64").put("digest", "sha256:" + "b".repeat(64))
            .put("env", org.json.JSONArray(listOf("PATH=/bin"))).put("cmd", org.json.JSONArray(listOf("sleep", "3600"))).put("entrypoint", org.json.JSONArray()).put("workingDir", "/").toString())
    }
    private fun launch(pb: ProcessBuilder): Process {
        builders.add(pb); val a = pb.command()
        return when (a[1]) {
            "container-backup" -> {
                assertEquals(File(a[2]).canonicalPath, a[2])
                File(a[3]).writeBytes("single private clone archive".toByteArray())
                P(0)
            }
            "container-restore" -> {
                unpackError?.let { return P(1, JSONObject().put("stage", "error").put("message", it).toString()) }
                val root = File(a[3])
                image(root, "alpine:latest")
                File(root, "mounts/0").mkdirs()
                File(root, "mounts/0/item").writeText("snapshot")
                File(root, "mounts/1").mkdirs()
                File(root, "mounts/1/item").writeText("snapshot")
                File(root, "mounts/2").writeText("single")
                val mounts = listOf(VolumeMount("old", "/data"), VolumeMount("old", "/alias"),
                    VolumeMount("", "/settings", MountSource.WORKSPACE, "original", MountKind.FILE))
                File(root, "meta.json").writeText(JSONObject().put("name", "before").put("imageId", "original")
                    .put("mounts", org.json.JSONArray(mounts.map { it.json() })).put("exitCode", 255)
                    .put("defaultOpenPort", "80/tcp").put("supersededById", "stale").toString())
                P(0)
            }
            "pull" -> { image(File(a[3]), a[2]); P(0) }
            "clone" -> { copyFixture(File(a[2]), File(a[3])); P(0) }
            "copy-path" -> { assertEquals(File(a[2]).canonicalPath, a[2]); assertEquals(File(a[3]).canonicalPath, a[3]); copyFixture(File(a[2]), File(a[3])); P(0) }
            "mount-init" -> { copyFixture(File(a[2], "rootfs" + a[3]), File(a[4])); P(0) }
            "image-import" -> {
                assertArrayEquals(imageBytes, File(a[2]).readBytes()); assertEquals(File(a[2]).canonicalPath, a[2])
                image(File(a[3]), a.getOrNull(4) ?: "local/imported:fixture"); P(if (failImport) 1 else 0)
            }
            "image-export" -> {
                assertEquals(File(a[2]).canonicalPath, a[2]); assertFalse(File(a[3]).exists())
                File(a[3]).writeBytes(imageBytes); exportEntered.countDown()
                exportGate ?: P(if (failExport) 1 else 0)
            }
            else -> P()
        }.also { all.add(it) }
    }
    @Before fun setup() {
        home = temp.newFolder(); val native = temp.newFolder(); File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(C(home, temp.newFolder(), native), ::launch) {}
        engine.uriInput = { ByteArrayInputStream(imageBytes) }
    }
    @After fun cleanup() = runBlocking { all.forEach { it.finish(137) }; engine.shutdown() }
    @Test fun restoresStoppedContainerWithIndependentDataAndSharedAliases() = runBlocking {
        File(home, "mapping-root/original").writeText("unchanged")
        val stages = mutableListOf<String>()
        val id = engine.restoreContainer(uri, "copy") { stages.add(it) }
        assertEquals(listOf("read", "unpack", "publish"), stages)
        val record = engine.containers.value.single()
        assertEquals(id, record.id)
        assertEquals("copy", record.name)
        assertEquals(Status.STOPPED, record.state)
        assertEquals("80/tcp", record.defaultOpenPort)
        assertNull(record.supersededById)
        assertNull(record.exitCode)
        val mounts = engine.configuredMounts(id)
        assertEquals(mounts[0].sourceId, mounts[1].sourceId)
        assertNotEquals("old", mounts[0].sourceId)
        assertEquals("snapshot", File(home, "volumes/${mounts[0].sourceId}/item").readText())
        assertEquals("single", File(home, "mapping-root/${mounts[2].sourcePath}").readText())
        assertEquals("unchanged", File(home, "mapping-root/original").readText())
        assertEquals("image default config", File(home, "containers/$id/rootfs/etc/config").readText())
        assertTrue(engine.images.value.isEmpty())
        assertTrue(runCatching { engine.restoreContainer(uri, "copy") }.isFailure)
        assertTrue(File(home, "transfers").list()!!.isEmpty())
    }

    @Test fun cloneUsesOnePrivateArchiveAndCreatesStoppedIndependentMountedData() = runBlocking {
        val sourceId = engine.restoreContainer(uri, "source")
        val source = engine.configuredMounts(sourceId)
        assertEquals(Status.STOPPED, engine.containers.value.single().state)
        val stages = mutableListOf<String>()
        val cloneId = engine.cloneContainer(sourceId, "source-copy", onProgress = {
            stages.add(it.stage)
        })
        assertEquals(listOf(Status.STOPPED, Status.STOPPED), engine.containers.value.map { it.state })
        assertEquals(listOf("source", "source-copy"), engine.containers.value.map { it.name }.sorted())
        val clone = engine.configuredMounts(cloneId)
        assertEquals(source.size, clone.size)
        assertEquals(source.map { it.target }, clone.map { it.target })
        assertEquals(clone[0].sourceId, clone[1].sourceId)
        assertNotEquals(source[0].sourceId, clone[0].sourceId)
        assertNotEquals(source[2].sourcePath, clone[2].sourcePath)
        File(home, "mapping-root/${clone[2].sourcePath}").writeText("clone changed")
        assertEquals("single", File(home, "mapping-root/${source[2].sourcePath}").readText())
        val sourceVolume = File(home, "volumes/${source[0].sourceId}/item")
        val cloneVolume = File(home, "volumes/${clone[0].sourceId}/item")
        assertEquals("snapshot", cloneVolume.readText())
        sourceVolume.writeText("source changed")
        assertEquals("snapshot", cloneVolume.readText())
        val backup = builders.single { it.command()[1] == "container-backup" }.command()
        val restore = builders.last { it.command()[1] == "container-restore" }.command()
        assertEquals(backup[3], restore[2])
        assertEquals(File(home, "transfers/restore-$cloneId/backup").canonicalPath, restore[2])
        assertEquals(listOf("pack", "unpack", "publish"), stages.distinct())
        assertTrue(File(home, "transfers").list()!!.isEmpty())
    }

    @Test fun cloneRejectsDuplicateNameBeforePacking() = runBlocking {
        val sourceId = engine.restoreContainer(uri, "source")
        val failure = runCatching { engine.cloneContainer(sourceId, " source ") }.exceptionOrNull()
        assertTrue(failure is RestoreNameConflict)
        assertFalse(builders.any { it.command()[1] == "container-backup" })
        assertTrue(File(home, "transfers").list()!!.isEmpty())
    }

    @Test fun cancelledCloneDoesNotChangeSourceOrPublishCopy() = runBlocking {
        val sourceId = engine.restoreContainer(uri, "source")
        try {
            engine.cloneContainer(sourceId, "cancelled-copy") {
                if (it == "publish") throw CancellationException("cancel")
            }
            fail("clone should have been cancelled before publication")
        } catch (_: CancellationException) {}
        assertEquals(listOf("source"), engine.containers.value.map { it.name })
        assertEquals(Status.STOPPED, engine.containers.value.single().state)
        assertTrue(engine.restoreReviews.value.isEmpty())
        assertTrue(File(home, "transfers").list()!!.isEmpty())
        assertEquals(0, engine.activityCount())
    }

    @Test fun pickerRestoreResolvesAndroidUserAliasForBothCorePaths() = runBlocking {
        engine.shutdown()
        val data = temp.newFolder()
        val real = File(data, "data").apply { mkdir() }
        val user = File(data, "user").apply { mkdir() }
        Files.createSymbolicLink(File(user, "0").toPath(), real.toPath())
        val files = File(user, "0/dev.prootdesk.beta/files").apply { mkdirs() }
        val native = temp.newFolder()
        File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(C(files, temp.newFolder(), native), ::launch) {}
        engine.uriInput = { ByteArrayInputStream(imageBytes) }

        val id = engine.restoreContainer(uri, "alias-copy")
        val args = builders.single { it.command()[1] == "container-restore" }.command()
        val work = File(real, "dev.prootdesk.beta/files/transfers/restore-$id")
        assertEquals(File(work, "backup").canonicalPath, args[2])
        assertEquals(File(work, "payload").canonicalPath, args[3])
        assertEquals("image default config", File(files, "containers/$id/rootfs/etc/config").readText())
        assertFalse(work.exists())
    }

    @Test fun unpackFailuresPreserveCategoryWithoutLoggingProviderPathsAndCanRetry() = runBlocking {
        for ((reason, expected) in listOf("no space left on device" to R.string.files_space,
            "permission denied" to R.string.files_denied, "invalid archive" to R.string.files_unknown)) {
            unpackError = "/provider-private/token-hidden: $reason"
            val e = runCatching { engine.restoreContainer(uri, "restore") }.exceptionOrNull()
            assertTrue(e is BrowserFileFailure)
            assertEquals(expected, fileErrorHint(e as BrowserFileFailure))
            assertFalse(engine.taskLog.value.contains("provider-private"))
            assertTrue(engine.logEntries.value.none { "provider-private" in it.message })
            assertTrue(engine.containers.value.isEmpty())
            assertTrue(engine.restoreReviews.value.isEmpty())
            assertEquals(0, engine.activityCount())
        }
        unpackError = null
        val id = engine.restoreContainer(uri, "restore")
        assertEquals(id, engine.containers.value.single().id)
    }

    @Test fun cancelledRestoreLeavesNoContainerOrData() = runBlocking {
        try {
            engine.restoreContainer(uri, "cancel") { if (it == "publish") throw CancellationException("cancel") }
            fail()
        } catch (_: CancellationException) {}
        for (path in listOf("containers", "transfers", "volumes", "mapping-root")) {
            assertTrue(File(home, path).list()!!.isEmpty())
        }
    }

    @Test fun restartPublishesOnlyCompleteMatchingPendingImports() = runBlocking {
        val pending = File(home, "image-import-pending")
        listOf("complete", "incomplete", "mismatch", "absent").forEach { id ->
            File(pending, "$id.json").writeText(JSONObject().put("id", if (id == "mismatch") "other" else id).toString())
        }
        image(File(home, "images/complete"), "local:complete")
        image(File(home, "images/mismatch"), "local:mismatch")
        File(home, "images/incomplete").mkdirs()
        File(home, "images/complete/config.json").copyTo(File(home, "images/incomplete/config.json"))
        engine.shutdown()
        engine = Engine(C(home, temp.newFolder(), temp.newFolder()), ::launch) {}
        assertEquals(listOf("complete"), engine.images.value.map { it.id })
        assertEquals(setOf("mismatch.json", "incomplete.json"), pending.list()!!.toSet())
        assertTrue(File(home, "images/incomplete/config.json").isFile)
    }
    @Test fun rejectsRootMountAndRetainsNamedDataVolume() = runBlocking {
        val image = engine.pull("fixture:latest")
        assertTrue(runCatching { engine.create(image, "invalid", mounts = listOf(MountRequest("/"))) }.isFailure)
        val id = engine.create(image, "valid", workdir = "/", mounts = listOf(
            MountRequest("/data", copyInitial = false, volumeName = "database")))
        assertTrue(runCatching { engine.editAndRestart(id, null, emptyMap(), "/", null,
            listOf(MountRequest("/")), restart = false) }.isFailure)
        assertEquals("/data", engine.configuredMounts(id).single().target)
        assertEquals("database", engine.volumes.value.single().name)
    }

    @Test fun deletionPreservesSourcesUnlessExplicitlySelected() = runBlocking {
        val image = engine.pull("fixture:latest")
        val request = listOf(MountRequest("/db", copyInitial = false), MountRequest("/env", copyInitial = false,
            sourceKind = MountSource.WORKSPACE, sourcePath = "config/app.env", kind = MountKind.FILE))
        val id = engine.create(image, "keep", mounts = request)
        val mounts = engine.configuredMounts(id)
        val volume = File(home, "volumes/${mounts.first().sourceId}")
        val definition = File(home, "volume-meta/${mounts.first().sourceId}.json")
        val config = File(home, "mapping-root/config/app.env")
        engine.removeContainer(id)
        assertTrue(volume.exists() && definition.exists() && config.exists())
        val next = engine.create(image, "clear", mounts = mounts.map { it.request() })
        val plan = engine.previewDeletion(next)
        assertEquals(2, plan.removable.size)
        engine.removeContainer(next, plan)
        assertFalse(volume.exists() || definition.exists() || config.exists())
        assertTrue(config.parentFile!!.isDirectory)
    }

    @Test fun rejectsStaleCleanupAndRechecksOverlappingMappingsAndSharedVolumes() = runBlocking {
        val image = engine.pull("fixture:latest")
        val id = engine.create(image, "one", mounts = listOf(
            MountRequest("/db", copyInitial = false),
            MountRequest("/config", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "shared"),
            MountRequest("/private", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "private")))
        val volume = engine.configuredMounts(id).first()
        val stale = engine.previewDeletion(id)
        engine.create(image, "two", mounts = listOf(volume.request(),
            MountRequest("/child", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "shared/child")))
        assertTrue(runCatching { engine.removeContainer(id, stale) }.isFailure)
        assertTrue(File(home, "containers/$id").isDirectory)
        val plan = engine.previewDeletion(id)
        assertEquals("private", plan.removable.keys.single().sourcePath)
        engine.removeContainer(id, plan)
        assertTrue(File(home, "volumes/${volume.sourceId}").isDirectory)
        assertTrue(File(home, "mapping-root/shared/child").isDirectory)
        assertFalse(File(home, "mapping-root/private").exists())
    }

    @Test fun deletionExcludesMappingRootPreviousAndStagedReferences() = runBlocking {
        val image = engine.pull("fixture:latest")
        val id = engine.create(image, "one", mounts = listOf(
            MountRequest("/root-dir", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "."),
            MountRequest("/first", copyInitial = false), MountRequest("/second", copyInitial = false)))
        val mounts = engine.configuredMounts(id)
        val other = engine.create(image, "two", mounts = emptyList())
        fun reference(path: String, mount: VolumeMount) {
            val file = File(home, "containers/$path")
            file.parentFile!!.mkdirs()
            file.writeText(JSONObject().put("schemaVersion", 3).put("mounts", org.json.JSONArray().put(mount.json())).toString())
        }
        reference("$other/meta.prev.json", mounts[1])
        reference(".creating-pending/meta.json", mounts[2])
        assertTrue(engine.previewDeletion(id).removable.isEmpty())
    }

    @Test fun brokenContainerMetadataDoesNotMasqueradeAsNoVolumes() = runBlocking {
        val img = engine.pull("sample:latest")
        val id = engine.create(img, "fixture", mounts = listOf(MountRequest("/db", copyInitial = false)))
        val volume = engine.configuredMounts(id).single().sourceId
        engine.shutdown()
        File(home, "containers/interrupted").mkdirs()
        engine = Engine(C(home, temp.newFolder(), temp.newFolder()), ::launch) {}
        assertTrue(engine.volumeAuditFailed.value)
        assertEquals(volume, engine.volumes.value.single().id)
        assertEquals(-1, engine.volumes.value.single().references)
        assertTrue(runCatching { engine.auditedVolumes() }.isFailure)
        assertTrue(runCatching { engine.removeVolume(volume) }.isFailure)
        assertTrue(File(home, "volumes/$volume").isDirectory)
    }
    @Test fun createListAndFileImportUsePrivateRelativeRootAndNeverOverwrite() = runBlocking {
        assertEquals("config", engine.createMappingSource("config", MountKind.DIRECTORY))
        assertEquals("config/app.conf", engine.importMappingFile(uri, "config/app.conf"))
        assertArrayEquals(imageBytes, File(engine.mappingRootPath, "config/app.conf").readBytes())
        assertEquals(listOf(WorkspaceEntry("config/app.conf", MountKind.FILE, imageBytes.size.toLong())), engine.listMappingSources("config"))
        assertTrue(runCatching { engine.importMappingFile(uri, "config/app.conf") }.isFailure)
        assertTrue(runCatching { engine.createMappingSource("../escape", MountKind.FILE) }.isFailure)
        assertTrue(runCatching { engine.createMappingSource("bad:name", MountKind.FILE) }.isFailure)
        assertArrayEquals(imageBytes, File(engine.mappingRootPath, "config/app.conf").readBytes())
        assertEquals(0, engine.activityCount()); assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
    }
    @Test fun fileAndDirectoryMountsPreserveKindsSourcesAndRuntimeBinds() = runBlocking {
        val img = engine.pull("fixture:latest")
        engine.createMappingSource("dir", MountKind.DIRECTORY); engine.createMappingSource("file", MountKind.FILE)
        File(engine.mappingRootPath, "file").writeText("user config")
        val mounts = listOf(MountRequest("/etc/config", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "file", kind = MountKind.FILE),
            MountRequest("/db", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "dir"))
        val id = engine.create(img, "mapped", mounts = mounts)
        assertEquals(mounts.map { it.copy(copyInitial = false) }, engine.configuredMounts(id).map { it.request() })
        assertEquals(3, engine.editable(id).getInt("schemaVersion")); engine.start(id)
        val args = builders.last().command()
        assertTrue(args.contains("${File(engine.mappingRootPath, "file").canonicalPath}:/etc/config"))
        assertTrue(args.contains("${File(engine.mappingRootPath, "dir").canonicalPath}:/db"))
        assertEquals("image default config", File(home, "containers/$id/rootfs/etc/config").readText())
        engine.stop(id); engine.editAndRestart(id, null, emptyMap(), "/", null, mounts, false)
        assertEquals(MountKind.FILE, engine.configuredMounts(id).first().kind)
        assertEquals("user config", File(engine.mappingRootPath, "file").readText())
    }
    @Test fun initialFileCopyUsesMountInitAndRootfsRemainsIndependent() = runBlocking {
        val image = engine.pull("fixture:latest")
        val id = engine.create(image, "initial", mounts = listOf(MountRequest("/etc/config", sourceKind = MountSource.WORKSPACE, sourcePath = "initial.conf", kind = MountKind.FILE)))
        assertEquals("image default config", File(engine.mappingRootPath, "initial.conf").readText())
        File(engine.mappingRootPath, "initial.conf").writeText("changed host source")
        assertEquals("image default config", File(home, "containers/$id/rootfs/etc/config").readText())
        assertTrue(builders.any { it.command().getOrNull(1) == "mount-init" && it.command().last() == "file" })
    }
    @Test fun repairChangesOnlyTheSelectedBindingAndLeavesOtherContainersAndSourcesIntact() = runBlocking {
        val image = engine.pull("fixture:latest")
        val file = VolumeMount("", "/etc/config", MountSource.WORKSPACE, "config", MountKind.FILE)
        val folder = VolumeMount("", "/work", MountSource.WORKSPACE, "work")
        val id = engine.create(image, "mapped", env = mapOf("DEMO" to "yes"),
            mounts = listOf(file.request(), folder.request(), MountRequest("/db", copyInitial = false)))
        val other = engine.create(image, "other", mounts = listOf(file.request()))
        val volume = engine.configuredMounts(id).last()
        val source = File(engine.mappingRootPath, "config")
        assertTrue(source.delete())
        val wrong = File(engine.mappingRootPath, "work")
        assertTrue(wrong.delete())
        wrong.writeText("wrong kind, keep me")
        val restored = File(engine.mappingRootPath, "restored").apply { writeText("settings") }
        assertEquals(listOf(file, folder), engine.unavailableMappings(id))
        engine.repairMapping(id, file, "restored")
        assertEquals(listOf(folder), engine.unavailableMappings(id))
        assertEquals(listOf(file), engine.unavailableMappings(other))
        assertTrue(runCatching { engine.repairMapping(id, file, null) }.isFailure)
        engine.repairMapping(id, folder, null)
        assertEquals(listOf(file.copy(sourcePath = "restored"), volume), engine.configuredMounts(id))
        assertTrue(engine.unavailableMappings(id).isEmpty())
        assertEquals("yes", engine.editable(id).getJSONObject("env").getString("DEMO"))
        assertEquals("wrong kind, keep me", wrong.readText())
        assertEquals("settings", restored.readText())
        assertFalse(source.exists())
        assertEquals("image default config", File(home, "containers/$id/rootfs/etc/config").readText())
        assertEquals(Status.STOPPED, engine.containers.value.single { it.id == id }.state)
    }

    @Test fun repairingOrEditingAMissingMappingDoesNotStopARunningContainer() = runBlocking {
        val image = engine.pull("fixture:latest")
        val old = VolumeMount("", "/etc/config", MountSource.WORKSPACE, "config", MountKind.FILE)
        val requests = listOf(old.request())
        val id = engine.create(image, "mapped", mounts = requests)
        engine.start(id)
        val process = all.last()
        val file = File(engine.mappingRootPath, "config")
        assertTrue(file.delete())
        assertTrue(runCatching { engine.repairMapping(id, old, null) }.isFailure)
        assertTrue(runCatching { engine.editAndRestart(id, null, emptyMap(), "/", null, requests, true) }.isFailure)
        assertTrue(process.isAlive)
        assertEquals(Status.RUNNING, engine.containers.value.single().state)
        assertFalse(file.exists())
        engine.stop(id)
        engine.repairMapping(id, old, null)
        assertTrue(engine.configuredMounts(id).isEmpty())
    }

    @Test fun repairRequiresAnExistingSafeSourceAndRejectsStaleDecisions() = runBlocking {
        val image = engine.pull("fixture:latest")
        val old = VolumeMount("", "/etc/config", MountSource.WORKSPACE, "config", MountKind.FILE)
        val id = engine.create(image, "mapped", mounts = listOf(old.request()))
        val original = File(engine.mappingRootPath, "config")
        assertTrue(original.delete())
        val outside = temp.newFile().apply { writeText("kept") }
        Files.createSymbolicLink(original.toPath(), outside.toPath())
        Files.createSymbolicLink(File(engine.mappingRootPath, "other").toPath(), outside.toPath())
        assertEquals(listOf(old), engine.unavailableMappings(id))
        for (replacement in listOf("config", "other", "missing/file", "..", ".")) {
            assertTrue(runCatching { engine.repairMapping(id, old, replacement) }.isFailure)
        }
        assertFalse(File(engine.mappingRootPath, "missing").exists())
        assertEquals("kept", outside.readText())
        assertTrue(original.delete())
        original.writeText("now available")
        File(engine.mappingRootPath, "new").writeText("new")
        assertTrue(runCatching { engine.repairMapping(id, old, "new") }.isFailure)
        assertTrue(runCatching { engine.repairMapping(id, old, null) }.isFailure)
        assertEquals(listOf(old), engine.configuredMounts(id))
        assertEquals("now available", original.readText())
    }

    @Test fun staleEditorCannotRecreateADetachedSourceAfterRepair() = runBlocking {
        val image = engine.pull("fixture:latest")
        val old = VolumeMount("", "/data", MountSource.WORKSPACE, "data")
        val id = engine.create(image, "mapped", mounts = listOf(old.request()))
        val original = engine.configuredMounts(id)
        val file = File(engine.mappingRootPath, "data")
        assertTrue(file.delete())
        engine.repairMapping(id, old, null)
        assertTrue(runCatching {
            engine.editAndRestart(id, null, emptyMap(), "/", null, listOf(old.request()), false, expectedMounts = original)
        }.isFailure)
        assertFalse(file.exists())
        assertTrue(engine.configuredMounts(id).isEmpty())
    }

    @Test fun missingPreviousWorkspaceSourceIsNotRecreatedAsEmpty() = runBlocking {
        val image = engine.pull("fixture:latest"); engine.createMappingSource("config", MountKind.FILE)
        val requests = listOf(MountRequest("/etc/config", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "config", kind = MountKind.FILE))
        val id = engine.create(image, "mapped", mounts = requests)
        Files.delete(File(engine.mappingRootPath, "config").toPath())
        assertTrue(runCatching { engine.editAndRestart(id, null, emptyMap(), "/", null, requests, false) }.isFailure)
        assertFalse(File(engine.mappingRootPath, "config").exists())
    }
    @Test fun hostileWorkspaceLinkCannotWriteOrCopyOutsidePrivateMappingRoot() = runBlocking {
        val outside = temp.newFolder(); val keep = File(outside, "keep").apply { writeText("outside untouched") }
        Files.createSymbolicLink(File(engine.mappingRootPath, "link").toPath(), outside.toPath())
        assertTrue(runCatching { engine.importMappingFile(uri, "link/keep") }.isFailure)
        assertTrue(runCatching { engine.createMappingSource("link/new", MountKind.FILE) }.isFailure)
        assertEquals("outside untouched", keep.readText()); assertFalse(File(outside, "new").exists())
    }
    @Test fun importImagePassesCompletedPrivateArchiveAndExplicitReference() = runBlocking {
        val id = engine.importImage(uri, "local/beta:custom")
        assertEquals(id, engine.images.value.single().id); assertEquals("local/beta:custom", engine.images.value.single().reference)
        assertEquals("local/beta:custom", builders.last().command().last())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty()); assertTrue(File(home, "image-import-pending").listFiles().orEmpty().isEmpty())
        assertEquals(0, engine.activityCount())
        val container = engine.create(id, "from imported image"); assertEquals(id, engine.containers.value.first { it.id == container }.imageId)
    }
    @Test fun importFailureDoesNotPublishOrKeepFakeImageAndDoesNotModifyOriginal() = runBlocking {
        val original = engine.pull("fixture:old"); val cfg = File(home, "images/$original/config.json").readBytes()
        failImport = true; assertTrue(runCatching { engine.importImage(uri) }.isFailure)
        assertEquals(listOf(original), engine.images.value.map { it.id }); assertArrayEquals(cfg, File(home, "images/$original/config.json").readBytes())
        assertEquals(1, File(home, "images").listFiles().orEmpty().size); assertEquals(0, engine.activityCount())
    }
    @Test fun unreadableUriFailureLeavesNoImageOrMappingSource() = runBlocking {
        engine.uriInput = { throw IOException("provider failed") }
        assertTrue(runCatching { engine.importImage(uri) }.isFailure)
        assertTrue(runCatching { engine.importMappingFile(uri, "new.conf") }.isFailure)
        assertTrue(engine.images.value.isEmpty()); assertTrue(engine.listMappingSources().isEmpty()); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun exportWaitsForArchiveCompletionBeforeOpeningUriAndKeepsImageLocked() = runBlocking {
        val id = engine.pull("fixture:latest"); val cfg = File(home, "images/$id/config.json").readBytes()
        val output = ByteArrayOutputStream(); var opened = false
        engine.uriOutput = { opened = true; output }; exportGate = P()
        val exporting = async(Dispatchers.IO) { engine.exportImage(id, uri, "oci") }
        assertTrue(exportEntered.await(5, TimeUnit.SECONDS)); assertFalse(opened)
        val deleting = async(Dispatchers.IO) { engine.removeImage(id) }
        try { assertNull(withTimeoutOrNull(100) { deleting.await() }) } finally { exportGate!!.finish(0) }
        withTimeout(5000) { exporting.await(); deleting.await() }
        assertTrue(opened); assertArrayEquals(imageBytes, output.toByteArray()); assertFalse(File(home, "images/$id").exists())
        assertEquals("oci", builders.first { it.command().getOrNull(1) == "image-export" }.command().last())
        assertTrue(cfg.isNotEmpty()); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun shutdownClosesActiveUriReadAndDoesNotPublishPartialImage() = runBlocking {
        val entered = CountDownLatch(1); val done = CountDownLatch(1)
        val stream = object : InputStream() {
            @Volatile var closed = false
            override fun read(): Int { entered.countDown(); while (!closed) { try { done.await() } catch (_: InterruptedException) {} }; return -1 }
            override fun read(bytes: ByteArray, off: Int, len: Int): Int = read()
            override fun close() { closed = true; done.countDown() }
        }
        engine.uriInput = { stream }
        val importing = async(Dispatchers.IO) { runCatching { engine.importImage(uri) } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        withTimeout(5000) { engine.shutdown(); importing.await() }
        assertTrue(stream.closed); assertTrue(engine.images.value.isEmpty()); assertEquals(0, engine.activityCount())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
    }

    private class OwnedInput(data: ByteArray) : ByteArrayInputStream(data) {
        var closed = false; var reads = 0
        override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return super.read(b, off, len) }
        override fun close() { closed = true; super.close() }
    }
    private class OwnedOutput : ByteArrayOutputStream() {
        var closed = false
        override fun close() { closed = true; super.close() }
    }
    @Test fun streamImageAndMappingEntriesReusePrivateGuardsAndCloseOwnedStreams() = runBlocking {
        val imageInput = OwnedInput(imageBytes); val id = engine.importImageStream(imageInput, "local/stream:fixture")
        assertTrue(imageInput.closed); assertEquals("local/stream:fixture", engine.images.value.single().reference)
        val mappingInput = OwnedInput("mapped bytes".toByteArray()); engine.importMappingFileStream(mappingInput, "stream.conf")
        assertTrue(mappingInput.closed); assertEquals("mapped bytes", File(engine.mappingRootPath, "stream.conf").readText())
        val output = OwnedOutput(); engine.exportImageStream(id, output, "oci")
        assertTrue(output.closed); assertArrayEquals(imageBytes, output.toByteArray())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty()); assertEquals(0, engine.activityCount())
    }
    @Test fun deniedStreamRequestsCloseButNeverConsumeCallerInputOrWriteOutput() = runBlocking {
        engine.createMappingSource("existing", MountKind.FILE)
        val mapping = OwnedInput(imageBytes); assertTrue(runCatching { engine.importMappingFileStream(mapping, "existing") }.isFailure)
        assertTrue(mapping.closed); assertEquals(0, mapping.reads)
        val invalid = OwnedInput(imageBytes); assertTrue(runCatching { engine.importImageStream(invalid, "") }.isFailure)
        assertTrue(invalid.closed); assertEquals(0, invalid.reads)
        val output = OwnedOutput(); assertTrue(runCatching { engine.exportImageStream("bad", output, "invalid") }.isFailure)
        assertTrue(output.closed); assertEquals(0, output.size())
    }
    @Test fun failedNativeStreamImportAndExportCloseStreamsWithoutPublishingOrWritingPartialResults() = runBlocking {
        val old = engine.pull("fixture:old"); val input = OwnedInput(imageBytes); failImport = true
        assertTrue(runCatching { engine.importImageStream(input) }.isFailure); assertTrue(input.closed)
        assertEquals(listOf(old), engine.images.value.map { it.id })
        val output = OwnedOutput(); failExport = true; assertTrue(runCatching { engine.exportImageStream(old, output) }.isFailure)
        assertTrue(output.closed); assertEquals(0, output.size()); assertEquals(0, engine.activityCount())
    }
    @Test fun closedEngineStreamRequestsStillCloseProvidedResources() = runBlocking {
        engine.shutdown(); val input = OwnedInput(imageBytes)
        assertTrue(runCatching { engine.importImageStream(input) }.isFailure); assertTrue(input.closed); assertEquals(0, input.reads)
        val output = OwnedOutput(); assertTrue(runCatching { engine.exportImageStream("bad", output) }.isFailure)
        assertTrue(output.closed); assertEquals(0, output.size())
    }

    @Test fun failedExportNeverOpensOrTruncatesDestinationUri() = runBlocking {
        val id = engine.pull("fixture:latest"); val output = ByteArrayOutputStream().apply { write("existing document".toByteArray()) }
        var opened = false; engine.uriOutput = { opened = true; output }; failExport = true
        assertTrue(runCatching { engine.exportImage(id, uri) }.isFailure)
        assertFalse(opened); assertEquals("existing document", output.toString()); assertEquals(id, engine.images.value.single().id)
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty()); assertEquals(0, engine.activityCount())
    }
}
