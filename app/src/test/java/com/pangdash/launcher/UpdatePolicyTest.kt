package com.pangdash.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {
    private val policy = UpdatePolicy("rakamartha/headunit-launcher")
    private val release = "https://github.com/rakamartha/headunit-launcher/releases/download/v1.4-b163/PangDash-Headunit-Launcher.apk"

    @Test fun officialReleaseAndCdnRedirectAreAllowed() {
        assertTrue(policy.isAllowedReleaseUrl(release))
        assertTrue(policy.isAllowedDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset/123/456?sig=abc"))
        assertFalse(policy.isAllowedReleaseUrl("https://release-assets.githubusercontent.com/anything.apk"))
    }

    @Test fun otherRepositoriesAndLookalikeHostsAreRejected() {
        assertFalse(policy.isAllowedReleaseUrl(release.replace("rakamartha", "other-owner")))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("headunit-launcher", "app-headunit")))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("github.com", "github.com.evil.example")))
        assertFalse(policy.isAllowedDownloadUrl("https://untrusted.githubusercontent.com/payload.apk"))
        assertFalse(policy.isAllowedDownloadUrl("https://release-assets.githubusercontent.com.evil.example/payload.apk"))
    }

    @Test fun downgradeCredentialsPortsAndTraversalAreRejected() {
        assertFalse(policy.isAllowedReleaseUrl(release.replace("https:", "http:")))
        assertFalse(policy.isAllowedDownloadUrl("http://release-assets.githubusercontent.com/payload.apk"))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("github.com", "user:pass@github.com")))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("github.com", "github.com:444")))
        assertFalse(policy.isAllowedReleaseUrl("$release#fragment"))
        assertFalse(policy.isAllowedReleaseUrl("$release?redirect=other"))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("v1.4-b163", "..")))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("v1.4-b163", "%2e%2e")))
        assertFalse(policy.isAllowedReleaseUrl(release.replace("v1.4-b163", "v1.4-b163%2fother")))
    }

    @Test fun compiledForkUsesOnlyItsOwnRepository() {
        val fork = UpdatePolicy("example/pangdash")
        assertFalse(fork.isAllowedReleaseUrl(release))
        assertTrue(fork.isAllowedReleaseUrl(release.replace("rakamartha/headunit-launcher", "example/pangdash")))
    }

    @Test fun checksumIsMandatoryAndExact() {
        assertTrue(UpdatePolicy.isValidSha256("a1".repeat(32)))
        assertFalse(UpdatePolicy.isValidSha256(""))
        assertFalse(UpdatePolicy.isValidSha256("a".repeat(63)))
        assertFalse(UpdatePolicy.isValidSha256("z".repeat(64)))
    }

    @Test fun sameSignerCannotAuthorizeAnotherAppOrDowngrade() {
        assertTrue(UpdatePolicy.isNewerOwnPackage("com.pangdash.launcher", 162, "com.pangdash.launcher", 163))
        assertFalse(UpdatePolicy.isNewerOwnPackage("com.pangdash.launcher", 162, "com.panglink.companion", 999))
        assertFalse(UpdatePolicy.isNewerOwnPackage("com.pangdash.launcher", 162, "com.pangdash.launcher", 161))
        assertFalse(UpdatePolicy.isNewerOwnPackage("com.pangdash.launcher", 162, "com.pangdash.launcher", 162))
    }

    @Test fun nativeBridgePageCannotBeReplacedWithRemoteOrInlineContent() {
        assertTrue(UpdatePolicy.isTrustedAppPage("file:///android_asset/index.html"))
        assertTrue(UpdatePolicy.isTrustedAppPage("file:///android_asset/index.html#settings"))
        assertFalse(UpdatePolicy.isTrustedAppPage("file:///sdcard/index.html"))
        assertFalse(UpdatePolicy.isTrustedAppPage("file://untrusted/android_asset/index.html"))
        assertFalse(UpdatePolicy.isTrustedAppPage("data:text/html,<script>alert(1)</script>"))
        assertFalse(UpdatePolicy.isTrustedAppPage("https://example.com/index.html"))
        assertFalse(UpdatePolicy.isTrustedAppPage("about:blank"))
    }
}
