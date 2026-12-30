package io.github.guilhermetonin.youauto

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Security & privacy unit tests for policies, redirects, cookies, logout, concurrency, and defaults. */
class SecurityTest {
    private class FakeConn(
        url: URL,
        private val code: Int,
        private val body: ByteArray = ByteArray(0),
        private val location: String? = null,
    ) : HttpURLConnection(url) {
        val sentHeaders = linkedMapOf<String, String>()
        override fun setRequestProperty(key: String, value: String?) {
            if (value != null) sentHeaders[key] = value
        }
        override fun getHeaderField(name: String?): String? =
            if (name.equals("Location", ignoreCase = true)) location else null
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
    }

    @Test
    fun `URL policy allows only exact HTTPS origins and expected hosts`() {
        assertTrue(UrlPolicy.isAllowedYoutubeOrigin("https://m.youtube.com"))
        assertTrue(UrlPolicy.isAllowedYoutubeOrigin("https://m.youtube.com/"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("http://m.youtube.com"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("https://m.youtube.com:8443"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("https://m.youtube.com.evil.example"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("https://user@m.youtube.com"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin("https://accounts.google.com"))
        assertFalse(UrlPolicy.isAllowedYoutubeOrigin(null))

        assertTrue(UrlPolicy.isAllowedCarUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(UrlPolicy.isAllowedCarUrl("https://www.youtube.com/feed/history"))
        assertFalse(UrlPolicy.isAllowedCarUrl("https://accounts.google.com/ServiceLogin"))
        assertFalse(UrlPolicy.isAllowedCarUrl("http://m.youtube.com/"))
        assertFalse(UrlPolicy.isAllowedCarUrl("file:///etc/passwd"))
        assertFalse(UrlPolicy.isAllowedCarUrl("content://io.github.guilhermetonin.youauto.thumbs/dQw4w9WgXcQ"))
        assertFalse(UrlPolicy.isAllowedCarUrl("javascript:alert(1)"))
        assertFalse(UrlPolicy.isAllowedCarUrl("intent://m.youtube.com/#Intent;end"))
        assertFalse(UrlPolicy.isAllowedCarUrl("https://evil.example/"))

        assertEquals("https://m.youtube.com", UrlPolicy.safeCarUrl("https://evil.example/"))
        assertEquals("https://m.youtube.com", UrlPolicy.safeCarUrl("http://m.youtube.com/"))
        assertEquals("https://m.youtube.com/feed/history", UrlPolicy.safeCarUrl("https://m.youtube.com/feed/history"))
        assertEquals("https://m.youtube.com", UrlPolicy.safePhoneUrl("javascript:alert(1)"))
        assertEquals("https://accounts.google.com/ServiceLogin", UrlPolicy.safePhoneUrl("https://accounts.google.com/ServiceLogin"))

        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com/ServiceLogin"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com.br/ServiceLogin"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://accounts.youtube.com/accounts/SetSID?ssdc=1"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://myaccount.google.com/security"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://consent.google.com/m?continue=https://m.youtube.com"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://gds.google.com/web/chip"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://m.youtube.com/"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com/ServiceLogin?continue=https://m.youtube.com/results?search_query=a|b"))
        assertTrue(UrlPolicy.isAllowedPhoneUrl("https://accounts.youtube.com/accounts/SetSID?q={a}^b"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("http://accounts.google.com/"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("http://accounts.youtube.com/accounts/SetSID"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com:8443/ServiceLogin"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://user@accounts.google.com/ServiceLogin"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com\\@evil.example/"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://accounts.google.com.evil.example/"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://accounts.youtube.com.evil.example/"))
        assertFalse(UrlPolicy.isAllowedPhoneUrl("https://evil.google.com/"))
    }

    @Test
    fun `auth hosts stay isolated from car WebView, cookie forwarding, and PHONE_JS injection`() {
        val authUrls = listOf(
            "https://accounts.google.com/ServiceLogin",
            "https://accounts.google.com.br/ServiceLogin",
            "https://accounts.youtube.com/accounts/SetSID?ssdc=1",
            "https://myaccount.google.com/",
            "https://consent.google.com/m",
            "https://gds.google.com/web/chip",
        )
        for (url in authUrls) {
            assertTrue(url, UrlPolicy.isPhoneAuthUrl(url))
            assertTrue(url, isPhoneAuthFlow(url))
            assertFalse(url, UrlPolicy.isAllowedCarUrl(url))
            assertFalse(url, UrlPolicy.isAllowedYoutubeCookieHost(url))
            assertFalse(url, UrlPolicy.isAllowedYoutubeOrigin(url))
            assertFalse(url, shouldInjectPhoneJs(url))
        }
        assertTrue(shouldInjectPhoneJs("https://m.youtube.com/"))
        assertTrue(shouldInjectPhoneJs("https://www.youtube.com/feed/history"))
        assertFalse(shouldInjectPhoneJs("about:blank"))
        assertFalse(shouldInjectPhoneJs("http://m.youtube.com/"))
        assertFalse(shouldInjectPhoneJs(null))
        assertFalse(UrlPolicy.isPhoneAuthUrl("https://m.youtube.com/"))
        assertFalse(isPhoneAuthFlow("https://m.youtube.com/"))
    }

    @Test
    fun `sanitizeUrlForLog strips credentials, paths, query params, and fragments`() {
        assertEquals(
            "https://accounts.google.com",
            UrlPolicy.sanitizeUrlForLog("https://user:pass@accounts.google.com/o/oauth2?code=SECRET&token=ABC#frag"),
        )
        assertEquals(
            "https://accounts.youtube.com",
            UrlPolicy.sanitizeUrlForLog("https://accounts.youtube.com/accounts/SetSID?sidt=VERY_SECRET"),
        )
        assertEquals("(empty)", UrlPolicy.sanitizeUrlForLog(""))
        assertEquals("(empty)", UrlPolicy.sanitizeUrlForLog(null))
        assertEquals("(invalid)", UrlPolicy.sanitizeUrlForLog("not-a-url"))
    }

    @Test
    fun `URL policy restricts cookie, thumbnail, sponsorblock, and update endpoints`() {
        assertTrue(UrlPolicy.isAllowedYoutubeCookieHost("https://www.youtube.com/feed/history"))
        assertFalse(UrlPolicy.isAllowedYoutubeCookieHost("https://accounts.google.com/"))
        assertFalse(UrlPolicy.isAllowedYoutubeCookieHost("http://www.youtube.com/feed/history"))
        assertFalse(UrlPolicy.isAllowedYoutubeCookieHost("https://evil.example/"))

        assertTrue(UrlPolicy.isAllowedProviderThumbUrl("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"))
        assertFalse(UrlPolicy.isAllowedProviderThumbUrl("https://evil.example/mqdefault.jpg"))
        assertFalse(UrlPolicy.isAllowedProviderThumbUrl("http://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"))

        assertTrue(UrlPolicy.isAllowedSponsorBlockUrl("https://sponsor.ajay.app/api/skipSegments/5f6b?categories=[]"))
        assertFalse(UrlPolicy.isAllowedSponsorBlockUrl("https://sponsor.ajay.app/other"))
        assertFalse(UrlPolicy.isAllowedSponsorBlockUrl("http://sponsor.ajay.app/api/skipSegments/5f6b"))

        assertTrue(UrlPolicy.isAllowedReleasesApiUrl(UrlPolicy.RELEASES_API))
        assertFalse(UrlPolicy.isAllowedReleasesApiUrl("https://api.github.com/repos/begati/yt-auto/releases/latest"))
        assertTrue(UrlPolicy.isAllowedReleasePageUrl("https://github.com/guilhermetonin/YouAuto/releases/tag/v1.0.0"))
        assertFalse(UrlPolicy.isAllowedReleasePageUrl("https://github.com/begati/yt-auto/releases/tag/v1.14"))
        assertFalse(UrlPolicy.isAllowedReleasePageUrl("https://evil.example/guilhermetonin/YouAuto/"))
    }

    @Test
    fun `SecureHttp resolves cookies per redirect URL and rejects static Cookie headers`() {
        val seen = mutableListOf<Pair<String, String?>>()
        val text = SecureHttp.getText(
            url = "https://www.youtube.com/feed/history",
            isAllowed = UrlPolicy::isAllowedYoutubeCookieHost,
            cookieProvider = { target ->
                if (target.startsWith("https://www.youtube.com/")) "SAPISID=www-cookie"
                else if (target.startsWith("https://m.youtube.com/")) "PREF=mobile-cookie"
                else null
            },
            openConnection = { u ->
                val conn = if (u.host == "www.youtube.com") {
                    FakeConn(u, 302, location = "https://m.youtube.com/feed/history")
                } else {
                    FakeConn(u, 200, body = "ok".toByteArray())
                }
                object : HttpURLConnection(u) {
                    override fun setRequestProperty(key: String, value: String?) = conn.setRequestProperty(key, value)
                    override fun getHeaderField(name: String?): String? = conn.getHeaderField(name)
                    override fun getResponseCode(): Int {
                        seen += u.toString() to conn.sentHeaders["Cookie"]
                        return conn.responseCode
                    }
                    override fun getInputStream(): InputStream = conn.inputStream
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy(): Boolean = false
                }
            },
        )
        assertEquals("ok", text)
        assertEquals(
            listOf(
                "https://www.youtube.com/feed/history" to "SAPISID=www-cookie",
                "https://m.youtube.com/feed/history" to "PREF=mobile-cookie",
            ),
            seen,
        )

        val rejectedStatic = runCatching {
            SecureHttp.getText(
                url = "https://www.youtube.com/",
                isAllowed = UrlPolicy::isAllowedYoutubeCookieHost,
                headers = mapOf("Cookie" to "SAPISID=leaked"),
                openConnection = { FakeConn(it, 200, "ok".toByteArray()) },
            )
        }.exceptionOrNull()
        assertTrue(rejectedStatic is IllegalArgumentException)
    }

    @Test
    fun `SecureHttp blocks unsafe redirects, redirect loops, and oversized responses`() {
        val evilRedirect = runCatching {
            SecureHttp.getText(
                url = "https://www.youtube.com/a",
                isAllowed = UrlPolicy::isAllowedYoutubeCookieHost,
                openConnection = { u -> FakeConn(u, 302, location = "https://evil.example/steal") },
            )
        }.exceptionOrNull()
        assertTrue(evilRedirect is SecurityException)

        val httpDowngrade = runCatching {
            SecureHttp.getText(
                url = "https://www.youtube.com/a",
                isAllowed = UrlPolicy::isAllowedYoutubeCookieHost,
                openConnection = { u -> FakeConn(u, 301, location = "http://www.youtube.com/a") },
            )
        }.exceptionOrNull()
        assertTrue(httpDowngrade is SecurityException)

        val loop = runCatching {
            SecureHttp.getText(
                url = "https://www.youtube.com/loop",
                isAllowed = UrlPolicy::isAllowedYoutubeCookieHost,
                maxRedirects = 2,
                openConnection = { u -> FakeConn(u, 302, location = "https://www.youtube.com/loop") },
            )
        }.exceptionOrNull()
        assertTrue(loop is IOException)

        val tooBig = runCatching {
            SecureHttp.getBytes(
                url = "https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg",
                isAllowed = UrlPolicy::isAllowedProviderThumbUrl,
                maxBytes = 1024,
                openConnection = { u -> FakeConn(u, 200, body = ByteArray(2048)) },
            )
        }.exceptionOrNull()
        assertTrue(tooBig is IOException)
    }

    @Test
    fun `ClientPolicy allows current and legacy official Android Auto certs and rejects spoofing`() {
        val currentGearhead = "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295"
        val legacyGearhead = "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf"
        assertTrue(ClientPolicy.isAuthorizedClient(1000, 10200, 1000, null, emptySet()))
        assertTrue(ClientPolicy.isAuthorizedClient(10200, 10200, 1000, "any", emptySet()))
        assertTrue(ClientPolicy.isAuthorizedClient(10500, 10200, 1000, "com.google.android.projection.gearhead", setOf(currentGearhead)))
        assertTrue(ClientPolicy.isAuthorizedClient(10500, 10200, 1000, "com.google.android.projection.gearhead", setOf(legacyGearhead)))
        assertFalse(
            ClientPolicy.isAuthorizedClient(
                10500, 10200, 1000,
                "com.google.android.projection.gearhead",
                setOf("0000000000000000000000000000000000000000000000000000000000000000"),
            ),
        )
        assertFalse(ClientPolicy.isAuthorizedClient(10500, 10200, 1000, "com.evil.app", setOf(currentGearhead)))

        // Keep XML resource and ClientPolicy allowlist aligned.
        val xml = File("src/main/res/values/car_hosts.xml").readText()
        assertTrue(currentGearhead in xml)
        assertTrue(legacyGearhead in xml)
    }

    @Test
    fun `SessionManager invalidates prior epochs and clears local state`() {
        val dir = kotlin.io.path.createTempDirectory("youauto-logout-test").toFile()
        try {
            File(dir, "dQw4w9WgXcQ.jpg").writeBytes(ByteArray(32))
            val prefs = MemoryPrefs().apply {
                map["signedIn"] = true
                map["bannerClosed"] = true
                map["recentSearches"] = "music\ncars"
            }
            val before = SessionManager.currentEpoch()
            assertTrue(SessionManager.isCurrent(before))

            SessionManager.clearLocalState(prefs, dir, clearedAt = 12345L)

            assertFalse(SessionManager.isCurrent(before))
            assertTrue(SessionManager.currentEpoch() > before)
            assertFalse(dir.exists())
            assertFalse(prefs.contains("signedIn"))
            assertFalse(prefs.contains("bannerClosed"))
            assertFalse(prefs.contains("recentSearches"))
            assertEquals(12345L, prefs.getLong("sessionClearedAt", 0L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SessionManager runClearSteps reports failure when cookie or storage clearing fails`() {
        var result: Boolean? = null
        SessionManager.runClearSteps(
            removeCookies = { cb -> cb(true) },
            flushCookies = {},
            deleteWebStorage = {},
            onComplete = { result = it },
        )
        assertEquals(true, result)

        result = null
        SessionManager.runClearSteps(
            removeCookies = { throw IllegalStateException("cookie manager unavailable") },
            flushCookies = {},
            deleteWebStorage = {},
            onComplete = { result = it },
        )
        assertEquals(false, result)

        result = null
        SessionManager.runClearSteps(
            removeCookies = { cb -> cb(true) },
            flushCookies = { throw IllegalStateException("flush failed") },
            deleteWebStorage = {},
            onComplete = { result = it },
        )
        assertEquals(false, result)

        result = null
        SessionManager.runClearSteps(
            removeCookies = { cb -> cb(true) },
            flushCookies = {},
            deleteWebStorage = { throw IllegalStateException("storage failed") },
            onComplete = { result = it },
        )
        assertEquals(false, result)
    }

    @Test
    fun `BridgeMessages rejects non-main frames, bad origins, oversized payloads, and invalid schemas`() {
        val okOrigin = "https://m.youtube.com"
        assertEquals(CarMessage.Playing(true), BridgeMessages.parseCarMessage("""{"t":"playing","p":true}""", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"playing","p":true}""", false, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"playing","p":true}""", true, "https://accounts.google.com"))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"playing","p":true}""", true, "http://m.youtube.com"))
        assertNull(BridgeMessages.parseCarMessage("{" + "x".repeat(9000) + "}", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"playing","p":"yes"}""", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"saveQuality","q":"invalid"}""", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"saveSpeed","r":"99"}""", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"time","id":"../../bad","s":1,"d":10,"r":1}""", true, okOrigin))
        assertNull(BridgeMessages.parseCarMessage("""{"t":"time","id":"dQw4w9WgXcQ","s":-5,"d":10,"r":1}""", true, okOrigin))

        val meta = BridgeMessages.parseCarMessage(
            """{"t":"meta","title":"Song","artist":"Artist","art":"https://evil.example/track.jpg"}""",
            true,
            okOrigin,
        ) as CarMessage.Meta
        assertEquals("", meta.art)

        assertEquals(
            PhoneMessage.Cast("dQw4w9WgXcQ"),
            BridgeMessages.parsePhoneMessage("""{"t":"cast","url":"https://m.youtube.com/watch?v=dQw4w9WgXcQ"}""", true, okOrigin),
        )
        assertNull(BridgeMessages.parsePhoneMessage("""{"t":"cast","url":"https://evil.example/watch?v=dQw4w9WgXcQ"}""", true, okOrigin))
        assertNull(BridgeMessages.parsePhoneMessage("""{"t":"cast","url":"https://m.youtube.com/watch?v=dQw4w9WgXcQ"}""", false, okOrigin))
        assertNull(BridgeMessages.parsePhoneMessage("""{"t":"cast","url":"https://m.youtube.com/watch?v=dQw4w9WgXcQ"}""", true, "https://accounts.google.com"))
    }

    @Test
    fun `ThumbCache handles concurrent writes and enforces bounds`() {
        val auth = "io.github.guilhermetonin.youauto.thumbs"
        assertEquals("dQw4w9WgXcQ", ThumbCache.validateThumbId(auth, auth, listOf("dQw4w9WgXcQ"), "r"))
        assertNull(ThumbCache.validateThumbId("other.auth", auth, listOf("dQw4w9WgXcQ"), "r"))
        assertNull(ThumbCache.validateThumbId(auth, auth, listOf("dQw4w9WgXcQ"), "rw"))
        assertNull(ThumbCache.validateThumbId(auth, auth, listOf("a", "dQw4w9WgXcQ"), "r"))
        assertNull(ThumbCache.validateThumbId(auth, auth, listOf("../secrets"), "r"))

        val dir = kotlin.io.path.createTempDirectory("youauto-thumb-conc").toFile()
        val pool = Executors.newFixedThreadPool(8)
        try {
            assertNull(ThumbCache.resolveSafeFile(dir, "../escape"))
            assertNotNull(ThumbCache.resolveSafeFile(dir, "dQw4w9WgXcQ"))
            val latch = CountDownLatch(24)
            for (i in 0 until 24) {
                val id = "000000000%02d".format(i)
                pool.execute {
                    try {
                        ThumbCache.writeAndPrune(dir, id, ByteArray(100) { i.toByte() }, maxFiles = 6, maxBytes = 10_000)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            val jpgs = dir.listFiles()?.filter { it.name.endsWith(".jpg") }.orEmpty()
            val tmps = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("expected <= 6 files, got ${jpgs.size}", jpgs.size <= 6)
            assertTrue("leftover tmp files: ${tmps.size}", tmps.isEmpty())
            assertTrue(jpgs.all { it.length() == 100L })
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `parseReleaseUpdate handles missing releases and rejects foreign URLs`() {
        assertNull(parseReleaseUpdate(null, "1.14"))
        assertNull(parseReleaseUpdate("", "1.14"))
        assertNull(parseReleaseUpdate("""{"message":"Not Found"}""", "1.14"))
        assertNull(
            parseReleaseUpdate(
                """{"tag_name":"v2.0","html_url":"https://github.com/begati/yt-auto/releases/tag/v2.0"}""",
                "1.14",
            ),
        )
        assertNull(
            parseReleaseUpdate(
                """{"tag_name":"v1.14","html_url":"https://github.com/guilhermetonin/YouAuto/releases/tag/v1.14"}""",
                "1.14",
            ),
        )
        assertEquals(
            "v1.15" to "https://github.com/guilhermetonin/YouAuto/releases/tag/v1.15",
            parseReleaseUpdate(
                """{"tag_name":"v1.15","html_url":"https://github.com/guilhermetonin/YouAuto/releases/tag/v1.15"}""",
                "1.14",
            ),
        )
    }

    @Test
    fun `privacy defaults disable SponsorBlock and navOverlay`() {
        val prefs = MemoryPrefs()
        assertFalse(flag(prefs, "sponsorBlock"))
        assertFalse(flag(prefs, "navOverlay"))
        assertFalse(flag(prefs, "audioWhileMoving"))
    }

    @Test
    fun `manifest and source enforce hardening with no addJavascriptInterface or UA spoofing`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("""android:allowBackup="false"""" in manifest)
        assertTrue("""android:networkSecurityConfig="@xml/network_security_config"""" in manifest)
        assertTrue("""android:dataExtractionRules="@xml/data_extraction_rules"""" in manifest)

        val mainSources = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
        for (f in mainSources) {
            val text = f.readText()
            assertFalse("${f.name} must not use addJavascriptInterface", "addJavascriptInterface(" in text)
            assertFalse("${f.name} must not use ALLOW_ALL_HOSTS_VALIDATOR", "ALLOW_ALL_HOSTS_VALIDATOR" in text)
            assertFalse("${f.name} must not strip '; wv' user agent", """.replace("; wv", "")""" in text)
        }
    }
}
