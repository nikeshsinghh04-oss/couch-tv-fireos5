package dev.nik.tvupdater

import org.junit.Assert.*
import org.junit.Test

class RulesTest {
    private val d = "a".repeat(64)
    private fun rel(tag: String = "v0.13.38", name: String = "couch-tv-ontv-watch.apk", repo: String = Rules.UPSTREAM,
                    url: String = "https://github.com/$repo/releases/download/$tag/$name", digest: String = "sha256:$d",
                    size: Long = 1000, pre: Boolean = false) =
        """{"tag_name":"$tag","prerelease":$pre,"draft":false,"assets":[{"name":"$name","browser_download_url":"$url","digest":"$digest","size":$size}]}"""

    @Test fun targetsByFireOs() {
        assertEquals(Rules.FORK, Rules.targets(22, "dev.nik.tvupdater")[0].repo)
        assertEquals(Rules.UPSTREAM, Rules.targets(28, "dev.nik.tvupdater")[0].repo)
        assertEquals("dev.nik.tvupdater", Rules.targets(28, "dev.nik.tvupdater").last().pkg)
    }

    @Test fun readsGoodRelease() {
        val a = Rules.read(rel(), Rules.UPSTREAM, Rules.COUCHTV_ASSET)!!
        assertEquals(d, a.digest); assertEquals(1000L, a.size); assertEquals("v0.13.38", a.tag)
    }

    @Test fun refusesBadReleases() {
        assertNull(Rules.read(rel(pre = true), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(tag = "v0.14.0-beta.1"), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(url = "https://evil.example/x/couch-tv-ontv-watch.apk"), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(url = "https://github.com/other/repo/releases/download/v1/couch-tv-ontv-watch.apk"), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(digest = ""), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(size = 0), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
        assertNull(Rules.read(rel(name = "couch-tv-ontv.apk"), Rules.UPSTREAM, Rules.COUCHTV_ASSET))
    }

    @Test fun hosts() {
        assertTrue(Rules.gitHubHost("objects.githubusercontent.com"))
        assertTrue(Rules.gitHubHost("raw.githubusercontent.com"))
        assertFalse(Rules.gitHubHost("github.com.evil.example"))
        assertFalse(Rules.gitHubHost("evilgithub.com"))
    }

    @Test fun signers() {
        assertTrue(Rules.signerOk(setOf("k1"), setOf("k1"), emptyList()))
        assertTrue(Rules.signerOk(setOf("k1"), setOf("k2"), listOf("k1", "k2")))   // key rotation
        assertFalse(Rules.signerOk(setOf("k1"), setOf("k2"), emptyList()))
    }

    @Test fun due() {
        assertTrue(Rules.due(true, false, 10, 9))
        assertTrue(Rules.due(false, true, 10, 9))
        assertFalse(Rules.due(false, false, 1000, 999))
        assertTrue(Rules.due(false, false, Rules.CHECK_MS + 1, 0))
        assertTrue(Rules.due(false, false, 5, 10))   // clock went back
    }

    @Test fun trigger() {
        assertEquals("2026-12-15 by nik", Rules.trigger("  2026-12-15 by nik \nmore"))
        assertEquals("", Rules.trigger(""))
    }

    @Test fun installResult() {
        assertNull(Rules.installResult(""))
        assertEquals("", Rules.installResult("\tpkg: /data/local/tmp/x.apk\nSuccess\n"))
        assertEquals("other_key", Rules.installResult("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"))
        assertEquals("space", Rules.installResult("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"))
    }

    @Test fun installScriptIsSafe() {
        val s = Rules.installScript("dev.couchtv.ontv", true)
        assertTrue(s.contains("pm install -r ${Rules.TMP_APK}"))
        assertTrue(s.contains("am start -n dev.couchtv.ontv/.SetupActivity"))
        assertFalse(Rules.installScript("dev.couchtv.ontv", false).contains("am start"))
        assertThrows(IllegalArgumentException::class.java) { Rules.installScript("x; rm -rf /", false) }
    }

    @Test fun onScreen() {
        assertTrue(Rules.onScreen("  mCurrentFocus=Window{1 u0 dev.couchtv.ontv/dev.couchtv.ontv.HomeActivity}", "dev.couchtv.ontv"))
        assertFalse(Rules.onScreen("  mCurrentFocus=Window{1 u0 com.netflix.ninja/.MainActivity}", "dev.couchtv.ontv"))
    }
}
