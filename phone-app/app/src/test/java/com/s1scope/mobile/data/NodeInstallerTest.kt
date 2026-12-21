package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeInstallerTest {
    @Test
    fun `parses node version from dumpsys output`() {
        val dumpsys = """
            Package [com.olaha.telemetry] (abc123):
              userId=10123
              versionCode=10 minSdk=29 targetSdk=35
              versionName=0.3.8
              codePath=/data/app/com.olaha.telemetry-xyz
        """.trimIndent()

        val parsed = NodeInstaller.parseDumpsysVersion(dumpsys)

        assertEquals(NodeInstaller.InstalledNode(10, "0.3.8"), parsed)
    }

    @Test
    fun `uninstalled node parses to null`() {
        assertNull(NodeInstaller.parseDumpsysVersion("Package [] does not exist"))
        assertNull(NodeInstaller.parseDumpsysVersion(""))
    }

    @Test
    fun `node manifest parses with sha256`() {
        val json = """
            {
              "mobile": {"version_code": 5, "version_name": "0.1.4",
                         "apk_url": "https://example.test/m.apk", "release_url": "https://example.test/m"},
              "node": {"version_code": 10, "version_name": "0.3.8",
                       "apk_url": "https://example.test/n.apk", "release_url": "https://example.test/n",
                       "sha256": "1CD23FD15ED01F544A65D1ECEC30CE7694C231BBEEF49ACBC3934CC05004B9D2"}
            }
        """.trimIndent()

        val info = UpdateChecker.parseManifest(json, component = "node")

        assertEquals(10, info?.versionCode)
        assertEquals("0.3.8", info?.versionName)
        assertEquals("1cd23fd15ed01f544a65d1ecec30ce7694c231bbeef49acbc3934cc05004b9d2", info?.sha256)
    }

    @Test
    fun `merge script preserves existing keys and adds ours once`() {
        val script = WifiCanProvisioner.mergeKeysScript(
            pubKeyLine = "QUJD s1scope-mobile",
            source = "/adb_keys",
            dest = "/data/local/tmp/s1scope_adb_keys",
        )

        // Reads the live store (other apps' keys survive), appends ours only
        // when its key body is not already present, writes via a temp file.
        assertTrue(script.contains("{ cat /adb_keys 2>/dev/null; echo; } | grep . > \$T"))
        assertTrue(script.contains("grep -qF -- 'QUJD' \$T || echo 'QUJD s1scope-mobile' >> \$T"))
        assertTrue(script.contains("cat \$T > /data/local/tmp/s1scope_adb_keys"))
    }
}
