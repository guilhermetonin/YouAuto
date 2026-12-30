package io.github.guilhermetonin.youauto

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Origin and URL allowlists for WebViews and network calls. */
internal object UrlPolicy {
    const val YOUTUBE_MOBILE_ORIGIN = "https://m.youtube.com"
    const val REPO_WEB_PREFIX = "https://github.com/guilhermetonin/YouAuto/"
    const val RELEASES_API = "https://api.github.com/repos/guilhermetonin/YouAuto/releases/latest"

    private val YOUTUBE_HOSTS = setOf("m.youtube.com", "www.youtube.com", "youtube.com")
    private val SIGN_IN_HOSTS = setOf("accounts.google.com")
    // Explicit allowlist of Google/YouTube SSO redirect hosts used only in the phone WebView (never on car WebView,
    // never with native bridges or SecureHttp cookie forwarding).
    private val PHONE_AUTH_HOSTS = setOf(
        "accounts.google.com",
        "accounts.google.com.br",
        "accounts.youtube.com",
        "myaccount.google.com",
        "consent.google.com",
        "gds.google.com",
    )
    private val THUMB_EXACT_HOSTS = setOf("i.ytimg.com")
    private val THUMB_SUFFIX_HOSTS = listOf(".ytimg.com", ".ggpht.com", ".googleusercontent.com")
    private val VALID_HOST_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*$")

    private fun parseHttpsUri(raw: String?): URI? {
        if (raw.isNullOrBlank()) return null
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null) return null
        val port = uri.port
        if (port != -1 && port != 443) return null
        val host = uri.host?.lowercase() ?: return null
        if (!VALID_HOST_REGEX.matches(host)) return null
        return uri
    }

    // Chromium leaves chars like '|', '{', '}', '^' unescaped in Google Sign-In query strings, which strict
    // java.net.URI rejects. Reject control chars, whitespace, backslashes, and '@' in authority before using URL.
    private fun parseHttpsUrlRelaxed(raw: String?): URL? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        val authorityEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), startIndex = 8)
            .let { if (it < 0) trimmed.length else it }
        val authority = trimmed.substring(8, authorityEnd)
        if (authority.isEmpty() || '@' in authority) return null
        val url = runCatching { URL(trimmed) }.getOrNull() ?: return null
        if (!url.protocol.equals("https", ignoreCase = true)) return null
        if (url.userInfo != null) return null
        val port = url.port
        if (port != -1 && port != 443) return null
        val host = url.host?.lowercase() ?: return null
        if (!VALID_HOST_REGEX.matches(host)) return null
        return url
    }

    /** Exact origin check for WebMessageListener (`https://m.youtube.com`). */
    fun isAllowedYoutubeOrigin(origin: String?): Boolean {
        val uri = parseHttpsUri(origin) ?: return false
        return uri.host.equals("m.youtube.com", ignoreCase = true) &&
            (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
            uri.rawQuery == null && uri.rawFragment == null
    }

    /** Main-frame URLs allowed inside the car WebView (no sign-in pages, no external domains). */
    fun isAllowedCarUrl(url: String?): Boolean {
        val host = parseHttpsUrlRelaxed(url)?.host?.lowercase() ?: return false
        return host in YOUTUBE_HOSTS
    }

    /** Returns [url] if allowed for the car WebView, else the safe mobile home URL. */
    fun safeCarUrl(url: String?): String = if (isAllowedCarUrl(url)) url!!.trim() else YOUTUBE_MOBILE_ORIGIN

    /** Whether [url] belongs to the phone WebView's Google/YouTube SSO authentication flow. */
    fun isPhoneAuthUrl(url: String?): Boolean {
        val host = parseHttpsUrlRelaxed(url)?.host?.lowercase() ?: return false
        return host in PHONE_AUTH_HOSTS
    }

    /** Main-frame URLs allowed inside the phone WebView (YouTube + explicit Google/YouTube SSO hosts, no bridges on auth). */
    fun isAllowedPhoneUrl(url: String?): Boolean {
        val host = parseHttpsUrlRelaxed(url)?.host?.lowercase() ?: return false
        return host in YOUTUBE_HOSTS || host in PHONE_AUTH_HOSTS || host in SIGN_IN_HOSTS
    }

    /** Returns [url] if allowed for the phone WebView, else the safe mobile home URL. */
    fun safePhoneUrl(url: String?): String = if (isAllowedPhoneUrl(url)) url!!.trim() else YOUTUBE_MOBILE_ORIGIN

    /** Sanitized `scheme://host` representation safe for Debug-only diagnostics (never logs paths, queries, or secrets). */
    fun sanitizeUrlForLog(url: String?): String {
        if (url.isNullOrBlank()) return "(empty)"
        val trimmed = url.trim()
        val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return "(invalid)"
        val scheme = parsed.protocol.lowercase()
        val host = parsed.host?.lowercase().orEmpty()
        return if (host.isEmpty()) "$scheme:(no-host)" else "$scheme://$host"
    }

    /** Allowed targets for authenticated YouTube fetches carrying session cookies. */
    fun isAllowedYoutubeCookieHost(url: String?): Boolean {
        val host = parseHttpsUri(url)?.host?.lowercase() ?: return false
        return host in YOUTUBE_HOSTS
    }

    /** Allowed thumbnail hosts for artwork downloads. */
    fun isAllowedThumbUrl(url: String?): Boolean {
        val host = parseHttpsUri(url)?.host?.lowercase() ?: return false
        return host in THUMB_EXACT_HOSTS || THUMB_SUFFIX_HOSTS.any { host.endsWith(it) }
    }

    /** Strict single-host allowlist for ThumbProvider fetches from YouTube CDN. */
    fun isAllowedProviderThumbUrl(url: String?): Boolean {
        val host = parseHttpsUri(url)?.host?.lowercase() ?: return false
        return host == "i.ytimg.com"
    }

    /** Allowed SponsorBlock API endpoint. */
    fun isAllowedSponsorBlockUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        return uri.host.equals("sponsor.ajay.app", ignoreCase = true) &&
            uri.rawPath?.startsWith("/api/skipSegments/") == true
    }

    /** Allowed GitHub releases API endpoint. */
    fun isAllowedReleasesApiUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        return uri.host.equals("api.github.com", ignoreCase = true) &&
            uri.rawPath == "/repos/guilhermetonin/YouAuto/releases/latest"
    }

    /** Allowed GitHub release page opened externally in the browser. */
    fun isAllowedReleasePageUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        return uri.host.equals("github.com", ignoreCase = true) &&
            uri.rawPath?.startsWith("/guilhermetonin/YouAuto/") == true
    }
}

