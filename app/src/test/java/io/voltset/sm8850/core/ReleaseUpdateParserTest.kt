package io.voltset.sm8850.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseUpdateParserTest {
    @Test
    fun compareSemVerHandlesPrefixesSuffixesPrereleasesAndMissingParts() {
        assertTrue(ReleaseUpdateParser.compareSemVer("v0.6.13", "0.6.12") > 0)
        assertEquals(0, ReleaseUpdateParser.compareSemVer("v0.6.12", "0.6.12 (KSU WebUI)"))
        assertTrue(ReleaseUpdateParser.compareSemVer("v0.6.12", "v0.6.12-beta.1") > 0)
        assertTrue(ReleaseUpdateParser.compareSemVer("0.6.12-beta.10", "0.6.12-beta.2") > 0)
        assertTrue(ReleaseUpdateParser.compareSemVer("0.6.12-alpha", "0.6.12-beta") < 0)
        assertEquals(0, ReleaseUpdateParser.compareSemVer("1.2", "1.2.0"))
        assertEquals(0, ReleaseUpdateParser.compareSemVer("0.6.12+build.1", "0.6.12+build.9"))
        assertTrue(ReleaseUpdateParser.compareSemVer("0.6.11", "0.6.12") < 0)
        assertNull(ReleaseUpdateParser.normalizeVersion("__VOLTSET_VERSION__"))
    }

    @Test
    fun isTrustedReleaseUrlEnforcesHttpsAndGitHubAllowlist() {
        assertTrue(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13",
            ),
        )
        assertTrue(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-0.6.13.apk",
            ),
        )
        assertTrue(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-2e65be/123?X-Amz=abc",
            ),
        )
        assertTrue(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/123",
            ),
        )

        assertFalse(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "http://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13",
            ),
        )
        assertFalse(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://github.com/evil-org/VoltSet/releases/download/v0.6.13/VoltSet.apk",
            ),
        )
        assertFalse(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://evil.example.com/VoltSet-0.6.13.apk",
            ),
        )
        assertFalse(
            ReleaseUpdateParser.isTrustedReleaseUrl(
                "https://user:pass@github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13",
            ),
        )
        assertFalse(ReleaseUpdateParser.isTrustedReleaseUrl("javascript:alert(1)"))
    }

    @Test
    fun parseGitHubReleaseExtractsVerifiedAssetsAndRejectsUntrustedOrDrafts() {
        val digestApk = "5236fcdfcd794431af673f955d444d157efac166d6f9d933e3e42fd20f4ddbb8"
        val digestZip = "667a61fab4b8fc4e884835f511d8fb1fe331a11b3cadfd3b87e44bb26bd740b9"
        val json = """
            {
              "tag_name": "v0.6.13",
              "name": "VoltSet v0.6.13",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-25T10:00:00Z",
              "html_url": "https://github.com/rfj53005-gif/VoltSet/releases/tag/v0.6.13",
              "body": "## \u66f4\u65b0\n- \u4fee\u590d bug\n- \u652f\u6301\u68c0\u67e5\u66f4\u65b0",
              "assets": [
                {
                  "name": "evil.apk",
                  "browser_download_url": "https://evil.example.com/evil.apk",
                  "size": 100
                },
                {
                  "name": "VoltSet-0.6.13.apk",
                  "browser_download_url": "https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-0.6.13.apk",
                  "size": 3499122,
                  "digest": "sha256:${digestApk.uppercase()}"
                },
                {
                  "name": "VoltSet-KSU-v0.6.13.zip",
                  "browser_download_url": "https://github.com/rfj53005-gif/VoltSet/releases/download/v0.6.13/VoltSet-KSU-v0.6.13.zip",
                  "size": 909366,
                  "digest": "sha256:$digestZip"
                }
              ]
            }
        """.trimIndent()

        val newer = ReleaseUpdateParser.parseGitHubRelease(json, "0.6.12")
        assertTrue(newer.hasUpdate)
        assertEquals("v0.6.13", newer.tagName)
        assertEquals("0.6.13", newer.versionName)
        assertEquals("## 更新\n- 修复 bug\n- 支持检查更新", newer.body)
        assertNotNull(newer.apkAsset)
        assertEquals("VoltSet-0.6.13.apk", newer.apkAsset?.name)
        assertEquals(3499122L, newer.apkAsset?.sizeBytes)
        assertEquals(digestApk, newer.apkAsset?.sha256)
        assertEquals("VoltSet-KSU-v0.6.13.zip", newer.ksuZipAsset?.name)
        assertEquals(digestZip, newer.ksuZipAsset?.sha256)

        val same = ReleaseUpdateParser.parseGitHubRelease(json, "0.6.13")
        assertFalse(same.hasUpdate)

        val older = ReleaseUpdateParser.parseGitHubRelease(json, "0.7.0")
        assertFalse(older.hasUpdate)

        val placeholder = ReleaseUpdateParser.parseGitHubRelease(json, "__VOLTSET_VERSION__ (KSU WebUI)")
        assertFalse(placeholder.hasUpdate)

        val draftErr = runCatching {
            ReleaseUpdateParser.parseGitHubRelease("""{"tag_name":"v0.6.13","draft":true}""", "0.6.12")
        }.exceptionOrNull()
        assertTrue(draftErr is IllegalArgumentException)

        val preErr = runCatching {
            ReleaseUpdateParser.parseGitHubRelease("""{"tag_name":"v0.6.13-rc1","prerelease":true}""", "0.6.12")
        }.exceptionOrNull()
        assertTrue(preErr is IllegalArgumentException)
    }
}
