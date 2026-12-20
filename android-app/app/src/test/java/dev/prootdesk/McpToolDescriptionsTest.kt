package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpToolDescriptionsTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var engine: Engine
    private lateinit var registry: McpEngineTools

    @Before fun setup() {
        val home = temp.newFolder()
        val cache = temp.newFolder()
        val native = temp.newFolder()
        File(native, "libtalloc.so").writeText("fixture")
        val context = object : ContextWrapper(null) {
            private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
            override fun getFilesDir() = home
            override fun getCacheDir() = cache
            override fun getApplicationInfo() = info
            override fun getApplicationContext(): Context = this
        }
        engine = Engine(context, { throw AssertionError("Description tests must not start a native process") }) {}
        registry = McpEngineTools(engine, McpTransferStore(File(home, "mcp/transfer-fixture")))
    }

    @After fun cleanup() = runBlocking { registry.cancelTransfers(); engine.shutdown() }

    private fun strings(locale: String): Map<String, String> {
        val file = File("src/main/res/$locale/mcp_tools.xml")
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
        val result = mutableMapOf<String, String>()
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            val key = node.attributes.getNamedItem("name").nodeValue
            assertNull("Duplicate key: $key", result.put(key, node.textContent.trim()))
        }
        return result
    }

    @Test fun registeredToolsHaveDistinctResourcesInBothLanguages() {
        val expected = registry.tools.map { "mcp_tool_desc_${it.name}" }.toSet()
        assertEquals(58, expected.size)
        val en = strings("values")
        val zh = strings("values-zh-rCN")
        val fallback = "mcp_tool_desc_unknown"
        assertEquals(expected + fallback, en.keys)
        assertEquals(en.keys, zh.keys)
        assertTrue(en.getValue("mcp_tool_desc_container_backup").contains("sensitive data"))
        assertTrue(zh.getValue("mcp_tool_desc_container_backup").contains("敏感信息"))
        val han = Regex("\\p{IsHan}")
        for (key in en.keys) {
            assertTrue(key, en.getValue(key).isNotBlank())
            assertFalse(key, han.containsMatchIn(en.getValue(key)))
            assertTrue(key, han.containsMatchIn(zh.getValue(key)))
        }
        val seen = mutableSetOf<Int>()
        for (tool in registry.tools) {
            val key = "mcp_tool_desc_${tool.name}"
            val resource = mcpToolDescriptionRes(tool.name)
            assertEquals(key, R.string::class.java.getField(key).getInt(null), resource)
            assertTrue("Resource reused: $key", seen.add(resource))
            assertNotEquals(R.string.mcp_tool_desc_unknown, resource)
            if (tool.operation == McpOperation.WRITE) {
                assertTrue(key, en.getValue(key).contains("explicit confirmation"))
                assertTrue(key, zh.getValue(key).contains("读写权限和明确确认"))
            }
        }
        assertEquals(R.string.mcp_tool_desc_unknown, mcpToolDescriptionRes("not_a_registered_tool"))
    }

    @Test fun presetsRespectSharedFeaturesAndNeverGrantWritesInReadMode() {
        val rows = permissionRows(registry.tools)
        assertEquals(56, rows.size)
        assertEquals(McpFeature.entries.toSet(), rows.map { it.feature }.toSet())
        val group = rows.single { it.feature == McpFeature.CONTAINER_CREATE }
        assertEquals(3, group.tools.size)
        val store = McpAccessStore()
        val all = McpPermissionPlan(store.currentSettings(), "all", rows, McpPermission.READ_WRITE)
        assertEquals(0, all.before)
        assertEquals(58, all.after)
        assertEquals(35, all.writes)
        assertTrue(store.applyPermissions(all.expected, all.changes))
        val read = McpPermissionPlan(store.currentSettings(), "all", rows, McpPermission.READ_ONLY)
        assertEquals(58, read.before)
        assertEquals(23, read.after)
        assertEquals(0, read.writes)
        assertTrue(store.applyPermissions(read.expected, read.changes))
        for (tool in registry.tools) {
            assertEquals(tool.name, tool.operation == McpOperation.READ, store.permits(tool.feature, tool.operation))
            assertEquals(R.string::class.java.getField("tool_title_${tool.name}").getInt(null), mcpToolTitleRes(tool.name))
        }
        assertEquals(McpPermission.READ_ONLY, group.mode(store.currentSettings()))
        assertTrue(store.permits(McpFeature.CONTAINER_BACKUP, McpOperation.READ))
        assertFalse(store.permits(McpFeature.CONTAINER_RESTORE, McpOperation.WRITE))
        val off = McpPermissionPlan(store.currentSettings(), "all", rows, McpPermission.OFF)
        assertEquals(0, off.after)
        assertTrue(store.applyPermissions(off.expected, off.changes))
        assertTrue(registry.tools.none { store.permits(it.feature, it.operation) })
    }

    @Test fun legacyGrantsWithUnchangedEffectiveAccessDoNotTriggerCleanup() {
        val rows = permissionRows(registry.tools)
        val store = McpAccessStore()
        for (row in rows) store.setPermission(row.feature, McpPermission.READ_WRITE)
        val generation = store.generation()
        var notifications = 0
        store.onChanged { notifications++ }
        val all = McpPermissionPlan(store.currentSettings(), "all", rows, McpPermission.READ_WRITE)
        assertEquals(58, all.before)
        assertEquals(all.before, all.after)
        assertTrue(all.changes.isEmpty())
        assertFalse(store.applyPermissions(all.expected, all.changes))
        assertEquals(generation, store.generation())
        assertEquals(0, notifications)
        val read = McpPermissionPlan(store.currentSettings(), "all", rows, McpPermission.READ_ONLY)
        assertEquals(rows.filter { it.write }.map { it.feature }.toSet(), read.changes.keys)
        assertTrue(store.applyPermissions(read.expected, read.changes))
        assertEquals(1, notifications)
        assertEquals(McpPermission.READ_ONLY, store.currentSettings().permissions[McpFeature.CONTAINER_CREATE])
        assertEquals(McpPermission.READ_WRITE, store.currentSettings().permissions[McpFeature.IMAGES_LIST])
    }

    @Test fun groupPresetKeepsOtherPermissionsAndNoOpDoesNotWrite() {
        val rows = permissionRows(registry.tools).filter { it.feature.name.startsWith("TERMINAL") }
        val store = McpAccessStore()
        store.setPermission(McpFeature.IMAGES_LIST, McpPermission.READ_ONLY)
        val plan = McpPermissionPlan(store.currentSettings(), "terminal", rows, McpPermission.READ_WRITE)
        assertEquals(7, plan.total)
        assertEquals(5, plan.writes)
        assertTrue(plan.changes.keys.all { it.name.startsWith("TERMINAL") })
        assertTrue(store.applyPermissions(plan.expected, plan.changes))
        assertTrue(store.permits(McpFeature.IMAGES_LIST, McpOperation.READ))
        assertTrue(McpPermissionPlan(store.currentSettings(), "terminal", rows, McpPermission.READ_WRITE).changes.isEmpty())
    }

    @Test fun protocolExportsOriginalEnglishDescriptionsAndAnnotations() {
        val access = McpAccessStore().also { store ->
            store.setToken("")
            for (tool in registry.tools) store.setPermission(tool.feature, McpPermission.READ_WRITE)
        }
        val dispatcher = McpDispatcher(access, registry.tools, serverVersion = "fixture")
        fun result(method: String, params: JSONObject = JSONObject()): JSONObject {
            val payload = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params)
                .toString().toByteArray()
            val request = McpHttpRequest("POST", "/mcp", mapOf(
                "host" to "127.0.0.1:9108", "content-type" to "application/json", "content-length" to payload.size.toString(),
            ))
            val response = dispatcher.handle(request, McpHttpGuard(access)) { payload }
            assertEquals(200, response.status)
            return JSONObject(response.body).getJSONObject("result")
        }
        val tools = result("tools/list").getJSONArray("tools")
        val actual = (0 until tools.length()).associate { i -> tools.getJSONObject(i).let { it.getString("name") to it } }
        assertEquals(registry.tools.map { it.name }.toSet(), actual.keys)
        val han = Regex("\\p{IsHan}")
        for (tool in registry.tools) {
            val descriptor = actual.getValue(tool.name)
            val annotations = descriptor.getJSONObject("annotations")
            assertEquals(tool.operation == McpOperation.READ, annotations.getBoolean("readOnlyHint"))
            assertEquals(tool.destructive, annotations.getBoolean("destructiveHint"))
            assertEquals(tool.description, descriptor.getString("description"))
            assertFalse(tool.name, han.containsMatchIn(descriptor.getString("description")))
        }
        val initialize = result("initialize", JSONObject().put("protocolVersion", "2025-03-26")
            .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "fixture").put("version", "1")))
        val instructions = initialize.getString("instructions")
        assertTrue(instructions.contains("Local UI alone controls MCP service"))
        assertFalse(han.containsMatchIn(instructions))
    }
}
