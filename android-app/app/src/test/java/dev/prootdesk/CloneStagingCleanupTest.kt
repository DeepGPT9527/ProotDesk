package dev.prootdesk

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloneStagingCleanupTest {
    @Test fun removesOnlyMatchingCloneEntriesAndDoesNotFollowSymlink() {
        val root = Files.createTempDirectory("clone-stage-test-").toFile()
        val owned = File(root, ".staging-clone-target-id-random")
        val other = File(root, ".staging-clone-other-id-random")
        assertTrue(owned.mkdir()); assertTrue(other.mkdir())
        File(owned, "partial").writeText("owned")
        File(other, "partial").writeText("keep")
        val alias = File(root, ".staging-clone-target-id-alias")
        Files.createSymbolicLink(alias.toPath(), other.toPath())

        CloneStagingCleanup.removeFor(root, "target-id")

        assertFalse(owned.exists())
        assertFalse(Files.exists(alias.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(other.isDirectory)
        assertTrue(File(other, "partial").readText() == "keep")
    }

    @Test fun acceptsAliasedParentButRejectsSymlinkedContainerRoot() {
        val parent = Files.createTempDirectory("clone-root-alias-test-").toFile()
        val realParent = File(parent, "real").apply { mkdir() }
        val realRoot = File(realParent, "containers").apply { mkdir() }
        val aliasParent = File(parent, "alias")
        Files.createSymbolicLink(aliasParent.toPath(), realParent.toPath())
        val staging = File(realRoot, ".staging-clone-valid-id-random").apply { mkdir() }
        File(staging, "partial").writeText("owned")

        CloneStagingCleanup.removeFor(File(aliasParent, "containers"), "valid-id")

        assertFalse(staging.exists())
        val rootLink = File(parent, "root-link")
        Files.createSymbolicLink(rootLink.toPath(), realRoot.toPath())
        assertFalse(runCatching { CloneStagingCleanup.removeFor(rootLink, "valid-id") }.isSuccess)
    }

    @Test fun rejectsUnsafeIdAndSymlinkedContainerRoot() {
        val parent = Files.createTempDirectory("clone-root-test-").toFile()
        val realRoot = File(parent, "containers").apply { mkdir() }
        val rootLink = File(parent, "link")
        Files.createSymbolicLink(rootLink.toPath(), realRoot.toPath())
        assertFalse(runCatching { CloneStagingCleanup.removeFor(rootLink, "valid-id") }.isSuccess)
        assertFalse(runCatching { CloneStagingCleanup.removeFor(realRoot, "../escape") }.isSuccess)
    }
}
