package dev.prootdesk

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ImageLocalMetadataTest {
    @Test fun legacyObjectsStayUnknownWithoutUsingDirectoryTime() {
        val dir = Files.createTempDirectory("image-legacy").toFile()
        try { assertEquals(ImageLocalMetadata(), ImageLocalMetadata.read(dir)) } finally { dir.deleteRecursively() }
    }
    @Test fun recoveredCommitCanRecordSizeWithoutInventingAdditionTime() {
        val dir = Files.createTempDirectory("image-recovered-facts").toFile()
        try {
            ImageLocalMetadata.record(dir, downloadBytes = 42, now = null)
            assertEquals(ImageLocalMetadata(null, 42), ImageLocalMetadata.read(dir))
        } finally { dir.deleteRecursively() }
    }

    @Test fun commitPersistsIndependentFactsAndDoesNotResetAdditionTime() {
        val dir = Files.createTempDirectory("image-facts").toFile()
        try {
            ImageLocalMetadata.record(dir, 42, 1000)
            ImageLocalMetadata.record(dir, 99, 2000)
            assertEquals(ImageLocalMetadata(1000, 42), ImageLocalMetadata.read(dir))
            val stored = File(dir, ".local-image.json")
            stored.writeText(JSONObject(stored.readText()).put("future", true).toString())
            ImageLocalMetadata.record(dir, null, 3000)
            assertTrue(JSONObject(stored.readText()).getBoolean("future"))
        } finally { dir.deleteRecursively() }
    }
    @Test fun importsHaveUnknownDownloadSizeAndKnownZeroIsPreserved() {
        val dir = Files.createTempDirectory("image-import-facts").toFile()
        try {
            ImageLocalMetadata.record(dir, now = 1000)
            assertNull(ImageLocalMetadata.read(dir).downloadBytes)
            ImageLocalMetadata.record(dir, 0, 2000)
            assertEquals(ImageLocalMetadata(1000, 0), ImageLocalMetadata.read(dir))
        } finally { dir.deleteRecursively() }
    }
    @Test fun corruptOrSymlinkedMetadataIsNotOverwrittenOrFollowed() {
        val dir = Files.createTempDirectory("image-corrupt-facts").toFile()
        val outside = File.createTempFile("outside-image-facts", ".json")
        try {
            val file = File(dir, ".local-image.json")
            file.writeText("broken")
            assertTrue(runCatching { ImageLocalMetadata.record(dir, 42, 1000) }.isFailure)
            assertEquals("broken", file.readText())
            assertTrue(file.delete())
            outside.writeText("keep")
            Files.createSymbolicLink(file.toPath(), outside.toPath())
            assertEquals(ImageLocalMetadata(readable = false), ImageLocalMetadata.read(dir))
            assertTrue(runCatching { ImageLocalMetadata.record(dir, 42, 1000) }.isFailure)
            assertEquals("keep", outside.readText())
            Files.delete(file.toPath())
        } finally { dir.deleteRecursively(); outside.delete() }
    }
    @Test fun timestampAndDownloadSortsKeepUnknownLastInEitherDirection() {
        val unknown = ImageRecord("unknown", "a", "digest")
        val first = unknown.copy(id = "first", addedAt = 10, downloadBytes = 0)
        val last = unknown.copy(id = "last", addedAt = 20, downloadBytes = 30)
        val input = listOf(unknown, last, first)
        assertEquals(listOf(first, last, unknown), sortHomeImages(input, HomeImageSort.ADDED_ASC))
        assertEquals(listOf(last, first, unknown), sortHomeImages(input, HomeImageSort.ADDED_DESC))
        assertEquals(listOf(first, last, unknown), sortHomeImages(input, HomeImageSort.DOWNLOAD_ASC))
        assertEquals(listOf(last, first, unknown), sortHomeImages(input, HomeImageSort.DOWNLOAD_DESC))
    }
    @Test fun thousandImagesFilterAndSortWithoutChangingIdentity() {
        val input = (0 until 1000).map { ImageRecord("id-$it", "repo/image:${it % 10}", "sha256:$it", addedAt = it.toLong()) }
        val selected = filterHomeImages(sortHomeImages(input, HomeImageSort.ADDED_DESC), "repo/image:7")
        assertEquals(100, selected.size)
        assertEquals("id-997", selected.first().id)
        assertEquals(1000, input.size)
    }
}
