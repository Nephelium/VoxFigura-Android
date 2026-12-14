package com.voxfigura.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateContractTest {

    @Test
    fun `compareSemver and stripFlavorSuffix follow semantic version ordering`() {
        assertEquals("0.1.0", AppUpdateContract.stripFlavorSuffix("v0.1.0-lite"))
        assertEquals("1.1.0", AppUpdateContract.stripFlavorSuffix("1.1.0-offlineFull"))
        assertTrue(AppUpdateContract.compareSemver("1.1.0", "0.1.0") > 0)
        assertTrue(AppUpdateContract.compareSemver("1.1.0", "1.1.0-rc.1") > 0)
        assertEquals(0, AppUpdateContract.compareSemver("v1.1.0", "1.1.0-lite"))
        assertTrue(AppUpdateContract.isNewerRelease("1.1.0", 11000, "1.1.0", 10000))
        assertFalse(AppUpdateContract.isNewerRelease("1.1.0", 11000, "1.1.0", 11000))
    }

    @Test
    fun `parseServerManifest selects matching flavor APK and ignores Windows manifests`() {
        val androidManifest = """
            {
              "schema": "voxfigura/android-update-manifest",
              "channels": {
                "offlineFull": {
                  "version": "1.1.0",
                  "version_code": 11000,
                  "released_at": "2026-12-14",
                  "title": "VoxFigura Android v1.1.0",
                  "notes_markdown": "- 新增离线包校验",
                  "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.0-offlineFull-release.apk",
                  "page_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.0",
                  "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                  "size_bytes": 265000000
                },
                "lite": {
                  "version": "1.1.0",
                  "version_code": 11000,
                  "apk_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.1.0-lite-release.apk",
                  "sha256": "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
                  "size_bytes": 109000000
                }
              }
            }
        """.trimIndent()

        val fullRes = AppUpdateContract.parseServerManifest(androidManifest, true, "1.0.0", 10000)
        assertNotNull(fullRes)
        assertTrue(fullRes!!.hasUpdate)
        assertTrue(fullRes.release!!.downloadUrl.endsWith("android-1.1.0-offlineFull-release.apk"))
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", fullRes.release!!.sha256)

        val liteRes = AppUpdateContract.parseServerManifest(androidManifest, false, "1.0.0-lite", 10000)
        assertNotNull(liteRes)
        assertTrue(liteRes!!.hasUpdate)
        assertTrue(liteRes.release!!.downloadUrl.endsWith("android-1.1.0-lite-release.apk"))

        // Desktop-only latest.json must never trigger an Android update
        val desktopOnly = """
            {
              "schema": "voxfigura/update-manifest",
              "channels": {
                "public": {
                  "version": "9.9.9",
                  "download_url": "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura.exe"
                }
              }
            }
        """.trimIndent()
        val desktopRes = AppUpdateContract.parseServerManifest(desktopOnly, true, "0.1.0", 1)
        assertNotNull(desktopRes)
        assertFalse(desktopRes!!.hasUpdate)
        assertTrue(desktopRes.noAndroidAsset)
        assertNull(desktopRes.release)
    }

    @Test
    fun `parseGithubRelease selects exact flavor APK and enforces URL allowlist`() {
        val releaseWithApks = """
            {
              "tag_name": "v1.1.0",
              "name": "VoxFigura Android v1.1.0",
              "published_at": "2026-12-14T20:00:00Z",
              "html_url": "https://github.com/Nephelium/VoxFigura-Android/releases/tag/v1.1.0",
              "body": "Android release notes",
              "assets": [
                {
                  "name": "VoxFigura-Setup.exe",
                  "size": 90000000,
                  "browser_download_url": "https://github.com/Nephelium/VoxFigura-Android/releases/download/v1.1.0/VoxFigura-Setup.exe"
                },
                {
                  "name": "VoxFigura-android-1.1.0-offlineFull-release.apk",
                  "size": 260000000,
                  "digest": "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "browser_download_url": "https://github.com/Nephelium/VoxFigura-Android/releases/download/v1.1.0/VoxFigura-android-1.1.0-offlineFull-release.apk"
                },
                {
                  "name": "VoxFigura-android-1.1.0-lite-release.apk",
                  "size": 108000000,
                  "digest": "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                  "browser_download_url": "https://github.com/Nephelium/VoxFigura-Android/releases/download/v1.1.0/VoxFigura-android-1.1.0-lite-release.apk"
                }
              ]
            }
        """.trimIndent()

        val ghFull = AppUpdateContract.parseGithubRelease(releaseWithApks, true, "1.0.0", 10000)
        assertNotNull(ghFull)
        assertTrue(ghFull!!.hasUpdate)
        assertEquals("1.1.0", ghFull.release!!.version)
        assertTrue(ghFull.release!!.downloadUrl.endsWith("VoxFigura-android-1.1.0-offlineFull-release.apk"))
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", ghFull.release!!.sha256)

        val ghLite = AppUpdateContract.parseGithubRelease(releaseWithApks, false, "1.0.0-lite", 10000)
        assertNotNull(ghLite)
        assertTrue(ghLite!!.hasUpdate)
        assertTrue(ghLite.release!!.downloadUrl.endsWith("VoxFigura-android-1.1.0-lite-release.apk"))
        assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", ghLite.release!!.sha256)

        // URL sanitizer rejects http:// and arbitrary hosts; manifest allowlist permits GitHub API only for metadata
        assertNull(AppUpdateContract.sanitizeHttpsUrl("http://www.phonetictoolbox.com/a.apk"))
        assertNull(AppUpdateContract.sanitizeHttpsUrl("https://evil.example.com/a.apk"))
        assertNull(AppUpdateContract.sanitizeHttpsUrl(AppUpdateContract.GITHUB_RELEASES_API_URL))
        assertNotNull(AppUpdateContract.sanitizeManifestHttpsUrl(AppUpdateContract.GITHUB_RELEASES_API_URL))
        assertNotNull(AppUpdateContract.sanitizeHttpsUrl("https://objects.githubusercontent.com/github-production-release-asset/foo.apk"))
    }

    @Test
    fun `pickAutoResult prefers newer update across server and GitHub without swallowing newer source`() {
        val olderServer = UpdateCheckResult(
            hasUpdate = false,
            release = AndroidReleaseInfo(
                version = "1.0.0",
                downloadUrl = "https://www.phonetictoolbox.com/voxfigura/downloads/VoxFigura-android-1.0.0-offlineFull-release.apk",
                pageUrl = AppUpdateContract.GITHUB_RELEASES_PAGE_URL,
                sourceLabel = "官方服务器",
            ),
            sourceLabel = "官方服务器",
        )
        val newerGithub = UpdateCheckResult(
            hasUpdate = true,
            release = AndroidReleaseInfo(
                version = "1.1.0",
                downloadUrl = "https://github.com/Nephelium/VoxFigura-Android/releases/download/v1.1.0/VoxFigura-android-1.1.0-offlineFull-release.apk",
                pageUrl = AppUpdateContract.GITHUB_RELEASES_PAGE_URL,
                sourceLabel = "GitHub Releases",
            ),
            sourceLabel = "GitHub Releases",
        )

        val picked = AppUpdateContract.pickAutoResult(olderServer, newerGithub)
        assertTrue(picked.hasUpdate)
        assertEquals("1.1.0", picked.release!!.version)
        assertEquals("GitHub Releases", picked.sourceLabel)
    }
}