/** Package + UID + signing certificate allowlist for MediaService and ThumbProvider. */
internal object ClientPolicy {
    // Official signing SHA-256 digests matching res/values/car_hosts.xml (youauto_allowed_hosts):
    // hosts_allowlist_sample from androidx.car.app:app:1.4.0 plus current official Google cert for gearhead.
    internal val ALLOWED_CLIENT_SIGNATURES: Map<String, Set<String>> = mapOf(
        "com.google.android.projection.gearhead" to setOf(
            "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295",
            "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
            "70811a3eacfd2e83e18da9bfede52df16ce91f2e69a44d21f18ab66991130771",
            "1975b2f17177bc89a5dff31f9e64a6cae281a53dc1d1d59b1d147fe1c82afa00",
        ),
        "com.google.android.apps.automotive.templates.host" to setOf(
            "c241ffbc8e287c4e9a4ad19632ba1b1351ad361d5177b7d7b29859bd2b7fc631",
            "dd66deaf312d8daec7adbe85a218ecc8c64f3b152f9b5998d5b29300c2623f61",
            "50e603d333c6049a37bd751375d08f3bd0abebd33facd30bd17b64b89658b421",
        ),
    )

    internal fun isAuthorizedClient(
        uid: Int,
        myUid: Int,
        systemUid: Int,
        packageName: String?,
        certSha256s: Set<String>,
    ): Boolean {
        if (uid == myUid || uid == systemUid) return true
        val pkg = packageName ?: return false
        val allowed = ALLOWED_CLIENT_SIGNATURES[pkg] ?: return false
        return certSha256s.any { it.lowercase() in allowed }
    }

    fun isAuthorizedUid(ctx: Context, uid: Int, expectedPackage: String? = null): Boolean {
        val myUid = Process.myUid()
        if (uid == myUid || uid == Process.SYSTEM_UID) return true
        val pm = ctx.packageManager
        val packages = pm.getPackagesForUid(uid)?.toList().orEmpty()
        if (packages.isEmpty()) return false
        val candidates = if (expectedPackage != null) {
            if (expectedPackage !in packages) return false
            listOf(expectedPackage)
        } else {
            packages
        }
        return candidates.any { pkg ->
            isAuthorizedClient(uid, myUid, Process.SYSTEM_UID, pkg, certSha256s(pm, pkg))
        }
    }

