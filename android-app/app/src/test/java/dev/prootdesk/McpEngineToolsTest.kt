package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Uses only a fresh synthetic Engine/private directory. Never Engine.get() or live Android data. */
class McpEngineToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var engine: Engine
    private lateinit var registry: McpEngineTools
    private lateinit var access: McpAccessStore
    private lateinit var dispatcher: McpDispatcher
    private class C(private val home: File, private val cache: File, native: File) : ContextWrapper(null) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    @Before fun setup() {
        val home = temp.newFolder(); val native = temp.newFolder(); File(native, "libtalloc.so").writeText("fixture")
        engine = Engine(C(home, temp.newFolder(), native), { throw AssertionError("MCP fixture must not launch a native process") }) {}
        registry = McpEngineTools(engine, McpTransferStore(File(home, "mcp/transfer-fixture")))
        access = McpAccessStore(); dispatcher = McpDispatcher(access, registry.tools)
    }
    @After fun cleanup() = runBlocking { registry.cancelTransfers(); engine.shutdown() }
    private fun call(name: String, arguments: JSONObject = JSONObject()): JSONObject {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call").put("params", JSONObject().put("name", name).put("arguments", arguments)).toString()
        val request = McpHttpRequest("POST", "/mcp", mapOf("host" to "127.0.0.1:9108", "content-type" to "application/json", "content-length" to body.toByteArray().size.toString()))
        return JSONObject(dispatcher.handle(request, McpHttpGuard(access)) { body.toByteArray() }.body)
    }
    @Test fun everyCapabilityHasToolsAndNoSecurityToolExists() {
        assertEquals(McpFeature.entries.toSet(), registry.tools.map { it.feature }.toSet())
        assertEquals(registry.tools.size, registry.tools.map { it.name }.toSet().size)
        val createTools = registry.tools.filter { it.feature == McpFeature.CONTAINER_CREATE }
        assertEquals(setOf(McpOperation.READ, McpOperation.WRITE), createTools.map { it.operation }.toSet())
        assertEquals(3, createTools.size)
        assertTrue(registry.tools.none { it.name in setOf("settings_write", "mcp_start", "token_rotate", "permissions_write", "agent_url_write") })
    }
    @Test fun imageExportAllocatesANewTransferWhilePreservingReadAccess() {
        val annotations = registry.tools.associate { it.name to it.descriptor().getJSONObject("annotations") }
        assertTrue(annotations.getValue("image_export").getBoolean("readOnlyHint"))
        assertFalse(annotations.getValue("image_export").getBoolean("idempotentHint"))
        assertTrue(annotations.getValue("images_list").getBoolean("idempotentHint"))
        assertFalse(annotations.getValue("image_remove").getBoolean("idempotentHint"))
    }
    @Test fun everyWriteSchemaRequiresLocalGrantAndExplicitAcknowledgement() {
        registry.tools.forEach { tool ->
            assertFalse(tool.schema.getBoolean("additionalProperties"))
            assertEquals(tool.operation == McpOperation.READ, tool.descriptor().getJSONObject("annotations").getBoolean("readOnlyHint"))
            if (tool.operation == McpOperation.WRITE) assertTrue((0 until tool.schema.getJSONArray("required").length()).any { tool.schema.getJSONArray("required").getString(it) == "acknowledged" })
        }
    }
    @Test fun failedVolumeAuditIsNotAnEmptySuccess() {
        access.setPermission(McpFeature.VOLUMES_LIST, McpPermission.READ_ONLY)
        assertFalse(call("volumes_list").getJSONObject("result").getBoolean("isError"))
        engine.volumeAuditFailed.value = true
        assertTrue(call("volumes_list").getJSONObject("result").getBoolean("isError"))
    }
    @Test fun configurationDescriptorsExplainSupportedSettingsAndProcessRestart() {
        val tools = registry.tools.associateBy { it.name }
        val create = tools.getValue("container_create").descriptor().getString("description")
        val config = tools.getValue("container_config_write").descriptor().getString("description")
        for (text in listOf("CMD/Env/Workdir", "ENTRYPOINT", "bind mappings", "persistent volumes", "next start", "unused phone port", "not Docker -p")) assertTrue("Create: $text", create.contains(text))
        for (text in listOf("CMD/Env/Workdir", "Env merges", "blank Workdir inherits", "bind mappings", "next process start", "stopped stays stopped", "restart=true", "No Android App restart needed", "unused phone port", "not Docker -p")) assertTrue("Config: $text", config.contains(text))
        assertTrue(tools.getValue("mounts_list").description.contains("next container process start"))
        assertTrue(tools.getValue("volumes_list").description.contains("not Docker kernel mounts"))
        assertEquals(0, engine.activityCount())
    }
    @Test fun openingPortDescriptorCannotBeMistakenForPortForwarding() {
        val description = registry.tools.single { it.name == "container_default_open_port" }.descriptor().getString("description")
        for (text in listOf("browser shortcut", "Does not start a listener", "forward ports", "network namespace", "or change MCP settings", "application itself", "unused phone port", "shares the phone network")) assertTrue(text, description.contains(text))
        assertEquals(0, engine.activityCount())
    }
    @Test fun processAndTerminalDescriptorsDoNotClaimAndroidRootOrDockerKernelFeatures() {
        for (name in listOf("container_start", "terminal_open", "terminal_exec")) {
            val description = registry.tools.single { it.name == name }.descriptor().getString("description")
            for (text in listOf("PRoot", "simulated", "Android", "Docker privileged", "seccomp", "cgroup")) assertTrue("$name: $text", description.contains(text))
        }
        for (name in listOf("terminal_open", "terminal_exec")) assertTrue(registry.tools.single { it.name == name }.description.contains("not a security sandbox") || registry.tools.single { it.name == name }.description.contains("NOT a shell sandbox"))
        assertEquals(0, engine.activityCount())
    }
    @Test fun allOffAndReadOnlyWritesNeverInvokeEngine() {
        for (tool in registry.tools) assertTrue(call(tool.name).has("error"))
        for (tool in registry.tools.filter { it.operation == McpOperation.WRITE }) {
            access.setPermission(tool.feature, McpPermission.READ_ONLY)
            assertTrue("${tool.name} must remain unavailable to READ_ONLY", call(tool.name).has("error"))
        }
        assertEquals(0, engine.activityCount()); assertEquals("", engine.taskLog.value); assertTrue(engine.images.value.isEmpty()); assertTrue(engine.containers.value.isEmpty()); assertTrue(engine.mirrorSources.value.isEmpty())
    }
    @Test fun falseAcknowledgementDoesNotWriteSettings() {
        access.setPermission(McpFeature.DOWNLOAD_MIRRORS, McpPermission.READ_WRITE)
        val result = call("download_mirrors_write", JSONObject().put("acknowledged", false).put("mirrors", JSONArray(listOf("mirror.example"))))
        assertTrue(result.getJSONObject("result").getBoolean("isError")); assertTrue(engine.mirrorSources.value.isEmpty())
    }
    @Test fun securityPropertiesAreRejectedEvenWithDownloadWritePermission() {
        access.setPermission(McpFeature.DOWNLOAD_MIRRORS, McpPermission.READ_WRITE); val settings = access.settings.value
        for (key in listOf("token", "permissions", "lan", "port", "agentUrl", "origin")) assertTrue(call("download_mirrors_write", JSONObject().put("acknowledged", true).put("mirrors", JSONArray()).put(key, "fixture-not-secret")).has("error"))
        assertEquals(settings, access.settings.value); assertTrue(engine.mirrorSources.value.isEmpty())
    }
    @Test fun creationHistoryCanReadAnUnresolvedTaskBeyondTheRecentWindowById() {
        val store = Engine::class.java.getDeclaredField("createTaskStore").apply { isAccessible = true }.get(engine) as CreateTaskStore
        store.enqueue("older", "reserved", "img")
        store.update("older", CreateTaskStore.INTERRUPTED, CreateTaskStore.CLONE, "待核对")
        repeat(CreateTaskStore.MAX_TASKS) { store.enqueue("task-$it", "container-$it", "img") }
        val tool = "container_create_tasks"
        val query = JSONObject().put("taskId", "older")
        assertTrue(call(tool, query).has("error"))
        access.setPermission(McpFeature.CONTAINER_CREATE, McpPermission.READ_ONLY)
        fun rows(args: JSONObject): JSONArray {
            val result = call(tool, args).getJSONObject("result")
            assertFalse(result.getBoolean("isError"))
            return JSONArray(result.getJSONArray("content").getJSONObject(0).getString("text"))
        }
        val recent = rows(JSONObject())
        assertEquals(CreateTaskStore.MAX_TASKS, recent.length())
        assertFalse((0 until recent.length()).any { recent.getJSONObject(it).getString("id") == "older" })
        val found = rows(query)
        assertEquals(1, found.length())
        assertEquals("reserved", found.getJSONObject(0).getString("containerId"))
        assertEquals(CreateTaskStore.INTERRUPTED, found.getJSONObject(0).getString("state"))
        assertEquals(0, rows(JSONObject().put("taskId", "missing")).length())
        assertTrue(call(tool, JSONObject().put("taskId", "x".repeat(65))).has("error"))
    }

    @Test fun pullListReturnsSanitizedFailedTaskWithItsExistingFields() {
        val store = Engine::class.java.getDeclaredField("pullTaskStore").apply { isAccessible = true }.get(engine) as PullTaskStore
        store.create("failed-reference", "invalid ref ! fixture")
        val cause = "could not parse reference: invalid ref ! fixture --token 'mcp token secret'"
        store.event("failed-reference", JSONObject().put("stage", "error").put("message", cause))
        store.finish("failed-reference", false, "Image operation failed: error: $cause")
        access.setPermission(McpFeature.PULLS_LIST, McpPermission.READ_ONLY)

        val result = call("pull_tasks_list").getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        val rows = JSONArray(result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(1, rows.length())
        val row = rows.getJSONObject(0)
        assertEquals("failed-reference", row.getString("id"))
        assertEquals("FAILED", row.getString("state"))
        assertEquals("error", row.getString("stage"))
        assertEquals(store.get("failed-reference").message, row.getString("message"))
        assertTrue(row.getString("message").contains("镜像引用格式无效"))
        assertFalse(row.toString().contains("mcp token secret"))
        assertEquals(setOf("id", "reference", "state", "stage", "message", "imageDigest", "updatedAt", "createdAt", "layers"), row.keys().asSequence().toSet())
        assertEquals(0, engine.activityCount())
    }

    @Test fun filesListMatchesCorePageBoundsBeforeDispatch() {
        val schema = registry.tools.single { it.name == "files_list" }.descriptor().getJSONObject("inputSchema")
        val properties = schema.getJSONObject("properties")
        val limit = properties.getJSONObject("limit")
        assertEquals(1, limit.getInt("minimum"))
        assertEquals(500, limit.getInt("maximum"))
        assertEquals(100, limit.getInt("default"))
        assertEquals(0, properties.getJSONObject("offset").getInt("default"))
        val args = JSONObject().put("id", "fixture")
        McpArguments.validate(args, schema)
        for (size in listOf(1, 100, 500)) McpArguments.validate(args.put("limit", size), schema)
        access.setPermission(McpFeature.FILES_LIST, McpPermission.READ_ONLY)
        for (size in listOf(0, 501, 1000)) {
            val error = call("files_list", args.put("limit", size)).getJSONObject("error")
            assertEquals(-32602, error.getInt("code"))
            assertTrue(error.getString("message").contains("limit 1..500"))
            val failure = runCatching { runBlocking { engine.listContainerFiles("fixture", limit = size) } }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException && failure.message.orEmpty().contains("1..500"))
        }
        assertEquals(0, engine.activityCount())
    }

    @Test fun androidUrisAndHostPathsAreNotFileOrTransferArguments() {
        for (feature in listOf(McpFeature.FILE_WRITE, McpFeature.IMAGE_IMPORT, McpFeature.IMAGE_EXPORT, McpFeature.MAPPING_IMPORT)) access.setPermission(feature, McpPermission.READ_WRITE)
        for (name in listOf("file_write", "image_import", "image_export", "mapping_source_import")) {
            assertTrue(call(name, JSONObject().put("acknowledged", true).put("uri", "content://fixture/example").put("hostPath", "/fixture-only/not-user-data")).has("error"))
        }
        assertEquals(0, engine.activityCount())
    }
}
