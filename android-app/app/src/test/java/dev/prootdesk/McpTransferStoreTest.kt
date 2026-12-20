package dev.prootdesk

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class McpTransferStoreTest {
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private inline fun fixture(action: (McpTransferStore) -> Unit) { val root = FilesForMcpTests.temp(); try { action(McpTransferStore(File(root, "transfers"))) } finally { FilesForMcpTests.clean(root) } }
    private fun rejects(action: () -> Unit) { try { action(); fail("Must reject") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {} }
    @Test fun exactOffsetAndDigestUploadIsReadableOnlyAfterSeal() = fixture { store ->
        val bytes = "synthetic image archive".toByteArray(); val id = store.beginUpload(bytes.size.toLong(), sha(bytes)).getString("transferId")
        store.append(id, 0, Base64.getEncoder().encodeToString(bytes))
        rejects { store.append(id, 0, Base64.getEncoder().encodeToString(bytes)) }
        store.sealForImport(id).use { assertArrayEquals(bytes, it.readBytes()) }
        store.complete(id, "fixture-image-id"); assertEquals("DONE", store.status(id).getString("state")); assertEquals("fixture-image-id", store.status(id).getString("imageId"))
    }
    @Test fun incompleteAndWrongDigestNeverExposeInput() = fixture { store ->
        val bytes = "fixture".toByteArray(); val id = store.beginUpload(10, sha(bytes)).getString("transferId")
        store.append(id, 0, Base64.getEncoder().encodeToString(bytes)); rejects { store.sealForImport(id) }
        val bad = store.beginUpload(bytes.size.toLong(), "0".repeat(64)).getString("transferId")
        store.append(bad, 0, Base64.getEncoder().encodeToString(bytes)); rejects { store.sealForImport(bad) }
        assertEquals("UPLOADING", store.status(id).getString("state"))
        assertEquals("FAILED", store.status(bad).getString("state"))
        rejects { store.sealForImport(bad) }
        rejects { store.append(bad, 0, Base64.getEncoder().encodeToString(bytes)) }
    }
    @Test fun failedTransferReleasesQuotaAndSlotsWhileStatusRemainsAvailable() = fixture { store ->
        repeat(5) {
            val id = store.beginExport().getString("transferId")
            store.failed(id)
            assertEquals("FAILED", store.status(id).getString("state"))
        }
        store.beginExport(); store.beginExport()
        rejects { store.beginUpload(1, "0".repeat(64)) }
    }
    @Test fun missingArchiveDuringSealOrExportDoesNotLeaveTransferInProgress() {
        val root = FilesForMcpTests.temp()
        try {
            val directory = File(root, "transfers")
            val store = McpTransferStore(directory)
            val upload = store.beginUpload(0, sha(byteArrayOf())).getString("transferId")
            assertTrue(File(directory, "$upload.part").delete())
            rejects { store.sealForImport(upload) }
            assertEquals("FAILED", store.status(upload).getString("state"))
            val export = store.beginExport().getString("transferId")
            assertTrue(File(directory, "$export.part").delete())
            assertTrue(runCatching { store.exportOutput(export) }.isFailure)
            assertEquals("FAILED", store.status(export).getString("state"))
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally { FilesForMcpTests.clean(root) }
    }
    @Test fun digestFailureDropsStagedBytesAndLateCompletionCannotReviveIt() = fixture { store ->
        val id = store.beginUpload(1, "0".repeat(64)).getString("transferId")
        store.append(id, 0, "AQ==")
        rejects { store.sealForImport(id) }
        store.complete(id, "unexpected")
        assertEquals("FAILED", store.status(id).getString("state"))
        assertTrue(store.status(id).isNull("imageId"))
        store.beginExport(); store.beginExport()
    }
    @Test fun chunkAndDeclaredSizeBounds() = fixture { store ->
        val id = store.beginUpload(1, "0".repeat(64)).getString("transferId")
        rejects { store.append(id, 0, "!") }; rejects { store.append(id, 0, Base64.getEncoder().encodeToString(byteArrayOf(1, 2))) }
        rejects { store.append(id, 0, Base64.getEncoder().encodeToString(ByteArray(MCP_TRANSFER_CHUNK + 1))) }
        rejects { store.beginUpload(MCP_TRANSFER_MAX + 1, "0".repeat(64)) }
    }
    @Test fun exportPublishesOnlyCompleteArchiveAndReadsChunks() = fixture { store ->
        val id = store.beginExport().getString("transferId"); val bytes = "complete synthetic archive".toByteArray()
        rejects { store.read(id, 0, 8) }
        store.exportOutput(id).use { it.write(bytes) }; store.complete(id)
        val first = store.read(id, 0, 8); assertArrayEquals(bytes.copyOf(8), Base64.getDecoder().decode(first.getString("dataBase64"))); assertFalse(first.getBoolean("eof"))
        val rest = store.read(id, 8, 256); assertTrue(rest.getBoolean("eof")); assertEquals(sha(bytes), store.status(id).getString("sha256"))
    }
    @Test fun handlesNeverAcceptHostPathOrUri() = fixture { store ->
        for (id in listOf("/etc/passwd", "../auth.json", "content://fixture/doc", "file:///tmp/example")) rejects { store.status(id) }
    }
    @Test fun totalQuotaAndHandleCountAreBounded() = fixture { store ->
        store.beginExport(); store.beginExport(); rejects { store.beginUpload(1, "0".repeat(64)) }
        store.closeAll()
        repeat(4) { store.beginUpload(0, sha(byteArrayOf())) }; rejects { store.beginUpload(0, sha(byteArrayOf())) }
    }
    @Test fun ttlExpiresOnlyOwnTransfers() {
        val root = FilesForMcpTests.temp(); var clock = 0L
        try { val store = McpTransferStore(File(root, "transfers")) { clock }; val id = store.beginUpload(1, "0".repeat(64)).getString("transferId"); clock = MCP_TRANSFER_TTL_MS + 1; store.expire(); rejects { store.status(id) }; assertTrue(File(root, "transfers").listFiles()!!.isEmpty()) }
        finally { FilesForMcpTests.clean(root) }
    }
    @Test fun closeAllCancelsJobClosesStreamAndDeletesTemporaryFiles() = fixture { store ->
        val id = store.beginExport().getString("transferId"); val stream = store.exportOutput(id); val job = kotlinx.coroutines.Job(); store.attachJob(id, job)
        store.closeAll(); assertTrue(job.isCancelled); rejects { store.status(id) }
        rejects { stream.write(byteArrayOf(1)) }
    }
    @Test fun failedFileDeletionStillInvalidatesEveryTransferAndCancelsAllJobs() {
        val root = FilesForMcpTests.temp()
        try {
            val directory = File(root, "transfers")
            val store = McpTransferStore(directory)
            val first = store.beginExport().getString("transferId")
            val second = store.beginExport().getString("transferId")
            val firstJob = kotlinx.coroutines.Job()
            val secondJob = kotlinx.coroutines.Job()
            store.attachJob(first, firstJob)
            store.attachJob(second, secondJob)
            val file = File(directory, "$first.part")
            assertTrue(file.delete())
            assertTrue(file.mkdir())
            File(file, "unrelated").writeText("private")
            assertThrows(java.io.IOException::class.java) { store.closeAll() }
            assertTrue(firstJob.isCancelled)
            assertTrue(secondJob.isCancelled)
            assertEquals(0, store.activeJobs())
            rejects { store.status(first) }
            rejects { store.status(second) }
            assertTrue(File(file, "unrelated").isFile)
            assertFalse(File(directory, "$second.part").exists())
            store.beginExport()
        } finally { FilesForMcpTests.clean(root) }
    }
    @Test fun backupProgressIsStageLocalAndNeverPublishesIncompleteBytes() = fixture { store ->
        val id = store.beginExport().getString("transferId")
        store.report(id, ContainerTransferProgress("pack", 75))
        assertTrue(store.status(id).isNull("stageTotalBytes"))
        store.report(id, ContainerTransferProgress("write", 8, 75))
        store.report(id, ContainerTransferProgress("pack", 100))
        store.report(id, ContainerTransferProgress("write", 2, 75))
        val status = store.status(id)
        assertEquals("write", status.getString("stage"))
        assertEquals(8L, status.getLong("stageBytes"))
        assertEquals(75L, status.getLong("stageTotalBytes"))
        assertEquals(0, status.getInt("size"))
        rejects { store.read(id, 0, 1) }
        store.failed(id, IllegalStateException("private", MappingSourceUnavailable("private path")))
        val failure = store.status(id)
        assertTrue(failure.getString("error").contains("Edit configuration"))
        assertFalse(failure.toString().contains("private"))
        store.complete(id)
        assertEquals("FAILED", store.status(id).getString("state"))
    }

    @Test fun publishedContainerSurvivesTimeoutOrLateProgress() = fixture { store ->
        val data = "archive".toByteArray()
        val id = store.beginUpload(data.size.toLong(), sha(data)).getString("transferId")
        store.append(id, 0, Base64.getEncoder().encodeToString(data))
        store.sealForImport(id).close()
        store.report(id, ContainerTransferProgress("unpack", 7, 7))
        store.report(id, ContainerTransferProgress("publish", 0))
        store.complete(id, containerId = "restored")
        store.failed(id)
        store.complete(id, "wrong")
        store.report(id, ContainerTransferProgress("read", 9))
        val status = store.status(id)
        assertEquals("DONE", status.getString("state"))
        assertEquals("restored", status.getString("containerId"))
        assertTrue(status.isNull("imageId"))
        assertTrue(status.isNull("error"))
        assertEquals("publish", status.getString("stage"))
    }

    @Test fun diskAndPermissionFailuresShowAdviceWithoutArchivePaths() = fixture { store ->
        for ((message, hint) in listOf("ENOSPC" to "storage", "permission denied" to "access")) {
            val id = store.beginExport().getString("transferId")
            store.failed(id, browserFileFailure("/private/file $message"))
            val text = store.status(id).getString("error")
            assertTrue(text.contains(hint))
            assertFalse(text.contains("/private"))
        }
    }
    @Test fun oversizeBackupSuggestsLocalPickerAndReleasesSlot() = fixture { store ->
        val id = store.beginExport().getString("transferId")
        store.failed(id, ArchiveSizeExceeded())
        assertTrue(store.status(id).getString("error").contains("512 MiB"))
        store.beginExport()
        store.beginExport()
        Unit
    }
}
