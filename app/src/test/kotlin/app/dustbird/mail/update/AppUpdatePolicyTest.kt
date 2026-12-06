package app.dustbird.mail.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePolicyTest {
    @Test
    fun versionComparisonHandlesMultiDigitNumbersAndRejectsInvalidStrings() {
        assertTrue(AppUpdatePolicy.isNewer("0.3.0", "0.4.0"))
        assertTrue(AppUpdatePolicy.isNewer("0.3.0", "v0.10.0"))
        assertTrue(AppUpdatePolicy.isNewer("0.3.0", "1.0.0"))
        assertFalse(AppUpdatePolicy.isNewer("0.3.0", "0.3.0"))
        assertFalse(AppUpdatePolicy.isNewer("0.3.0", "0.2.9"))
        assertFalse(AppUpdatePolicy.isNewer("0.3.0", "0.4.0-rc1"))
        assertFalse(AppUpdatePolicy.isNewer("0.3.0", ""))
        assertEquals("0.4.1", AppUpdatePolicy.normalizeVersion("v0.4.1"))
    }

    @Test
    fun urlAllowlistPermitsOnlyOfficialGithubHttpsHosts() {
        assertTrue(AppUpdatePolicy.isAllowedUrl("https://api.github.com/repos/yldst-dev/dustbird-mail/releases/latest"))
        assertTrue(AppUpdatePolicy.isAllowedUrl("https://github.com/yldst-dev/dustbird-mail/releases/download/v0.4.0/dustbird-mail-0.4.0.apk"))
        assertTrue(AppUpdatePolicy.isAllowedUrl("https://release-assets.githubusercontent.com/some/path.apk"))
        assertTrue(AppUpdatePolicy.isAllowedUrl("https://objects.githubusercontent.com/some/path.apk"))
        assertFalse(AppUpdatePolicy.isAllowedUrl("http://github.com/yldst-dev/dustbird-mail/releases/download/v0.4.0/app.apk"))
        assertFalse(AppUpdatePolicy.isAllowedUrl("https://evilgithub.com/app.apk"))
        assertFalse(AppUpdatePolicy.isAllowedUrl("https://github.com.evil.example/app.apk"))
        assertFalse(AppUpdatePolicy.isAllowedUrl("https://user@github.com/app.apk"))
    }

    @Test
    fun digestParserAcceptsOnlyValidSha256Values() {
        val hex = "b54b9169cb944bf0424cecd049133f8bc786780108392f906344df389739e708"
        assertEquals(hex, AppUpdatePolicy.parseDigest("sha256:${hex.uppercase()}"))
        assertNull(AppUpdatePolicy.parseDigest("sha1:$hex"))
        assertNull(AppUpdatePolicy.parseDigest("sha256:short"))
        assertNull(AppUpdatePolicy.parseDigest(null))
    }

    @Test
    fun parseReleaseSkipsDraftsPrereleasesAndUnsafeAssetsAndTrimsEnglishTail() {
        val goodAsset = ReleaseAsset(
            name = "dustbird-mail-0.4.0.apk",
            downloadUrl = "https://github.com/yldst-dev/dustbird-mail/releases/download/v0.4.0/dustbird-mail-0.4.0.apk",
            size = 35_000_000L,
            digest = "sha256:b54b9169cb944bf0424cecd049133f8bc786780108392f906344df389739e708",
        )
        val badAsset = ReleaseAsset(
            name = "dustbird-mail-0.4.0.apk",
            downloadUrl = "https://attacker.example/evil.apk",
            size = 1000L,
            digest = null,
        )

        val release = AppUpdatePolicy.parseRelease(
            tagName = "v0.4.0",
            name = "Dustbird 0.4.0",
            body = "한국어 변경 내역\n---\nEnglish notes",
            draft = false,
            prerelease = false,
            assets = listOf(badAsset, goodAsset),
        )
        assertNotNull(release)
        assertEquals("0.4.0", release!!.version)
        assertEquals("한국어 변경 내역", release.notes)
        assertEquals(goodAsset.downloadUrl, release.apkUrl)
        assertEquals("b54b9169cb944bf0424cecd049133f8bc786780108392f906344df389739e708", release.sha256)

        assertNull(AppUpdatePolicy.parseRelease("v0.4.0", "Draft", "", draft = true, prerelease = false, assets = listOf(goodAsset)))
        assertNull(AppUpdatePolicy.parseRelease("v0.4.0", "Pre", "", draft = false, prerelease = true, assets = listOf(goodAsset)))
        assertNull(AppUpdatePolicy.parseRelease("v0.4.0", "NoApk", "", draft = false, prerelease = false, assets = listOf(badAsset)))
    }
}
