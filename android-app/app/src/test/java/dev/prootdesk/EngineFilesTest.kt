package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.net.TestUri
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Controlled native protocol, but real bytes/dirs/mount sources and actual Engine locks. */
class EngineFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var home: File
    private lateinit var engine: Engine
    private lateinit var id: String
    private val builds = CopyOnWriteArrayList<ProcessBuilder>()
    private val processes = CopyOnWriteArrayList<P>()
    private val main = CopyOnWriteArrayList<P>()
    private var blocked: P? = null
    private var skippedNonUtf8: Int? = null
    private var duplicateListingPath = false
    private var batchError: JSONObject? = null
    private val entered = CountDownLatch(1)
    private var digest = "sha256:" + "a".repeat(64)
    private class C(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    private class P(text: String = "", initial: Int? = null) : Process() {
        private val done = CountDownLatch(1); private var code = 0
        var failKill = false
        private val input = ByteArrayInputStream(text.toByteArray()); private val output = ByteArrayOutputStream()
        init { if (initial != null) finish(initial) }
        fun finish(exit: Int) { code = exit; done.countDown() }
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = output
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive() = done.count > 0
        override fun destroy() { if (!failKill) finish(143) }
        override fun destroyForcibly(): Process { if (!failKill) finish(137); return this }
    }
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun image(dest: File, reference: String) {
        File(dest, "rootfs/etc").mkdirs(); File(dest, "rootfs/etc/config").writeText("image default")
        File(dest, "rootfs/file").writeText("root file"); File(dest, "rootfs/binary").writeBytes(byteArrayOf(-1, -2, 0))
        File(dest, "config.json").writeText(JSONObject().put("image", reference).put("digest", digest).put("platform", "linux/arm64")
            .put("env", JSONArray(listOf("PATH=/bin"))).put("cmd", JSONArray(listOf("sleep", "100000"))).put("entrypoint", JSONArray()).put("workingDir", "/").toString())
    }
    private fun fs(a: List<String>): P {
        val operation = a[1].removePrefix("fs-"); val manifest = JSONObject(File(a[2]).readText())
        assertEquals(File(a[2]).canonicalPath, a[2]); val root = File(manifest.getString("rootfs")); assertEquals(root.canonicalPath, root.path)
        val m = manifest.getJSONArray("mounts"); val mounts = (0 until m.length()).map { m.getJSONObject(it) }
        mounts.forEach { assertEquals(File(it.getString("source")).canonicalPath, it.getString("source")); assertTrue(it.getString("kind") in listOf("file", "directory")) }
        fun host(guest: String): File {
            val mount = mounts.filter { guest == it.getString("target") || guest.startsWith(it.getString("target") + "/") }.maxByOrNull { it.getString("target").length }
            return if (mount == null) File(root, guest.removePrefix("/")) else {
                val source = File(mount.getString("source")); val suffix = guest.removePrefix(mount.getString("target")).trimStart('/')
                if (suffix.isEmpty()) source else File(source, suffix)
            }
        }
        val guest = a[3]; val result = JSONObject().put("stage", "fs").put("type", operation).put("path", guest)
        try {
            when (operation) {
                "batch" -> {
                    val selection = JSONObject(File(guest).readText())
                    assertEquals("copy", selection.getString("action"))
                    assertEquals("/etc", selection.getString("target"))
                    val entries = selection.getJSONArray("entries")
                    assertEquals("/file", entries.getJSONObject(0).getString("path"))
                    assertEquals(hash("/file".toByteArray()), entries.getJSONObject(0).getString("identity"))
                    assertFalse(selection.getBoolean("recursive"))
                    batchError?.let { return P(it.toString() + "\n", 1) }
                    result.put("completed", entries.length())
                }
                "list" -> {
                    val offset = a[4].toInt(); val limit = a[5].toInt(); val directory = host(guest)
                    require(directory.isDirectory); val names = directory.listFiles()!!.map { it.name }.toMutableSet()
                    mounts.forEach { mount -> val target = mount.getString("target"); if (target.substringBeforeLast('/', "").ifEmpty { "/" } == guest) names.add(target.substringAfterLast('/')) }
                    val sorted = names.sorted(); val entries = JSONArray()
                    sorted.drop(offset).take(limit).forEach { name ->
                        val path = if (guest == "/") "/$name" else "$guest/$name"; val file = host(path)
                        entries.put(JSONObject().put("name", name).put("path", path).put("kind", if (file.isDirectory) "directory" else "file").put("size", if (file.isFile) file.length() else 0)
                            .put("identity", hash(path.toByteArray()))
                            .put("mode", "0644").put("modifiedMs", file.lastModified()).put("mounted", mounts.any { path == it.getString("target") || path.startsWith(it.getString("target") + "/") }))
                    }
                    skippedNonUtf8?.let { result.put("skippedNonUtf8", it) }
                    if (duplicateListingPath) entries.put(1, entries.getJSONObject(0))
                    result.put("entries", entries).put("total", sorted.size).put("nextOffset", if (offset + entries.length() < sorted.size) offset + entries.length() else JSONObject.NULL)
                }
                "read" -> {
                    val data = host(guest).readBytes(); val output = File(a[4]); assertFalse(output.exists()); val count = minOf(data.size.toLong(), a[5].toLong()).toInt()
                    Files.newOutputStream(output.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { it.write(data, 0, count) }
                    result.put("size", data.size).put("sha256", hash(data)).put("truncated", count < data.size)
                }
                "write" -> {
                    val target = host(guest); val source = File(a[4]); assertEquals(source.canonicalPath, source.path)
                    require(!target.exists() || a[5].toBoolean()) { "overwrite denied" }
                    require(a[6] == "-" || (target.isFile && hash(target.readBytes()) == a[6])) { "SHA mismatch" }
                    require(target.parentFile!!.isDirectory && !target.isDirectory)
                    target.writeBytes(source.readBytes())
                }
                "mkdir" -> check(host(guest).mkdir())
                "rename" -> { val target = host(a[4]); require(!target.exists()); check(host(guest).renameTo(target)) }
                "delete" -> { val target = host(guest); if (target.isDirectory && a[4].toBoolean()) SafeFiles.deleteTree(target) else check(target.delete()) }
                else -> error("unrecognized fake operation")
            }
        } catch (e: Exception) { return P(JSONObject().put("stage", "fs").put("type", "error").put("message", e.message).toString() + "\n", 1) }
        val text = result.toString() + "\n"
        if (operation == "write" && blocked != null) { entered.countDown(); return blocked!! }
        return P(text, 0)
    }
    private fun launch(pb: ProcessBuilder): Process {
        builds.add(pb); val a = pb.command()
        val p = when {
            a[1] == "pull" -> { image(File(a[3]), a[2]); P(initial = 0) }
            a[1] == "clone" || a[1] == "copy-path" -> { copyFixture(File(a[2]), File(a[3])); P(initial = 0) }
            a[1].startsWith("fs-") -> fs(a)
            else -> P().also { main.add(it) }
        }; processes.add(p); return p
    }
    @Before fun setup() = runBlocking {
        home = temp.newFolder(); val native = temp.newFolder(); File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(C(home, temp.newFolder(), native), ::launch) {}; id = engine.create(engine.pull("fixture:latest"), "file fixture")
    }
    @After fun cleanup() = runBlocking { processes.forEach { it.failKill = false; it.finish(137) }; engine.shutdown() }

    @Test fun batchUsesOnePrivateRequestAndReportsConfirmedItemsOnFailure() = runBlocking {
        val entries = engine.listContainerFiles(id).entries
        val selected = listOf("file", "binary").map { name -> entries.single { it.name == name } }
        engine.batchContainerFiles(id, selected, BatchAction.COPY, "/etc")
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
        batchError = JSONObject().put("stage", "fs").put("type", "error").put("completed", 1)
            .put("message", "/private/example: no space left on device")
        val failure = runCatching { engine.batchContainerFiles(id, selected, BatchAction.COPY, "/etc") }.exceptionOrNull()
        assertTrue(failure is BatchFileFailure)
        assertEquals(1, (failure as BatchFileFailure).completed)
        assertEquals(R.string.files_space, failure.hint)
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
        assertEquals(2, builds.count { it.command()[1] == "fs-batch" })
    }
    @Test fun listPaginationReadFullHashAndInvalidUtf8MatchPublicContractWithoutHostPaths() = runBlocking {
        val first = engine.listContainerFiles(id, limit = 1); assertEquals(1, first.entries.size); assertEquals(1, first.nextOffset)
        val rest = engine.listContainerFiles(id, offset = first.nextOffset!!); assertEquals(first.total - 1, rest.entries.size)
        assertTrue((first.entries + rest.entries).all { it.path.startsWith("/") && !it.path.contains(home.path) })
        val data = engine.readContainerFile(id, "/file", 4); assertEquals("root", data.text); assertTrue(data.truncated)
        assertEquals(9L, data.size); assertEquals(hash("root file".toByteArray()), data.sha256)
        val binary = engine.readContainerFile(id, "/binary"); assertNull(binary.text); assertArrayEquals(byteArrayOf(-1, -2, 0), Base64.getDecoder().decode(binary.dataBase64))
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
    }
    @Test fun listingReportsSkippedNamesSeparatelyFromPageSizeAndDefaultsToZero() = runBlocking {
        val first = engine.listContainerFiles(id, limit = 1)
        assertEquals(0, first.skippedNonUtf8)
        skippedNonUtf8 = 3
        val second = engine.listContainerFiles(id, offset = first.nextOffset!!, limit = 1)
        assertEquals(3, second.skippedNonUtf8)
        assertEquals(first.total, second.total)
        assertEquals(1, second.entries.size)
    }
    @Test fun duplicatePathsInOneListingPageFailBeforeReachingTheUi() = runBlocking {
        duplicateListingPath = true
        val failure = runCatching { engine.listContainerFiles(id) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("文件列表包含重复路径", failure?.message)
        duplicateListingPath = false
        assertTrue(engine.listContainerFiles(id).entries.size > 1)
    }
    @Test fun fileMountAndDirectoryVolumeNamespaceModifySourcesNotHiddenRootfsAndDoNotRestart() = runBlocking {
        engine.createMappingSource("config", MountKind.FILE); File(engine.mappingRootPath, "config").writeText("mapped config")
        val requests = listOf(MountRequest("/etc/config", copyInitial = false, sourceKind = MountSource.WORKSPACE, sourcePath = "config", kind = MountKind.FILE), MountRequest("/data", copyInitial = false))
        engine.editAndRestart(id, null, emptyMap(), "/", null, requests, false); engine.start(id); val process = main.last()
        val mounts = engine.configuredMounts(id); val volume = mounts.last().sourceId
        assertEquals("mapped config", engine.readContainerFile(id, "/etc/config").text)
        engine.writeContainerFile(id, "/etc/config", "edited config".toByteArray(), true, hash("mapped config".toByteArray()))
        engine.writeContainerFile(id, "/data/new", "volume bytes".toByteArray())
        assertEquals("edited config", File(engine.mappingRootPath, "config").readText()); assertEquals("image default", File(home, "containers/$id/rootfs/etc/config").readText())
        assertEquals("volume bytes", File(home, "volumes/$volume/new").readText()); assertTrue(engine.listContainerFiles(id, "/etc").entries.single { it.name == "config" }.mounted)
        assertTrue(process.isAlive); assertSame(process, main.last()); assertEquals(1, main.size)
    }
    @Test fun overwriteShaConflictRenameAndRecursiveDeletionNeverOverwriteUnexpectedData() = runBlocking {
        assertTrue(runCatching { engine.writeContainerFile(id, "/file", "bad".toByteArray()) }.isFailure)
        assertTrue(runCatching { engine.writeContainerFile(id, "/file", "bad".toByteArray(), true, "b".repeat(64)) }.isFailure)
        assertEquals("root file", engine.readContainerFile(id, "/file").text)
        engine.createContainerDirectory(id, "/newdir"); engine.writeContainerFile(id, "/newdir/value", "hello".toByteArray())
        assertTrue(runCatching { engine.deleteContainerPath(id, "/newdir") }.isFailure)
        assertTrue(runCatching { engine.renameContainerPath(id, "/file", "/binary") }.isFailure)
        engine.renameContainerPath(id, "/newdir/value", "/newdir/moved"); assertEquals("hello", engine.readContainerFile(id, "/newdir/moved").text)
        engine.deleteContainerPath(id, "/newdir", true); assertFalse(File(home, "containers/$id/rootfs/newdir").exists())
    }
    @Test fun rootsMountRootsVirtualAndMalformedPathsAreRejectedBeforeNativeLaunch() = runBlocking {
        engine.editAndRestart(id, null, emptyMap(), "/", null, listOf(MountRequest("/data", copyInitial = false)), false)
        val count = builds.size
        for (path in listOf("/", "/data", "/proc/self", "/dev/null", "/sys", "/../outside", "relative", "/bad\u0000name")) {
            assertTrue(runCatching { engine.deleteContainerPath(id, path, true) }.isFailure)
            assertTrue(runCatching { engine.renameContainerPath(id, path, "/target") }.isFailure)
        }
        assertEquals(count, builds.size); assertTrue(File(home, "containers/$id/rootfs").isDirectory)
    }
    @Test(timeout = 15000) fun slowDocumentProviderReleasesLocksAndRemountCancelsWrite() = runBlocking {
        val other = engine.create(engine.images.value.single().id, "other")
        val opened = CountDownLatch(1); val release = CountDownLatch(1)
        engine.uriInput = {
            opened.countDown(); check(release.await(10, TimeUnit.SECONDS))
            ByteArrayInputStream("late data".toByteArray())
        }
        val pending = async(Dispatchers.IO) { runCatching { engine.importContainerFile(id, "/db/value", TestUri()) } }
        try {
            assertTrue(opened.await(4, TimeUnit.SECONDS))
            withTimeout(4000) {
                engine.start(other)
                engine.editAndRestart(id, null, emptyMap(), "/", null, listOf(MountRequest("/db", copyInitial = false)), false)
            }
        } finally { release.countDown() }
        assertTrue(pending.await().isFailure)
        assertTrue(engine.listContainerFiles(id, "/db").entries.isEmpty())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
    }
    @Test(timeout = 15000) fun slowExportUsesSnapshotAndAllowsOtherContainerStart() = runBlocking {
        val other = engine.create(engine.images.value.single().id, "other")
        val opened = CountDownLatch(1); val release = CountDownLatch(1)
        val sink = ByteArrayOutputStream()
        engine.uriOutput = { opened.countDown(); check(release.await(10, TimeUnit.SECONDS)); sink }
        val exporting = async(Dispatchers.IO) { engine.exportContainerFile(id, "/file", TestUri()) }
        try {
            assertTrue(opened.await(4, TimeUnit.SECONDS))
            withTimeout(4000) { engine.start(other); engine.writeContainerFile(id, "/file", "changed".toByteArray(), true) }
        } finally { release.countDown() }
        exporting.await()
        assertEquals("root file", sink.toString())
    }
    @Test fun uriImportAndExportUseCompletePrivateTempsAndNeverOpenUriOnReadFailure() = runBlocking {
        val uri = TestUri(); engine.uriInput = { ByteArrayInputStream("URI bytes".toByteArray()) }
        engine.importContainerFile(id, "/from-uri", uri); assertEquals("URI bytes", engine.readContainerFile(id, "/from-uri").text)
        val output = ByteArrayOutputStream(); var opened = false; engine.uriOutput = { opened = true; output }
        assertTrue(runCatching { engine.exportContainerFile(id, "/missing", uri) }.isFailure); assertFalse(opened)
        engine.exportContainerFile(id, "/from-uri", uri); assertTrue(opened); assertEquals("URI bytes", output.toString())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty()); assertEquals(0, engine.activityCount())
    }
    @Test(timeout = 10000) fun snapshotUpgradeAndContainerDeleteWaitForActualFileWriterCompletion() = runBlocking {
        engine.start(id); digest = "sha256:" + "b".repeat(64); val image = engine.pull("fixture:new")
        blocked = P("{\"stage\":\"fs\",\"type\":\"write\"}\n")
        val writing = async(Dispatchers.IO) { engine.writeContainerFile(id, "/file", "edited".toByteArray(), true) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val upgrading = async(Dispatchers.IO) { engine.upgradeContainer(id, true, imageId = image) }
        try { assertNull(withTimeoutOrNull(100) { upgrading.await() }) } finally { blocked!!.finish(0) }
        withTimeout(5000) { writing.await(); upgrading.await() }
        assertEquals("edited", File(home, "containers/$id/rootfs/file").readText())
    }
    @Test(timeout = 10000) fun failedFileCoreCleanupRetainsManifestPayloadAndBlocksFurtherMutationOrDeletion() = runBlocking {
        blocked = P().apply { failKill = true }
        val writing = async(Dispatchers.IO) { runCatching { engine.writeContainerFile(id, "/file", "changed".toByteArray(), true) } }
        assertTrue(entered.await(5, TimeUnit.SECONDS)); writing.cancel(); withTimeout(4000) { writing.join() }
        assertTrue(blocked!!.isAlive); assertTrue(File(home, "transfers").listFiles().orEmpty().isNotEmpty())
        assertTrue(runCatching { engine.writeContainerFile(id, "/other", byteArrayOf(1)) }.isFailure)
        assertTrue(runCatching { engine.removeContainer(id) }.isFailure); assertTrue(File(home, "containers/$id").isDirectory)
    }
    @Test(timeout = 15000) fun oversizedUriImportIsClosedAndRejectedBeforeAnyNativeWriteOrGuestMutation() = runBlocking {
        val cap = 64L * 1048576
        val input = object : InputStream() {
            var remaining = cap + 1
            var delivered = 0L
            var closed = false
            override fun read(): Int {
                if (remaining == 0L) return -1
                remaining--; delivered++; return 97
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining == 0L) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                java.util.Arrays.fill(bytes, offset, offset + count, 97.toByte())
                remaining -= count; delivered += count
                return count
            }
            override fun close() { closed = true }
        }
        engine.start(id)
        val running = main.single()
        val target = File(home, "containers/$id/rootfs/file")
        val original = target.readBytes()
        val nativeWrites = builds.count { it.command().getOrNull(1) == "fs-write" }
        val activity = engine.activityCount()
        engine.uriInput = { input }
        val result = runCatching { engine.importContainerFile(id, "/file", TestUri(), overwrite = true) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("大小上限"))
        assertTrue(input.closed); assertEquals(cap + 1, input.delivered)
        assertEquals(nativeWrites, builds.count { it.command().getOrNull(1) == "fs-write" })
        assertArrayEquals(original, target.readBytes())
        assertTrue(running.isAlive); assertSame(running, main.single())
        assertEquals(activity, engine.activityCount())
        assertTrue(File(home, "transfers").listFiles().orEmpty().isEmpty())
    }

    @Test(timeout = 10000) fun shutdownCancelsBlockedFileUriTransferBeforeNativeMutationAndReleasesLocks() = runBlocking {
        val enteredRead = CountDownLatch(1); val done = CountDownLatch(1)
        val input = object : InputStream() {
            @Volatile var closed = false
            override fun read(): Int { enteredRead.countDown(); while (!closed) { try { done.await() } catch (_: InterruptedException) {} }; return -1 }
            override fun read(b: ByteArray, off: Int, len: Int) = read()
            override fun close() { closed = true; done.countDown() }
        }
        engine.uriInput = { input }; val importing = async(Dispatchers.IO) { runCatching { engine.importContainerFile(id, "/pending", TestUri()) } }
        assertTrue(enteredRead.await(5, TimeUnit.SECONDS)); withTimeout(5000) { engine.shutdown(); importing.await() }
        assertTrue(input.closed); assertFalse(File(home, "containers/$id/rootfs/pending").exists()); assertEquals(0, engine.activityCount())
    }
}
