package dev.prootdesk

import org.junit.Assert.*
import org.junit.Test

class ImageReferenceCopyTest {
    @Test fun copiesCompleteReferenceRatherThanAnEllipsizedDisplay() {
        val reference = "registry.example.com/" + "very-long-namespace/".repeat(100) +
            "image@sha256:" + "a".repeat(64)
        val writes = mutableListOf<String>()
        assertTrue(copyImageReference(reference) { writes.add(it) }.isSuccess)
        assertEquals(listOf(reference), writes)
    }

    @Test fun preservesOriginalCaseWhitespaceAndUnicode() {
        val reference = " Registry.Example/镜像:Latest "
        var copied: String? = null
        assertTrue(copyImageReference(reference) { copied = it }.isSuccess)
        assertEquals(reference, copied)
    }

    @Test fun reportsFailureWithoutRetryingOrSubstitutingTheReference() {
        val failure = IllegalStateException("clipboard unavailable")
        var attempts = 0
        val result = copyImageReference("registry/image:tag") {
            attempts++
            throw failure
        }
        assertEquals(1, attempts)
        assertSame(failure, result.exceptionOrNull())
    }
}
