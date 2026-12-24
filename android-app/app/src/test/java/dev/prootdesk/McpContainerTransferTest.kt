package dev.prootdesk

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Set PROOTDESK_TEST_CORE to the host-native executable for a real archive round trip. */
class McpContainerTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val home get() = File(temp.root, "user/0/dev.prootdesk.beta/files")
    private lateinit var engine: Engine
    private lateinit var registry: McpEngineTools
    private lateinit var dispatcher: McpDispatcher
    private val access = McpAccessStore()
    private val b64 = Base64.getEncoder()
    private val goCore = System.getenv("PROOTDESK_TEST_CORE")
    private val data = ByteArray(340000).also { java.util.Random(7).nextBytes(it) }
    private val mounts = listOf(VolumeMount("volume", "/data"),
        VolumeMount("", "/notes", MountSource.WORKSPACE, "notes", MountKind.FILE))
    private fun files(directory: File) {
        File(directory, "rootfs/etc").mkdirs()
        File(directory, "rootfs/etc/value").writeText("root")
        File(directory, "config.json").writeText("""{"image":"fixture:latest","platform":"linux/arm64","cmd":["sleep","30"]}""")
        File(directory, "meta.json").writeText(JSONObject().put("schemaVersion", 3).put("imageId", "sample")
            .put("name", "original").put("mounts", JSONArray(mounts.map { it.json() })).toString())
    }
    @Volatile private var holdBackup = false
    @Volatile private var backupStarted = false
    private class HeldProcess : Process() {
        private val done = java.util.concurrent.CountDownLatch(1)
        override fun isAlive() = done.count > 0
        override fun destroy() = done.countDown()
        override fun waitFor(): Int { done.await(); return 143 }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return 143 }
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
    }

    private fun launch(builder: ProcessBuilder): Process {
        val args = builder.command()
        if (args.first().endsWith("/libproot.so")) return HeldProcess()
        if (args[1] == "container-backup" && holdBackup) {
            backupStarted = true
            return HeldProcess()
        }
        check(args[1] in setOf("container-backup", "container-restore", "image-export", "image-import", "fs-write", "copy-path"))
        if (goCore != null) {
            args[0] = goCore
            return builder.start()
        }
        if (args[1] == "copy-path") {
            File(args[2]).copyTo(File(args[3]))
            return completed("""{"stage":"complete","message":"OK"}""")
        }
        if (args[1] == "fs-write") return completed("""{"stage":"fs","type":"error","message":"expected SHA256 mismatch"}""", 1)
        if (args[1] == "image-export") {
            File(args[3]).writeText(args[4])
            return completed("""{"stage":"complete","message":"OK"}""")
        }
        if (args[1] == "image-import") {
            val issue = if (File(args[2]).readText() == "docker")
                "Docker-save is ambiguous or requested reference is absent; select an existing RepoTag"
            else "OCI index is ambiguous or requested reference is absent"
            return completed("""{"stage":"error","message":"prepare new destination: $issue"}""", 1)
        }
        val target = File(args[3])
        val stage = if (args[1] == "container-backup") {
            target.writeBytes(data)
            "pack"
        } else {
            check(File(args[2]).readBytes().contentEquals(data))
            files(target)
            File(target, "mounts/0").mkdirs()
            File(target, "mounts/0/test").writeBytes(data)
            File(target, "mounts/1").writeText("mapped")
            "unpack"
        }
        val output = """{"type":"progress","stage":"$stage","bytes":${data.size}}"""
        return completed(output)
    }
    private fun completed(output: String, code: Int = 0) = object : Process() {
        override fun isAlive() = false
        override fun waitFor() = code
        override fun exitValue() = code
        override fun destroy() {}
        override fun getInputStream() = ByteArrayInputStream(output.toByteArray())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
    }
    @Before fun setup() {
        // Exercise the same OS-managed user directory alias as an Android owner profile.
        val user = temp.newFolder("user")
        Files.createSymbolicLink(File(user, "0").toPath(), temp.newFolder("data").toPath())
        check(home.mkdirs())
        val native = temp.newFolder()
        File(native, "libtalloc.so").writeText("fixture")
        val context = object : ContextWrapper(null) {
            private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
            override fun getFilesDir() = home
            override fun getCacheDir() = home
            override fun getApplicationInfo() = info
        }
        files(File(home, "containers/original"))
        File(home, "volumes/volume").mkdirs()
        File(home, "volumes/volume/test").writeBytes(data)
        File(home, "mapping-root").mkdir()
        File(home, "mapping-root/notes").writeText("mapped")
        engine = Engine(context, ::launch) {}
        registry = McpEngineTools(engine, McpTransferStore(File(home, "mcp/transfers")))
        dispatcher = McpDispatcher(access, registry.tools)
        registry.tools.forEach { access.setPermission(it.feature, McpPermission.READ_WRITE) }
    }
    @After fun cleanup() = runBlocking { registry.cancelTransfers(); engine.shutdown() }

    private fun request(name: String, args: JSONObject): JSONObject {
        val bytes = mcpJson("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mcpJson("name" to name, "arguments" to args)).toString().toByteArray()
        val req = McpHttpRequest("POST", "/mcp", mapOf("host" to "127.0.0.1:9108",
            "content-type" to "application/json", "content-length" to bytes.size.toString()))
        return JSONObject(dispatcher.handle(req, McpHttpGuard(access)) { bytes }.body)
    }
    private fun call(name: String, args: JSONObject, fails: Boolean = false): String {
        val response = request(name, args)
        assertFalse(response.toString(), response.has("error"))
        val result = response.getJSONObject("result")
        assertEquals(name, fails, result.getBoolean("isError"))
        return result.getJSONArray("content").getJSONObject(0).getString("text")
    }
    private fun status(handle: String) = JSONObject(call("transfer_status", mcpJson("transferId" to handle)))
    private suspend fun finish(handle: String, expected: String): JSONObject {
        return withTimeout(10000) {
            var result = status(handle)
            while (result.getString("state") in setOf("IMPORTING", "EXPORTING")) {
                delay(10)
                result = status(handle)
            }
            assertEquals(result.toString(), expected, result.getString("state"))
            result
        }
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun localCloneKeepsRootVolumeAndMappingIndependentThroughAndroidDirectoryAlias() = runBlocking {
        val id = engine.cloneContainer("original", "private-copy")
        val copy = engine.containers.value.single { it.id == id }
        assertEquals(Status.STOPPED, copy.state)
        val restored = engine.configuredMounts(id)
        val root = File(home, "containers/$id/rootfs/etc/value")
        val volume = File(home, "volumes/${restored[0].sourceId}/test")
        val mapping = File(home, "mapping-root/${restored[1].sourcePath}")
        assertEquals("root", root.readText())
        assertArrayEquals(data, volume.readBytes())
        assertEquals("mapped", mapping.readText())
        listOf(root, volume, mapping).forEach { it.writeText("clone-only") }
        assertEquals("root", File(home, "containers/original/rootfs/etc/value").readText())
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
        assertEquals("mapped", File(home, "mapping-root/notes").readText())
        assertTrue(File(home, "transfers").list().orEmpty().isEmpty())
    }

    @Test fun transfersMountedDataAndReturnsAnIndependentStoppedContainer() = runBlocking {
        val handle = JSONObject(call("container_backup", mcpJson("id" to "original"))).getString("transferId")
        val ready = finish(handle, "READY")
        assertEquals("write", ready.getString("stage"))
        assertEquals(ready.getLong("size"), ready.getLong("stageBytes"))
        assertEquals(ready.getLong("size"), ready.getLong("stageTotalBytes"))
        val bytes = ByteArrayOutputStream()
        while (true) {
            val chunk = JSONObject(call("transfer_read", mcpJson("transferId" to handle, "offset" to bytes.size())))
            bytes.write(Base64.getDecoder().decode(chunk.getString("dataBase64")))
            if (chunk.getBoolean("eof")) break
        }
        val raw = bytes.toByteArray()
        assertTrue(raw.size > MCP_TRANSFER_CHUNK)
        assertEquals(sha(raw), ready.getString("sha256"))
        val upload = JSONObject(call("transfer_upload_begin", mcpJson("size" to raw.size, "sha256" to sha(raw),
            "acknowledged" to true))).getString("transferId")
        for (start in raw.indices step MCP_TRANSFER_CHUNK) {
            val chunk = raw.copyOfRange(start, minOf(raw.size, start + MCP_TRANSFER_CHUNK))
            call("transfer_upload_append", mcpJson("transferId" to upload, "offset" to start,
                "dataBase64" to b64.encodeToString(chunk), "acknowledged" to true))
        }
        val args = mcpJson("transferId" to upload, "name" to "restored", "acknowledged" to false)
        call("container_restore", args, fails = true)
        assertEquals("UPLOADING", status(upload).getString("state"))
        args.put("acknowledged", true).put("name", " original ")
        assertEquals(RESTORE_NAME_HINT, call("container_restore", args, fails = true))
        assertEquals("UPLOADING", status(upload).getString("state"))
        call("container_restore", args.put("name", "restored"))
        val done = finish(upload, "DONE")
        assertEquals("publish", done.getString("stage"))
        assertTrue(done.isNull("imageId"))
        val id = done.getString("containerId")
        assertNotEquals("original", id)
        val record = engine.containers.value.single { it.id == id }
        assertEquals(Status.STOPPED, record.state)
        assertEquals("restored", record.name)
        val restored = engine.configuredMounts(id)
        assertNotEquals("volume", restored[0].sourceId)
        assertNotEquals("notes", restored[1].sourcePath)
        assertEquals("root", File(home, "containers/$id/rootfs/etc/value").readText())
        assertArrayEquals(data, File(home, "volumes/${restored[0].sourceId}/test").readBytes())
        assertEquals("mapped", File(home, "mapping-root/${restored[1].sourcePath}").readText())
        for (transfer in listOf(handle, upload)) call("transfer_remove", mcpJson("transferId" to transfer, "acknowledged" to true))
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
        assertTrue(File(home, "containers/original/rootfs/etc/value").exists())
        assertTrue(engine.logEntries.value.none { it.message.contains("\"type\":\"progress\"") })
    }

    @Test fun disabledBackupAndReadOnlyRestoreRejectCallsBeforeStaging() {
        access.setPermission(McpFeature.CONTAINER_BACKUP, McpPermission.OFF)
        access.setPermission(McpFeature.CONTAINER_RESTORE, McpPermission.READ_ONLY)
        val backup = request("container_backup", mcpJson("id" to "original"))
        val restore = request("container_restore", mcpJson("transferId" to "unused",
            "name" to "restored", "acknowledged" to true))
        for (response in listOf(backup, restore)) {
            assertEquals(-32602, response.getJSONObject("error").getInt("code"))
        }
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
        assertEquals(0, registry.activeTransfers)
    }

    @Test fun correctDigestDoesNotMakeATruncatedArchiveRestorable() = runBlocking {
        val bad = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 3)
        val upload = JSONObject(call("transfer_upload_begin", mcpJson("size" to bad.size,
            "sha256" to sha(bad), "acknowledged" to true))).getString("transferId")
        call("transfer_upload_append", mcpJson("transferId" to upload, "offset" to 0,
            "dataBase64" to b64.encodeToString(bad), "acknowledged" to true))
        call("container_restore", mcpJson("transferId" to upload, "name" to "restored",
            "acknowledged" to true))
        val failed = finish(upload, "FAILED")
        assertEquals("unpack", failed.getString("stage"))
        assertTrue(failed.isNull("containerId"))
        assertEquals("original", engine.containers.value.single().id)
        assertEquals(listOf("volume"), File(home, "volumes").list()!!.toList())
        assertEquals(listOf("notes"), File(home, "mapping-root").list()!!.toList())
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
        assertTrue(File(home, "transfers").list().orEmpty().none { it.startsWith("restore-") })
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
    }

    @Test fun digestMismatchClearsUploadAndLeavesOriginalUntouched() {
        val upload = JSONObject(call("transfer_upload_begin", mcpJson("size" to 1,
            "sha256" to "0".repeat(64), "acknowledged" to true))).getString("transferId")
        call("transfer_upload_append", mcpJson("transferId" to upload, "offset" to 0,
            "dataBase64" to "AQ==", "acknowledged" to true))
        val hint = call("container_restore", mcpJson("transferId" to upload, "name" to "restored",
            "acknowledged" to true), fails = true)
        assertTrue(hint, hint.contains("SHA-256 mismatch") && hint.contains("transfer_upload_begin"))
        assertEquals(hint, status(upload).getString("error"))
        assertEquals("FAILED", status(upload).getString("state"))
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
        assertEquals("original", engine.containers.value.single().id)
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
        assertEquals(0, registry.activeTransfers)
    }

    @Test fun missingMappingErrorsAreActionableAndDoNotExposeTheSource() = runBlocking {
        File(home, "mapping-root/notes").delete()
        val args = mcpJson("id" to "original")
        val edit = mcpJson("id" to "original", "cmd" to null, "ports" to null, "env" to JSONObject(), "workdir" to "/",
            "mounts" to listOf(mcpJson("target" to "/notes", "sourceKind" to "WORKSPACE", "kind" to "FILE", "sourcePath" to "notes")),
            "restart" to false, "acknowledged" to true)
        val handle = JSONObject(call("container_backup", args)).getString("transferId")
        val failures = listOf(call("files_list", args, true), call("container_config_write", edit, true),
            call("container_start", mcpJson("id" to "original", "acknowledged" to true), true),
            finish(handle, "FAILED").getString("error"))
        failures.forEach {
            assertTrue(it, it.contains("Edit configuration"))
            assertFalse(it.contains("notes"))
        }
        assertFalse(File(home, "mapping-root/notes").exists())
    }

    private fun upload(bytes: ByteArray): String {
        val id = JSONObject(call("transfer_upload_begin", mcpJson("size" to bytes.size, "sha256" to sha(bytes),
            "acknowledged" to true))).getString("transferId")
        call("transfer_upload_append", mcpJson("transferId" to id, "offset" to 0,
            "dataBase64" to b64.encodeToString(bytes), "acknowledged" to true))
        return id
    }

    @Test fun staleFileDigestSuggestsReviewWithoutExposingPathsOrReplacingBytes() {
        val args = mcpJson("id" to "original", "path" to "/etc/value", "dataBase64" to "AQ==",
            "overwrite" to true, "expectedSha256" to "0".repeat(64), "acknowledged" to true)
        val hint = call("file_write", args, true)
        assertTrue(hint, hint.contains("file_read") && hint.contains("expectedSha256"))
        assertFalse(hint.contains("/etc/value") || hint.contains("0".repeat(64)))
        assertEquals("root", File(home, "containers/original/rootfs/etc/value").readText())
        assertTrue(engine.logEntries.value.any { it.message == "fs: error" && it.level == "ERROR" })
        assertFalse(engine.logEntries.value.toString().contains("0".repeat(64)))
        assertTrue(call("file_write", args.put("overwrite", false), true).contains("overwrite=true"))
        assertTrue(call("file_write", args.put("overwrite", true).put("expectedSha256", "bad"), true).contains("64-digit"))
        val protected = call("file_delete", mcpJson("id" to "original", "path" to "/data", "acknowledged" to true), true)
        assertTrue(protected, protected.contains("mount points"))
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
    }

    @Test fun rejectedChangesExplainDependenciesAndLeaveResourcesIntact() = runBlocking {
        fun remove(tool: String, id: String) = call(tool, mcpJson("id" to id, "acknowledged" to true), true)
        val volume = remove("volume_remove", "volume")
        assertTrue(volume, volume.contains("previous") && volume.contains("volumes_list"))
        assertTrue(remove("image_remove", "sample").contains("containers_list"))
        assertTrue(remove("terminal_open", "original").contains("running container"))
        val duplicate = call("mapping_source_create", mcpJson("path" to "notes", "kind" to "FILE", "acknowledged" to true), true)
        assertTrue(duplicate, duplicate.contains("mapping_sources_list") && !duplicate.contains("notes"))
        val handle = upload("new value".toByteArray())
        call("mapping_source_import", mcpJson("path" to "notes", "transferId" to handle, "acknowledged" to true))
        assertEquals(duplicate, finish(handle, "FAILED").getString("error"))
        assertEquals("mapped", File(home, "mapping-root/notes").readText())
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
        withTimeout(5000) { while (registry.activeTransfers != 0) delay(10) }
        assertTrue(engine.logEntries.value.any { it.message == "MCP archive transfer failed" && it.level == "ERROR" })
    }

    @Test fun runningEditNeedsExplicitRestartAndDoesNotChangeTheSavedConfiguration() {
        val args = mcpJson("id" to "original", "acknowledged" to true)
        call("container_start", args)
        assertTrue(call("container_start", args, true).contains("already running"))
        val before = File(home, "containers/original/meta.json").readText()
        val edit = mcpJson("id" to "original", "cmd" to null, "ports" to null,
            "env" to mcpJson("KEY" to "private-setting"), "workdir" to "/", "mounts" to JSONArray(),
            "restart" to false, "acknowledged" to true)
        val hint = call("container_config_write", edit, true)
        assertTrue(hint, hint.contains("restart=true") && !hint.contains("private-setting"))
        assertEquals(before, File(home, "containers/original/meta.json").readText())
        assertEquals(Status.RUNNING, engine.containers.value.single().state)
        call("container_stop", args)
        val meta = File(home, "containers/original/meta.json")
        meta.writeText(JSONObject(meta.readText()).put("supersededById", "private-candidate").toString())
        val replaced = call("container_start", args, true)
        assertTrue(replaced, replaced.contains("upgrade_rollback") && !replaced.contains("private-candidate"))
    }

    @Test fun incompleteAndReplayedChunksCanResumeAtTheReportedOffset() = runBlocking {
        val bytes = byteArrayOf(1, 2)
        val handle = JSONObject(call("transfer_upload_begin", mcpJson("size" to 2, "sha256" to sha(bytes),
            "acknowledged" to true))).getString("transferId")
        val args = mcpJson("transferId" to handle, "acknowledged" to true)
        val wrongDirection = call("transfer_read", mcpJson("transferId" to handle, "offset" to 0), true)
        assertTrue(wrongDirection, wrongDirection.contains("READY") && wrongDirection.contains("nextOffset"))
        assertTrue(call("container_restore", JSONObject(args.toString()).put("name", "new"), true).contains("incomplete"))
        val chunk = JSONObject(args.toString()).put("offset", 0).put("dataBase64", "AQ==")
        call("transfer_upload_append", chunk)
        assertTrue(call("transfer_upload_append", chunk, true).contains("transfer_status"))
        assertTrue(call("image_import", args, true).contains("expectedSize"))
        assertEquals("UPLOADING", status(handle).getString("state"))
        assertEquals(1L, status(handle).getLong("size"))
        call("transfer_upload_append", chunk.put("offset", 1).put("dataBase64", "Ag=="))
        call("mapping_source_import", args.put("path", "resumed"))
        finish(handle, "DONE")
        assertArrayEquals(bytes, File(home, "mapping-root/resumed").readBytes())
    }

    @Test fun unknownImageReferencesGiveFormatSpecificAdviceWithoutPublishing() = runBlocking {
        files(File(home, "images/sample"))
        for ((format, selection) in listOf("docker" to "RepoTag", "oci" to "OCI tag")) {
            val archive = ByteArrayOutputStream()
            engine.exportImageStream("sample", archive, format)
            val handle = upload(archive.toByteArray())
            call("image_import", mcpJson("transferId" to handle, "reference" to "private:absent", "acknowledged" to true))
            val result = finish(handle, "FAILED")
            val hint = result.getString("error")
            assertTrue(hint, hint.contains(selection) && hint.contains("omit reference") && hint.contains("new upload"))
            assertTrue(result.isNull("imageId"))
            assertFalse(result.toString().contains("private:absent") || engine.logEntries.value.toString().contains("private:absent"))
            assertEquals("sample", engine.images.value.single().id)
            assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
        }
    }

    @Test fun removingAnActiveBackupReportsCancellationWithoutFailure() = runBlocking {
        holdBackup = true
        val id = JSONObject(call("container_backup", mcpJson("id" to "original"))).getString("transferId")
        withTimeout(5000) { while (!backupStarted) delay(10) }
        call("transfer_remove", mcpJson("transferId" to id, "acknowledged" to true))
        withTimeout(5000) { while (registry.activeTransfers != 0) delay(10) }
        val removed = call("transfer_status", mcpJson("transferId" to id), true)
        assertTrue(removed, removed.contains("expired") && !removed.contains(id))
        val events = engine.logEntries.value.filter { it.message.startsWith("MCP archive transfer") }
        assertEquals("MCP archive transfer cancelled", events.single().message)
        assertEquals("INFO", events.single().level)
        assertTrue(engine.logEntries.value.none { it.level == "ERROR" })
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
        assertArrayEquals(data, File(home, "volumes/volume/test").readBytes())
    }

    @Test fun restoreRejectsDownloadAndEmptyUploadsAtomicallyUnderSeal() = runBlocking {
        holdBackup = true
        val download = JSONObject(call("container_backup", mcpJson("id" to "original"))).getString("transferId")
        withTimeout(5000) { while (!backupStarted) delay(10) }
        val wrongDirection = call("container_restore", mcpJson("transferId" to download, "name" to "restored",
            "acknowledged" to true), fails = true)
        assertTrue(wrongDirection, wrongDirection.contains("transfer_status"))
        assertEquals("EXPORTING", status(download).getString("state"))
        call("transfer_remove", mcpJson("transferId" to download, "acknowledged" to true))
        withTimeout(5000) { while (registry.activeTransfers != 0) delay(10) }

        val empty = JSONObject(call("transfer_upload_begin", mcpJson("size" to 0,
            "sha256" to sha(byteArrayOf()), "acknowledged" to true))).getString("transferId")
        call("container_restore", mcpJson("transferId" to empty, "name" to "restored",
            "acknowledged" to true), fails = true)
        assertEquals("UPLOADING", status(empty).getString("state"))
        call("transfer_remove", mcpJson("transferId" to empty, "acknowledged" to true))
        assertTrue(File(home, "mcp/transfers").list()!!.isEmpty())
    }
}
