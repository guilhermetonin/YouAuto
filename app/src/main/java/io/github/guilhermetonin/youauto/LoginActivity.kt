package io.github.guilhermetonin.youauto

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.session.MediaController
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

private const val AUTH_LOG_TAG = "YouAutoAuth"
private const val AUTH_LOAD_TIMEOUT_MS = 25_000L

/** Only inject PHONE_JS on HTTPS YouTube pages — never on Google/YouTube SSO authentication pages. */
internal fun shouldInjectPhoneJs(url: String?): Boolean = UrlPolicy.isAllowedCarUrl(url)

/** True while the phone WebView is navigating through Google/YouTube sign-in pages. */
internal fun isPhoneAuthFlow(url: String?): Boolean = isCarSignIn(url) || UrlPolicy.isPhoneAuthUrl(url)

// Latest release of this app on GitHub: the app isn't on the Play Store, so it checks there for updates.
private const val RELEASES_API = UrlPolicy.RELEASES_API

/** Whether release tag [tag] ("v1.1") is a newer version than [current] ("1.0"), number by number. */
internal fun isNewer(tag: String, current: String): Boolean {
    fun parts(v: String) = v.trim().trimStart('v', 'V').split('.').map { p -> p.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
    val a = parts(tag)
    val b = parts(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

// Phone sign-in banner: shown while signed out, unless closed since the last sign-in state change.
internal fun bannerShown(signedIn: Boolean, closedWhileSignedOut: Boolean) = !signedIn && !closedWhileSignedOut
// The car's gestures have no buttons: the first video played on a watch page shows them (gestureHint),
// while the video is on screen (not behind another app or the audio-only cover).
internal fun takeGestureHint(prefs: SharedPreferences, onWatch: Boolean, visible: Boolean, shownThisSession: Boolean): Boolean {
    if (!onWatch || !visible || shownThisSession) return false
    // A passenger or another driver uses the car too: the hint comes back on the first video of each car screen, for
    // the first GESTURE_HINT_SESSIONS of them. The old once-only flag counts as one.
    val shown = prefs.getInt("gestureHints", if (prefs.getBoolean("gestureHintShown", false)) 1 else 0)
    if (shown >= GESTURE_HINT_SESSIONS) return false
    prefs.edit().putInt("gestureHints", shown + 1).apply()
    return true
}

internal fun bannerClosed(prefs: SharedPreferences) = prefs.getBoolean("bannerClosed", false)
internal fun closeBanner(prefs: SharedPreferences) = prefs.edit().putBoolean("bannerClosed", true).apply()

/** Records the sign-in state [signedIn]; a change clears the banner's closing. True when it went from out to in. */
internal fun signInChanged(prefs: SharedPreferences, signedIn: Boolean): Boolean {
    val was = prefs.getBoolean("signedIn", signedIn) // first run: no change
    val edit = prefs.edit().putBoolean("signedIn", signedIn)
    if (was != signedIn) edit.putBoolean("bannerClosed", false)
    edit.apply()
    return !was && signedIn
}

// Google's sign-in for YouTube, back to the mobile site; the same link as the page's own "Fazer login".
private const val SIGN_IN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&uilel=3&passive=true&continue=" +
    "https%3A%2F%2Fwww.youtube.com%2Fsignin%3Faction_handle_signin%3Dtrue%26app%3Dm%26next%3D%252F"

/**
 * Phone launcher screen: YouTube, signed in or not (prioritizing signed-out usage). WebView cookies are
 * app-wide, so the car WebView shares the optional session. No user-agent spoofing is performed.
 */
class LoginActivity : Activity() {
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) =
        locationAnswered()

    private var client: OfflineRetry? = null
    private var web: WebView? = null
    private var barBox: FrameLayout? = null
    private var authOverlay: View? = null
    private var authTitleView: TextView? = null
    private var authMessageView: TextView? = null
    private var offlineOverlay: View? = null
    private var lastRetryUrl: String = SIGN_IN_URL
    private var lastSessionClearedAt = 0L
    private var rendererDead = false
    private var loadingUrl: String? = null
    private var bar: RemoteBar? = null
    private var banner: View? = null
    private var installBanner: View? = null
    private val authTimeout = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        val target = loadingUrl
        if (!isPhoneAuthFlow(target)) return@Runnable
        authLog("timeout host=${UrlPolicy.sanitizeUrlForLog(target)}")
        web?.stopLoading()
        showAuthError(
            title = getString(R.string.auth_timeout_title),
            message = getString(R.string.auth_timeout_message),
            retryUrl = target ?: SIGN_IN_URL,
        )
    }
    // Phone -> car: the same session the steering wheel uses; it opens the video in the car, or keeps it for later.
    private val car by lazy { MediaController(this, mediaSession(this).sessionToken) }

    private fun authLog(event: String) {
        if (BuildConfig.DEBUG) Log.d(AUTH_LOG_TAG, event)
    }

    private fun cancelAuthTimeout() {
        AppExecutors.mainHandler.removeCallbacks(authTimeout)
    }

    private fun armAuthTimeout(url: String?) {
        cancelAuthTimeout()
        if (isPhoneAuthFlow(url)) {
            AppExecutors.mainHandler.postDelayed(authTimeout, AUTH_LOAD_TIMEOUT_MS)
        }
    }

    private fun hideAuthError() {
        authOverlay?.visibility = View.GONE
    }

    private fun showAuthError(title: String, message: String, retryUrl: String) {
        cancelAuthTimeout()
        lastRetryUrl = UrlPolicy.safePhoneUrl(retryUrl)
        offlineOverlay?.visibility = View.GONE
        authTitleView?.text = title
        authMessageView?.text = message
        authOverlay?.visibility = View.VISIBLE
    }

    private fun loadPhoneUrl(target: String, fromRetry: Boolean = false) {
        if (rendererDead || web == null) {
            authLog("recreate-on-load dead=$rendererDead")
            recreate()
            return
        }
        val safe = UrlPolicy.safePhoneUrl(target)
        hideAuthError()
        offlineOverlay?.visibility = View.GONE
        cancelAuthTimeout()
        loadingUrl = safe
        barBox?.visibility = if (isPhoneAuthFlow(safe)) View.GONE else View.VISIBLE
        if (fromRetry) authLog("retry host=${UrlPolicy.sanitizeUrlForLog(safe)}")
        web?.apply {
            stopLoading()
            loadUrl(safe)
        }
        armAuthTimeout(safe)
    }

    private fun buildAuthErrorOverlay(): View = FrameLayout(this).apply {
        val dp = resources.displayMetrics.density
        setBackgroundColor(android.graphics.Color.BLACK)
        visibility = View.GONE
        isClickable = true
        addView(ScrollView(context).apply {
            isFillViewport = true
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
                addView(TextView(context).apply {
                    authTitleView = this
                    setTextColor(android.graphics.Color.WHITE)
                    textSize = 20f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = android.view.Gravity.CENTER
                })
                addView(TextView(context).apply {
                    authMessageView = this
                    setTextColor(0xB3FFFFFF.toInt())
                    textSize = 15f
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, (12 * dp).toInt(), 0, (24 * dp).toInt())
                })
                addView(Button(context).apply {
                    setText(R.string.auth_retry)
                    setOnClickListener { loadPhoneUrl(lastRetryUrl, fromRetry = true) }
                }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = (8 * dp).toInt() })
                addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                    setText(R.string.auth_back_youtube)
                    setTextColor(android.graphics.Color.WHITE)
                    setOnClickListener { loadPhoneUrl(UrlPolicy.YOUTUBE_MOBILE_ORIGIN) }
                }, LinearLayout.LayoutParams(-2, -2))
            }, FrameLayout.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -1))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        // Spec app-bar-icon: the launcher icon beside "YouAuto", the only cue that this is not the YouTube site.
        // Drawn at 32dp: at the bar's own size the adaptive icon fills its height and outweighs the title. The bar puts no
        // space between the icon and the title, so the icon carries 12dp of it on its end side (the left one in RTL).
        actionBar?.apply {
            val dp = resources.displayMetrics.density
            val px = (32 * dp).toInt()
            val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
            getDrawable(R.mipmap.ic_launcher)!!.apply { setBounds(0, 0, px, px) }.draw(android.graphics.Canvas(bmp))
            setIcon(android.graphics.drawable.LayerDrawable(arrayOf(android.graphics.drawable.BitmapDrawable(resources, bmp)))
                .apply { setLayerInsetEnd(0, (12 * dp).toInt()) })
            setDisplayShowHomeEnabled(true)
        }
        val offline = offlineView(this).also { offlineOverlay = it }
        val errorOverlay = buildAuthErrorOverlay().also { authOverlay = it }
        val barContainer = FrameLayout(this).also { barBox = it } // the remote bar sets its own visibility; this hides it on Google's sign-in
        val retrying = object : OfflineRetry(this, offline) {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                loadingUrl = url
                barContainer.visibility = if (isPhoneAuthFlow(url)) View.GONE else View.VISIBLE
                authLog("pageStarted host=${UrlPolicy.sanitizeUrlForLog(url)}")
                if (url != null && url != "about:blank") armAuthTimeout(url)
            }

            override fun onLoaded(view: WebView) {
                cancelAuthTimeout()
                val current = view.url
                loadingUrl = current
                barContainer.visibility = if (isPhoneAuthFlow(current)) View.GONE else View.VISIBLE
                authLog("pageFinished host=${UrlPolicy.sanitizeUrlForLog(current)} injectPhoneJs=${shouldInjectPhoneJs(current)}")
                if (shouldInjectPhoneJs(current)) {
                    view.evaluateJavascript(PHONE_JS, null)
                }
                checkSignIn()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    cancelAuthTimeout()
                    authLog("error code=${error.errorCode} host=${UrlPolicy.sanitizeUrlForLog(request.url?.toString())}")
                }
                super.onReceivedError(view, request, error)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                val reqUrl = request.url?.toString()
                if (!request.isForMainFrame || !isPhoneAuthFlow(reqUrl)) return
                val code = errorResponse.statusCode
                if (code < 400) return
                authLog("httpError code=$code host=${UrlPolicy.sanitizeUrlForLog(reqUrl)}")
                showAuthError(
                    title = getString(R.string.auth_error_title),
                    message = getString(R.string.auth_error_message, "HTTP $code"),
                    retryUrl = reqUrl ?: SIGN_IN_URL,
                )
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                cancelAuthTimeout()
                authLog("sslError code=${error.primaryError} host=${UrlPolicy.sanitizeUrlForLog(error.url)}")
                super.onReceivedSslError(view, handler, error)
                if (isPhoneAuthFlow(error.url)) {
                    showAuthError(
                        title = getString(R.string.auth_error_title),
                        message = getString(R.string.auth_error_message, "SSL ${error.primaryError}"),
                        retryUrl = error.url ?: SIGN_IN_URL,
                    )
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                cancelAuthTimeout()
                rendererDead = true
                authLog("renderProcessGone didCrash=${detail.didCrash()}")
                runCatching {
                    SessionManager.unregisterPhoneWebView(view)
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy()
                }
                web = null
                showAuthError(
                    title = getString(R.string.auth_renderer_title),
                    message = getString(R.string.auth_renderer_message),
                    retryUrl = loadingUrl ?: UrlPolicy.YOUTUBE_MOBILE_ORIGIN,
                )
                return true
            }

            // Every main-frame navigation, page loads and in-page ones alike.
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                barContainer.visibility = if (isPhoneAuthFlow(url)) View.GONE else View.VISIBLE
            }

            // Restrict phone WebView to HTTPS YouTube and explicit Google/YouTube SSO pages (no native bridge on auth).
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val target = request.url?.toString()
                val allowed = UrlPolicy.isAllowedPhoneUrl(target)
                if (!allowed) {
                    authLog("blocked host=${UrlPolicy.sanitizeUrlForLog(target)}")
                    showAuthError(
                        title = getString(R.string.auth_blocked_title),
                        message = getString(R.string.auth_blocked_message),
                        retryUrl = SIGN_IN_URL,
                    )
                }
                return !allowed
            }
        }.also { client = it }
        bar = RemoteBar(this).also { it.bind(car); barContainer.addView(it) }
        val page = FrameLayout(this).apply {
            addView(WebView(context).also { web = it }.apply {
                hardenWebViewSettings(settings)
                settings.mediaPlaybackRequiresUserGesture = true // no autoplay on the phone; PHONE_JS pauses the rest
                // Origin-scoped WebMessageListener: never injected on Google/YouTube auth or external pages.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    WebViewCompat.addWebMessageListener(
                        this,
                        "remote",
                        setOf(UrlPolicy.YOUTUBE_MOBILE_ORIGIN),
                    ) { _, message, sourceOrigin, isMainFrame, _ ->
                        val epoch = SessionManager.currentEpoch()
                        if (!SessionManager.isCurrent(epoch)) return@addWebMessageListener
                        val parsed = BridgeMessages.parsePhoneMessage(message.data, isMainFrame, sourceOrigin.toString())
                            ?: return@addWebMessageListener
                        if (parsed is PhoneMessage.Cast) {
                            runOnUiThread {
                                if (!SessionManager.isCurrent(epoch)) return@runOnUiThread
                                if (!carPlaying()) {
                                    android.widget.Toast.makeText(
                                        this@LoginActivity, R.string.video_saved,
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                                car.transportControls.playFromMediaId(parsed.videoId, null)
                            }
                        }
                    }
                }
                webViewClient = retrying
                SessionManager.registerPhoneWebView(this)
                // No sign-in required: optional sign-in uses accounts.google.com without any native bridge.
                loadUrl(UrlPolicy.safePhoneUrl(UrlPolicy.YOUTUBE_MOBILE_ORIGIN))
            })
            addView(offline)
            addView(errorOverlay)
        }
        setContentView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(installBanner().also { installBanner = it })
            addView(signInBanner().also { banner = it })
            addView(page, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
            addView(barContainer)
        })
        lastSessionClearedAt = prefs(this).getLong("sessionClearedAt", 0L)
        checkSignIn()
        if (savedInstanceState == null) {
            checkUpdate()
            // Audio-only turned on in the car: the car can't ask for location, so the phone does on its next launch.
            if (flag(this, "audioWhileMoving")) requestLocation()
        }
    }

    // Back from KingInstaller (or the system) after a reinstall: the warning goes away without restarting the app.
    override fun onResume() {
        super.onResume()
        web?.onResume()
        bar?.setActive(true)
        // KingInstaller may have just been installed (or removed): rebuild the strip so its text and button follow.
        installBanner?.let { old ->
            val parent = old.parent as? android.view.ViewGroup ?: return@let
            val at = parent.indexOfChild(old)
            parent.removeView(old)
            parent.addView(installBanner().also { installBanner = it }, at)
        }
        // Back from Settings after logout/session clear: wipe phone WebView state and reload signed out.
        if (!SessionManager.isClearing()) {
            val clearedAt = prefs(this).getLong("sessionClearedAt", 0L)
            if (clearedAt > lastSessionClearedAt) {
                lastSessionClearedAt = clearedAt
                web?.apply {
                    stopLoading()
                    clearCache(true)
                    clearHistory()
                    clearFormData()
                    loadUrl(UrlPolicy.safePhoneUrl(UrlPolicy.YOUTUBE_MOBILE_ORIGIN))
                }
            }
        }
        checkSignIn()
    }

    // Spec install-check: flag icon, "Reinstale pelo KingInstaller" and the effect, open/get KingInstaller and X (Ignorar,
    // until the app is installed again). Same strip as the sign-in banner, which it replaces while shown.
    private fun installBanner() = android.widget.LinearLayout(this).apply {
        val dp = resources.displayMetrics.density
        gravity = android.view.Gravity.CENTER_VERTICAL
        setBackgroundColor(0xFF1F1F1F.toInt())
        setPadding((12 * dp).toInt(), (8 * dp).toInt(), 0, (8 * dp).toInt())
        val white = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
        val (title, text) = installTextsNow()
        addView(android.widget.ImageView(context).apply {
            setImageResource(R.drawable.ic_flag)
            imageTintList = white
        })
        addView(android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            addView(android.widget.TextView(context).apply {
                setText(title)
                setTextColor(android.graphics.Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            addView(android.widget.TextView(context).apply {
                setText(text)
                setTextColor(0xB3FFFFFF.toInt())
            })
            addView(android.widget.Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                val king = packageManager.getLaunchIntentForPackage(KING_PACKAGE)
                when (kingAction(king != null)) {
                    KingAction.OPEN -> { setText(R.string.install_open_king); setOnClickListener { startActivity(king) } }
                    KingAction.DOWNLOAD -> {
                        setText(R.string.install_get_king)
                        setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(KING_RELEASES))) }
                    }
                }
                setPadding(0, 0, 0, 0)
                minWidth = 0
                minimumWidth = 0
            })
        }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        addView(android.widget.ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = white
            contentDescription = getString(R.string.install_ignore)
            setBackgroundResource(obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless)).run {
                getResourceId(0, 0).also { recycle() }
            })
            minimumWidth = (48 * dp).toInt()
            minimumHeight = (48 * dp).toInt()
            setOnClickListener {
                prefs(this@LoginActivity).edit().putLong("installIgnoredAt", installedAt()).apply()
                checkSignIn()
            }
        })
    }

    // Account icon, "Entre para ver suas inscrições no carro", Entrar (Google's sign-in here) and X (closes until the next change).
    private fun signInBanner() = android.widget.LinearLayout(this).apply {
        val dp = resources.displayMetrics.density
        gravity = android.view.Gravity.CENTER_VERTICAL
        setBackgroundColor(0xFF1F1F1F.toInt()) // same as the remote bar
        setPadding((12 * dp).toInt(), (4 * dp).toInt(), 0, (4 * dp).toInt())
        val white = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
        addView(android.widget.ImageView(context).apply {
            setImageResource(R.drawable.ic_account_circle)
            imageTintList = white
        })
        addView(android.widget.TextView(context).apply {
            setText(R.string.banner_text)
            setTextColor(android.graphics.Color.WHITE)
            setPadding((12 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        addView(android.widget.Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            setText(R.string.banner_signin)
            setOnClickListener {
                authLog("signInButtonTapped")
                loadPhoneUrl(SIGN_IN_URL)
            }
        })
        addView(android.widget.ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = white
            contentDescription = getString(R.string.close)
            setBackgroundResource(obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless)).run {
                getResourceId(0, 0).also { recycle() }
            })
            minimumWidth = (48 * dp).toInt()
            minimumHeight = (48 * dp).toInt()
            setOnClickListener {
                closeBanner(prefs(this@LoginActivity))
                checkSignIn()
            }
        })
    }

    // SAPISID is the cookie Google sets on sign-in (as in MediaService). On sign-in: toast, and the car reloads signed in.
    private fun checkSignIn() {
        if (SessionManager.isClearing()) return
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val signedIn = "SAPISID=" in cm.getCookie("https://m.youtube.com").orEmpty() ||
            "SAPISID=" in cm.getCookie("https://www.youtube.com").orEmpty()
        val p = prefs(this)
        if (signInChanged(p, signedIn)) {
            authLog("signedInChanged signedIn=$signedIn")
            android.widget.Toast.makeText(this, R.string.signed_in_toast, android.widget.Toast.LENGTH_LONG).show()
            currentCarLink()?.reload()
        }
        val install = installWarningNow()
        installBanner?.visibility = if (install) View.VISIBLE else View.GONE
        // One banner at a time: a wrong install keeps the car from working, signing in does not.
        banner?.visibility = if (!install && bannerShown(signedIn, bannerClosed(p))) View.VISIBLE else View.GONE
        // The car notification needs this (Android 13+); asked once, right after the warning it serves shows.
        if (install && android.os.Build.VERSION.SDK_INT >= 33 && !p.getBoolean("notifAsked", false) &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            p.edit().putBoolean("notifAsked", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    // Offers a newer GitHub release once per launch, until it's installed or skipped. Missing releases (404) and errors stay silent.
    private fun checkUpdate() {
        val app = applicationContext
        val pkg = packageName
        AppExecutors.executeIo {
            val body = runCatching {
                SecureHttp.getText(
                    url = RELEASES_API,
                    isAllowed = UrlPolicy::isAllowedReleasesApiUrl,
                    headers = mapOf("Accept" to "application/vnd.github+json"),
                    maxBytes = 256 * 1024,
                )
            }.getOrNull() ?: return@executeIo
            val current = runCatching { app.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: return@executeIo
            val (tag, page) = parseReleaseUpdate(body, current) ?: return@executeIo
            if (prefs(app).getString("skippedUpdate", null) == tag) return@executeIo
            AppExecutors.postMain {
                if (isFinishing || isDestroyed) return@postMain
                android.app.AlertDialog.Builder(this)
                    .setTitle(getString(R.string.update_title, tag))
                    .setMessage(R.string.update_message)
                    .setPositiveButton(R.string.update_download) { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page))) }
                    .setNegativeButton(R.string.update_skip) { _, _ -> prefs(app).edit().putString("skippedUpdate", tag).apply() }
                    .show()
            }
        }
    }

    override fun onDestroy() {
        cancelAuthTimeout()
        bar?.release()
        bar = null
        barBox = null
        authOverlay = null
        authTitleView = null
        authMessageView = null
        offlineOverlay = null
        client?.release()
        client = null
        web?.let {
            SessionManager.unregisterPhoneWebView(it)
            it.destroy() // e.g. on rotation: the old page must not keep loading in the background
        }
        web = null
        super.onDestroy()
    }

    override fun onPause() {
        cancelAuthTimeout()
        super.onPause()
        bar?.setActive(false)
        web?.onPause()
        if (!SessionManager.isClearing()) CookieManager.getInstance().flush()
    }

    // Settings live here, on the phone, so they're not fiddled with while driving.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // The gear is white; tint it to the action bar's icon color so it shows in light mode too.
        val tint = obtainStyledAttributes(intArrayOf(android.R.attr.colorControlNormal)).run {
            getColorStateList(0).also { recycle() }
        }
        menu.add(R.string.settings)
            .setIcon(getDrawable(R.drawable.ic_settings)!!.mutate().apply { setTintList(tint) })
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        startActivity(Intent(this, SettingsActivity::class.java))
        return true
    }
}
