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
}
