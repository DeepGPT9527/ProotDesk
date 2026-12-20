package dev.prootdesk

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * A real Engine over a scripted native core, filled with believable data for design review.
 * Nothing here ships: the source set is only compiled with -PuiShots.
 */
internal class ShotWorld(app: Context, root: File) {
    private class Ctx(base: Context, private val home: File, private val cache: File, native: File) : ContextWrapper(base) {
        private val info = ApplicationInfo().apply { nativeLibraryDir = native.path }
        override fun getFilesDir() = home
        override fun getCacheDir() = cache
        override fun getApplicationInfo() = info
        override fun getApplicationContext(): Context = this
    }
    private class Proc(text: String = "", exit: Int? = null, terminal: Boolean = false) : Process() {
        private val done = CountDownLatch(1); private var code = 0
        private val input = if (terminal) java.io.SequenceInputStream(ByteArrayInputStream(text.toByteArray()),
            object : InputStream() {
                override fun read(): Int { done.await(); return -1 }
            }) else ByteArrayInputStream(text.toByteArray())
        val output = ByteArrayOutputStream()
        init { if (exit != null) finish(exit) }
        fun finish(exit: Int) { code = exit; done.countDown() }
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = output
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return code }
        override fun isAlive() = done.count > 0
        override fun destroy() { finish(143) }
        override fun destroyForcibly(): Process { finish(137); return this }
    }

    private val home = File(root, "files").apply { mkdirs() }
    private val native = File(root, "native").apply { mkdirs(); File(this, "libtalloc.so").writeText("fixture") }
    private val live = CopyOnWriteArrayList<Proc>()
    private lateinit var terminal: Proc
    val engine: Engine = Engine(Ctx(app, home, File(root, "cache").apply { mkdirs() }, native), ::launch) {}

    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun image(dest: File, reference: String) {
        val web = reference.contains("nginx"); val assistant = reference.contains("home-assistant")
        File(dest, "rootfs/etc/nginx/conf.d").mkdirs(); File(dest, "rootfs/var/log").mkdirs(); File(dest, "rootfs/usr/share").mkdirs()
        File(dest, "rootfs/etc/nginx/nginx.conf").writeText("worker_processes auto;\nevents { worker_connections 1024; }\nhttp {\n    include       mime.types;\n    sendfile      on;\n    server {\n        listen 8080;\n        root /usr/share/nginx/html;\n    }\n}\n")
        File(dest, "rootfs/etc/hostname").writeText("prootdesk\n"); File(dest, "rootfs/etc/resolv.conf").writeText("nameserver 223.5.5.5\n")
        File(dest, "rootfs/docker-entrypoint.sh").writeText("#!/bin/sh\nexec \"$@\"\n")
        File(dest, "config.json").writeText(JSONObject().put("image", reference).put("digest", "sha256:" + hash(reference.toByteArray())).put("platform", "linux/arm64")
            .put("env", JSONArray(listOf("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "TZ=Asia/Shanghai") + if (web) listOf("NGINX_VERSION=1.27.3") else emptyList()))
            .put("cmd", JSONArray(if (web) listOf("nginx", "-g", "daemon off;") else listOf("/bin/sh")))
            .put("entrypoint", JSONArray(if (web) listOf("/docker-entrypoint.sh") else emptyList<String>()))
            .put("workingDir", if (assistant) "/config" else "/")
            .put("exposedPorts", JSONArray(when { web -> listOf("80/tcp", "443/tcp"); assistant -> listOf("8123/tcp"); reference.contains("redis") -> listOf("6379/tcp"); else -> emptyList() }))
            .put("volumes", JSONArray(when { assistant -> listOf("/config"); reference.contains("redis") -> listOf("/data"); else -> emptyList() }))
            .put("rootfsBytes", when { web -> 48_500_000L; assistant -> 1_930_000_000L; reference.contains("redis") -> 41_200_000L; else -> 8_300_000L }).toString())
    }

    private fun fs(a: List<String>): Proc {
        val operation = a[1].removePrefix("fs-"); val manifest = JSONObject(File(a[2]).readText())
        val rootfs = File(manifest.getString("rootfs"))
        val m = manifest.getJSONArray("mounts"); val mounts = (0 until m.length()).map { m.getJSONObject(it) }
        fun host(guest: String): File {
            val mount = mounts.filter { guest == it.getString("target") || guest.startsWith(it.getString("target") + "/") }.maxByOrNull { it.getString("target").length }
            return if (mount == null) File(rootfs, guest.removePrefix("/")) else {
                val source = File(mount.getString("source")); val suffix = guest.removePrefix(mount.getString("target")).trimStart('/')
                if (suffix.isEmpty()) source else File(source, suffix)
            }
        }
        val guest = a[3]; val result = JSONObject().put("stage", "fs").put("type", operation).put("path", guest)
        try {
            when (operation) {
                "list" -> {
                    val offset = a[4].toInt(); val limit = a[5].toInt(); val directory = host(guest)
                    require(directory.isDirectory); val names = directory.listFiles()!!.map { it.name }.toMutableSet()
                    mounts.forEach { mount -> val target = mount.getString("target"); if (target.substringBeforeLast('/', "").ifEmpty { "/" } == guest) names.add(target.substringAfterLast('/')) }
                    val sorted = names.sorted(); val entries = JSONArray()
                    sorted.drop(offset).take(limit).forEach { name ->
                        val path = if (guest == "/") "/$name" else "$guest/$name"; val file = host(path)
                        entries.put(JSONObject().put("name", name).put("path", path).put("kind", if (file.isDirectory) "directory" else "file").put("size", if (file.isFile) file.length() else 0)
                            .put("mode", if (file.isDirectory) "0755" else "0644").put("modifiedMs", file.lastModified())
                            .put("mounted", mounts.any { path == it.getString("target") || path.startsWith(it.getString("target") + "/") }))
                    }
                    result.put("entries", entries).put("total", sorted.size).put("nextOffset", if (offset + entries.length() < sorted.size) offset + entries.length() else JSONObject.NULL)
                }
                "read" -> {
                    val data = host(guest).readBytes(); val output = File(a[4]); val count = minOf(data.size.toLong(), a[5].toLong()).toInt()
                    Files.newOutputStream(output.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { it.write(data, 0, count) }
                    result.put("size", data.size).put("sha256", hash(data)).put("truncated", count < data.size)
                }
                else -> error("unsupported in screenshots")
            }
        } catch (e: Exception) { return Proc(JSONObject().put("stage", "fs").put("type", "error").put("message", e.message).toString() + "\n", 1) }
        return Proc(result.toString() + "\n", 0)
    }

    private fun launch(pb: ProcessBuilder): Process {
        val a = pb.command()
        return when {
            a[1] == "pull" -> { image(File(a[3]), a[2]); Proc(exit = 0) }
            a[1] == "pty-run" -> {
                val text = java.util.Base64.getEncoder().encodeToString("\u001b[32mnginx-web\u001b[0m:/ # ".toByteArray())
                val ready = """{"stage":"terminal","type":"ready"}"""
                val output = """{"stage":"terminal","type":"output","dataBase64":"$text"}"""
                Proc("$ready\n$output\n", terminal = true).also { terminal = it; live.add(it) }
            }
            a[1] == "clone" || a[1] == "copy-path" -> { copyFixture(File(a[2]), File(a[3])); Proc(exit = 0) }
            a[1].startsWith("fs-") -> fs(a)
            a[1] == "volume-init" -> { File(a[4]).mkdirs(); Proc(exit = 0) }
            a[1] == "mount-init" -> { File(a[4]).let { if (a[5] == "file") it.writeText("") else it.mkdirs() }; Proc(exit = 0) }
            else -> Proc().also { live.add(it) }
        }
    }

    lateinit var web: String; lateinit var assistant: String
    lateinit var nginxImage: String

    /** Images only: the state right after the first pulls. */
    fun seedImages() = runBlocking {
        nginxImage = engine.pull("nginx:alpine")
        engine.pull("ghcr.io/home-assistant/home-assistant:stable")
        engine.pull("alpine:latest")
        engine.pull("docker.m.daocloud.io/library/redis:7-alpine")
    }

    /** A small fleet in every state the board has to express. */
    fun seedFleet() = runBlocking {
        seedImages()
        val images = engine.images.value
        fun imageId(part: String) = images.first { it.reference.contains(part) }.id
        web = engine.create(imageId("nginx"), "nginx-web", mounts = listOf(MountRequest("/usr/share/nginx/html"), MountRequest("/etc/nginx/conf.d")))
        assistant = engine.create(imageId("home-assistant"), "home-assistant", mounts = listOf(MountRequest("/config")))
        val database = engine.create(imageId("redis"), "redis-cache", mounts = listOf(MountRequest("/data")))
        val sandbox = engine.create(imageId("alpine:"), "alpine-sandbox")
        val builder = engine.create(imageId("alpine:"), "build-runner-with-a-rather-long-name-01")
        engine.start(web); engine.start(assistant)
        engine.containers.value = engine.containers.value.map { c ->
            when (c.id) {
                database -> c.copy(state = Status.ERROR, exitCode = 1, error = "主进程退出：exit status 1。请查看容器日志。")
                sandbox -> c.copy(state = Status.STOPPED, exitCode = 0)
                builder -> c.copy(state = Status.STARTING)
                else -> c
            }
        }
        engine.clientEvent("已创建容器配置"); engine.clientEvent("已请求浏览器打开容器本机 TCP 服务")
        engine.clientEvent("操作失败：IllegalStateException", true)
    }

    fun seedPull() {
        val digest = "sha256:" + hash("postgres".toByteArray())
        fun layer(n: Int, size: Long, done: Long, state: String) = LayerProgress("sha256:" + hash("layer$n".toByteArray()), size, done, state)
        engine.pullTasks.value = listOf(
            PullTask("pull-1", "postgres:17-alpine", PullState.RUNNING, "下载层", "正在下载第 4 层，镜像源 docker.m.daocloud.io",
                listOf(layer(1, 3_600_000, 3_600_000, "cached"), layer(2, 1_200_000, 1_200_000, "complete"), layer(3, 28_000_000, 28_000_000, "complete"),
                    layer(4, 96_000_000, 41_000_000, "downloading"), layer(5, 9_800_000, 0, "pending"), layer(6, 5_000, 0, "pending")), digest),
            PullTask("pull-2", "ghcr.io/gethomepage/homepage:latest", PullState.FAILED, "解析清单", "镜像源返回 429，稍后重试或更换加速源", emptyList(), null),
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun seedUpgrade() {
        val field = Engine::class.java.getDeclaredField("upgradeRows").apply { isAccessible = true }
        (field.get(engine) as MutableStateFlow<List<UpgradeTask>>).value = listOf(
            UpgradeTask("upgrade-1", assistant, "COPYING", "正在复制 /config 的备份数据，完成前旧容器保持可用。", reference = "ghcr.io/home-assistant/home-assistant:beta"))
    }

    fun seedTerminal() = runBlocking {
        File(home, "containers/$web/rootfs/bin/sh").apply {
            parentFile!!.mkdirs()
            writeText("fixture")
            check(setExecutable(true))
        }
        engine.openTerminal(web)
    }

    fun resizedTerminal(): Boolean = terminal.output.toString("UTF-8").lineSequence().filter { it.isNotBlank() }.any {
        val frame = JSONObject(it)
        frame.getString("type") == "resize" && frame.getInt("rows") > 0 && frame.getInt("cols") > 0
    }

    fun seedVolumesAndMappings() = runBlocking {
        engine.createMappingSource("config", MountKind.DIRECTORY)
        engine.createMappingSource("config/app.conf", MountKind.FILE)
        engine.createMappingSource("shared-media", MountKind.DIRECTORY)
        engine.volumes.value = engine.volumes.value + VolumeRecord("0f9d2c7a-old-backup", "home-assistant-config.bak-20261124", 0)
    }

    fun close() = runBlocking { live.forEach { it.finish(137) }; engine.shutdown() }
}
