package dev.prootdesk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpArgumentsTest {
    private fun rejects(value: Any?, schema: JSONObject) { try { McpArguments.validate(value, schema); fail("Invalid schema argument must reject") } catch (_: IllegalArgumentException) {} }
    @Test fun nullableStringStillAdvertisesValidJsonSchemaUnion() { val s = McpArguments.string(16, true); assertEquals("string", s.getJSONArray("type").getString(0)); McpArguments.validate(JSONObject.NULL, s); McpArguments.validate("ok", s); rejects(9, s) }
    @Test fun stringBoundsAndNulAreRejected() { val s = McpArguments.string(3); rejects("long", s); rejects("\u0000", s); rejects(true, s) }
    @Test fun integerBoundsAndFractionsAreRejected() { val s = JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 24); McpArguments.validate(2, s); for (n in listOf(0, 25, 1.5, Double.NaN)) rejects(n, s) }
    @Test fun enumsAreStrict() { val s = JSONObject().put("type", "string").put("enum", JSONArray(listOf("FILE", "DIRECTORY"))); McpArguments.validate("FILE", s); rejects("file", s) }
    @Test fun requiredUnknownAndMapTypesAreStrict() {
        val s = JSONObject().put("type", "object").put("properties", JSONObject().put("acknowledged", JSONObject().put("type", "boolean"))).put("required", JSONArray(listOf("acknowledged"))).put("additionalProperties", false)
        rejects(JSONObject(), s); rejects(JSONObject().put("acknowledged", "true"), s); rejects(JSONObject().put("acknowledged", true).put("token", "fixture"), s)
        McpArguments.validate(JSONObject().put("acknowledged", true), s)
    }
    @Test fun arraysAreBoundedAndValidateEveryItem() { val s = JSONObject().put("type", "array").put("items", McpArguments.string(8)).put("maxItems", 2); McpArguments.validate(JSONArray(listOf("a", "b")), s); rejects(JSONArray(listOf("a", "b", "c")), s); rejects(JSONArray(listOf("a", true)), s) }
    @Test fun envMapsCannotSmuggleObjectOrSecuritySettings() { val s = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", true); McpArguments.validate(JSONObject().put("A", "value"), s); rejects(JSONObject().put("A", JSONObject().put("lan", true)), s) }
    @Test fun failedLocalSettingsCommitNeverGrantsPermissionOrRotatesActiveToken() {
        val root = FilesForMcpTests.temp()
        try {
            val file = java.io.File(root, "mcp-only.json"); val store = McpAccessStore(file)
            store.setToken("prior-fixture-token")
            val priorAuthorization = "Bearer ${store.tokenForLocalCopy()}"; val epoch = store.generation()
            require(file.canonicalFile.parentFile == root.canonicalFile); java.nio.file.Files.delete(file.toPath()); check(file.mkdir())
            try { store.setPermission(McpFeature.FILE_WRITE, McpPermission.READ_WRITE); fail("Commit must fail") } catch (_: IllegalStateException) {}
            assertFalse(store.permits(McpFeature.FILE_WRITE, McpOperation.WRITE)); assertEquals(epoch, store.generation())
            try { store.rotateToken(); fail("Commit must fail") } catch (_: IllegalStateException) {}
            assertTrue(store.authenticates(priorAuthorization)); assertEquals(epoch, store.generation())
        } finally { FilesForMcpTests.clean(root) }
    }
    @Test fun pauseAdmissionRejectsBeforeBodyAndCanResume() { val f = McpFakeFixture(); f.store.setPermission(f.feature, McpPermission.READ_ONLY); f.dispatcher.pauseAdmission(); assertEquals(503, f.send().status); assertEquals(0, f.bodies.get()); f.dispatcher.resumeAdmission(); f.send(); assertEquals(1, f.effects.get()) }
}
