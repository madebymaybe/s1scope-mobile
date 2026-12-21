package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun `parses a valid mobile manifest`() {
        val json = """
            {
              "mobile": {
                "version_code": 4,
                "version_name": "0.1.3",
                "apk_url": "https://example.test/s1scope-mobile.apk",
                "release_url": "https://example.test/releases/v0.1.3",
                "notes": "Update notes"
              }
            }
        """.trimIndent()

        val info = UpdateChecker.parseManifest(json)

        assertEquals(4, info?.versionCode)
        assertEquals("0.1.3", info?.versionName)
        assertEquals("https://example.test/s1scope-mobile.apk", info?.apkUrl)
        assertEquals("https://example.test/releases/v0.1.3", info?.releaseUrl)
        assertEquals("Update notes", info?.notes)
    }

    @Test
    fun `rejects missing, non-positive or non-HTTPS manifest entries`() {
        assertNull(UpdateChecker.parseManifest("not json"))
        assertNull(UpdateChecker.parseManifest("{}"))
        assertNull(
            UpdateChecker.parseManifest(
                """{"mobile":{"version_code":0,"version_name":"0.1.3","apk_url":"https://a","release_url":"https://b"}}""",
            ),
        )
        assertNull(
            UpdateChecker.parseManifest(
                """{"mobile":{"version_code":4,"version_name":"0.1.3","apk_url":"http://a","release_url":"https://b"}}""",
            ),
        )
        assertNull(
            UpdateChecker.parseManifest(
                """{"mobile":{"version_code":4,"version_name":"0.1.3","apk_url":"https://a","release_url":"javascript:b"}}""",
            ),
        )
    }

    @Test
    fun `silent check is due only after the throttle interval`() {
        val hour = 60L * 60L * 1000L
        val last = 1_000_000L
        assertTrue(UpdateChecker.isSilentCheckDue(0L, last))
        assertFalse(UpdateChecker.isSilentCheckDue(last, last + 71 * hour))
        assertTrue(UpdateChecker.isSilentCheckDue(last, last + 72 * hour))
        assertTrue(UpdateChecker.isSilentCheckDue(last, last + 96 * hour))
    }

    @Test
    fun `newer compares version codes`() {
        val info = UpdateInfo(4, "0.1.3", "https://a", "https://b", "")

        assertTrue(UpdateChecker.isNewer(3, info))
        assertFalse(UpdateChecker.isNewer(4, info))
        assertFalse(UpdateChecker.isNewer(5, info))
    }
}