    private fun certSha256s(pm: PackageManager, pkg: String): Set<String> = runCatching {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signingInfo = info.signingInfo ?: return@runCatching emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
        sigs.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }.getOrDefault(emptySet())
}

/** Strict validation for messages arriving via WebViewCompat.addWebMessageListener. */
internal sealed interface CarMessage {
    data class Playing(val playing: Boolean) : CarMessage
    data class Time(val id: String, val seconds: Int, val duration: Int, val rate: Float) : CarMessage
    data class Meta(val title: String, val artist: String, val art: String) : CarMessage
    data class Neighbors(val previous: Boolean, val next: Boolean) : CarMessage
    data class Ended(val ended: Boolean, val autonav: Int, val video: String) : CarMessage
    data class SaveQuality(val quality: String) : CarMessage
    data class SaveSpeed(val speed: String) : CarMessage
}

internal sealed interface PhoneMessage {
    data class Cast(val videoId: String) : PhoneMessage
}

internal object BridgeMessages {
    private const val MAX_CAR_MESSAGE_BYTES = 8 * 1024
    private const val MAX_PHONE_MESSAGE_BYTES = 2 * 1024
    private const val MAX_META_TEXT = 300
    private const val MAX_URL_LEN = 2048

    fun parseCarMessage(raw: String?, isMainFrame: Boolean, origin: String?): CarMessage? {
        if (!isMainFrame || !UrlPolicy.isAllowedYoutubeOrigin(origin)) return null
        if (raw.isNullOrEmpty() || raw.length > MAX_CAR_MESSAGE_BYTES) return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return when (o.optString("t")) {
            "playing" -> if (o.has("p") && o.opt("p") is Boolean) CarMessage.Playing(o.getBoolean("p")) else null
            "time" -> {
                val id = o.optString("id").takeIf(::isVideoId) ?: return null
                val s = o.optInt("s", -1).takeIf { it in 0..864_000 } ?: return null
                val d = o.optInt("d", 0).takeIf { it in 0..864_000 } ?: return null
                val r = o.optDouble("r", 1.0).toFloat().takeIf { it.isFinite() && it in 0.25f..4.0f } ?: return null
                CarMessage.Time(id, s, d, r)
            }
            "meta" -> {
                val title = o.optString("title").take(MAX_META_TEXT)
                if (title.isBlank()) return null
                val artist = o.optString("artist").take(MAX_META_TEXT)
                val artRaw = o.optString("art").take(MAX_URL_LEN)
                val art = if (UrlPolicy.isAllowedThumbUrl(artRaw)) artRaw else ""
                CarMessage.Meta(title, artist, art)
            }
            "neighbors" -> {
                if (o.opt("p") !is Boolean || o.opt("n") !is Boolean) return null
                CarMessage.Neighbors(o.getBoolean("p"), o.getBoolean("n"))
            }
            "ended" -> {
                if (o.opt("e") !is Boolean) return null
                val an = o.optInt("an", -1).coerceIn(-1, 1)
                val v = o.optString("v").let { if (it.isEmpty() || isVideoId(it)) it else "" }
                CarMessage.Ended(o.getBoolean("e"), an, v)
            }
            "saveQuality" -> {
                val q = o.optString("q").takeIf { it in QUALITIES } ?: return null
                CarMessage.SaveQuality(q)
            }
            "saveSpeed" -> {
                val r = o.optString("r").takeIf { it in SPEED.options } ?: return null
                CarMessage.SaveSpeed(r)
            }
            else -> null
        }
    }

    fun parsePhoneMessage(raw: String?, isMainFrame: Boolean, origin: String?): PhoneMessage? {
        if (!isMainFrame || !UrlPolicy.isAllowedYoutubeOrigin(origin)) return null
        if (raw.isNullOrEmpty() || raw.length > MAX_PHONE_MESSAGE_BYTES) return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (o.optString("t") != "cast") return null
        val url = o.optString("url").takeIf { it.length in 1..MAX_URL_LEN } ?: return null
        val id = videoIdFromUrl(url) ?: return null
        return PhoneMessage.Cast(id)
    }
}

