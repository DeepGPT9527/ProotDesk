package dev.prootdesk

import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

internal class McpFakeFixture(val feature: McpFeature = McpFeature.FILE_READ, operation: McpOperation = McpOperation.READ, timeout: Long = 1000) {
    val store = McpAccessStore().also { it.setToken("fixture-bearer-token_0123456789") }
    val effects = AtomicInteger()
    val bodies = AtomicInteger()
    val audit = mutableListOf<String>()
    val schema = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false)
    val tool = McpTool("fixture", "Fixture, never a real Engine", feature, operation, schema) { effects.incrementAndGet(); JSONObject().put("ok", true) }
    val dispatcher = McpDispatcher(store, listOf(tool), timeout) { audit.add(it) }
    val guard = McpHttpGuard(store) { setOf("192.168.5.10") }
    fun request(text: String, extra: Map<String, String> = emptyMap(), method: String = "POST", path: String = "/mcp") = McpHttpRequest(method, path,
        mapOf("host" to "127.0.0.1:9108", "content-type" to "application/json", "content-length" to text.toByteArray().size.toString()) +
            (store.tokenForLocalCopy()?.let { mapOf("authorization" to "Bearer $it") } ?: emptyMap()) + extra)
    fun send(text: String = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fixture\",\"arguments\":{}}}", extra: Map<String, String> = emptyMap(), method: String = "POST", path: String = "/mcp"): McpHttpResult =
        dispatcher.handle(request(text, extra, method, path), guard) { bodies.incrementAndGet(); text.toByteArray() }
    fun listed(): Int = JSONObject(send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body).getJSONObject("result").getJSONArray("tools").length()
}

@RunWith(Parameterized::class)
class McpPermissionsTest(private val feature: McpFeature) {
    companion object { @JvmStatic @Parameterized.Parameters(name = "{0}") fun features(): List<Array<Any>> = McpFeature.entries.map { arrayOf(it) } }
    @Test fun defaultOffHidesReadAndWrite() { for (op in McpOperation.entries) { val f = McpFakeFixture(feature, op); assertEquals(0, f.listed()); f.send(); assertEquals(0, f.effects.get()) } }
    @Test fun offExplicitlyDeniesBoth() { for (op in McpOperation.entries) { val f = McpFakeFixture(feature, op); f.store.setPermission(feature, McpPermission.OFF); assertEquals(0, f.listed()); f.send(); assertEquals(0, f.effects.get()) } }
    @Test fun readOnlyAllowsRead() { val f = McpFakeFixture(feature); f.store.setPermission(feature, McpPermission.READ_ONLY); assertEquals(1, f.listed()); f.send(); assertEquals(1, f.effects.get()) }
    @Test fun readOnlyDeniesWrite() { val f = McpFakeFixture(feature, McpOperation.WRITE); f.store.setPermission(feature, McpPermission.READ_ONLY); assertEquals(0, f.listed()); f.send(); assertEquals(0, f.effects.get()) }
    @Test fun readWriteAllowsBoth() { for (op in McpOperation.entries) { val f = McpFakeFixture(feature, op); f.store.setPermission(feature, McpPermission.READ_WRITE); assertEquals(1, f.listed()); f.send(); assertEquals(1, f.effects.get()) } }
    @Test fun permissionIsRecheckedAfterList() { val f = McpFakeFixture(feature); f.store.setPermission(feature, McpPermission.READ_ONLY); assertEquals(1, f.listed()); f.store.setPermission(feature, McpPermission.OFF); f.send(); assertEquals(0, f.effects.get()) }
    @Test fun independentFromOtherFeatures() { val f = McpFakeFixture(feature); for (other in McpFeature.entries.filter { it != feature }) f.store.setPermission(other, McpPermission.READ_WRITE); f.send(); assertEquals(0, f.effects.get()) }
    @Test fun passwordlessStillEnforcesEachPermission() {
        for (op in McpOperation.entries) {
            val f = McpFakeFixture(feature, op)
            f.store.setToken("")
            assertFalse(f.request("{}").headers.containsKey("authorization"))
            assertEquals(0, f.listed()); f.send(); assertEquals(0, f.effects.get())
            f.store.setPermission(feature, McpPermission.READ_ONLY)
            assertEquals(if (op == McpOperation.READ) 1 else 0, f.listed())
            f.send(); assertEquals(if (op == McpOperation.READ) 1 else 0, f.effects.get())
            f.store.setPermission(feature, McpPermission.READ_WRITE)
            f.send(); assertEquals(if (op == McpOperation.READ) 2 else 1, f.effects.get())
        }
    }
    @Test fun annotationsMatchOperation() { for (op in McpOperation.entries) { val f = McpFakeFixture(feature, op); val a = f.tool.descriptor().getJSONObject("annotations"); assertEquals(op == McpOperation.READ, a.getBoolean("readOnlyHint")); assertFalse(a.getBoolean("destructiveHint")) } }
}
