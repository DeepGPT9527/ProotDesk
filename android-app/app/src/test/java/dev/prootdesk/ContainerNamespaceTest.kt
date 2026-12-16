package dev.prootdesk

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ContainerNamespaceTest {
    @get:Rule val temp = TemporaryFolder()
    private fun executable(file: File) { file.parentFile!!.mkdirs(); file.writeText("owned shell"); check(file.setExecutable(true, false)) }
    @Test fun absoluteGuestLinksResolveInsideGuestAndNeverUseExistingHostExecutable() {
        val root = temp.newFolder(); File(root, "bin").mkdir(); Files.createSymbolicLink(File(root, "bin/sh").toPath(), Path.of("/usr/bin/owned"))
        val namespace = ContainerNamespace(root.canonicalFile, emptyList())
        assertTrue(runCatching { namespace.requireShell("/bin/sh") }.isFailure)
        executable(File(root, "usr/bin/owned")); assertEquals("/bin/sh", namespace.requireShell("/bin/sh"))
        val outside = temp.newFolder(); executable(File(outside, "real")); Files.createSymbolicLink(File(root, "bin/escape").toPath(), File(outside, "real").toPath())
        assertTrue(runCatching { namespace.requireShell("/bin/escape") }.isFailure)
    }
    @Test fun relativeLinksDotDotAndDirectoryLinksStayInGuestRoot() {
        val root = temp.newFolder(); executable(File(root, "usr/bin/sh"))
        Files.createSymbolicLink(File(root, "bin").toPath(), Path.of("usr/bin"))
        Files.createSymbolicLink(File(root, "usr/bin/shell").toPath(), Path.of("../bin/sh"))
        val namespace = ContainerNamespace(root.canonicalFile, emptyList())
        assertEquals("/bin/sh", namespace.requireShell("/bin/sh")); assertEquals("/usr/bin/shell", namespace.requireShell("/usr/bin/shell"))
    }
    @Test fun fileMountShellAndDirectoryMountUseTypedValidatedSourceNotHiddenRootfs() {
        val root = temp.newFolder(); val shell = temp.newFile(); executable(shell)
        val directory = temp.newFolder(); executable(File(directory, "sh"))
        val namespace = ContainerNamespace(root.canonicalFile, listOf(FileMount(shell.canonicalFile, "/bin/sh", MountKind.FILE), FileMount(directory.canonicalFile, "/tools", MountKind.DIRECTORY)))
        assertEquals("/bin/sh", namespace.requireShell("/bin/sh")); assertEquals("/tools/sh", namespace.requireShell("/tools/sh"))
        assertTrue(runCatching { namespace.requireShell("/bin/sh/child") }.isFailure)
        assertTrue(runCatching { namespace.requireMutation("/bin/sh") }.isFailure)
        assertEquals("/bin/sh", namespace.requireMutation("/bin/sh", protectMountRoots = false))
    }
    @Test fun wrongSourceTypesAndLinkedNamespaceRootAreRejected() {
        val root = temp.newFolder(); val file = temp.newFile(); val directory = temp.newFolder()
        assertTrue(runCatching { ContainerNamespace(root.canonicalFile, listOf(FileMount(file.canonicalFile, "/data", MountKind.DIRECTORY))) }.isFailure)
        assertTrue(runCatching { ContainerNamespace(root.canonicalFile, listOf(FileMount(directory.canonicalFile, "/config", MountKind.FILE))) }.isFailure)
        val alias = File(temp.newFolder(), "alias"); Files.createSymbolicLink(alias.toPath(), root.toPath())
        assertTrue(runCatching { ContainerNamespace(alias, emptyList()) }.isFailure)
    }
    @Test fun guestPathsRejectVirtualUpwardNulAndNonAbsoluteAndNormalizeOnlySafeDots() {
        for (path in listOf("relative", "/../escape", "/a/../b", "/proc/self/exe", "/dev/null", "/sys", "/bad\u0000name", "/bad\nname"))
            assertTrue(path, runCatching { ContainerNamespace.guestPath(path) }.isFailure)
        assertEquals("/etc/config", ContainerNamespace.guestPath("//etc/./config/"))
    }
    @Test fun namespaceManifestContainsCanonicalSourcesTypedKindsAndGuestTargetsOnly() {
        val root = temp.newFolder(); val directory = temp.newFolder()
        val value = ContainerNamespace(root.canonicalFile, listOf(FileMount(directory.canonicalFile, "/data", MountKind.DIRECTORY))).json()
        assertEquals(root.canonicalPath, value.getString("rootfs")); val mount = value.getJSONArray("mounts").getJSONObject(0)
        assertEquals("directory", mount.getString("kind")); assertEquals(directory.canonicalPath, mount.getString("source")); assertEquals("/data", mount.getString("target"))
    }
}