/** Strict HTTPS client that validates every redirect hop, resolves cookies per URL, and caps response size. */
internal object SecureHttp {
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    fun getBytes(
        url: String,
        isAllowed: (String) -> Boolean,
        headers: Map<String, String> = emptyMap(),
        cookieProvider: ((String) -> String?)? = null,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 15_000,
        maxBytes: Int = 2 * 1024 * 1024,
        maxRedirects: Int = 5,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): ByteArray {
        require(headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            "Use cookieProvider instead of a static Cookie header"
        }
        var current = url
        var redirects = 0
        while (true) {
            if (!isAllowed(current)) throw SecurityException("Blocked URL host or scheme")
            val conn = openConnection(URL(current)).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (cookieProvider != null && UrlPolicy.isAllowedYoutubeCookieHost(current)) {
                    cookieProvider(current)?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
                }
            }
            try {
                val code = conn.responseCode
                if (code in REDIRECT_CODES) {
                    if (++redirects > maxRedirects) throw IOException("Too many redirects")
                    val loc = conn.getHeaderField("Location") ?: throw IOException("Redirect without Location")
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                return conn.inputStream.use { inp -> readLimited(inp, maxBytes) }
            } finally {
                conn.disconnect()
            }
        }
    }

    fun getText(
        url: String,
        isAllowed: (String) -> Boolean,
        headers: Map<String, String> = emptyMap(),
        cookieProvider: ((String) -> String?)? = null,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 15_000,
        maxBytes: Int = 5 * 1024 * 1024,
        maxRedirects: Int = 5,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): String = getBytes(
        url, isAllowed, headers, cookieProvider, connectTimeoutMs, readTimeoutMs, maxBytes, maxRedirects, openConnection,
    ).decodeToString()

