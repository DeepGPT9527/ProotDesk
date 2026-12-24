package dev.prootdesk

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.*

/** Shared stream ownership and staging paths for document, file and archive transfers. */
internal class EngineTransfers(
    private val context: Context,
    scope: CoroutineScope,
    activity: EngineActivity,
) {
    val transferIo = TransferIo(scope) { activity.service() }
    internal var uriInput: (Uri) -> InputStream? = { context.contentResolver.openInputStream(it) }
    internal var uriOutput: (Uri) -> OutputStream? = { context.contentResolver.openOutputStream(it, "w") }
    fun transferTemp(): File {
        val root = File(context.filesDir.canonicalFile, "transfers")
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root.toPath())
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "私有传输临时目录不安全" }
        return File(root, UUID.randomUUID().toString())
    }

    suspend fun uriToTemp(uri: Uri, temp: File, maxBytes: Long) {
        val input = uriInput(uri) ?: error("无法读取所选文件")
        transferIo.streamToTemp(input, temp, maxBytes)
    }
}
