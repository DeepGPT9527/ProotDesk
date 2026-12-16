package dev.prootdesk

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.*
import org.junit.Test

class CloneStagingExternalLinkTest {
    @Test fun removesOwnedExternalSymlinkWithoutFollowingItsTarget() {
        val root = Files.createTempDirectory("clone-external-link").toFile()
        val outside = Files.createTempDirectory("clone-preserved-target").toFile()
        val link = File(root, ".staging-clone-owned-id-external")
        try {
            File(outside, "preserved").writeText("keep")
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            CloneStagingCleanup.removeFor(root, "owned-id")
            assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertEquals("keep", File(outside, "preserved").readText())
        } finally {
            Files.deleteIfExists(link.toPath())
            root.deleteRecursively(); outside.deleteRecursively()
        }
    }
}
