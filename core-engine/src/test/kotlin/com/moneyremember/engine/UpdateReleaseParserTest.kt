package com.moneyremember.engine

import com.moneyremember.engine.update.UpdateReleaseParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpdateReleaseParserTest {

    @Test
    fun `normalizes github repo url and slug inputs`() {
        assertEquals("alice/auto-ledger", UpdateReleaseParser.normalizeRepoSlug("alice/auto-ledger"))
        assertEquals("alice/auto-ledger", UpdateReleaseParser.normalizeRepoSlug("https://github.com/alice/auto-ledger.git"))
        assertEquals("alice/auto-ledger", UpdateReleaseParser.normalizeRepoSlug("github.com/alice/auto-ledger/"))
        assertNull(UpdateReleaseParser.normalizeRepoSlug("invalid"))
    }

    @Test
    fun `applies mirror proxy cleanly without double prefixing`() {
        val raw = "https://github.com/alice/auto-ledger/releases/download/v1.2.0/AutoLedger-v1.2.0-release.apk"
        assertEquals(
            "https://ghfast.top/$raw",
            UpdateReleaseParser.applyMirrorProxy(raw, "https://ghfast.top")
        )
        assertEquals(
            raw,
            UpdateReleaseParser.applyMirrorProxy(raw, "")
        )
    }

    @Test
    fun `parses version json manifest accurately`() {
        val json = """
            {
              "versionCode": 5,
              "versionName": "1.2.0",
              "tagName": "v1.2.0",
              "apkFileName": "AutoLedger-v1.2.0-release.apk",
              "apkUrl": "https://github.com/alice/auto-ledger/releases/download/v1.2.0/AutoLedger-v1.2.0-release.apk",
              "apkSizeBytes": 5242880,
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
              "changelog": "- 适配新版微信付款页\n- 优化统计图表"
            }
        """.trimIndent()

        val info = UpdateReleaseParser.parseVersionManifestJson(json, "alice/auto-ledger")
        assertNotNull(info)
        assertEquals(5, info!!.versionCode)
        assertEquals("1.2.0", info.versionName)
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", info.sha256)
        assertTrue(UpdateReleaseParser.isNewerVersion(info, 2, "1.1.0"))
        assertFalse(UpdateReleaseParser.isNewerVersion(info, 5, "1.2.0"))
    }

    @Test
    fun `parses standard github releases latest api json and prefers release apk`() {
        val apiJson = """
            {
              "tag_name": "v1.3.1",
              "published_at": "2026-12-01T10:00:00Z",
              "body": "新增云闪付适配\n<!-- versionCode: 8 -->\nsha256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "size": 20000000,
                  "browser_download_url": "https://github.com/alice/auto-ledger/releases/download/v1.3.1/app-debug.apk"
                },
                {
                  "name": "AutoLedger-v1.3.1-release.apk",
                  "size": 5800000,
                  "browser_download_url": "https://github.com/alice/auto-ledger/releases/download/v1.3.1/AutoLedger-v1.3.1-release.apk"
                }
              ]
            }
        """.trimIndent()

        val info = UpdateReleaseParser.parseGitHubReleaseJson(apiJson)
        assertNotNull(info)
        assertEquals(8, info!!.versionCode)
        assertEquals("1.3.1", info.versionName)
        assertEquals("AutoLedger-v1.3.1-release.apk", info.apkFileName)
        assertEquals(5800000L, info.apkSizeBytes)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", info.sha256)
        assertTrue(UpdateReleaseParser.isNewerVersion(info, 2, "1.1.0"))
    }

    @Test
    fun `compares semver when versionCode is absent`() {
        val apiJson = """
            {
              "tag_name": "v1.2.0",
              "body": "手动发布的版本",
              "assets": [
                {
                  "name": "AutoLedger.apk",
                  "size": 4500000,
                  "browser_download_url": "https://github.com/alice/auto-ledger/releases/download/v1.2.0/AutoLedger.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateReleaseParser.parseGitHubReleaseJson(apiJson)!!
        assertNull(info.versionCode)
        assertTrue(UpdateReleaseParser.isNewerVersion(info, 2, "1.1.0"))
        assertFalse(UpdateReleaseParser.isNewerVersion(info, 2, "1.2.0"))
        assertFalse(UpdateReleaseParser.isNewerVersion(info, 2, "1.3.0"))
    }
}
