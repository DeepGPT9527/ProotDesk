package dev.prootdesk

import org.junit.Assert.assertEquals
import org.junit.Test

class UpgradeUiInputTest {
    @Test fun latestIsDefaultInsteadOfReusingBetaTag() {
        assertEquals("alpine:latest", suggestedUpgradeReference("alpine:beta"))
        assertEquals("team/app:latest", suggestedUpgradeReference("team/app:fork-build"))
    }
    @Test fun registryPortIsNotMistakenForAnImageTag() {
        assertEquals("registry.example:5000/team/app:latest", suggestedUpgradeReference("registry.example:5000/team/app"))
        assertEquals("registry.example:5000/team/app:latest", suggestedUpgradeReference("registry.example:5000/team/app:beta"))
    }
    @Test fun digestPinIsReplacedByLatestSuggestion() {
        assertEquals("ghcr.io/team/app:latest", suggestedUpgradeReference("ghcr.io/team/app@sha256:abcd"))
        assertEquals("alpine:latest", suggestedUpgradeReference("alpine"))
    }
}
