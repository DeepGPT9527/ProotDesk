package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException

class BrowserFileFailureTest {
    @Test fun nativeMessagesBecomeActionableHintsWithoutPaths() {
        val cases = mapOf(
            "expected SHA256 mismatch after atomic exchange" to R.string.files_changed,
            "mkdir refuses existing entry" to R.string.files_exists,
            "rename across mount fence is forbidden" to R.string.files_cross_mount,
            "cannot modify mount root or mount ancestor" to R.string.files_protected,
            "directory not empty" to R.string.files_nonempty,
            "no space left on device" to R.string.files_space,
            "list requires directory" to R.string.files_type,
            "other error" to R.string.files_unknown
        )
        for ((message, hint) in cases) {
            val failure = browserFileFailure("/private/example: $message")
            assertEquals(message, hint, fileErrorHint(failure))
            assertFalse(failure.message.orEmpty().contains("/private"))
        }
    }

    @Test fun batchFailuresRetainTheCauseAndCompletedCount() {
        val failure = BatchFileFailure(2, R.string.files_exists)
        assertEquals(2, failure.completed)
        assertEquals(R.string.files_exists, fileErrorHint(failure))
        assertEquals(R.string.files_changed, browserFileFailure("selected entry changed").hint)
        assertEquals(R.string.files_batch_limit, browserFileFailure("archive selection limit exceeded").hint)
    }

    @Test fun explainsProviderAndUpgradeErrors() {
        assertEquals(R.string.mapping_unavailable, fileErrorHint(MappingSourceUnavailable("private-path")))
        assertEquals(R.string.files_denied, fileErrorHint(FileNotFoundException("Permission denied")))
        assertEquals(R.string.files_missing, fileErrorHint(FileNotFoundException()))
        assertEquals(R.string.files_busy, fileErrorHint(IllegalArgumentException("来源正在升级复制，请等待完成")))
        assertEquals(R.string.files_restore, fileErrorHint(IllegalArgumentException("数据恢复未确认，不能修改候选文件")))
        assertEquals(R.string.files_size, fileErrorHint(IllegalArgumentException("传输文件超出大小上限")))
    }
}
