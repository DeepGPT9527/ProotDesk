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

class EngineLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private val mains = CopyOnWriteArrayList<ControlledProcess>()
    private val execs = CopyOnWriteArrayList<ControlledProcess>()
    private val builders = CopyOnWriteArrayList<ProcessBuilder>()
    private var blockedClone: ControlledProcess? = null
    private val cloneEntered = CountDownLatch(1)
    private val execEntered = CountDownLatch(1)
    private var failClone = false
    private var failMetaCommit = false
    private var failService = false
    private var failMetadataRefresh = false
    private var blockedMetadataRefresh: ControlledProcess? = null
    private var reviewHook: (() -> Unit)? = null
    private val metadataEntered = CountDownLatch(1)

    private class TestContext(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        private val lifecyclePrefs = ContainerLifecycleTest.Prefs()
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences = lifecyclePrefs
        override fun getFilesDir(): File = home
        override fun getCacheDir(): File = cache
        override fun getApplicationInfo(): ApplicationInfo = info
        override fun getApplicationContext(): Context = this
    }
    private class ControlledProcess(initial: String = "", exit: Int? = null) : Process() {
        private val stdout = PipedInputStream(4096)
        private val writer = PipedOutputStream(stdout)
        private val stdin = ByteArrayOutputStream()
        private val done = CountDownLatch(1)
        @Volatile private var code = 0
        var onDestroy: (() -> Unit)? = null
        var onFinish: ((Int) -> Unit)? = null
        init { if (initial.isNotEmpty()) writer.write(initial.toByteArray()); if (exit != null) finish(exit) }
        @Synchronized fun finish(exit: Int, tail: String = "") {
            if (done.count == 0L) return
            code = exit
            try {
                onFinish?.invoke(exit)
                if (tail.isNotEmpty()) writer.write(tail.toByteArray())
            } finally {
                // A failing publication assertion must not strand the core reader
                // or its async test parent waiting forever on this fixture process.
                try { writer.close() } finally { done.countDown() }
            }
        }
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = stdin
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive(): Boolean = done.count != 0L
        override fun destroy() { onDestroy?.invoke(); finish(143, "terminated\n") }
        override fun destroyForcibly(): Process { finish(137); return this }
    }
    private fun makeImage(dest: File, ref: String) {
        File(dest, "rootfs").mkdirs()
        File(dest, "rootfs/app").writeText("fixture")
        File(dest, "config.json").writeText("""{"image":"$ref","digest":"sha256:fixture","platform":"linux/arm64","env":["PATH=/bin:/usr/bin","BASE=original"],"entrypoint":[],"cmd":["sleep","3600"],"workingDir":"/"}""")
    }
    private fun launch(pb: ProcessBuilder): Process {
        builders.add(pb)
        val a = pb.command()
        return when (a.getOrNull(1)) {
            "pull" -> { makeImage(File(a[3]), a[2]); ControlledProcess("{\"stage\":\"complete\"}\n", 0) }
            "metadata-refresh" -> {
                val file = File(a[2], "config.json")
                val commit = {
                    val cfg = JSONObject(file.readText())
                    if (a.getOrNull(3) == "--confirm-archive") {
                        check(a[4] == cfg.getString("digest"))
                        cfg.put("importedArchive", true)
                    }
                    // Only registry refreshes fill absent/null config from a pinned manifest.
                    if (!cfg.optBoolean("importedArchive")) {
                        if (cfg.isNull("exposedPorts")) cfg.put("exposedPorts", org.json.JSONArray(listOf("8080/tcp", "53/udp")))
                        if (cfg.isNull("volumes")) cfg.put("volumes", org.json.JSONArray(listOf("/db")))
                    }
                    cfg.put("rootfsBytes", 99)
                    file.writeText(cfg.toString())
                }
                val result = if (failMetadataRefresh) ControlledProcess("metadata source failed\n", 1)
                else blockedMetadataRefresh?.also { p -> p.onFinish = { code -> if (code == 0) commit() } }
                    ?: run { commit(); ControlledProcess("metadata refreshed\n", 0) }
                metadataEntered.countDown()
                result
            }
            "volume-init" -> {
                val dest = File(a[4]).apply { mkdirs() }
                val seed = File(File(a[2], "rootfs"), a[3].trimStart('/') + "/value")
                if (Files.isRegularFile(seed.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) seed.copyTo(File(dest, "value"))
                ControlledProcess("volume initialized\n", 0)
            }
            "clone" -> {
                val dest = File(a[3]); makeImage(dest, "fixture:arm64")
                File(a[2], "config.json").copyTo(File(dest, "config.json"), overwrite = true)
                if (failMetaCommit) File(dest, "meta.json.tmp").mkdirs()
                cloneEntered.countDown()
                blockedClone ?: ControlledProcess("clone\n", if (failClone) 1 else 0)
            }
            else -> if (a.contains("hold-exec")) {
                ControlledProcess("pending\n").also { execs.add(it); execEntered.countDown() }
            } else if (a.contains("exec-marker")) {
                ControlledProcess("exec-ok\n", 0).also { execs.add(it) }
            } else if (a.contains("fail-start")) {
                reviewHook?.invoke()
                throw IOException("fixture new command failed")
            } else ControlledProcess("boot\n").also { mains.add(it) }
        }
    }
    @Before fun setup() {
        home = temp.newFolder("home")
        val native = temp.newFolder("native")
        File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(TestContext(home, temp.newFolder("cache"), native), ::launch) {
            if (failService) throw IOException("notification denied")
        }
    }
    @After fun teardown() = runBlocking {
        blockedClone?.finish(1)
        blockedMetadataRefresh?.finish(1)
        engine.shutdown()
        SafeFiles.deleteTree(home)
    }
    private suspend fun container(): String {
        engine.pull("fixture:arm64")
        return engine.create(engine.images.value.single().id, "test", listOf("sleep", "3600"), mapOf("BASE" to "override", "TOKEN" to "x=y"))
    }
    private suspend fun stopped(id: String): ContainerRecord = withTimeout(5000) {
        engine.containers.first { rows -> rows.any { it.id == id && it.state == Status.STOPPED } }.first { it.id == id }
    }

    @Test fun scheduledStopCancelsPendingRetryAndADeletedPolicyCannotReturn() = runBlocking {
        val id = container()
        val policy = ContainerLifecyclePolicy(restartAfterFailure = true)
        engine.setLifecyclePolicy(id, policy)
        engine.start(id)
        mains.single().finish(137)
        engine.awaitExitCleanup()
        assertEquals(Status.STOPPED, engine.containers.value.single().state)
        assertEquals(1, engine.activityCount())
        assertTrue(engine.automate(id, AutomationAction.STOP) { true })
        assertEquals(0, engine.activityCount())
        engine.removeContainer(id)
        assertFalse(engine.lifecycleSettings.policies.value.containsKey(id))
        assertTrue(runCatching { engine.setLifecyclePolicy(id, policy) }.isFailure)
        assertFalse(engine.automate(id, AutomationAction.START) { true })
        assertEquals(1, mains.size)
    }

    @Test fun pausedAutomaticStartStaysPausedAndManualStopNeverTriggersRetry() = runBlocking {
        val id = container()
        engine.setLifecyclePolicy(id, ContainerLifecyclePolicy(startOnAppLaunch = true, restartAfterFailure = true))
        engine.pauseAutomation()
        engine.restoreAutomation(boot = false, appLaunch = true)
        assertTrue(engine.lifecycleSettings.automationPaused.value)
        assertFalse(engine.automate(id, AutomationAction.START) { true })
        assertTrue(mains.isEmpty())
        engine.resumeAutomation()
        assertTrue(engine.automate(id, AutomationAction.START) { true })
        engine.stop(id)
        engine.awaitExitCleanup()
        assertEquals(0, engine.activityCount())
        assertEquals(1, mains.size)
    }

    @Test fun automaticRestartRechecksValidityAfterStopping() = runBlocking {
        val id = container()
        engine.start(id)
        var valid = true
        mains.single().onDestroy = { valid = false }
        assertFalse(engine.automate(id, AutomationAction.RESTART) { valid })
        assertEquals(Status.STOPPED, engine.containers.value.single().state)
        assertEquals(0, engine.activityCount())
        assertEquals(1, mains.size)
    }

    @Test fun failureRetriesOnceThenDisablingPolicyCancelsTheNextRetry() = runBlocking {
        val id = container()
        engine.setLifecyclePolicy(id, ContainerLifecyclePolicy(restartAfterFailure = true))
        engine.start(id)
        mains.single().finish(137)
        engine.awaitExitCleanup()
        withTimeout(6000) { engine.containers.first { rows -> rows.any { it.id == id && it.state == Status.RUNNING } } }
        assertEquals(2, mains.size)
        // RUNNING is published just before exit monitoring is installed; cross the
        // container lock before finishing this second process.
        engine.setLifecyclePolicy(id, ContainerLifecyclePolicy(restartAfterFailure = true))
        mains.last().finish(137)
        engine.awaitExitCleanup()
        assertEquals(1, engine.activityCount())
        engine.setLifecyclePolicy(id, ContainerLifecyclePolicy())
        assertEquals(0, engine.activityCount())
    }

    @Test fun reviewSharedVolumeSurvivesFailedStart() = runBlocking {
        val first = container()
        val second = engine.create(engine.images.value.single().id, "second")
        engine.start(first)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        reviewHook = { entered.countDown(); check(release.await(12, TimeUnit.SECONDS)) }
        val edit = async(Dispatchers.IO) { runCatching {
            engine.editAndRestart(first, listOf("fail-start"), emptyMap(), "/", null,
                listOf(MountRequest("/db", copyInitial = false)), true)
        } }
        val marker = try {
            assertTrue(entered.await(8, TimeUnit.SECONDS))
            val source = engine.configuredMounts(first).single().sourceId
            withTimeout(6000) { engine.editAndRestart(second, null, emptyMap(), "/", null,
                listOf(MountRequest("/db", source, false)), false) }
            assertEquals(source, engine.configuredMounts(second).single().sourceId)
            File(home, "volumes/$source/review-marker").apply { writeText("keep") }
        } finally { release.countDown() }
        assertTrue(edit.await().isFailure)
        assertEquals(marker.parentFile!!.name, engine.configuredMounts(second).single().sourceId)
        assertTrue("Second container still references a volume that rollback deleted", marker.isFile)
        assertEquals("keep", marker.readText())
        assertTrue(engine.configuredMounts(first).isEmpty())
        assertTrue(engine.volumes.value.any { it.id == marker.parentFile!!.name })
    }
    @Test fun failedLaunchKeepsWrittenWorkspaceAndRestoresMounts() = runBlocking {
        val first = container()
        engine.start(first)
        val file = File(home, "mapping-root/a/value")
        reviewHook = { file.writeText("keep") }
        val mapping = MountRequest("/db", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "a")
        assertTrue(runCatching { engine.editAndRestart(first, listOf("fail-start"), emptyMap(), "/", null, listOf(mapping), true) }.isFailure)
        assertEquals("keep", file.readText())
        assertTrue(engine.configuredMounts(first).isEmpty())
    }

    @Test fun basicPullCreateStartExecRestartStopRemove() = runBlocking {
        val id = container(); val imageId = engine.images.value.single().id
        engine.start(id)
        assertEquals(Status.RUNNING, engine.containers.value.single().state)
        assertEquals("override", builders.last().environment()["BASE"])
        assertEquals("x=y", builders.last().environment()["TOKEN"])
        assertEquals("/bin:/usr/bin", builders.last().environment()["PATH"])
        assertFalse(builders.last().environment().containsKey("LD_PRELOAD"))
        assertEquals(listOf("sleep", "3600"), builders.last().command().takeLast(2))
        assertTrue(engine.exec(id, listOf("/bin/echo", "exec-marker")).contains("exec-ok"))
        assertEquals(0, engine.execProcessCount())
        engine.restart(id); engine.awaitExitCleanup()
        assertFalse(mains[0].isAlive); assertTrue(mains[1].isAlive)
        engine.stop(id); engine.awaitExitCleanup()
        assertEquals(0, engine.activityCount())
        assertTrue(engine.logs(id).contains("boot"))
        engine.removeContainer(id); engine.removeImage(imageId)
        assertTrue(engine.containers.value.isEmpty()); assertTrue(engine.images.value.isEmpty())
    }
    @Test fun concurrentStartLaunchesOnlyOneMain() = runBlocking {
        val id = container()
        val outcomes = List(12) { async(Dispatchers.Default) { runCatching { engine.start(id) } } }.awaitAll()
        assertEquals(1, outcomes.count { it.isSuccess }); assertEquals(1, mains.size)
        assertEquals(Status.RUNNING, engine.containers.value.single().state)
    }
    @Test fun oldExitCallbacksCannotEvictRestartedProcess() = runBlocking {
        val id = container(); engine.start(id)
        repeat(12) {
            engine.restart(id); engine.awaitExitCleanup()
            assertEquals(Status.RUNNING, engine.containers.value.single().state)
            assertTrue(mains.last().isAlive); assertEquals(1, mains.count { it.isAlive })
            assertTrue(engine.exec(id, listOf("/bin/echo", "exec-marker")).contains("exec-ok"))
        }
    }
    @Test(timeout = 20000) fun abnormalChildExitLeavesSiblingAndLoopbackMcpUsable() = runBlocking {
        val first = container()
        val sibling = engine.create(engine.images.value.single().id, "sibling")
        val port = java.net.ServerSocket(0).use { it.localPort }
        McpAccessStore(File(home, "mcp/settings.json")).apply {
            configureListener(port, false)
            setPermission(McpFeature.CONTAINERS_LIST, McpPermission.READ_ONLY)
        }
        val host = McpHost(TestContext(home, File(temp.root, "cache"), File(temp.root, "native")), engine) {}
        fun states(): Map<String, JSONObject> {
            val url = java.net.URL("http://127.0.0.1:$port/mcp")
            val connection = url.openConnection() as java.net.HttpURLConnection
            return try {
                connection.connectTimeout = 2000
                connection.readTimeout = 2000
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val request = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"containers_list"}}"""
                val bytes = request.toByteArray()
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                assertEquals(200, connection.responseCode)
                val result = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }.getJSONObject("result")
                assertFalse(result.getBoolean("isError"))
                val rows = org.json.JSONArray(result.getJSONArray("content").getJSONObject(0).getString("text"))
                (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("id") }
            } finally { connection.disconnect() }
        }
        try {
            host.start()
            engine.start(first)
            engine.start(sibling)
            assertEquals("RUNNING", states().getValue(first).getString("state"))
            mains.first().finish(17, "unexpected-exit-tail\n")
            assertEquals(17, stopped(first).exitCode)
            val after = states()
            assertEquals(17, after.getValue(first).getInt("exitCode"))
            assertEquals("STOPPED", after.getValue(first).getString("state"))
            assertEquals("RUNNING", after.getValue(sibling).getString("state"))
            assertTrue(engine.logs(first).contains("unexpected-exit-tail"))
            assertTrue(engine.exec(sibling, listOf("/bin/echo", "exec-marker")).contains("exec-ok"))
            host.stop()
            assertTrue(mains.last().isAlive)
            assertEquals(Status.RUNNING, row(sibling).state)
            engine.stop(sibling)
        } finally { host.shutdown() }
    }
    @Test fun naturalExitReapsIndependentExec() = runBlocking {
        val id = container(); engine.start(id)
        val command = async(Dispatchers.IO) { engine.exec(id, listOf("/bin/echo", "hold-exec")) }
        assertTrue(execEntered.await(5, TimeUnit.SECONDS))
        // execEntered fires while the fake process is constructed, immediately
        // before Engine registers it under the container lock, so reading the
        // count at that instant races with registration on a loaded machine.
        // The registration is still guaranteed before exec() returns: poll it.
        val registeredBy = System.nanoTime() + 2_000_000_000L
        while (engine.execProcessCount() != 1 && System.nanoTime() < registeredBy) delay(10)
        assertEquals(1, engine.execProcessCount())
        mains.single().finish(17, "final-output\n")
        assertEquals(17, stopped(id).exitCode)
        assertTrue(withTimeout(5000) { command.await() }.contains("exec exit 143"))
        assertFalse(execs.single().isAlive); assertEquals(0, engine.activityCount())
        assertTrue(engine.logs(id).contains("final-output"))
    }
    @Test fun stopReapsExecBeforeDeletingDirectories() = runBlocking {
        val id = container(); engine.start(id)
        val d = File(home, "containers/$id")
        mains.single().onDestroy = { assertTrue(d.exists()) }
        val command = async(Dispatchers.IO) { engine.exec(id, listOf("/bin/echo", "hold-exec")) }
        assertTrue(execEntered.await(5, TimeUnit.SECONDS))
        execs.single().onDestroy = { assertTrue(d.exists()) }
        engine.removeContainer(id)
        val output = command.await()
        assertTrue(output.contains("pending\nterminated\n"))
        assertTrue(output.contains("exec exit 143"))
        engine.awaitExitCleanup()
        assertFalse(d.exists()); assertFalse(File(home, "volumes/$id").exists())
        assertEquals(0, engine.activityCount()); assertTrue(engine.containers.value.isEmpty())
    }
    private suspend fun restartForRecovery() {
        engine.shutdown()
        engine = Engine(TestContext(home, File(temp.root, "cache"), File(temp.root, "native")), ::launch) {}
    }

    @Test fun interruptedCreatesStayHiddenAndCommittedTaskIsNotReplayed() = runBlocking {
        engine.pull("fixture:arm64")
        val image = engine.images.value.single().id
        val id = engine.create(image, "healthy", mounts = listOf(MountRequest("/db", copyInitial = false)))
        val published = File(home, "containers/$id")
        val store = CreateTaskStore(home)
        store.enqueue("published", id, image)
        store.update("published", "RUNNING", "mount-initialization", "pending")
        for (phase in listOf("clone", "mount-initialization", "before-rename")) {
            val stage = File(home, "containers/.creating-$phase")
            makeImage(stage, "fixture:arm64")
            if (phase == "before-rename") File(published, "meta.json").copyTo(File(stage, "meta.json"))
            store.enqueue(phase, phase, image)
            store.update(phase, "RUNNING", if (phase == "clone") phase else "mount-initialization", "pending")
        }
        val launches = builders.size
        repeat(2) {
            restartForRecovery()
            assertEquals(id, engine.containers.value.single().id)
            assertEquals(2, engine.auditedVolumes().single().references)
            assertEquals("SUCCEEDED", engine.containerCreateTask("published")!!.state)
            assertEquals(3, engine.createRecoveryIssues.value.size)
            assertEquals(launches, builders.size)
        }
    }

    @Test fun interruptedQueueEntryWithoutDirectoryRemainsVisibleAfterRecheck() = runBlocking {
        CreateTaskStore(home).enqueue("queued-task", "never-started", "fixture")
        restartForRecovery()
        engine.recheckCreates()
        assertTrue(engine.createRecoveryIssues.value.single().contains("queued-task"))
        assertEquals("INTERRUPTED", engine.containerCreateTask("queued-task")!!.state)
        assertFalse(File(home, "containers/never-started").exists())
    }

    @Test fun reviewedTaskWithoutResidueStaysArchivedAfterRestart() = runBlocking {
        CreateTaskStore(home).enqueue("review", "absent", "fixture")
        restartForRecovery()
        engine.archiveReviewedTask(engine.pendingReviews.value.single())
        assertTrue(engine.pendingReviews.value.isEmpty())
        restartForRecovery()
        assertEquals("ARCHIVED", engine.containerCreateTask("review")!!.state)
        assertTrue(engine.pendingReviews.value.isEmpty())
        assertTrue(engine.createRecoveryIssues.value.isEmpty())
    }

    @Test fun reviewRechecksNewResidueAndPreservesIncompleteStage() = runBlocking {
        engine.pull("fixture:arm64")
        val store = CreateTaskStore(home)
        store.enqueue("review", "partial", engine.images.value.single().id)
        store.update("review", "RUNNING", "mount-initialization", "pending")
        restartForRecovery()
        val row = engine.pendingReviews.value.single()
        val stage = File(home, "containers/.creating-partial")
        makeImage(stage, "fixture:arm64")
        assertTrue(runCatching { engine.archiveReviewedTask(row) }.isFailure)
        assertTrue(runCatching { engine.restoreInterruptedTask(row) }.isFailure)
        assertEquals("fixture", File(stage, "rootfs/app").readText())
        assertFalse(File(home, "containers/partial").exists())
        assertEquals("INTERRUPTED", engine.containerCreateTask("review")!!.state)
    }

    @Test fun reviewedCompleteStageRestoresOnceWithoutCloning() = runBlocking {
        engine.pull("fixture:arm64")
        val id = engine.create(engine.images.value.single().id, "restore", mounts = listOf(MountRequest("/db", copyInitial = false)))
        val published = File(home, "containers/$id")
        val stage = File(home, "containers/.creating-$id")
        val store = CreateTaskStore(home)
        store.enqueue("review", id, engine.images.value.single().id)
        store.update("review", "RUNNING", "mount-initialization", "pending")
        check(published.renameTo(stage))
        val launches = builders.size
        restartForRecovery()
        val row = engine.pendingReviews.value.single()
        val volume = engine.auditedVolumes().single()
        assertEquals(1, volume.references)
        assertTrue(runCatching { engine.removeVolume(volume.id) }.isFailure)
        engine.restoreInterruptedTask(row)
        assertEquals(1, engine.auditedVolumes().single().references)
        assertFalse(stage.exists())
        assertEquals("fixture", File(published, "rootfs/app").readText())
        assertTrue(engine.pendingReviews.value.isEmpty())
        restartForRecovery()
        assertEquals(id, engine.containers.value.single().id)
        assertEquals("SUCCEEDED", engine.containerCreateTask("review")!!.state)
        assertEquals(launches, builders.size)
    }

    @Test fun previousSettingsPreviewLeavesCurrentMetadataUntouched() = runBlocking {
        val id = container()
        val before = engine.editable(id).toString()
        val backup = File(home, "containers/$id/meta.prev.json")
        val old = engine.editable(id).put("name", "previous")
        backup.writeText(old.toString())
        assertEquals("previous", engine.previousLaunchSettings(id).getString("name"))
        backup.writeText(old.put("imageId", "other").toString())
        assertTrue(runCatching { engine.previousLaunchSettings(id) }.isFailure)
        assertEquals(before, engine.editable(id).toString())
    }

    @Test fun legacyMissingMetadataPreservesUnknownReferencesUntilRecheck() = runBlocking {
        val id = container()
        val dir = File(home, "containers/$id")
        val meta = File(dir, "meta.json")
        val previous = File(dir, "meta.prev.json")
        check(meta.renameTo(previous))
        CreateTaskStore(home).enqueue("legacy", id, engine.images.value.single().id)
        restartForRecovery()
        assertTrue(engine.volumeAuditFailed.value)
        assertTrue(id in engine.createRecoveryIssues.value)
        assertTrue(previous.isFile && !meta.exists())
        assertEquals("INTERRUPTED", engine.containerCreateTask("legacy")!!.state)
        previous.copyTo(meta)
        engine.recheckCreates()
        assertFalse(engine.volumeAuditFailed.value)
        assertTrue(engine.createRecoveryIssues.value.isEmpty())
        assertEquals("SUCCEEDED", engine.containerCreateTask("legacy")!!.state)
    }

    private fun createLogs() = engine.logEntries.value.filter {
        it.source == LogSource.ENGINE && it.message.startsWith("[container-create ")
    }

    @Test fun engineOwnedAsyncCreatePublishesTaskAndCreatedContainer() = runBlocking {
        engine.pull("fixture:arm64")
        val image = engine.images.value.single().id
        val taskId = engine.launchContainerCreate(image, "async-created")
        val result = withTimeout(5000) { engine.createTasks.first { tasks -> tasks.any { it.id == taskId && it.state == "SUCCEEDED" } }.single { it.id == taskId } }
        assertTrue(result.containerId.isNotBlank())
        assertEquals(image, result.imageId)
        assertEquals("async-created", engine.containers.value.single { it.id == result.containerId }.name)
        withTimeout(2000) { while (engine.activityCount() != 0) delay(10) }
        val logs = createLogs()
        for (stage in listOf("waiting-image-lock", "image-lock-acquired", "clone", "mount-initialization", "committed")) {
            assertTrue(stage, logs.any { it.message.contains("stage=$stage") })
        }
        assertTrue(logs.all { it.level == "INFO" })
    }

    @Test fun explicitAsyncCreateCancelWaitsForCloneAndCleansTarget() = runBlocking {
        engine.pull("fixture:arm64")
        val image = engine.images.value.single().id
        blockedClone = ControlledProcess("cloning\n")
        val taskId = engine.launchContainerCreate(image, "cancelled-async")
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        engine.cancelContainerCreate(taskId)
        val result = engine.containerCreateTask(taskId)!!
        assertEquals(CreateTaskStore.CANCELLED, result.state)
        assertFalse(File(home, "containers/${result.containerId}").exists())
        assertTrue(engine.containers.value.isEmpty())
        assertTrue(engine.images.value.any { it.id == image })
        assertEquals(0, engine.activityCount())
        val logs = createLogs()
        assertTrue(logs.any { it.message.contains("stage=clone cancelled") })
        assertTrue(logs.all { it.level == "INFO" && !it.message.contains("failed", ignoreCase = true) })
    }

    @Test fun cancelledCreateWithUnresolvedStagingWarnsWithoutReportingCreationFailure() = runBlocking {
        val image = engine.pull("fixture:arm64")
        blockedClone = ControlledProcess("cloning\n")
        val taskId = engine.launchContainerCreate(image, "pending-cleanup")
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val id = engine.containerCreateTask(taskId)!!.containerId
        // A separate legacy staging directory requires review even after our own clone is reaped.
        val legacy = File(home, "containers/.staging-clone-$id-fixture")
        assertTrue(legacy.mkdir())
        engine.cancelContainerCreate(taskId)
        assertEquals(CreateTaskStore.CLEANUP_PENDING, engine.containerCreateTask(taskId)!!.state)
        assertTrue(legacy.isDirectory)
        val logs = createLogs()
        assertTrue(logs.any { it.level == "WARN" && it.message.contains("cleanup pending") })
        assertFalse(logs.any { it.message.contains("failed", ignoreCase = true) })
    }

    @Test fun committedCreateWarnsIfTaskStatusCannotBeSaved() = runBlocking {
        val image = engine.pull("fixture:arm64")
        blockedClone = ControlledProcess("cloning\n")
        val taskId = engine.launchContainerCreate(image, "persistence-failure")
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val id = engine.containerCreateTask(taskId)!!.containerId
        val record = File(home, "create-tasks/$taskId.json")
        assertTrue(record.delete() && record.mkdir())
        blockedClone!!.finish(0)
        withTimeout(5000) { engine.logEntries.first { logs -> logs.any { it.message.contains("interrupted status could not be saved") } } }
        assertTrue(engine.containers.value.any { it.id == id })
        assertTrue(createLogs().any { it.level == "WARN" && it.message.contains("terminal task status could not be saved") })
    }

    @Test fun cancelledCreateReapsCloneAndCleansOnlyItsOwnStaging() = runBlocking {
        engine.pull("fixture:arm64")
        val image = engine.images.value.single().id
        blockedClone = ControlledProcess("cloning\n")
        val creating = async(Dispatchers.IO) { engine.create(image, "cancelled") }
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val target = File(builders.last { it.command().getOrNull(1) == "clone" }.command()[3])
        assertTrue(target.name.startsWith(".creating-"))
        assertFalse(engine.volumeAuditFailed.value)
        val owned = File(target.parentFile, ".staging-clone-${target.name}-fixture").apply { mkdir() }
        File(owned, "partial").writeText("owned")
        val other = File(target.parentFile, ".staging-clone-other-operation-fixture").apply { mkdir() }
        File(other, "partial").writeText("keep")
        creating.cancelAndJoin()
        assertFalse(blockedClone!!.isAlive)
        assertFalse(target.exists())
        assertFalse(owned.exists())
        assertTrue(File(other, "partial").isFile)
        assertTrue(engine.containers.value.isEmpty())
        assertTrue(engine.images.value.any { it.id == image })
        assertEquals(0, engine.activityCount())
    }

    @Test fun createBlocksImageRemovalUntilRegistration() = runBlocking {
        engine.pull("fixture:arm64"); val image = engine.images.value.single().id
        blockedClone = ControlledProcess("cloning\n")
        val creating = async(Dispatchers.IO) { engine.create(image, "created") }
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val removing = async(Dispatchers.IO) { runCatching { engine.removeImage(image) } }
        assertNull(withTimeoutOrNull(200) { removing.await() })
        blockedClone!!.finish(0)
        val id = withTimeout(5000) { creating.await() }
        assertTrue(withTimeout(5000) { removing.await() }.isFailure)
        assertEquals(id, engine.containers.value.single().id); assertEquals(image, engine.images.value.single().id)
    }
    @Test fun cloneFailureRollsBackTarget() = runBlocking {
        engine.pull("fixture:arm64"); failClone = true
        assertTrue(runCatching { engine.create(engine.images.value.single().id, "failed") }.isFailure)
        assertTrue(engine.containers.value.isEmpty()); assertTrue(File(home, "containers").listFiles().orEmpty().isEmpty())
        assertEquals(0, engine.activityCount())
        assertTrue(createLogs().any { it.level == "ERROR" && it.message.contains("stage=clone failed") })
    }
    @Test fun metadataCommitFailureRollsBackRootfsAndVolume() = runBlocking {
        engine.pull("fixture:arm64"); failMetaCommit = true
        assertTrue(runCatching { engine.create(engine.images.value.single().id, "failed") }.isFailure)
        assertTrue(File(home, "containers").listFiles().orEmpty().isEmpty())
        assertTrue(File(home, "volumes").listFiles().orEmpty().isEmpty())
    }
    @Test fun metadataExitFailureDoesNotLeaveRunningState() = runBlocking {
        val id = container(); engine.start(id)
        File(home, "containers/$id/meta.json.tmp").mkdirs()
        mains.single().finish(9)
        val row = stopped(id)
        assertEquals(9, row.exitCode); assertTrue(row.error!!.contains("Metadata")); assertEquals(0, engine.activityCount())
    }
    @Test fun logFailureDoesNotPreventShutdown() = runBlocking {
        val id = container(); File(home, "containers/$id/container.log").mkdirs()
        engine.start(id); mains.single().finish(0)
        stopped(id)
        assertEquals(0, engine.activityCount()); assertTrue(engine.taskLog.value.contains("[log"))
    }
    @Test fun foregroundStartFailureRestoresCount() = runBlocking {
        val id = container(); failService = true
        assertTrue(runCatching { engine.start(id) }.isFailure)
        assertEquals(Status.ERROR, engine.containers.value.single().state)
        assertEquals(0, engine.activityCount()); assertTrue(mains.isEmpty())
    }
    @Test fun foregroundPullFailureRestoresCount() = runBlocking {
        failService = true
        assertTrue(runCatching { engine.pull("fixture:arm64") }.isFailure)
        assertEquals(0, engine.activityCount()); assertTrue(engine.images.value.isEmpty())
    }
    @Test fun newContainerDoesNotForceDataMount() = runBlocking {
        val id = container()
        assertTrue(engine.configuredMounts(id).isEmpty())
        assertFalse(File(home, "volumes/$id").exists())
        assertEquals(3, engine.editable(id).getInt("schemaVersion"))
    }
    @Test fun legacyDataMountIsPreservedAndNotDeletedWithContainer() = runBlocking {
        val id = container(); val file = File(home, "containers/$id/meta.json")
        val old = JSONObject(file.readText()); old.remove("mounts"); old.remove("schemaVersion"); file.writeText(old.toString())
        val volume = File(home, "volumes/$id").apply { mkdirs() }; File(volume, "value").writeText("old data")
        engine.start(id)
        assertTrue(builders.last().command().contains("${volume.path}:/data"))
        engine.removeContainer(id); engine.awaitExitCleanup()
        assertEquals("old data", File(volume, "value").readText())
        engine.removeVolume(id); assertFalse(volume.exists())
    }
    @Test fun namedMountPersistsAfterContainerDeletionAndProtectsReferences() = runBlocking {
        engine.pull("fixture:arm64")
        val id = engine.create(engine.images.value.single().id, "test", mounts = listOf(MountRequest("/var/lib/db", copyInitial = false)))
        val mount = engine.configuredMounts(id).single()
        val data = File(home, "volumes/${mount.sourceId}/value").apply { writeText("user data") }
        engine.start(id)
        assertTrue(builders.last().command().contains("${data.parent}:/var/lib/db"))
        assertTrue(runCatching { engine.removeVolume(mount.sourceId) }.isFailure)
        engine.removeContainer(id); engine.awaitExitCleanup()
        assertEquals("user data", data.readText()); engine.removeVolume(mount.sourceId); assertFalse(data.exists())
    }
    @Test fun runningEditRequiresExplicitRestartAndThenRestarts() = runBlocking {
        val id = container(); engine.start(id)
        assertTrue(runCatching { engine.editAndRestart(id, listOf("sleep", "120"), mapOf("BASE" to "changed"), "/", listOf("8080/tcp", "53/udp"), emptyList(), false) }.isFailure)
        assertTrue(mains.single().isAlive)
        engine.editAndRestart(id, listOf("sleep", "120"), mapOf("BASE" to "changed"), "/", listOf("8080/tcp", "53/udp"), emptyList(), true)
        engine.awaitExitCleanup()
        assertFalse(mains[0].isAlive); assertTrue(mains.last().isAlive)
        assertEquals(listOf("sleep", "120"), builders.last().command().takeLast(2))
        assertEquals("changed", builders.last().environment()["BASE"])
        assertEquals(listOf("8080/tcp", "53/udp"), engine.containers.value.single().ports)
        assertTrue(File(home, "containers/$id/meta.prev.json").isFile)
    }
    @Test fun failedNewCommandRestoresPreviousConfigAndRunningProcess() = runBlocking {
        val id = container(); engine.start(id)
        assertTrue(runCatching { engine.editAndRestart(id, listOf("fail-start"), mapOf("BASE" to "new"), "/", null, emptyList(), true) }.isFailure)
        engine.awaitExitCleanup()
        assertEquals(Status.RUNNING, engine.containers.value.single().state)
        assertEquals(listOf("sleep", "3600"), builders.last().command().takeLast(2))
        assertEquals("override", builders.last().environment()["BASE"])
    }
    @Test fun newMountCopiesCurrentUnboundRootfsAfterStopping() = runBlocking {
        val id = container(); val dir = File(home, "containers/$id/rootfs/db").apply { mkdirs() }; File(dir, "value").writeText("existing rootfs data")
        engine.start(id)
        engine.editAndRestart(id, null, emptyMap(), "/", null, listOf(MountRequest("/db")), true)
        engine.awaitExitCleanup()
        val mount = engine.configuredMounts(id).single()
        assertEquals("existing rootfs data", File(home, "volumes/${mount.sourceId}/value").readText())
    }
    @Test fun metadataCommitFailureAlsoRollsBackPreparedNamedVolume() = runBlocking {
        engine.pull("fixture:arm64"); failMetaCommit = true
        assertTrue(runCatching { engine.create(engine.images.value.single().id, "failed", mounts = listOf(MountRequest("/db", copyInitial = false))) }.isFailure)
        assertTrue(File(home, "volumes").listFiles().orEmpty().isEmpty())
        assertTrue(File(home, "volume-meta").listFiles().orEmpty().isEmpty())
    }
    private fun configFile(objectPath: String) = File(home, "$objectPath/config.json")
    private fun changeConfig(objectPath: String, edit: (JSONObject) -> Unit) {
        val file = configFile(objectPath); val cfg = JSONObject(file.readText()); edit(cfg); file.writeText(cfg.toString())
    }
    private fun snapshot(vararg paths: String): Map<String, ByteArray> = paths.associateWith { File(home, it).readBytes() }
    private fun assertSnapshot(saved: Map<String, ByteArray>) { saved.forEach { (path, bytes) -> assertArrayEquals(path, bytes, File(home, path).readBytes()) } }
    private fun row(id: String) = engine.containers.value.first { it.id == id }
    private fun metadataCalls() = builders.count { it.command().getOrNull(1) == "metadata-refresh" }

    @Test fun legacyArchiveConfirmationRequiresUnmarkedImageAndRechecksDigestAndPullEvidence() = runBlocking {
        val digest = "sha256:" + "a".repeat(64)
        val changed = "sha256:" + "b".repeat(64)
        for (id in listOf("legacy", "marked", "downloaded", "damaged")) {
            val dir = File(home, "images/$id")
            makeImage(dir, "example/alpine:latest")
            changeConfig("images/$id") {
                it.put("digest", digest)
                if (id == "marked") it.put("importedArchive", false)
            }
            if (id == "downloaded") ImageLocalMetadata.record(dir, downloadBytes = 0)
            if (id == "damaged") File(dir, ".local-image.json").writeText("unreadable")
        }
        val pulled = engine.pull("example/alpine:latest")
        changeConfig("images/$pulled") { it.put("digest", digest) }
        val container = engine.create("legacy", "keep")
        val original = snapshot("containers/$container/config.json", "containers/$container/meta.json", "images/legacy/rootfs/app")
        assertEquals(listOf("legacy"), engine.images.value.filter { it.canConfirmArchive }.map { it.id })
        for (id in listOf(pulled, "marked", "downloaded", "damaged")) {
            assertTrue(runCatching { engine.refreshImageMetadata(id, digest) }.isFailure)
        }
        changeConfig("images/legacy") { it.put("digest", changed) }
        assertTrue(runCatching { engine.refreshImageMetadata("legacy", digest) }.isFailure)
        changeConfig("images/legacy") { it.put("digest", digest) }
        assertEquals(0, metadataCalls())
        engine.refreshImageMetadata("legacy", digest)
        assertEquals(listOf("--confirm-archive", digest), builders.last().command().drop(3))
        assertTrue(engine.images.value.none { it.canConfirmArchive })
        assertTrue(JSONObject(configFile("images/legacy").readText()).getBoolean("importedArchive"))
        assertTrue(runCatching { engine.refreshImageMetadata("legacy", digest) }.isFailure)
        engine.refreshImageMetadata("legacy")
        assertEquals(3, builders.last().command().size)
        assertEquals(2, metadataCalls())
        assertSnapshot(original)
    }
    @Test fun metadataRefreshCompletesSameImageAndDigestDefaultsWithoutRewritingContainer() = runBlocking {
        val image = engine.pull("fixture:arm64")
        val id = engine.create(image, "old", mounts = listOf(MountRequest("/user-db", copyInitial = false)))
        val mount = engine.configuredMounts(id).single()
        File(home, "volumes/${mount.sourceId}/value").writeText("existing database")
        File(home, "containers/$id/rootfs/app").writeText("manual rootfs change")
        val saved = snapshot("containers/$id/config.json", "containers/$id/meta.json", "containers/$id/rootfs/app",
            "images/$image/rootfs/app", "volumes/${mount.sourceId}/value")
        val oldImage = configFile("images/$image").readBytes()
        assertTrue(engine.containerDefaults(id).ports.isEmpty()); assertNull(row(id).imageBytes)
        engine.start(id); val process = mains.single()
        engine.refreshImageMetadata(image)
        assertFalse(oldImage.contentEquals(configFile("images/$image").readBytes()))
        assertEquals(listOf("8080/tcp", "53/udp"), engine.imageDefaults(image).ports)
        assertEquals(listOf("/db"), engine.imageDefaults(image).volumeTargets)
        assertEquals(99L, engine.imageDefaults(image).rootfsBytes)
        assertEquals(engine.imageDefaults(image), engine.containerDefaults(id))
        assertEquals(listOf("8080/tcp", "53/udp"), row(id).ports); assertEquals(99L, row(id).imageBytes)
        assertEquals(listOf(mount), engine.configuredMounts(id)); assertEquals(listOf(mount), row(id).mounts)
        assertEquals(Status.RUNNING, row(id).state); assertTrue(process.isAlive); assertEquals(1, engine.activityCount())
        assertEquals(1, metadataCalls()); assertEquals(1, engine.pullTasks.value.size)
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshNullAndAbsentFieldsInheritButRemainUnwrittenInOldContainers() = runBlocking {
        val image = engine.pull("fixture:arm64")
        changeConfig("images/$image") { it.put("exposedPorts", JSONObject.NULL).put("volumes", JSONObject.NULL).put("rootfsBytes", JSONObject.NULL) }
        val absent = engine.create(image, "absent"); val nullable = engine.create(image, "nullable")
        changeConfig("containers/$absent") { it.remove("exposedPorts"); it.remove("volumes"); it.remove("rootfsBytes") }
        changeConfig("containers/$nullable") { it.put("exposedPorts", JSONObject.NULL).put("volumes", JSONObject.NULL).put("rootfsBytes", JSONObject.NULL) }
        val metaFile = File(home, "containers/$nullable/meta.json")
        metaFile.writeText(JSONObject(metaFile.readText()).put("portsOverride", JSONObject.NULL).toString())
        val saved = snapshot("containers/$absent/config.json", "containers/$nullable/config.json", "containers/$absent/meta.json", "containers/$nullable/meta.json")
        engine.refreshImageMetadata(image)
        assertEquals(setOf(absent, nullable), engine.containers.value.map { it.id }.toSet())
        for (id in listOf(absent, nullable)) {
            val defaults = engine.containerDefaults(id)
            assertEquals(listOf("8080/tcp", "53/udp"), defaults.ports)
            assertEquals(listOf("/db"), defaults.volumeTargets); assertEquals(99L, defaults.rootfsBytes)
            assertEquals(defaults.ports, row(id).ports); assertEquals(99L, row(id).imageBytes)
            assertTrue(engine.configuredMounts(id).isEmpty())
        }
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshDoesNotOverrideExplicitEmptyOrCustomUserPorts() = runBlocking {
        val image = engine.pull("fixture:arm64")
        val empty = engine.create(image, "empty ports", ports = emptyList())
        val custom = engine.create(image, "custom ports", ports = listOf("443/tcp"))
        val saved = snapshot("containers/$empty/meta.json", "containers/$custom/meta.json")
        engine.refreshImageMetadata(image)
        assertEquals(listOf("8080/tcp", "53/udp"), engine.containerDefaults(empty).ports)
        assertTrue(row(empty).ports.isEmpty()); assertEquals(listOf("443/tcp"), row(custom).ports)
        assertEquals(0, engine.editable(empty).getJSONArray("portsOverride").length())
        assertEquals("443/tcp", engine.editable(custom).getJSONArray("portsOverride").getString(0))
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshPreservesExplicitEmptyContainerDefaultsAndZeroSize() = runBlocking {
        val image = engine.pull("fixture:arm64"); val id = engine.create(image, "explicit")
        changeConfig("containers/$id") { it.put("exposedPorts", org.json.JSONArray()).put("volumes", org.json.JSONArray()).put("rootfsBytes", 0) }
        val saved = snapshot("containers/$id/config.json", "containers/$id/meta.json")
        engine.refreshImageMetadata(image)
        assertEquals(listOf("8080/tcp", "53/udp"), engine.imageDefaults(image).ports)
        assertTrue(engine.containerDefaults(id).ports.isEmpty()); assertTrue(engine.containerDefaults(id).volumeTargets.isEmpty())
        assertEquals(0L, engine.containerDefaults(id).rootfsBytes); assertTrue(row(id).ports.isEmpty()); assertEquals(0L, row(id).imageBytes)
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshDifferentDigestCannotSupplyOldContainerDefaults() = runBlocking {
        val image = engine.pull("fixture:arm64"); val id = engine.create(image, "other digest")
        changeConfig("containers/$id") { it.put("digest", "sha256:different") }
        val saved = snapshot("containers/$id/config.json", "containers/$id/meta.json")
        engine.refreshImageMetadata(image)
        assertEquals(listOf("8080/tcp", "53/udp"), engine.imageDefaults(image).ports)
        assertTrue(engine.containerDefaults(id).ports.isEmpty()); assertTrue(engine.containerDefaults(id).volumeTargets.isEmpty())
        assertNull(engine.containerDefaults(id).rootfsBytes); assertTrue(row(id).ports.isEmpty()); assertNull(row(id).imageBytes)
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshSameDigestOnAnotherImageIdCannotLeakDefaults() = runBlocking {
        val first = engine.pull("fixture:first"); val second = engine.pull("fixture:second")
        val firstContainer = engine.create(first, "first"); val secondContainer = engine.create(second, "second")
        assertEquals(engine.images.value[0].digest, engine.images.value[1].digest)
        val saved = snapshot("images/$second/config.json", "containers/$secondContainer/config.json", "containers/$secondContainer/meta.json")
        engine.refreshImageMetadata(first)
        assertEquals(listOf("8080/tcp", "53/udp"), engine.containerDefaults(firstContainer).ports)
        assertTrue(engine.imageDefaults(second).ports.isEmpty()); assertTrue(engine.containerDefaults(secondContainer).ports.isEmpty())
        assertTrue(engine.containerDefaults(secondContainer).volumeTargets.isEmpty()); assertNull(row(secondContainer).imageBytes)
        assertSnapshot(saved)
    }
    @Test fun metadataMissingDigestDoesNotProveContainerIdentity() = runBlocking {
        val image = engine.pull("fixture:arm64"); val id = engine.create(image, "no digest")
        engine.refreshImageMetadata(image)
        assertEquals(99L, row(id).imageBytes)
        // Legacy/corrupt configs lacking the digest must not match simply because
        // both optString calls happen to return the same empty string.
        changeConfig("images/$image") { it.remove("digest") }; changeConfig("containers/$id") { it.put("digest", JSONObject.NULL) }
        engine.update(id, null, emptyMap(), "/")
        assertTrue(engine.containerDefaults(id).ports.isEmpty()); assertTrue(engine.containerDefaults(id).volumeTargets.isEmpty())
        assertNull(engine.containerDefaults(id).rootfsBytes); assertNull(row(id).imageBytes)
    }
    @Test fun metadataRefreshFailureLeavesAllConfigMetadataMountsAndProcessesUntouched() = runBlocking {
        val image = engine.pull("fixture:arm64")
        val id = engine.create(image, "failed refresh", mounts = listOf(MountRequest("/user-data", copyInitial = false)))
        engine.editAndRestart(id, listOf("sleep", "120"), mapOf("BASE" to "user"), "/", listOf("443/tcp"),
            engine.configuredMounts(id).map { MountRequest(it.target, it.sourceId, false) }, false)
        val mount = engine.configuredMounts(id).single()
        File(home, "volumes/${mount.sourceId}/value").writeText("preserve data")
        val saved = snapshot("images/$image/config.json", "images/$image/rootfs/app", "containers/$id/config.json",
            "containers/$id/meta.json", "containers/$id/meta.prev.json", "containers/$id/rootfs/app", "volumes/${mount.sourceId}/value")
        engine.start(id); val process = mains.single(); val before = engine.images.value
        failMetadataRefresh = true
        assertTrue(runCatching { engine.refreshImageMetadata(image) }.isFailure)
        assertEquals(before, engine.images.value); assertEquals(listOf("443/tcp"), row(id).ports)
        assertEquals(listOf(mount), row(id).mounts); assertEquals(listOf(mount), engine.configuredMounts(id))
        assertTrue(process.isAlive); assertEquals(Status.RUNNING, row(id).state); assertEquals(1, engine.activityCount())
        assertEquals(1, metadataCalls()); assertEquals(1, mains.size); assertTrue(engine.taskLog.value.contains("metadata source failed"))
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshServiceFailureDoesNotLaunchOrTouchObjects() = runBlocking {
        val id = container(); val image = row(id).imageId
        val saved = snapshot("images/$image/config.json", "containers/$id/config.json", "containers/$id/meta.json")
        failService = true
        assertTrue(runCatching { engine.refreshImageMetadata(image) }.isFailure)
        assertEquals(0, metadataCalls()); assertEquals(0, engine.activityCount()); assertTrue(row(id).mounts.isEmpty())
        assertSnapshot(saved)
    }
    @Test fun metadataRefreshVolumeRecommendationsNeverReplaceLegacyDataMount() = runBlocking {
        val id = container(); val image = row(id).imageId
        val file = File(home, "containers/$id/meta.json")
        file.writeText(JSONObject(file.readText()).apply { remove("mounts"); remove("schemaVersion") }.toString())
        val volume = File(home, "volumes/$id").apply { mkdirs() }; File(volume, "value").writeText("legacy")
        val saved = snapshot("containers/$id/meta.json", "containers/$id/config.json", "volumes/$id/value")
        engine.refreshImageMetadata(image)
        assertEquals(listOf("/db"), engine.containerDefaults(id).volumeTargets)
        assertEquals(listOf(VolumeMount(id, "/data")), row(id).mounts)
        assertEquals(listOf(VolumeMount(id, "/data")), engine.configuredMounts(id))
        assertEquals(setOf(id), File(home, "volumes").listFiles().orEmpty().map { it.name }.toSet())
        engine.start(id)
        assertTrue(builders.last().command().contains("${volume.path}:/data"))
        assertFalse(builders.last().command().any { it.endsWith(":/db") })
        assertEquals(0, builders.count { it.command().getOrNull(1) == "volume-init" }); assertSnapshot(saved)
    }
    @Test fun metadataRefreshWaitsForCloneAndPublishesInheritedDefaultsAfterRegistration() = runBlocking {
        val image = engine.pull("fixture:arm64"); blockedClone = ControlledProcess("cloning\n")
        val creating = async(Dispatchers.IO) { engine.create(image, "old clone") }
        assertTrue(cloneEntered.await(5, TimeUnit.SECONDS))
        val refreshing = async(Dispatchers.IO) { engine.refreshImageMetadata(image) }
        try {
            assertNull(withTimeoutOrNull(100) { refreshing.await() }); assertEquals(0, metadataCalls())
            assertEquals(1L, metadataEntered.count)
        } finally { blockedClone!!.finish(0) }
        val id = withTimeout(5000) { creating.await() }; withTimeout(5000) { refreshing.await() }
        assertFalse(JSONObject(configFile("containers/$id").readText()).has("exposedPorts"))
        assertEquals(listOf("8080/tcp", "53/udp"), row(id).ports); assertEquals(listOf("/db"), engine.containerDefaults(id).volumeTargets)
        assertEquals(99L, row(id).imageBytes); assertTrue(engine.configuredMounts(id).isEmpty())
        assertEquals(1, metadataCalls()); assertTrue(File(home, "images/$image").exists())
    }
    @Test fun cloneWaitsForMetadataRefreshAndClonesOnlyCommittedImageConfig() = runBlocking {
        val image = engine.pull("fixture:arm64"); blockedMetadataRefresh = ControlledProcess("metadata pending\n")
        val refreshing = async(Dispatchers.IO) { engine.refreshImageMetadata(image) }
        assertTrue(metadataEntered.await(5, TimeUnit.SECONDS))
        val old = snapshot("images/$image/config.json")
        val creating = async(Dispatchers.IO) { engine.create(image, "new clone") }
        try {
            assertNull(withTimeoutOrNull(100) { creating.await() }); assertEquals(1L, cloneEntered.count)
            assertEquals(0, builders.count { it.command().getOrNull(1) == "clone" }); assertSnapshot(old)
        } finally { blockedMetadataRefresh!!.finish(0) }
        withTimeout(5000) { refreshing.await() }; val id = withTimeout(5000) { creating.await() }
        val cloned = JSONObject(configFile("containers/$id").readText())
        assertEquals("8080/tcp", cloned.getJSONArray("exposedPorts").getString(0))
        assertEquals("/db", cloned.getJSONArray("volumes").getString(0)); assertEquals(99L, cloned.getLong("rootfsBytes"))
        assertEquals(99L, row(id).imageBytes); assertTrue(row(id).mounts.isEmpty())
    }
    @Test fun imageDeletionWaitsForMetadataRefreshWithoutRemovingItsSourceEarly() = runBlocking {
        val image = engine.pull("fixture:arm64"); blockedMetadataRefresh = ControlledProcess("metadata pending\n")
        val refreshing = async(Dispatchers.IO) { engine.refreshImageMetadata(image) }
        assertTrue(metadataEntered.await(5, TimeUnit.SECONDS))
        val deleting = async(Dispatchers.IO) { engine.removeImage(image) }
        try {
            assertNull(withTimeoutOrNull(100) { deleting.await() })
            assertTrue(configFile("images/$image").exists()); assertTrue(File(home, "images/$image/rootfs/app").exists())
        } finally { blockedMetadataRefresh!!.finish(0) }
        withTimeout(5000) { refreshing.await() }; withTimeout(5000) { deleting.await() }
        assertFalse(File(home, "images/$image").exists()); assertTrue(engine.images.value.isEmpty())
        assertEquals(1, metadataCalls()); assertEquals(0, engine.activityCount())
    }
    @Test fun confirmedEditQueuedBehindStopOnlySavesAndDoesNotRestartStoppedGeneration() = runBlocking {
        val id = container(); engine.start(id)
        val stopEntered = CountDownLatch(1); val releaseStop = CountDownLatch(1)
        mains.single().onDestroy = { stopEntered.countDown(); check(releaseStop.await(5, TimeUnit.SECONDS)) }
        val stopping = async(Dispatchers.IO) { engine.stop(id) }
        assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
        val editing = async(Dispatchers.IO) { engine.editAndRestart(id, listOf("sleep", "42"), mapOf("BASE" to "late"), "/late", null, emptyList(), true) }
        try { assertNull(withTimeoutOrNull(100) { editing.await() }) }
        finally { releaseStop.countDown() }
        withTimeout(5000) { stopping.await(); editing.await() }; engine.awaitExitCleanup()
        assertEquals(1, mains.size); assertFalse(mains.single().isAlive); assertEquals(Status.STOPPED, row(id).state)
        assertEquals("/late", row(id).workdir); assertEquals("late", engine.editable(id).getJSONObject("env").getString("BASE"))
        assertEquals("42", engine.editable(id).getJSONArray("cmd").getString(1)); assertEquals(0, engine.activityCount())
    }
    @Test fun confirmedEditAfterNaturalExitDoesNotStartExitedGeneration() = runBlocking {
        val id = container(); engine.start(id); mains.single().finish(7, "exited before save\n")
        engine.editAndRestart(id, listOf("sleep", "33"), mapOf("BASE" to "after-exit"), "/after-exit", null, emptyList(), true)
        engine.awaitExitCleanup()
        assertEquals(1, mains.size); assertFalse(mains.single().isAlive); assertEquals(Status.STOPPED, row(id).state)
        assertEquals(7, row(id).exitCode); assertEquals("/after-exit", row(id).workdir)
        assertEquals("33", engine.editable(id).getJSONArray("cmd").getString(1)); assertEquals(0, engine.activityCount())
    }

    @Test fun imageDeletionDoesNotFollowGuestSymlink() = runBlocking {
        engine.pull("fixture:arm64"); val image = engine.images.value.single().id
        val outside = temp.newFolder("outside"); val keep = File(outside, "keep").apply { writeText("safe") }
        Files.createSymbolicLink(File(home, "images/$image/rootfs/escape").toPath(), outside.toPath())
        engine.removeImage(image)
        assertEquals("safe", keep.readText()); assertFalse(File(home, "images/$image").exists())
    }
}
