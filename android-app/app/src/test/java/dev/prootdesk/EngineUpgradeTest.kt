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
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Engine/file/lock regression tests; only Android Context, Process and service are controlled. */
class EngineUpgradeTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var context: TestContext
    private lateinit var engine: Engine
    private val otherEngines = mutableListOf<Engine>()
    private val builders = CopyOnWriteArrayList<ProcessBuilder>()
    private val mains = CopyOnWriteArrayList<Pair<String, ControlledProcess>>()
    private val events = CopyOnWriteArrayList<String>()
    @Volatile private var nextDigest = "sha256:old"
    @Volatile private var failNewStart = false
    @Volatile private var immediateNewExit: Int? = null
    @Volatile private var failClone = false
    @Volatile private var failCopy = false
    @Volatile private var failFinalMeta = false
    @Volatile private var blockedExecLaunch: CountDownLatch? = null
    private val execEntered = CountDownLatch(1)
    private val execs = CopyOnWriteArrayList<ControlledProcess>()
    private var copyCheck: (() -> Unit)? = null
    @Volatile private var blockedPull: ControlledProcess? = null
    @Volatile private var blockedClone: ControlledProcess? = null
    @Volatile private var blockedNewLaunch: CountDownLatch? = null
    private val pullEntered = CountDownLatch(1)
    private val cloneEntered = CountDownLatch(1)
    private val newLaunchEntered = CountDownLatch(1)

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir(): File = home
        override fun getCacheDir(): File = cache
        override fun getApplicationInfo(): ApplicationInfo = info
        override fun getApplicationContext(): Context = this
    }
    private class ControlledProcess(initial: String = "", exit: Int? = null) : Process() {
        private val done = CountDownLatch(1)
        private val stdout = ByteArrayInputStream(initial.toByteArray())
        private val stdin = ByteArrayOutputStream()
        @Volatile private var code = 0
        var onDestroy: (() -> Unit)? = null
        init { if (exit != null) finish(exit) }
        @Synchronized fun finish(exit: Int) { if (done.count != 0L) { code = exit; done.countDown() } }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = stdin
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive(): Boolean = done.count != 0L
        override fun destroy() { onDestroy?.invoke(); finish(143) }
        override fun destroyForcibly(): Process { finish(137); return this }
    }
    private fun makeImage(dest: File, ref: String, digest: String) {
        File(dest, "rootfs").mkdirs()
        File(dest, "rootfs/app").writeText(digest)
        File(dest, "config.json").writeText(JSONObject().put("image", ref).put("digest", digest).put("platform", "linux/arm64")
            .put("env", org.json.JSONArray(listOf("PATH=/bin:/usr/bin", "BASE=$digest", "NEW_DEFAULT=$digest")))
            .put("entrypoint", org.json.JSONArray()).put("cmd", org.json.JSONArray(listOf("image-command", digest)))
            .put("workingDir", "/image-default").put("exposedPorts", org.json.JSONArray(listOf("9000/tcp"))).toString())
    }
    private fun containerId(pb: ProcessBuilder): String {
        val a = pb.command(); return File(a[a.indexOf("-r") + 1]).parentFile!!.name
    }
    private fun launch(pb: ProcessBuilder): Process {
        builders.add(pb)
        val a = pb.command()
        return when (a.getOrNull(1)) {
            "pull" -> {
                makeImage(File(a[3]), a[2], nextDigest)
                blockedPull?.also { pullEntered.countDown() } ?: ControlledProcess("{\"stage\":\"complete\"}\n", 0)
            }
            "copy-path" -> {
                val source = File(a[2]); val dest = File(a[3])
                val candidate = engine.containers.value.firstOrNull { it.upgradeFromId != null && it.imageId != engine.containers.value.firstOrNull { row -> row.id == it.upgradeFromId }?.imageId }
                if (candidate != null) assertFalse(mains.lastOrNull { it.first == candidate.upgradeFromId }?.second?.isAlive == true)
                copyCheck?.invoke()
                copyFixture(source, dest); events.add("copy:${source.name}")
                ControlledProcess("copied\n", if (failCopy) 1 else 0)
            }
            "clone" -> {
                // Simulate core's fresh image clone, not an old-container rootfs copy.
                val source = File(a[2]); val dest = File(a[3])
                dest.mkdirs(); File(source, "config.json").copyTo(File(dest, "config.json"))
                File(dest, "rootfs").mkdirs(); File(source, "rootfs/app").copyTo(File(dest, "rootfs/app"))
                if (blockedClone != null) cloneEntered.countDown()
                blockedClone ?: ControlledProcess("cloned\n", if (failClone) 1 else 0)
            }
            else -> {
                if (a.contains("held-exec")) {
                    val process = ControlledProcess(); execs.add(process); execEntered.countDown()
                    blockedExecLaunch?.let { check(it.await(5, TimeUnit.SECONDS)) }
                    return process
                }
                val id = containerId(pb)
                val digest = JSONObject(File(home, "containers/$id/config.json").readText()).getString("digest")
                if (digest == "sha256:new") {
                    newLaunchEntered.countDown()
                    blockedNewLaunch?.let { check(it.await(5, TimeUnit.SECONDS)) { "fixture launch gate timed out" } }
                    if (failNewStart) throw IOException("new image launch failed")
                    if (failFinalMeta) {
                        val source = metadata(id).getString("upgradeFromId")
                        File(home, "containers/$source/meta.json.tmp").mkdirs()
                    }
                }
                events.add("start:$id")
                ControlledProcess("boot:$id\n", if (digest == "sha256:new") immediateNewExit else null).also { p ->
                    p.onDestroy = { events.add("stop:$id") }; mains.add(id to p)
                }
            }
        }
    }
    @Before fun setup() {
        home = temp.newFolder("home")
        val native = temp.newFolder("native"); File(native, "libtalloc.so").writeText("fixture")
        context = TestContext(home, temp.newFolder("cache"), native)
        engine = Engine(context, ::launch) {}
    }
    @After fun teardown() = runBlocking {
        blockedPull?.finish(1); blockedClone?.finish(1); blockedNewLaunch?.countDown(); blockedExecLaunch?.countDown()
        execs.forEach { it.finish(143) }
        engine.shutdown(); otherEngines.forEach { it.shutdown() }
    }
    private suspend fun oldContainer(mount: Boolean = false, overrides: Boolean = true): String {
        val image = engine.pull("fixture:latest")
        return engine.create(image, "database", if (overrides) listOf("user-command", "argument") else null,
            if (overrides) mapOf("BASE" to "user=value", "TOKEN" to "a=b") else emptyMap(),
            if (overrides) "/user-work" else null,
            if (overrides) listOf("8080/tcp", "53/udp") else null,
            if (mount) listOf(MountRequest("/db", copyInitial = false)) else emptyList())
    }
    private fun row(id: String): ContainerRecord = engine.containers.value.first { it.id == id }
    private fun metadata(id: String): JSONObject = JSONObject(File(home, "containers/$id/meta.json").readText())
    private fun mainFor(id: String): ControlledProcess = mains.last { it.first == id }.second
    private suspend fun candidateFor(old: String): String = withTimeout(5000) {
        engine.containers.first { rows -> rows.any { it.upgradeFromId == old } }.first { it.upgradeFromId == old }.id
    }
    private fun newEngine(): Engine = Engine(context, ::launch) {}.also { otherEngines.add(it) }

    @Test(timeout = 15000) fun acknowledgementIsRequiredBeforeAnyPullOrClone() = runBlocking {
        val old = oldContainer(); val count = builders.size
        val result = runCatching { engine.upgradeContainer(old, false) }
        assertTrue(result.isFailure); assertEquals(count, builders.size)
        assertEquals(1, engine.images.value.size); assertEquals(old, engine.containers.value.single().id)
    }
    @Test(timeout = 15000) fun freshRootfsCopiesVolumesAndOnlyUserOverridesWithStopBeforeStart() = runBlocking {
        val old = oldContainer(mount = true); val oldImage = row(old).imageId
        val mount = engine.configuredMounts(old).single()
        val volume = File(home, "volumes/${mount.sourceId}/data").apply { writeText("user database") }
        val oldRoot = File(home, "containers/$old/rootfs/app").apply { writeText("manual old rootfs change") }
        engine.start(old); nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true); engine.awaitExitCleanup()
        assertNotEquals(old, candidate); assertEquals("manual old rootfs change", oldRoot.readText())
        assertEquals("sha256:new", File(home, "containers/$candidate/rootfs/app").readText())
        val newMount = engine.configuredMounts(candidate).single()
        val newVolume = File(home, "volumes/${newMount.sourceId}/data")
        assertNotEquals(mount.sourceId, newMount.sourceId); assertEquals(mount.target, newMount.target)
        assertEquals("user database", volume.readText()); assertEquals("user database", newVolume.readText())
        newVolume.writeText("candidate database migration")
        assertEquals("user database", volume.readText())
        assertEquals(2, engine.volumes.value.size); assertTrue(engine.volumes.value.all { it.references == 1 })
        assertTrue(row(old).name.startsWith("database.backup-")); assertEquals("database", row(candidate).name)
        assertTrue(runCatching { engine.removeVolume(mount.sourceId) }.isFailure)
        assertEquals(listOf("8080/tcp", "53/udp"), row(candidate).ports); assertEquals("/user-work", row(candidate).workdir)
        assertEquals("user=value", builders.last().environment()["BASE"])
        assertEquals("a=b", builders.last().environment()["TOKEN"])
        assertEquals("sha256:new", builders.last().environment()["NEW_DEFAULT"])
        assertEquals(listOf("user-command", "argument"), builders.last().command().takeLast(2))
        assertTrue(builders.last().command().contains("${newVolume.parent}:/db"))
        assertFalse(builders.last().command().contains("${volume.parent}:/db"))
        assertTrue(events.indexOf("stop:$old") < events.indexOf("copy:${mount.sourceId}"))
        assertTrue(events.indexOf("stop:$old") < events.indexOf("start:$candidate"))
        assertFalse(mainFor(old).isAlive); assertTrue(mainFor(candidate).isAlive)
        assertEquals(Status.STOPPED, row(old).state); assertEquals(Status.RUNNING, row(candidate).state)
        assertEquals(candidate, row(old).supersededById); assertEquals(old, row(candidate).upgradeFromId)
        assertEquals("active", metadata(candidate).getString("upgradeStatus"))
        assertTrue(File(home, "images/$oldImage/rootfs/app").isFile)
        assertEquals(2, engine.images.value.size)
        assertTrue(runCatching { engine.start(old) }.isFailure) // queued/user start cannot cause shared-port conflict
    }
    @Test(timeout = 15000) fun stoppedSourceDoesNotStartCandidateAndImplicitDefaultsComeFromNewImage() = runBlocking {
        val old = oldContainer(overrides = false); nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true)
        assertTrue(mains.isEmpty()); assertEquals(Status.STOPPED, row(old).state); assertEquals(Status.STOPPED, row(candidate).state)
        assertFalse(metadata(candidate).has("cmd")); assertFalse(metadata(candidate).has("portsOverride"))
        assertEquals("", metadata(candidate).getString("workdir")); assertEquals("ready", metadata(candidate).getString("upgradeStatus"))
        engine.start(candidate)
        assertEquals(listOf("image-command", "sha256:new"), builders.last().command().takeLast(2))
        assertEquals("sha256:new", builders.last().environment()["BASE"])
    }
    @Test(timeout = 15000) fun explicitCommandAndEmptyPortsAndEnvironmentRemainOverrides() = runBlocking {
        val old = oldContainer(overrides = false)
        engine.editAndRestart(old, listOf("explicit-command"), emptyMap(), "/", emptyList(), emptyList(), false)
        nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        assertTrue(metadata(candidate).has("portsOverride")); assertTrue(row(candidate).ports.isEmpty())
        assertEquals(listOf("explicit-command"), (0 until metadata(candidate).getJSONArray("cmd").length()).map { metadata(candidate).getJSONArray("cmd").getString(it) })
    }
    @Test(timeout = 15000) fun legacyImplicitDataMountReferencesOldVolumeNotCandidateId() = runBlocking {
        val old = oldContainer(); val m = metadata(old).apply { remove("mounts"); remove("schemaVersion") }
        File(home, "containers/$old/meta.json").writeText(m.toString())
        File(home, "volumes/$old").mkdirs(); File(home, "volumes/$old/data").writeText("legacy database")
        nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        val candidateMount = engine.configuredMounts(candidate).single()
        assertEquals("/data", candidateMount.target); assertNotEquals(old, candidateMount.sourceId)
        assertEquals("legacy database", File(home, "volumes/${candidateMount.sourceId}/data").readText())
        assertEquals(listOf(VolumeMount(old, "/data")), engine.configuredMounts(old))
        assertFalse(File(home, "volumes/$candidate").exists())
        assertEquals("legacy database", File(home, "volumes/$old/data").readText())
    }
    @Test(timeout = 15000) fun launchFailureRestoresPreviouslyRunningOldAndPersistsCandidateFailure() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; failNewStart = true
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure); engine.awaitExitCleanup()
        val candidate = candidateFor(old)
        assertEquals(Status.RUNNING, row(old).state); assertTrue(mainFor(old).isAlive)
        assertEquals(2, mains.count { it.first == old }); assertNull(row(old).supersededById)
        assertEquals(Status.ERROR, row(candidate).state); assertTrue(row(candidate).error!!.contains("launch failed"))
        assertEquals("failed", metadata(candidate).getString("upgradeStatus"))
        assertEquals(old, metadata(candidate).getString("upgradeFromId"))
        assertTrue(engine.logs(candidate).contains("upgrade failed")); assertEquals(2, engine.images.value.size)
        val persisted = newEngine().containers.value.first { it.id == candidate }
        assertEquals(Status.ERROR, persisted.state); assertTrue(persisted.error!!.contains("launch failed"))
        assertEquals(old, persisted.upgradeFromId)
    }
    @Test(timeout = 15000) fun immediateExitRestoresOldAndOldCallbacksDoNotEvictRestoredGeneration() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; immediateNewExit = 19
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure); engine.awaitExitCleanup()
        val candidate = candidateFor(old)
        assertEquals(Status.RUNNING, row(old).state); assertTrue(mainFor(old).isAlive)
        assertEquals(Status.ERROR, row(candidate).state); assertEquals(19, row(candidate).exitCode)
        assertEquals(1, mains.count { it.second.isAlive }); assertEquals(1, engine.activityCount())
    }
    @Test(timeout = 15000) fun exitDuringObservationWindowAlsoRestoresOld() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"
        blockedNewLaunch = CountDownLatch(1)
        val upgrading = async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } }
        assertTrue(newLaunchEntered.await(5, TimeUnit.SECONDS))
        val candidate = candidateFor(old); blockedNewLaunch!!.countDown()
        withTimeout(5000) { while (mains.none { it.first == candidate }) delay(5) }
        mainFor(candidate).finish(23)
        assertTrue(withTimeout(5000) { upgrading.await() }.isFailure); engine.awaitExitCleanup()
        assertEquals(Status.RUNNING, row(old).state); assertEquals(Status.ERROR, row(candidate).state)
        assertEquals(23, row(candidate).exitCode)
    }
    @Test(timeout = 15000) fun upgradeCloneStaysHiddenUntilMetadataIsPublished() = runBlocking {
        val old = oldContainer(mount = true)
        nextDigest = "sha256:new"
        val gate = ControlledProcess().also { blockedClone = it }
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        val stage = try {
            assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
            val dest = File(builders.last { it.command()[1] == "clone" }.command()[3])
            assertTrue(dest.name.startsWith(".creating-"))
            assertFalse(File(dest, "meta.json").exists())
            assertFalse(File(dest.parentFile, dest.name.removePrefix(".creating-")).exists())
            val restarted = newEngine()
            assertEquals(old, restarted.containers.value.single().id)
            assertFalse(restarted.volumeAuditFailed.value)
            assertEquals(1, restarted.volumes.value.single().references)
            dest
        } finally { gate.finish(0) }
        val candidate = upgrading.await()
        assertEquals(".creating-$candidate", stage.name)
        assertFalse(stage.exists())
        assertEquals(old, metadata(candidate).getString("upgradeFromId"))
    }

    @Test(timeout = 15000) fun failedCloneDoesNotRegisterOverAnotherDirectory() = runBlocking {
        val old = oldContainer()
        nextDigest = "sha256:new"
        val gate = ControlledProcess().also { blockedClone = it }
        val upgrading = async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } }
        val target = try {
            assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
            val dest = File(builders.last { it.command()[1] == "clone" }.command()[3])
            val other = File(dest.parentFile, dest.name.removePrefix(".creating-"))
            assertTrue(other.mkdir())
            makeImage(other, "unrelated:latest", "sha256:other")
            File(other, "meta.json").writeText("unrelated metadata")
            other
        } finally { gate.finish(1) }
        assertTrue(upgrading.await().isFailure)
        assertEquals("unrelated metadata", File(target, "meta.json").readText())
        assertEquals("sha256:other", File(target, "rootfs/app").readText())
        assertEquals(old, engine.containers.value.single().id)
    }

    @Test(timeout = 15000) fun stoppedSourceCloneFailureNeverStartsOldOrDeletesImages() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; failClone = true
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure)
        assertTrue(mains.isEmpty()); assertEquals(Status.STOPPED, row(old).state)
        assertEquals(2, engine.images.value.size); assertTrue(File(home, "containers/$old/rootfs/app").exists())
        assertNull(row(old).supersededById)
        // This fixture left a complete clone before reporting failure: it remains
        // inspectable, but is visibly/persistently failed rather than silently ready.
        val failed = candidateFor(old)
        assertEquals(Status.ERROR, row(failed).state); assertEquals("failed", metadata(failed).getString("upgradeStatus"))
    }
    @Test(timeout = 15000) fun rollbackRestoresIndependentOldDataAndRetainsCandidateData() = runBlocking {
        val old = oldContainer(mount = true); nextDigest = "sha256:new"
        val oldData = File(home, "volumes/${engine.configuredMounts(old).single().sourceId}/data").apply { writeText("old schema") }
        val candidate = engine.upgradeContainer(old, true) // source initially stopped
        engine.start(candidate)
        val volume = File(home, "volumes/${engine.configuredMounts(candidate).single().sourceId}/data").apply { writeText("new schema") }
        assertEquals(old, engine.rollbackUpgrade(candidate)); engine.awaitExitCleanup()
        assertTrue(events.indexOf("stop:$candidate") < events.indexOf("start:$old"))
        assertEquals("new schema", volume.readText()); assertEquals("old schema", oldData.readText()); assertEquals(Status.RUNNING, row(old).state)
        assertEquals("database", row(old).name); assertTrue(row(candidate).name.startsWith("database.retired-"))
        assertEquals(Status.STOPPED, row(candidate).state); assertNull(row(old).supersededById)
        assertEquals(old, row(candidate).upgradeFromId); assertEquals("rolled_back", metadata(candidate).getString("upgradeStatus"))
        assertNull(newEngine().containers.value.first { it.id == old }.supersededById)
        assertEquals(old, engine.rollbackUpgrade(candidate)) // retry does not duplicate the running old process
        assertEquals(1, mains.count { it.first == old && it.second.isAlive })
    }
    @Test(timeout = 15000) fun missingOldSourceFailsRollbackWithoutStoppingLiveCandidateOrInventingSource() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        engine.start(candidate); engine.removeContainer(old)
        assertTrue(runCatching { engine.rollbackUpgrade(candidate) }.isFailure)
        assertTrue(mainFor(candidate).isAlive); assertEquals(Status.RUNNING, row(candidate).state)
        assertFalse(File(home, "containers/$old").exists()); assertEquals(candidate, engine.containers.value.single().id)
        assertEquals(old, row(candidate).upgradeFromId)
    }
    @Test(timeout = 15000) fun sameDigestCreatesNoCandidateAndKeepsBothImageObjects() = runBlocking {
        val old = oldContainer(); engine.start(old); val count = builders.count { it.command().getOrNull(1) == "clone" }
        assertEquals(old, engine.upgradeContainer(old, true))
        assertEquals(count, builders.count { it.command().getOrNull(1) == "clone" })
        assertEquals(2, engine.images.value.size); assertEquals(old, engine.containers.value.single().id)
        assertTrue(mainFor(old).isAlive); assertEquals(1, mains.size); assertNull(row(old).supersededById)
    }
    @Test(timeout = 15000) fun latestEditAndRunningStateDuringDownloadAreUsedAtSwitch() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; blockedPull = ControlledProcess()
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(pullEntered.await(5, TimeUnit.SECONDS))
        engine.editAndRestart(old, listOf("edited-during-pull"), mapOf("LATEST" to "yes"), "/latest-work",
            listOf("9999/udp"), listOf(MountRequest("/latest-data", copyInitial = false)), false)
        engine.start(old)
        blockedPull!!.finish(0); val candidate = withTimeout(5000) { upgrading.await() }; engine.awaitExitCleanup()
        assertEquals(listOf("edited-during-pull"), builders.last().command().takeLast(1))
        assertEquals("yes", builders.last().environment()["LATEST"]); assertEquals("/latest-work", row(candidate).workdir)
        assertEquals(listOf("9999/udp"), row(candidate).ports)
        assertEquals(engine.configuredMounts(old).map { it.target }, engine.configuredMounts(candidate).map { it.target })
        assertNotEquals(engine.configuredMounts(old).single().sourceId, engine.configuredMounts(candidate).single().sourceId)
        assertEquals(Status.RUNNING, row(candidate).state)
    }
    @Test(timeout = 15000) fun sourceDeletedDuringDownloadFailsBeforeCloneAndKeepsPulledImage() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; blockedPull = ControlledProcess()
        val count = builders.count { it.command().getOrNull(1) == "clone" }
        val upgrading = async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } }
        assertTrue(pullEntered.await(5, TimeUnit.SECONDS)); engine.removeContainer(old)
        blockedPull!!.finish(0); assertTrue(withTimeout(5000) { upgrading.await() }.isFailure)
        assertEquals(count, builders.count { it.command().getOrNull(1) == "clone" })
        assertTrue(engine.containers.value.isEmpty()); assertEquals(2, engine.images.value.size)
    }
    @Test(timeout = 15000) fun concurrentSourceEditAndImageRemovalWaitForCandidateRegistration() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; blockedClone = ControlledProcess()
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val newImage = engine.images.value.first { it.digest == "sha256:new" }.id
        val editing = async(Dispatchers.IO) { engine.update(old, listOf("later-edit"), emptyMap(), "/later") }
        val deletingImage = async(Dispatchers.IO) { runCatching { engine.removeImage(newImage) } }
        assertNull(withTimeoutOrNull(100) { editing.await() }); assertNull(withTimeoutOrNull(100) { deletingImage.await() })
        blockedClone!!.finish(0); val candidate = withTimeout(5000) { upgrading.await() }
        withTimeout(5000) { editing.await() }; assertTrue(withTimeout(5000) { deletingImage.await() }.isFailure)
        assertEquals("/later", row(old).workdir); assertEquals("/user-work", row(candidate).workdir)
        assertEquals(newImage, row(candidate).imageId)
    }
    @Test(timeout = 15000) fun visibleCandidateStartDeleteAndRollbackAreSerializedWithUpgrade() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; blockedNewLaunch = CountDownLatch(1)
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(newLaunchEntered.await(5, TimeUnit.SECONDS)); val candidate = candidateFor(old)
        val starting = async(Dispatchers.IO) { runCatching { engine.start(candidate) } }
        val editing = async(Dispatchers.IO) { runCatching { engine.update(candidate, listOf("unsafe"), emptyMap(), "/") } }
        val oldStarting = async(Dispatchers.IO) { runCatching { engine.start(old) } }
        assertNull(withTimeoutOrNull(100) { starting.await() }); assertNull(withTimeoutOrNull(100) { editing.await() })
        assertNull(withTimeoutOrNull(100) { oldStarting.await() })
        blockedNewLaunch!!.countDown(); assertEquals(candidate, withTimeout(5000) { upgrading.await() })
        assertTrue(withTimeout(5000) { starting.await() }.isFailure); assertTrue(withTimeout(5000) { editing.await() }.isFailure)
        assertTrue(withTimeout(5000) { oldStarting.await() }.isFailure)
        val results = listOf(
            async(Dispatchers.IO) { runCatching { engine.rollbackUpgrade(candidate) } },
            async(Dispatchers.IO) { runCatching { engine.removeContainer(candidate) } },
        )
        withTimeout(5000) { results.awaitAll() } // either ordering is safe; no pair-lock inversion/deadlock
        engine.awaitExitCleanup(); assertTrue(File(home, "containers/$old/meta.json").isFile)
        assertFalse(File(home, "containers/$candidate").exists()); assertNull(row(old).supersededById)
    }
    @Test(timeout = 15000) fun concurrentUpgradesCreateOnlyOneReplacement() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; blockedPull = ControlledProcess()
        val results = List(6) { async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } } }
        withTimeout(5000) { while (builders.count { it.command().getOrNull(1) == "pull" } < 2) delay(5) }
        blockedPull!!.finish(0)
        val completed = withTimeout(10000) { results.awaitAll() }
        assertEquals(1, completed.count { it.isSuccess }); assertEquals(2, engine.containers.value.size)
        assertEquals(1, engine.containers.value.count { it.upgradeFromId == old })
        assertEquals(2, engine.images.value.size) // Duplicate enqueue rejects before another download.
        assertEquals(1, engine.upgradeTasks.value.size)
    }
    @Test(timeout = 15000) fun pairMetadataCommitFailureDoesNotPublishSuccessAndRestoresRunningSource() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"
        // Old stop's exit metadata and the final relationship commit cannot be saved.
        File(home, "containers/$old/meta.json.tmp").mkdirs()
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure); engine.awaitExitCleanup()
        val candidate = candidateFor(old)
        assertEquals(Status.RUNNING, row(old).state); assertTrue(mainFor(old).isAlive)
        assertNull(row(old).supersededById); assertFalse(metadata(old).has("supersededById"))
        assertEquals(Status.ERROR, row(candidate).state); assertEquals("failed", metadata(candidate).getString("upgradeStatus"))
        assertEquals(old, metadata(candidate).getString("upgradeFromId")); assertTrue(mains.none { it.first == candidate && it.second.isAlive })
        assertFalse(metadata(candidate).getBoolean("upgradeDataReady")); assertTrue(runCatching { engine.start(candidate) }.isFailure)
        assertTrue(File(home, "containers/$old/rootfs/app").exists()); assertEquals(2, engine.images.value.size)
    }
    @Test(timeout = 15000) fun rollbackMetadataFailureIsReportedAndCanBeRetriedWithoutDuplicatingOldProcess() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        engine.start(candidate); val blocker = File(home, "containers/$old/meta.json.tmp").apply { mkdirs() }
        assertTrue(runCatching { engine.rollbackUpgrade(candidate) }.isFailure)
        assertEquals(candidate, metadata(old).getString("supersededById")); assertEquals("failed", metadata(candidate).getString("upgradeStatus"))
        assertEquals(Status.RUNNING, row(old).state); assertFalse(mainFor(candidate).isAlive)
        assertTrue(blocker.delete())
        assertEquals(old, engine.rollbackUpgrade(candidate)); engine.awaitExitCleanup()
        assertNull(row(old).supersededById); assertEquals(Status.STOPPED, row(candidate).state)
        assertEquals(1, mains.count { it.first == old && it.second.isAlive })
    }
    @Test(timeout = 15000) fun reviewCandidateDeleteWithMetaFailure() = runBlocking {
        val old = oldContainer()
        nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true)
        assertEquals(candidate, metadata(old).getString("supersededById"))
        val blocker = File(home, "containers/$old/meta.json.tmp").apply { check(mkdirs()) }
        val result = runCatching { engine.removeContainer(candidate) }
        assertTrue(result.isFailure)
        check(blocker.renameTo(File(home, "old-write-blocker")))
        val canStart = runCatching { engine.start(old) }.isSuccess
        val candidateExists = File(home, "containers/$candidate").exists()
        assertTrue("Candidate removed but source cannot start after storage recovered", candidateExists || canStart)
        assertTrue(candidateExists)
        assertFalse(canStart)
        engine.removeContainer(candidate)
        engine.start(old)
        assertTrue(mainFor(old).isAlive)
    }
    @Test(timeout = 15000) fun recoverDeleteBeforeRenameKeepsCandidate() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true)
        val file = File(home, "containers/$old/meta.json")
        file.writeText(metadata(old).put("pendingCandidateDelete", candidate).toString())
        engine.shutdown()
        val restarted = Engine(context, ::launch) {}.also { otherEngines.add(it) }
        assertFalse(metadata(old).has("pendingCandidateDelete"))
        assertEquals(candidate, metadata(old).getString("supersededById"))
        assertTrue(restarted.containers.value.any { it.id == candidate })
        assertTrue(runCatching { restarted.start(old) }.isFailure)
    }
    @Test(timeout = 15000) fun recoverDeleteAfterRenameReleasesSourceWithoutStartingIt() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true)
        engine.shutdown()
        File(home, "containers/$old/meta.json").writeText(metadata(old).put("pendingCandidateDelete", candidate).toString())
        val retired = File(home, "containers/.retired-$candidate")
        assertTrue(File(home, "containers/$candidate").renameTo(retired))
        val restarted = Engine(context, ::launch) {}.also { otherEngines.add(it) }
        assertFalse(retired.exists())
        assertFalse(metadata(old).has("pendingCandidateDelete"))
        assertFalse(metadata(old).has("supersededById"))
        assertEquals(Status.STOPPED, restarted.containers.value.single { it.id == old }.state)
        restarted.start(old)
        assertTrue(mainFor(old).isAlive)
    }
    @Test(timeout = 15000) fun visibleCandidateDeletionWaitsUntilSwitchCompletesAndUnstrandsRetainedSource() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; blockedNewLaunch = CountDownLatch(1)
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(newLaunchEntered.await(5, TimeUnit.SECONDS)); val candidate = candidateFor(old)
        val deleting = async(Dispatchers.IO) { engine.removeContainer(candidate) }
        assertNull(withTimeoutOrNull(100) { deleting.await() }); assertTrue(File(home, "containers/$candidate").exists())
        blockedNewLaunch!!.countDown(); assertEquals(candidate, withTimeout(5000) { upgrading.await() })
        withTimeout(5000) { deleting.await() }; engine.awaitExitCleanup()
        assertFalse(File(home, "containers/$candidate").exists()); assertNull(row(old).supersededById)
        engine.start(old); assertTrue(mainFor(old).isAlive)
    }
    @Test(timeout = 15000) fun visibleCandidateRollbackWaitsUntilSwitchCompletesAndUsesSameOrderedLocks() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; blockedNewLaunch = CountDownLatch(1)
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(newLaunchEntered.await(5, TimeUnit.SECONDS)); val candidate = candidateFor(old)
        val rollingBack = async(Dispatchers.IO) { engine.rollbackUpgrade(candidate) }
        assertNull(withTimeoutOrNull(100) { rollingBack.await() })
        blockedNewLaunch!!.countDown(); assertEquals(candidate, withTimeout(5000) { upgrading.await() })
        assertEquals(old, withTimeout(5000) { rollingBack.await() }); engine.awaitExitCleanup()
        assertEquals(Status.RUNNING, row(old).state); assertEquals(Status.STOPPED, row(candidate).state)
        assertNull(row(old).supersededById)
    }
    @Test(timeout = 15000) fun sourceDeletionDuringCloneWaitsForRegistrationThenMakesRollbackFailHonestly() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; blockedClone = ControlledProcess()
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val deleting = async(Dispatchers.IO) { engine.removeContainer(old) }
        assertNull(withTimeoutOrNull(100) { deleting.await() })
        blockedClone!!.finish(0); val candidate = withTimeout(5000) { upgrading.await() }
        withTimeout(5000) { deleting.await() }
        assertTrue(runCatching { engine.rollbackUpgrade(candidate) }.isFailure)
        assertFalse(File(home, "containers/$old").exists()); assertEquals(old, row(candidate).upgradeFromId)
    }
    @Test(timeout = 15000) fun subsequentUpgradeMustBeRolledBackFirstAndCannotHijackAnotherCandidate() = runBlocking {
        val old = oldContainer(); nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        nextDigest = "sha256:newer"; val later = engine.upgradeContainer(candidate, true)
        assertTrue(runCatching { engine.rollbackUpgrade(candidate) }.isFailure)
        assertEquals(later, row(candidate).supersededById); assertEquals(candidate, row(later).upgradeFromId)
        assertEquals(candidate, engine.rollbackUpgrade(later)); assertEquals(old, engine.rollbackUpgrade(candidate))
        engine.awaitExitCleanup(); assertEquals(Status.RUNNING, row(old).state)
        assertNull(row(old).supersededById); assertNull(row(candidate).supersededById)
    }
    private suspend fun workspaceContainer(kind: MountKind = MountKind.DIRECTORY, path: String = "data"): String {
        val old = oldContainer(overrides = false)
        engine.createMappingSource(path, kind)
        if (kind == MountKind.FILE) File(engine.mappingRootPath, path).writeText("old file data")
        else File(engine.mappingRootPath, "$path/value").writeText("old directory data")
        val requests = listOf(MountRequest("/data", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = path, kind = kind))
        engine.editAndRestart(old, null, emptyMap(), "/", null, requests, false)
        engine.editAndRestart(old, null, emptyMap(), "/", null, requests, false) // previous config also references source
        return old
    }
    @Test(timeout = 15000) fun localBetaImageCopiesVolumeMetadataAndDefaultOpenPortWithoutDownload() = runBlocking {
        val old = oldContainer(mount = true); val oldImage = row(old).imageId
        val mount = engine.configuredMounts(old).single(); val definition = File(home, "volume-meta/${mount.sourceId}.json")
        definition.writeText(JSONObject(definition.readText()).put("futureField", JSONObject().put("keep", 42)).toString())
        File(home, "volumes/${mount.sourceId}/data").writeText("old database")
        engine.setDefaultOpenPort(old, "8080"); engine.start(old); nextDigest = "sha256:beta"
        val local = engine.pull("fixture:beta"); val pullCount = builders.count { it.command().getOrNull(1) == "pull" }
        val candidate = engine.upgradeContainer(old, true, imageId = local)
        assertEquals(pullCount, builders.count { it.command().getOrNull(1) == "pull" })
        assertEquals(local, row(candidate).imageId); assertEquals("fixture:beta", row(candidate).image)
        assertEquals("8080/tcp", row(candidate).defaultOpenPort); assertEquals("database", row(candidate).name)
        val copied = engine.configuredMounts(candidate).single(); assertNotEquals(mount.sourceId, copied.sourceId)
        val newMeta = JSONObject(File(home, "volume-meta/${copied.sourceId}.json").readText())
        assertEquals(42, newMeta.getJSONObject("futureField").getInt("keep")); assertEquals(mount.sourceId, newMeta.getString("copyFrom"))
        assertEquals(copied.sourceId, newMeta.getString("id")); assertEquals(42, JSONObject(definition.readText()).getJSONObject("futureField").getInt("keep"))
        File(home, "volumes/${copied.sourceId}/data").writeText("new database")
        assertEquals("old database", File(home, "volumes/${mount.sourceId}/data").readText()); assertTrue(File(home, "images/$oldImage").exists())
        assertTrue(runCatching { engine.upgradeContainer(old, true, "fixture:beta", local) }.isFailure)
    }
    @Test(timeout = 15000) fun defaultTargetUsesRepositoryLatestAndExplicitBetaIsHonoured() = runBlocking {
        val image = engine.pull("registry:5000/group/app:stable"); val old = engine.create(image, "repository")
        nextDigest = "sha256:new"; val candidate = engine.upgradeContainer(old, true)
        assertEquals("registry:5000/group/app:latest", row(candidate).image)
        nextDigest = "sha256:beta"; val later = engine.upgradeContainer(candidate, true, reference = "registry:5000/group/app:beta")
        assertEquals("registry:5000/group/app:beta", row(later).image)
    }
    @Test(timeout = 15000) fun workspaceFileAndDirectoryHaveSeparateBackupPathsAndRollbackRestoresOldBytes() = runBlocking {
        for (kind in listOf(MountKind.FILE, MountKind.DIRECTORY)) {
            val path = if (kind == MountKind.FILE) "app.conf" else "database-dir"
            val old = workspaceContainer(kind, path); engine.start(old); nextDigest = "sha256:new"
            val candidate = engine.upgradeContainer(old, true)
            val backup = engine.configuredMounts(old).single(); val fresh = engine.configuredMounts(candidate).single()
            assertEquals(MountSource.WORKSPACE, backup.sourceKind); assertEquals(kind, backup.kind); assertTrue(backup.sourcePath.startsWith("$path.backup-"))
            assertEquals(path, fresh.sourcePath); assertEquals(kind, fresh.kind)
            val previous = VolumeMount.from(metadata(old).let { JSONObject(File(home, "containers/$old/meta.prev.json").readText()).getJSONArray("mounts").getJSONObject(0) })
            assertEquals(backup.sourcePath, previous.sourcePath)
            val oldData = File(engine.mappingRootPath, backup.sourcePath + if (kind == MountKind.DIRECTORY) "/value" else "")
            val newData = File(engine.mappingRootPath, path + if (kind == MountKind.DIRECTORY) "/value" else "")
            val original = oldData.readText(); assertEquals(original, newData.readText()); newData.writeText("new schema")
            assertEquals(original, oldData.readText()); assertEquals(old, engine.rollbackUpgrade(candidate)); assertEquals(original, oldData.readText())
            assertEquals("new schema", newData.readText()); assertEquals(Status.RUNNING, row(old).state)
            engine.stop(old); nextDigest = "sha256:old"
        }
    }
    @Test(timeout = 15000) fun sharedWorkspaceAndRootAreRejectedWithoutStoppingOldOrRenamingSources() = runBlocking {
        val old = workspaceContainer(); val image = row(old).imageId
        val shared = engine.create(image, "shared", mounts = listOf(engine.configuredMounts(old).single().request()))
        engine.start(old); nextDigest = "sha256:new"
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure)
        assertTrue(mainFor(old).isAlive); assertEquals("data", engine.configuredMounts(shared).single().sourcePath)
        assertEquals("old directory data", File(engine.mappingRootPath, "data/value").readText())
        assertFalse(engine.listMappingSources().any { it.path.contains("backup-") })
        val root = engine.create(image, "root", mounts = listOf(MountRequest("/root-data", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = ".")))
        assertTrue(runCatching { engine.upgradeContainer(root, true) }.isFailure); assertEquals("root", row(root).name)
    }
    @Test(timeout = 15000) fun runningSharedVolumeRejectsCopyWithoutStoppingOtherContainer() = runBlocking {
        val old = oldContainer(mount = true); val mount = engine.configuredMounts(old).single()
        val other = engine.create(row(old).imageId, "other", mounts = listOf(mount.request()))
        engine.start(old); engine.start(other); nextDigest = "sha256:new"
        val count = events.count { it.startsWith("copy:") }
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure)
        assertTrue(mainFor(old).isAlive); assertTrue(mainFor(other).isAlive); assertEquals(count, events.count { it.startsWith("copy:") })
        assertEquals("database", row(old).name)
    }
    @Test(timeout = 15000) fun secondPreflightSeesWorkspaceReferenceCreatedWhileOldStopWasPending() = runBlocking {
        val old = workspaceContainer(); engine.start(old); nextDigest = "sha256:new"
        val stopEntered = CountDownLatch(1); val release = CountDownLatch(1)
        mainFor(old).onDestroy = { stopEntered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val upgrading = async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } }
        assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
        val other = try { engine.create(row(old).imageId, "new shared", mounts = listOf(engine.configuredMounts(old).single().request())) }
            finally { release.countDown() }
        assertTrue(withTimeout(5000) { upgrading.await() }.isFailure)
        assertEquals("data", engine.configuredMounts(old).single().sourcePath); assertEquals("data", engine.configuredMounts(other).single().sourcePath)
        assertEquals("old directory data", File(engine.mappingRootPath, "data/value").readText()); assertTrue(mainFor(old).isAlive)
        assertFalse(engine.listMappingSources().any { it.path.contains("backup-") })
    }
    @Test(timeout = 15000) fun pendingExecLaunchCannotSlipPastSharedVolumePreflight() = runBlocking {
        val old = oldContainer(mount = true); val mount = engine.configuredMounts(old).single()
        val other = engine.create(row(old).imageId, "exec owner", mounts = listOf(mount.request()))
        engine.start(old); engine.start(other); blockedExecLaunch = CountDownLatch(1)
        val executing = async(Dispatchers.IO) { runCatching { engine.exec(other, listOf("held-exec")) } }
        assertTrue(execEntered.await(5, TimeUnit.SECONDS)); mainFor(other).finish(0); nextDigest = "sha256:new"
        var copied = false; copyCheck = { copied = true; assertTrue(execs.none { it.isAlive }); assertFalse(mainFor(old).isAlive) }
        val upgrading = async(Dispatchers.IO) { runCatching { engine.upgradeContainer(old, true) } }
        try { assertNull(withTimeoutOrNull(100) { upgrading.await() }) } finally { blockedExecLaunch!!.countDown() }
        val result = withTimeout(5000) { upgrading.await() }
        if (result.isSuccess) assertTrue(copied) else assertFalse(copied)
        execs.forEach { it.finish(143) }; withTimeout(5000) { executing.await() }; engine.awaitExitCleanup()
        assertTrue(execs.none { it.isAlive })
    }
    @Test(timeout = 15000) fun missingOldVolumeOrWorkspaceBackupDoesNotInterruptHealthyCandidate() = runBlocking {
        val old = oldContainer(mount = true); val mount = engine.configuredMounts(old).single(); nextDigest = "sha256:new"
        val candidate = engine.upgradeContainer(old, true); engine.start(candidate); val process = mainFor(candidate)
        SafeFiles.deleteTree(File(home, "volumes/${mount.sourceId}"))
        assertTrue(runCatching { engine.rollbackUpgrade(candidate) }.isFailure); assertSame(process, mainFor(candidate)); assertTrue(process.isAlive)
        assertEquals(Status.RUNNING, row(candidate).state)
        engine.stop(candidate); nextDigest = "sha256:old"
        val workspaceOld = workspaceContainer(MountKind.FILE, "backup.conf"); nextDigest = "sha256:new"
        val newCandidate = engine.upgradeContainer(workspaceOld, true); engine.start(newCandidate)
        val backup = engine.configuredMounts(workspaceOld).single(); Files.delete(File(engine.mappingRootPath, backup.sourcePath).toPath())
        val running = mainFor(newCandidate)
        assertTrue(runCatching { engine.rollbackUpgrade(newCandidate) }.isFailure); assertSame(running, mainFor(newCandidate)); assertTrue(running.isAlive)
    }
    @Test(timeout = 15000) fun copyOrFinalMetadataFailureRestoresNamesAndOldDataWithoutDeletingCopies() = runBlocking {
        val old = oldContainer(mount = true); val mount = engine.configuredMounts(old).single()
        File(home, "volumes/${mount.sourceId}/data").writeText("old payload")
        val definition = File(home, "volume-meta/${mount.sourceId}.json"); val before = definition.readBytes()
        engine.start(old); nextDigest = "sha256:new"; failCopy = true
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure)
        assertEquals("database", row(old).name); assertArrayEquals(before, definition.readBytes())
        assertEquals("old payload", File(home, "volumes/${mount.sourceId}/data").readText()); assertTrue(mainFor(old).isAlive)
        val failed = engine.containers.value.last { it.upgradeFromId == old }.id
        assertFalse(metadata(failed).getBoolean("upgradeDataReady")); assertTrue(runCatching { engine.start(failed) }.isFailure)
        assertTrue(File(home, "volumes").listFiles().orEmpty().size >= 2)
        failCopy = false; failFinalMeta = true
        assertTrue(runCatching { engine.upgradeContainer(old, true) }.isFailure)
        assertEquals("database", row(old).name); assertArrayEquals(before, definition.readBytes()); assertTrue(mainFor(old).isAlive)
        assertTrue(mains.filter { it.first != old }.none { it.second.isAlive })
    }
    @Test(timeout = 15000) fun enqueueUpgradeReturnsImmediatelyAndFailureTaskSurvivesReload() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; blockedPull = ControlledProcess()
        val started = System.nanoTime(); val taskId = engine.enqueueUpgrade(old, true)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500); assertTrue(pullEntered.await(5, TimeUnit.SECONDS))
        assertTrue(mainFor(old).isAlive); assertTrue(runCatching { engine.enqueueUpgrade(old, true) }.isFailure)
        engine.setDefaultOpenPort(old, "8081")
        failNewStart = true; blockedPull!!.finish(0)
        withTimeout(5000) { engine.upgradeTasks.first { it.any { row -> row.id == taskId && row.state == "FAILED" } } }
        assertEquals("FAILED", newEngine().upgradeTasks.value.first { it.id == taskId }.state)
        assertTrue(mainFor(old).isAlive); assertEquals("8081/tcp", row(old).defaultOpenPort)
    }

    @Test(timeout = 15000) fun shutdownCancelsUpgradeDownloadAndNeverRenamesOrCopiesOldData() = runBlocking {
        val old = oldContainer(mount = true); val mount = engine.configuredMounts(old).single()
        File(home, "volumes/${mount.sourceId}/value").writeText("untouched original")
        engine.start(old); nextDigest = "sha256:new"; blockedPull = ControlledProcess()
        val taskId = engine.enqueueUpgrade(old, true); assertTrue(pullEntered.await(5, TimeUnit.SECONDS))
        withTimeout(6000) { engine.shutdown() }
        assertFalse(blockedPull!!.isAlive); assertFalse(mainFor(old).isAlive)
        assertEquals("database", row(old).name); assertEquals(mount, engine.configuredMounts(old).single())
        assertEquals("untouched original", File(home, "volumes/${mount.sourceId}/value").readText())
        assertEquals("FAILED", engine.upgradeTasks.value.first { it.id == taskId }.state)
        assertEquals(0, events.count { it.startsWith("copy:") }); assertEquals(0, engine.activityCount())
    }

    @Test(timeout = 15000) fun cancellationDuringSwitchStopsCandidateAndRestoresOld() = runBlocking {
        val old = oldContainer(); engine.start(old); nextDigest = "sha256:new"; blockedNewLaunch = CountDownLatch(1)
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(old, true) }
        assertTrue(newLaunchEntered.await(5, TimeUnit.SECONDS)); val candidate = candidateFor(old)
        upgrading.cancel(); blockedNewLaunch!!.countDown(); withTimeout(5000) { upgrading.join() }
        engine.awaitExitCleanup()
        assertEquals(Status.RUNNING, row(old).state); assertTrue(mainFor(old).isAlive)
        assertEquals(Status.ERROR, row(candidate).state); assertFalse(mainFor(candidate).isAlive)
        assertNull(row(old).supersededById); assertEquals("failed", metadata(candidate).getString("upgradeStatus"))
    }
}
