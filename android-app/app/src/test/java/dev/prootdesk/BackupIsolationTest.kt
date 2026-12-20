package dev.prootdesk

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.net.TestUri
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch

class BackupIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private fun mapping(path: String, kind: MountKind = MountKind.DIRECTORY, target: String = "/data") =
        VolumeMount("", target, MountSource.WORKSPACE, path, kind)

    private class FixtureProcess(running: Boolean) : Process() {
        private val done = CountDownLatch(if (running) 1 else 0)
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int { done.await(); return 0 }
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
        override fun isAlive() = done.count != 0L
        override fun destroy() = done.countDown()
    }

    @Test(timeout = 10000) fun missingUnrelatedMappingDoesNotBlockBackupOrMaskSharedData() = runBlocking {
        val home = temp.newFolder()
        val native = temp.newFolder()
        File(native, "libtalloc.so").writeText("fixture")
        val context = object : ContextWrapper(null) {
            private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
            override fun getFilesDir() = home
            override fun getCacheDir() = home
            override fun getApplicationInfo() = info
        }
        fun container(id: String, vararg mounts: VolumeMount) {
            val dir = File(home, "containers/$id")
            File(dir, "rootfs").mkdirs()
            File(dir, "config.json").writeText("""{"image":"fixture","cmd":["sleep","60"]}""")
            File(dir, "meta.json").writeText(JSONObject().put("schemaVersion", 3)
                .put("name", id).put("imageId", "fixture")
                .put("mounts", JSONArray(mounts.map { it.json() })).toString())
        }
        val missing = File(home, "mapping-root/db/settings")
        missing.parentFile!!.mkdirs()
        missing.writeText("original")
        File(home, "mapping-root/db2").mkdirs()
        File(home, "volumes/shared").mkdirs()
        container("running", mapping("db/settings", MountKind.FILE), VolumeMount("shared", "/other"))
        container("separate", mapping("db2"))
        container("parent", mapping("db"))
        container("same-volume", VolumeMount("shared", "/alias"))
        container("broken", mapping("db/settings", MountKind.FILE))
        val packed = mutableListOf<String>()
        val sink = ByteArrayOutputStream()
        val engine = Engine(context, { builder ->
            val args = builder.command()
            if (args[1] == "container-backup") {
                val manifest = JSONObject(File(args[2]).readText())
                packed.add(File(manifest.getString("rootfs")).parentFile!!.name)
                File(args[3]).writeText("archive")
                FixtureProcess(false)
            } else {
                check(args.first().endsWith("libproot.so"))
                FixtureProcess(true)
            }
        }) {}
        engine.uriOutput = { sink }
        try {
            engine.start("running")
            assertTrue(missing.delete())
            engine.backupContainer("separate", TestUri())
            assertEquals("archive", sink.toString())
            assertFalse(missing.exists())
            for (id in listOf("parent", "same-volume")) {
                val cause = runCatching { engine.backupContainer(id, TestUri()) }.exceptionOrNull()
                assertTrue(cause is IllegalStateException && cause.message.orEmpty().contains("running"))
            }
            val missingSource = runCatching { engine.backupContainer("broken", TestUri()) }.exceptionOrNull()
            assertTrue(missingSource is MappingSourceUnavailable)
            assertEquals(listOf("separate"), packed)
            assertEquals(Status.RUNNING, engine.containers.value.single { it.id == "running" }.state)
            assertTrue(File(home, "transfers").list()!!.isEmpty())
        } finally {
            engine.shutdown()
        }
    }

    @Test fun checksBothDirectionsAndWorkspaceRootWithoutConfusingGuestTargetsOrVolumeIds() {
        val home = temp.newFolder()
        val store = VolumeStore(home) {}
        val file = store.workspace.createEmpty("db/file", MountKind.FILE)
        File(home, "volumes/db").mkdir()
        fun checkSources(active: VolumeMount) = store.requireBackupIsolation(listOf(file), listOf("a")) {
            listOf(active)
        }
        checkSources(VolumeMount("db", "/data"))
        checkSources(mapping("db/other"))
        store.workspace.createEmpty("db/config", MountKind.DIRECTORY)
        checkSources(mapping("db/config", MountKind.FILE, "/other"))
        for (source in listOf(mapping("."), mapping("db"), mapping("db/./file", MountKind.FILE, "/elsewhere"))) {
            assertThrows(IllegalStateException::class.java) { checkSources(source) }
        }
    }

    @Test fun refusesHardLinksSymlinksAndUnverifiableConfiguration() {
        val store = VolumeStore(temp.newFolder()) {}
        val file = store.workspace.createEmpty("source", MountKind.FILE)
        Files.createLink(store.workspace.path("alias").toPath(), file.toPath())
        Files.createSymbolicLink(store.workspace.path("link").toPath(), file.toPath())
        for (mount in listOf(mapping("alias", MountKind.FILE), mapping("link", MountKind.FILE),
            mapping("link/child"), VolumeMount("deleted", "/data"))) {
            assertThrows(IllegalStateException::class.java) {
                store.requireBackupIsolation(listOf(file), listOf("a")) { listOf(mount) }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            store.requireBackupIsolation(listOf(file), listOf("a")) {
                store.readMounts(JSONObject().put("schemaVersion", 3), it)
            }
        }
    }
}
