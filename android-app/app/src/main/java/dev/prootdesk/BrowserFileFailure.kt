package dev.prootdesk

import java.io.FileNotFoundException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException

// Native and provider messages may include private paths. Only expose a known category.
internal class BrowserFileFailure(val hint: Int) : IllegalStateException("Container file operation failed")

internal fun browserFileFailure(message: String) = BrowserFileFailure(fileErrorHint(IllegalStateException(message)))

internal fun fileErrorHint(error: Exception): Int {
    if (error is MappingSourceUnavailable) return R.string.mapping_unavailable
    if (error is BatchFileFailure) return error.hint
    if (error is BrowserFileFailure) return error.hint
    val detail = error.message.orEmpty()
    fun has(vararg terms: String) = terms.any { detail.contains(it, ignoreCase = true) }
    return when {
        has("no space left", "ENOSPC", "quota exceeded") -> R.string.files_space
        has("SHA256 mismatch", "changed", "grew while reading", "挂载已变化", "文件列表包含重复路径") -> R.string.files_changed
        error is FileAlreadyExistsException || has("file exists", "refuses existing entry", "never overwrites", "destination appeared") -> R.string.files_exists
        error is AccessDeniedException || error is SecurityException ||
            has("permission denied", "read-only file system", "operation not permitted", "无法写入所选文档") -> R.string.files_denied
        error is NoSuchFileException || error is FileNotFoundException || has("no such file or directory") -> R.string.files_missing
        has("not empty") -> R.string.files_nonempty
        has("rename across mount") -> R.string.files_cross_mount
        has("mount root", "namespace root", "virtual system", "不能修改根目录", "系统虚拟路径") -> R.string.files_protected
        has("数据恢复未确认") -> R.string.files_restore
        has("升级复制", "未收尾", "resource busy") -> R.string.files_busy
        has("source byte limit", "source file count limit", "archive selection limit", "source directory depth limit") -> R.string.files_batch_limit
        has("上限", "regular file <=10GiB") -> R.string.files_size
        has("not a directory", "list requires directory", "不是目录", "is a directory") -> R.string.files_type
        has("新路径与原路径相同", "逻辑路径", "文件路径", "inside itself") -> R.string.files_path
        else -> R.string.files_unknown
    }
}
