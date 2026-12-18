package dev.prootdesk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EditorInputTest {
    private val defaults = ImageDefaults(entrypoint = listOf("/entry"), cmd = listOf("serve", "a b"),
        env = linkedMapOf("PATH" to "/bin", "APP" to "default", "PROOT_NO_SECCOMP" to "image-value"),
        workdir = "/app", ports = listOf("8080/tcp", "53/udp"), volumeTargets = listOf("/app/data"))
    private fun initial() = EditorInput.seed(defaults, null, emptyList(), "demo")
    private fun failure(block: () -> Unit): String {
        try { block(); fail("Expected invalid input") } catch (e: IllegalArgumentException) { return e.message.orEmpty() }
        return ""
    }

    @Test fun unmodifiedDefaultsDoNotFreezeImageConfiguration() {
        val seed = initial()
        val edits = EditorInput.overrides(seed, seed.name, seed.cmd, seed.env, seed.workdir, seed.ports, seed.mounts)
        assertNull(edits.cmd); assertTrue(edits.env.isEmpty()); assertEquals("", edits.workdir); assertNull(edits.ports)
        assertEquals(listOf(MountRequest("/app/data", "", true)), edits.mounts)
    }

    @Test fun strictArgvAllowsEmptyAndPreservesSpacesAndEscapes() {
        assertNull(EditorInput.argv("  \n"))
        assertEquals(emptyList<String>(), EditorInput.argv("[]"))
        assertEquals(listOf("/bin/sh", "a b", "a\"b", "line\nnext", "中文"),
            EditorInput.argv("[\"/bin/sh\",\"a b\",\"a\\\"b\",\"line\\nnext\",\"\\u4e2d\\u6587\"]"))
    }

    @Test fun emptyCmdOverrideKeepsEntrypoint() {
        val seed = initial()
        val edits = EditorInput.overrides(seed, "demo", "[]", seed.env, seed.workdir, seed.ports, emptyList())
        assertEquals(emptyList<String>(), edits.cmd)
        assertEquals(listOf("/entry"), RuntimeRules.command(defaults.entrypoint, defaults.cmd, edits.cmd))
        val inherit = EditorInput.overrides(seed, "demo", "", seed.env, "", seed.ports, emptyList())
        assertNull(inherit.cmd)
        assertEquals(defaults.entrypoint + defaults.cmd, RuntimeRules.command(defaults.entrypoint, defaults.cmd, inherit.cmd))
    }

    @Test fun argvRejectsNonJsonAndNeverEchoesInput() {
        listOf("serve secret-value", "[1]", "[null]", "[true]", "[unquoted]", "['single']", "[\"x\",]",
            "[\"x\"] trailing-secret", "[\"\\u0000\"]", "[\"line\nbreak\"]", "[\"\\q\"]").forEach { raw ->
            val message = failure { EditorInput.argv(raw) }
            assertFalse(message.contains("secret")); assertFalse(message.contains(raw))
        }
    }

    @Test fun envSavesDifferencesAndPreservesEqualsWhitespaceAndEmptyValues() {
        val env = EditorInput.environment(defaults.env, "PATH=/bin\nAPP=changed=a=b\nPROOT_NO_SECCOMP=image-value\nEXTRA= spaced \nEMPTY=")
        assertEquals(mapOf("APP" to "changed=a=b", "EXTRA" to " spaced ", "EMPTY" to ""), env)
        assertEquals(emptyMap<String, String>(), EditorInput.environment(defaults.env, "PROOT_NO_SECCOMP=image-value"))
    }

    @Test fun reservedDefaultsCanBeViewedButNotChangedRemovedOrAdded() {
        assertTrue(EditorInput.environment(defaults.env, initial().env).isEmpty())
        failure { EditorInput.environment(defaults.env, initial().env.replace("image-value", "secret")) }
        failure { EditorInput.environment(defaults.env, "PATH=/bin") }
        listOf("LD_LIBRARY_PATH", "PROOTDESK_DNS", "PROOT_NEW", "PROOT_LOADER").forEach {
            val message = failure { EditorInput.environment(emptyMap(), "$it=secret-value") }
            assertFalse(message.contains("secret-value"))
        }
    }

    @Test fun envRejectsDuplicatesInvalidNamesAndNulWithoutLeakingValues() {
        listOf("A=secret\nA=other", "BAD KEY=secret", "1KEY=secret", "MISSING", "A=secret\u0000").forEach {
            val message = failure { EditorInput.environment(emptyMap(), it) }
            assertFalse(message.contains("secret"))
        }
    }

    @Test fun existingEffectiveValuesArePrefilledWithoutReplacingOriginalMounts() {
        val metadata = JSONObject("""{"name":"old","cmd":[],"env":{"APP":"custom","EXTRA":"a=b"},"workdir":"/srv","portsOverride":[]} """)
        val legacy = listOf(VolumeMount("legacy-id", "/data"))
        val seed = EditorInput.seed(defaults, metadata, legacy, "ignored")
        assertEquals("old", seed.name); assertEquals("[]", seed.cmd)
        assertTrue(seed.env.contains("PATH=/bin")); assertTrue(seed.env.contains("APP=custom")); assertTrue(seed.env.contains("EXTRA=a=b"))
        assertEquals("/srv", seed.workdir); assertEquals("", seed.ports)
        assertEquals(listOf(MountRequest("/data", "legacy-id", false)), seed.mounts)
        val edits = EditorInput.overrides(seed, seed.name, seed.cmd, seed.env, seed.workdir, seed.ports, seed.mounts)
        assertEquals(emptyList<String>(), edits.cmd); assertEquals(mapOf("APP" to "custom", "EXTRA" to "a=b"), edits.env)
        assertEquals("/srv", edits.workdir); assertEquals(emptyList<String>(), edits.ports); assertEquals(seed.mounts, edits.mounts)
    }

    @Test fun missingOverridesInheritDefaultsAndExplicitNoMountsStayEmpty() {
        val seed = EditorInput.seed(defaults, JSONObject("{\"name\":\"old\",\"mounts\":[]}"), emptyList(), "ignored")
        assertEquals(initial().cmd, seed.cmd); assertEquals(initial().env, seed.env)
        assertEquals(defaults.workdir, seed.workdir); assertEquals(initial().ports, seed.ports); assertTrue(seed.mounts.isEmpty())
    }

    @Test fun workdirAndPortOverridesAreIndependentAndNormalized() {
        val seed = initial()
        val edits = EditorInput.overrides(seed, "demo", seed.cmd, seed.env, " /srv ", "9000,53/UDP 9000/tcp", emptyList())
        assertEquals("/srv", edits.workdir); assertEquals(listOf("9000/tcp", "53/udp"), edits.ports)
        assertTrue(edits.mounts.isEmpty())
        assertNull(EditorInput.overrides(seed, "demo", seed.cmd, seed.env, "", "53/udp,8080", emptyList()).ports)
        failure { EditorInput.overrides(seed, "demo", seed.cmd, seed.env, "relative", seed.ports, emptyList()) }
        failure { EditorInput.overrides(seed, "demo", seed.cmd, seed.env, "", "65536/tcp", emptyList()) }
        failure { EditorInput.overrides(seed, "demo", seed.cmd, seed.env, "", "8080/http", emptyList()) }
    }

    @Test fun originalMountIsReusedAndCannotBeReplacedOrOverlaid() {
        val old = listOf(VolumeMount("legacy-id", "/data"))
        assertEquals(listOf(MountRequest("/data", "legacy-id", false)), EditorInput.mounts(listOf(MountRequest("/data/", "legacy-id", false)), old))
        failure { EditorInput.mounts(listOf(MountRequest("/data")), old) }
        failure { EditorInput.mounts(listOf(MountRequest("/data", "other", false)), old) }
        failure { EditorInput.mounts(listOf(MountRequest("/data/sub")), old) }
        failure { EditorInput.mounts(listOf(MountRequest("/app")), listOf(VolumeMount("old", "/app/data"))) }
        assertTrue(EditorInput.mounts(emptyList(), old).isEmpty()) // Explicit confirmed removal, never deletion.
        assertEquals(listOf(MountRequest("/other")), EditorInput.mounts(listOf(MountRequest("/other")), old))
    }

    @Test fun mountTargetsNormalizeRelativeAndRejectUnsafePaths() {
        assertEquals(listOf(MountRequest("/data")), EditorInput.mounts(listOf(MountRequest(" data ")), emptyList()))
        failure { EditorInput.mounts(listOf(MountRequest("")), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("/proc/data")), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("/data/../x")), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("/data"), MountRequest("/data/sub")), emptyList()) }
    }

    @Test fun systemVolumeCopiesInitialFilesAndAllowsNamedChildVolume() {
        val requests = listOf(MountRequest("/", copyInitial = false, volumeName = " Debian "),
            MountRequest("data", volumeName = "数据库"))
        val normalized = EditorInput.mounts(requests, emptyList())
        assertEquals(MountRequest("/", volumeName = "Debian"), normalized[0])
        assertEquals(MountRequest("/data", volumeName = "数据库"), normalized[1])
        val old = VolumeMount("system", "/")
        val edited = listOf(old.request(), normalized[1])
        assertEquals(edited, EditorInput.mounts(edited, listOf(old)))
        failure { EditorInput.mounts(listOf(MountRequest("/", sourceKind = MountSource.WORKSPACE, sourcePath = "root")), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("/"), MountRequest("/")), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("/data", volumeName = "a".repeat(65))), emptyList()) }
    }

    @Test fun systemPickerOnlyOffersUnusedSystemVolumes() {
        val available = VolumeRecord("system", "Debian", 0, system = true)
        val shared = VolumeRecord("ordinary", "数据", 2)
        val all = listOf(available, shared, available.copy(id = "in-use", references = 1),
            available.copy(id = "unknown", references = -1))
        assertEquals(listOf(available), EditorInput.selectableVolumes(all, true))
        assertEquals(listOf(shared), EditorInput.selectableVolumes(all, false))
    }

    @Test fun workspaceSeedRetainsFileAndDirectorySources() {
        val sources = listOf(
            VolumeMount("", "/etc/app.conf", MountSource.WORKSPACE, "config/app.conf", MountKind.FILE),
            VolumeMount("", "/srv/data", MountSource.WORKSPACE, "data", MountKind.DIRECTORY),
            VolumeMount("legacy-id", "/data"),
        )
        val seed = EditorInput.seed(defaults, JSONObject("{\"name\":\"old\"}"), sources, "ignored")
        assertEquals(sources.map { it.request() }, seed.mounts)
        assertEquals(sources, seed.originalMounts)
        val edits = EditorInput.overrides(seed, seed.name, seed.cmd, seed.env, seed.workdir, seed.ports, seed.mounts)
        assertEquals(seed.mounts, edits.mounts)
        assertEquals(MountKind.FILE, edits.mounts.first().kind)
        assertEquals("config/app.conf", edits.mounts.first().sourcePath)
        assertFalse(edits.mounts.first().copyInitial)
    }

    @Test fun workspaceEmptyIdsDoNotPermitReplacingAnOriginalSource() {
        val old = VolumeMount("", "/etc/app.conf", MountSource.WORKSPACE, "config/app.conf", MountKind.FILE)
        assertEquals(listOf(old.request()), EditorInput.mounts(listOf(old.request()), listOf(old)))
        failure { EditorInput.mounts(listOf(old.request().copy(sourcePath = "config/other.conf")), listOf(old)) }
        failure { EditorInput.mounts(listOf(old.request().copy(kind = MountKind.DIRECTORY)), listOf(old)) }
        failure { EditorInput.mounts(listOf(MountRequest("/etc/app.conf")), listOf(old)) }
        failure { EditorInput.mounts(listOf(MountRequest("/etc/app.conf", "another", false)), listOf(old)) }
        val volume = VolumeMount("legacy-id", "/data")
        failure { EditorInput.mounts(listOf(MountRequest("/data", sourceKind = MountSource.WORKSPACE, sourcePath = "data")), listOf(volume)) }
    }

    @Test fun workspacePathsAndRelativeFileTargetsAreNormalized() {
        val request = MountRequest(" etc/app.conf ", copyInitial = false, sourceKind = MountSource.WORKSPACE,
            sourcePath = "config/./app.conf", kind = MountKind.FILE)
        val result = EditorInput.mounts(listOf(request), emptyList()).single()
        assertEquals("/etc/app.conf", result.target)
        assertEquals("config/app.conf", result.sourcePath)
        assertEquals(MountKind.FILE, result.kind)
        assertFalse(result.copyInitial)
        val old = VolumeMount("", "/etc/app.conf", MountSource.WORKSPACE, "config/app.conf", MountKind.FILE)
        assertTrue(EditorInput.sameSource(request, old))
        assertEquals(listOf(old.request()), EditorInput.mounts(listOf(request), listOf(old)))
    }

    @Test fun workspaceSourcePathsMustStayRelativeToMappingRoot() {
        listOf("", "/host/private", "../private", "dir/../private", "dir\\\\file", "a\u0000b").forEach { path ->
            failure { EditorInput.mounts(listOf(MountRequest("data", sourceKind = MountSource.WORKSPACE, sourcePath = path)), emptyList()) }
        }
        failure { EditorInput.mounts(listOf(MountRequest("data", "old-id", sourceKind = MountSource.WORKSPACE, sourcePath = "data")), emptyList()) }
        val root = MountRequest("shared", sourceKind = MountSource.WORKSPACE, sourcePath = ".")
        assertEquals(".", EditorInput.mounts(listOf(root), emptyList()).single().sourcePath)
        failure { EditorInput.mounts(listOf(root.copy(kind = MountKind.FILE)), emptyList()) }
    }

    @Test fun filesNeverBecomeDirectoryVolumesAndIncompleteSourcesDoNotCrashIdentityChecks() {
        failure { EditorInput.mounts(listOf(MountRequest("app.conf", kind = MountKind.FILE)), emptyList()) }
        failure { EditorInput.mounts(listOf(MountRequest("data", sourcePath = "workspace-data")), emptyList()) }
        val old = VolumeMount("", "/data", MountSource.WORKSPACE, "data")
        assertFalse(EditorInput.sameSource(MountRequest("data", sourceKind = MountSource.WORKSPACE), old))
        assertFalse(EditorInput.sameSource(old.request().copy(sourcePath = "../escape"), old))
    }
}
