package dev.prootdesk

import java.io.File
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

/** Copies real fixture bytes without following symbolic links or publishing hardlinks. */
internal fun copyFixture(source: File, destination: File) {
    require(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
    destination.parentFile!!.mkdirs()
    if (Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        Files.copy(source.toPath(), destination.toPath()); return
    }
    require(Files.isDirectory(source.toPath(), LinkOption.NOFOLLOW_LINKS))
    Files.walkFileTree(source.toPath(), object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.createDirectory(destination.toPath().resolve(source.toPath().relativize(dir)))
            return FileVisitResult.CONTINUE
        }
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            val target = destination.toPath().resolve(source.toPath().relativize(file))
            if (Files.isSymbolicLink(file)) Files.createSymbolicLink(target, Files.readSymbolicLink(file))
            else { require(attrs.isRegularFile); Files.copy(file, target) }
            return FileVisitResult.CONTINUE
        }
    })
}