    private fun readLimited(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("Response exceeds limit")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

/** Validates thumbnail URIs and bounds the thumbnail cache directory with thread-safe operations. */
internal object ThumbCache {
    const val MAX_FILES = 100
    const val MAX_BYTES = 10L * 1024 * 1024
    const val MAX_FILE_BYTES = 1024 * 1024
    internal val lock = Any()

    fun validateThumbId(
        authority: String?,
        expectedAuthority: String,
        pathSegments: List<String>,
        mode: String?,
    ): String? {
        if (authority != expectedAuthority) return null
        if (mode != "r") return null
        if (pathSegments.size != 1) return null
        return pathSegments[0].takeIf(::isVideoId)
    }

    fun resolveSafeFile(dir: File, id: String): File? {
        if (!isVideoId(id)) return null
        val root = dir.canonicalFile
        val target = File(root, "$id.jpg").canonicalFile
        if (target.parentFile != root) return null
        return target
    }

    fun writeAndPrune(dir: File, id: String, bytes: ByteArray, maxFiles: Int = MAX_FILES, maxBytes: Long = MAX_BYTES): File? =
        synchronized(lock) {
            dir.mkdirs()
            val file = resolveSafeFile(dir, id) ?: return null
            val tmp = File(dir, "$id-${Thread.currentThread().id}-${System.nanoTime()}.tmp")
            try {
                tmp.outputStream().use { it.write(bytes) }
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    if (!file.exists()) return null
                }
                file.setLastModified(System.currentTimeMillis())
                prune(dir, maxFiles, maxBytes)
                return file
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

    fun prune(dir: File, maxFiles: Int = MAX_FILES, maxBytes: Long = MAX_BYTES) = synchronized(lock) {
        if (!dir.exists()) return
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }
            ?.sortedBy { it.lastModified() }?.toMutableList() ?: return
        var totalBytes = files.sumOf { it.length() }
        while (files.size > maxFiles || totalBytes > maxBytes) {
            val oldest = files.removeFirstOrNull() ?: break
            totalBytes -= oldest.length()
            oldest.delete()
        }
    }
}

/** Hardened defaults applied to both car and phone WebViews (minSdk 29). */
internal fun hardenWebViewSettings(settings: WebSettings) {
    settings.javaScriptEnabled = true // Required by m.youtube.com
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.setSupportMultipleWindows(false)
    settings.safeBrowsingEnabled = true
}

/** Parses GitHub releases/latest JSON and verifies tag + URL strictly belong to this repo. */
internal fun parseReleaseUpdate(json: String?, currentVersion: String): Pair<String, String>? {
    if (json.isNullOrBlank()) return null
    val release = runCatching { JSONObject(json) }.getOrNull() ?: return null
    val tag = release.optString("tag_name").takeIf { it.isNotBlank() } ?: return null
    val page = release.optString("html_url").takeIf(UrlPolicy::isAllowedReleasePageUrl) ?: return null
    return if (isNewer(tag, currentVersion)) tag to page else null
}

/**
 * Full logout & local session wipe. Uses a monotonic [epoch] and [clearing] flag so in-flight
 * network calls, WebView callbacks, and onPause cookie flushes cannot restore cleared session data.
 */
internal object SessionManager {
    private val epoch = AtomicLong(0L)
    private val clearing = AtomicBoolean(false)
    private var phoneWebViewRef: WeakReference<WebView>? = null

    fun currentEpoch(): Long = epoch.get()
    fun isClearing(): Boolean = clearing.get()
    fun isCurrent(capturedEpoch: Long): Boolean = !clearing.get() && epoch.get() == capturedEpoch

    fun registerPhoneWebView(webView: WebView) {
        phoneWebViewRef = WeakReference(webView)
    }

    fun unregisterPhoneWebView(webView: WebView) {
        if (phoneWebViewRef?.get() === webView) phoneWebViewRef = null
    }

    /** Pure state clear helper (testable on JVM without Android framework classes). */
    internal fun clearLocalState(prefs: SharedPreferences, thumbsDir: File, clearedAt: Long = System.currentTimeMillis()) {
        epoch.incrementAndGet()
        synchronized(ThumbCache.lock) { thumbsDir.deleteRecursively() }
        prefs.edit()
            .remove("signedIn")
            .remove("bannerClosed")
            .remove("recentSearches")
            .putLong("sessionClearedAt", clearedAt)
            .apply()
    }

    /** Pure helper to execute cookie/storage clear steps and report whether every step succeeded. */
    internal fun runClearSteps(
        removeCookies: ((Boolean) -> Unit) -> Unit,
        flushCookies: () -> Unit,
        deleteWebStorage: () -> Unit,
        onComplete: (Boolean) -> Unit,
    ) {
        val finished = AtomicBoolean(false)
        fun complete(success: Boolean) {
            if (finished.compareAndSet(false, true)) onComplete(success)
        }
        try {
            removeCookies { _ ->
                var ok = true
                if (runCatching { flushCookies() }.isFailure) ok = false
                if (runCatching { deleteWebStorage() }.isFailure) ok = false
                complete(ok)
            }
        } catch (_: Throwable) {
            complete(false)
        }
    }

    fun clearSession(ctx: Context, phoneWebView: WebView? = null, onDone: (Boolean) -> Unit = {}) {
        if (!clearing.compareAndSet(false, true)) {
            onDone(false)
            return
        }
        val app = ctx.applicationContext
        val localOk = runCatching {
            clearLocalState(prefs(app), File(app.cacheDir, "thumbs"))
        }.isSuccess
        pageUrl = ""
        resumeAt = null
        sharedSession?.setMetadata(null)
        sharedSession?.setPlaybackState(playbackState(false))
        val targetPhoneWv = phoneWebView ?: phoneWebViewRef?.get()
        // Stop active loads and wipe BOTH phone and car WebView state immediately BEFORE removing cookies
        // so no in-flight or early reload can carry stale session cookies.
        AppExecutors.postMain {
            runCatching {
                targetPhoneWv?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    clearCache(true)
                    clearHistory()
                    clearFormData()
                }
            }
            currentCarLink()?.prepareLogout()
        }
        val finishReset = { storageOk: Boolean ->
            AppExecutors.postMain {
                val allOk = localOk && storageOk
                try {
                    if (allOk) {
                        targetPhoneWv?.loadUrl(UrlPolicy.safePhoneUrl(UrlPolicy.YOUTUBE_MOBILE_ORIGIN))
                        currentCarLink()?.resetToHome()
                    } else {
                        targetPhoneWv?.loadUrl("about:blank")
                    }
                } finally {
                    clearing.set(false)
                    onDone(allOk)
                }
            }
        }
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        if (cm == null) {
            finishReset(false)
            return
        }
        runClearSteps(
            removeCookies = { cb -> cm.removeAllCookies { removed -> cb(removed) } },
            flushCookies = { cm.flush() },
            deleteWebStorage = { WebStorage.getInstance().deleteAllData() },
            onComplete = finishReset,
        )
    }
}
