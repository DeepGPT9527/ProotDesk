package dev.prootdesk

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

class SafeFilesTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun nestedSymlinkDoesNotDeleteOutsideTarget() {
        val root = temp.newFolder("root")
        val outside = temp.newFolder("outside")
        val keep = File(outside, "keep").apply { writeText("safe") }
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        File(root, "normal").writeText("remove")
        SafeFiles.deleteTree(root)
        assertFalse(root.exists()); assertEquals("safe", keep.readText())
    }
    @Test fun rootSymlinkIsRemovedWithoutFollowingIt() {
        val outside = temp.newFolder("outside")
        val keep = File(outside, "keep").apply { writeText("safe") }
        val link = File(temp.root, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        SafeFiles.deleteTree(link)
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("safe", keep.readText())
    }
    @Test fun danglingSymlinkIsRemoved() {
        val link = File(temp.root, "dangling")
        Files.createSymbolicLink(link.toPath(), File(temp.root, "missing").toPath())
        SafeFiles.deleteTree(link)
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
    @Test fun deletingMissingTreeIsIdempotent() {
        val root = temp.newFolder("root"); File(root, "file").writeText("data")
        SafeFiles.deleteTree(root); SafeFiles.deleteTree(root)
        assertFalse(root.exists())
    }
    @Test fun readOnlyImageDirectoryContainingJsonCanBeDeleted() {
        val root = temp.newFolder("root"); val data = File(root, "app/data").apply { mkdirs() }
        val json = File(data, "123.json").apply { writeText("{\"data\":1}") }
        Files.setPosixFilePermissions(json.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))
        Files.setPosixFilePermissions(data.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"))
        SafeFiles.deleteTree(root)
        assertFalse(root.exists())
    }
    @Test fun inaccessibleNestedDirectoryIsRepairedWithoutFollowingLinks() {
        val root = temp.newFolder("root"); val inner = File(root, "locked").apply { mkdir() }
        val outside = temp.newFolder("outside"); val keep = File(outside, "keep").apply { writeText("safe") }
        val original = Files.getPosixFilePermissions(outside.toPath())
        Files.createSymbolicLink(File(inner, "outside").toPath(), outside.toPath())
        File(inner, "data").writeText("remove")
        Files.setPosixFilePermissions(inner.toPath(), emptySet())
        SafeFiles.deleteTree(root)
        assertFalse(root.exists()); assertEquals("safe", keep.readText()); assertEquals(original, Files.getPosixFilePermissions(outside.toPath()))
    }
    @Test fun readonlyRootAndFileAreDeleted() {
        val root = temp.newFolder("root"); File(root, "data").writeText("remove")
        Files.setPosixFilePermissions(root.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"))
        SafeFiles.deleteTree(root); assertFalse(root.exists())
        val file = File(temp.root, "single.json").apply { writeText("remove") }
        Files.setPosixFilePermissions(file.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))
        SafeFiles.deleteTree(file); assertFalse(file.exists())
    }
}
