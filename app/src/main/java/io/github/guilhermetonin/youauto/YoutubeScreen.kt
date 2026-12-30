package io.github.guilhermetonin.youauto

import android.app.Presentation
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Renders a WebView onto the car's navigation Surface through a VirtualDisplay + Presentation.
 * The WebView outlives the surface (the display just loses its surface), so audio keeps going
 * while another car app is on screen; everything is torn down only when the screen is destroyed.
 *
 * Surface layout/strip tracking lives in [CarSurfaceLayout] and touch gestures live in [CarGestureController].
 */
class YoutubeScreen(ctx: CarContext) : Screen(ctx), SurfaceCallback, CarScreenLink {
    private val ui = AppExecutors.mainHandler
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var webView: WebView? = null
    private var client: OfflineRetry? = null
    private var exitFullscreen: WebChromeClient.CustomViewCallback? = null

    private var playing = false
    private var endedAt = 0L
    private var hasPrevious = false
    private var hasNext = false
    private var neighborsOf: String? = null
    private var autonav: Boolean? = null
    private var nextSent = false
    private var toggleShown = false
    private var stripWatch = false
    private var stripList = false
    private var positionMs = PlaybackState.PLAYBACK_POSITION_UNKNOWN
    private var durationMs = 0L
    private var rate = 1f
    private var published = 0L
    private var meta: MediaMetadata? = null
    private var metaKey = ""
    private var cover: AudioCover? = null
    private var end: EndPanel? = null
    private var endCounting = false
    private var hintShown = false
    private var nav: NavCard? = null
    private var navPreviewActive = false
    private val navChanged = { showNav() }
    private val navExpire = Runnable { showNav() }
    private val navPreviewEnd = Runnable {
        navPreviewActive = false
        showNav()
    }

    private val onWatch get() = videoIdFromUrl(pageUrl) != null
    override val hasPlayer get() = webView != null

    private val goHome = Runnable {
        stopEnd()
        pageUrl = UrlPolicy.safeCarUrl(choice(carContext, HOME_PAGE))
        webView?.loadUrl(pageUrl)
    }

    private val layout = CarSurfaceLayout(
        ui = ui,
        isAlive = { lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED) },
        isPlaying = { playing },
        isOnWatch = { onWatch },
        onInvalidate = { invalidate() },
        onJs = { js(it) },
    )

    private val gestures = CarGestureController(
        carContext = ctx,
        ui = ui,
        layout = layout,
        pageUrl = { pageUrl },
        onWatch = { onWatch },
        durationMs = { durationMs },
        positionMs = { positionMs },
        webView = { webView },
        root = { layout.root },
        endCounting = { endCounting },
        onEndTap = { goHome.run() },
        onInvalidate = { invalidate() },
        onJs = { js(it) },
    )

    private val speed = SpeedWatch(ctx) { updateCover() }

    private val sponsors = SponsorSkip(AppExecutors.mainExecutor) { end ->
        js(jsSeekTo(end))
        CarToast.makeText(carContext, R.string.sponsor_skipped, CarToast.LENGTH_SHORT).show()
    }

    private val navPref = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "navOverlay", "navPosition", "navSize" -> showNav()
            "textZoom" -> webView?.settings?.textZoom = choice(carContext, TEXT_ZOOM).toInt()
            "audioWhileMoving", "locationGrantedAt" -> {
                listenSpeed()
                updateCover()
            }
            "mediaButtonMode", "seekStep" -> {
                published = SystemClock.elapsedRealtime()
                session.setPlaybackState(playbackState(playing, positionMs, rate))
                invalidate()
            }
            "captions", "quality", "speed", "aspect", "skipAds", "fullscreen", "background" -> applyPlayback()
            "autoplay" -> { pushConfig(); applyAutoplay() }
        }
    }

    // Steering-wheel media keys: respects configurable mode (seek vs track) and interval (5/10/15/30 s).
    private val wheelTick = Runnable { wheel.tick() }
    private val wheel: WheelKeys = WheelKeys(
        schedule = { ui.postDelayed(wheelTick, it) },
        cancel = { ui.removeCallbacks(wheelTick) },
        act = { action ->
            val step = seekStepSeconds(carContext)
            when (action) {
                Wheel.NEXT -> js(JS_NEXT)
                Wheel.PREVIOUS -> js(previousJs(hasPrevious))
                Wheel.FORWARD -> seekByStep(step)
                Wheel.BACK -> seekByStep(-step)
            }
        },
        mode = { wheelMode(carContext) },
    )

    private val session = mediaSession(ctx).apply {
        setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(i: Intent): Boolean {
                @Suppress("DEPRECATION") // typed overload is API 33+
                val k = i.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return super.onMediaButtonEvent(i)
                val down = k.action == android.view.KeyEvent.ACTION_DOWN
                val long = k.flags and android.view.KeyEvent.FLAG_LONG_PRESS != 0
                return wheel.key(down, k.keyCode, k.repeatCount, long) || super.onMediaButtonEvent(i)
            }
            override fun onPlay() { js(JS_PLAY) }
            override fun onPause() { js(JS_PAUSE) }
            override fun onSkipToNext() {
                if (wheelMode(carContext) == WheelMode.SEEK) seekByStep(seekStepSeconds(carContext)) else js(JS_NEXT)
            }
            override fun onSkipToPrevious() {
                if (wheelMode(carContext) == WheelMode.SEEK) seekByStep(-seekStepSeconds(carContext)) else js(previousJs(hasPrevious))
            }
            override fun onSeekTo(pos: Long) { js(jsSeekTo(pos / 1000.0)) }
            override fun onCustomAction(action: String, extras: Bundle?) {
                val step = seekStepSeconds(carContext)
                when (action) {
                    REWIND -> seekByStep(-step)
                    FORWARD -> seekByStep(step)
                }
            }
            override fun onPlayFromMediaId(mediaId: String, extras: Bundle?) = open(watchUrl(mediaId))
            override fun onPlayFromSearch(query: String?, extras: Bundle?) {
                if (query.isNullOrBlank()) js(JS_PLAY) else searchToPlay(query, ::open)
            }
        })
    }

    init {
        registerCarLink(this)
        ctx.getCarService(AppManager::class.java).setSurfaceCallback(this)
        pendingUrl?.let { pageUrl = it }
        pendingUrl = null
        pageUrl = startUrl(prefs(ctx), pageUrl)
        setPlaying(false)
        listenSpeed()
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                stopSpeed()
                teardown()
                unregisterCarLink(this@YoutubeScreen)
                session.setCallback(idleCallback)
                session.setPlaybackState(playbackState(false))
            }
        })
    }

    private fun seekByStep(seconds: Int) {
        js(jsSeekBy(seconds))
        if (onWatch && durationMs > 0) gestures.showSeekFeedback(seconds)
    }

    private fun listenSpeed() {
        if (!flag(carContext, "audioWhileMoving")) return stopSpeed()
        speed.start()
    }

    private fun stopSpeed() {
        speed.stop()
        updateCover()
    }

    private fun updateCover() {
        val on = speed.moving && flag(carContext, "audioWhileMoving")
        cover?.update(on, meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(), meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))
        placeEnd()
    }

    private fun open(url: String) {
        val safeUrl = UrlPolicy.safeCarUrl(url)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) return waitForCar(safeUrl)
        stopEnd()
        pageUrl = safeUrl
        val wv = webView
        if (wv != null) wv.loadUrl(safeUrl) else sharedSession?.setPlaybackState(waitingForCar())
    }

    override fun reload() {
        if (SessionManager.isClearing()) return
        webView?.reload()
    }

    override fun prepareLogout() {
        AppExecutors.postMain {
            stopEnd()
            sponsors.reset()
            meta = null
            metaKey = ""
            durationMs = 0L
            positionMs = PlaybackState.PLAYBACK_POSITION_UNKNOWN
            neighborsOf = null
            hasPrevious = false
            hasNext = false
            resumeAt = null
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                clearCache(true)
                clearHistory()
                clearFormData()
            }
            invalidate()
        }
    }

    override fun resetToHome() {
        AppExecutors.postMain {
            pageUrl = UrlPolicy.safeCarUrl(choice(carContext, HOME_PAGE))
            webView?.loadUrl(pageUrl)
            invalidate()
        }
    }

    override fun pushConfig() {
        val flags = FLAGS.associate { it.key to flag(carContext, it.key) }
        js(jsUpdateConfig(choice(carContext, QUALITY), choice(carContext, SPEED), choice(carContext, ASPECT), flags))
    }

    override fun applyPlayback() {
        pushConfig()
        js(JS_APPLY_QUALITY)
        js(JS_APPLY_PLAYBACK)
    }

    /** Manually toggles fullscreen CSS mode on the current video without reloading or losing playback position. */
    override fun toggleFullscreen() {
        AppExecutors.postMain {
            val next = !flag(carContext, "fullscreen")
            setFlag(carContext, "fullscreen", next)
            applyPlayback()
            if (next) layout.fitToArea()
            invalidate()
        }
    }

    private fun js(code: String) { webView?.evaluateJavascript(code, null) }

    private fun setPlaying(p: Boolean) {
        val visible = display?.surface != null && cover?.shown != true && screenManager.top === this
        if (p) stopEnd()
        if (p && takeGestureHint(prefs(carContext), onWatch, visible, hintShown)) {
            hintShown = true
            gestures.hint?.show()
        }
        playing = p
        if (!p) layout.resetCollapsedIfStopped()
        layout.armCollapse()
        published = SystemClock.elapsedRealtime()
        session.setPlaybackState(playbackState(p, positionMs, rate))
        invalidate()
        dropVideoIfGone()
    }

    private fun setNeighbors(prev: Boolean, next: Boolean) {
        if (prev == hasPrevious && next == hasNext) return
        hasPrevious = prev
        hasNext = next
        invalidate()
    }

    private fun applyAutoplay() {
        val cm = CookieManager.getInstance()
        val pref = cm.getCookie("https://m.youtube.com").orEmpty().split("; ").firstOrNull { it.startsWith("PREF=") }?.substring(5)
        cm.setCookie(
            "https://m.youtube.com",
            "PREF=${prefWithAutoplay(pref, flag(carContext, "autoplay"))}; Domain=.youtube.com; Path=/; Max-Age=63072000; Secure",
        )
    }

    private fun setEnded(ended: Boolean, an: Int, video: String) {
        autonav = autonavState(an, flag(carContext, "autoplay"))
        endedAt = if (!ended) 0L else endedAt.takeIf { it > 0 } ?: SystemClock.uptimeMillis()
        if (earlyNextDue(ended, autonav, pageUrl, nextSent, video)) {
            nextSent = true
            js(JS_NEXT)
        }
        if (!ended) nextSent = false
        val due = flag(carContext, "fullscreen") && endCountdownDue(ended, autonav, SystemClock.uptimeMillis() - endedAt)
        val seen = screenManager.top === this && display?.surface != null
        if (!ended || !seen) stopEnd() else if (due && !endCounting) startEnd()
    }

    private fun startEnd() {
        val panel = end ?: return
        endCounting = true
        panel.setText(carContext.getString(R.string.going_home, carContext.getString(homeLabel(prefs(carContext)))))
        placeEnd()
        panel.show()
        ui.removeCallbacks(goHome)
        ui.postDelayed(goHome, 5000)
    }

    private fun stopEnd() {
        if (!endCounting) return
        endCounting = false
        ui.removeCallbacks(goHome)
        end?.hide()
        placeEnd()
    }

    private fun placeEnd() {
        val overCover = endCounting && cover?.shown == true
        cover?.hideArt(overCover)
        end?.place(overCover)
    }

    private fun dropVideoIfGone() {
        if (metaKey.isEmpty() || playToggleShown(pageUrl, playing)) return
        meta = null
        metaKey = ""
        durationMs = 0L
        positionMs = PlaybackState.PLAYBACK_POSITION_UNKNOWN
        session.setMetadata(null)
        session.setPlaybackState(playbackState(false))
        updateCover()
    }

    private fun setTime(id: String, seconds: Int, duration: Int, playbackRate: Float) {
        resumeAt = id to seconds
        if (flag(carContext, "sponsorBlock")) sponsors.onTime(id, seconds)
        val now = SystemClock.elapsedRealtime()
        val expected = positionMs + if (playing) ((now - published) * rate).toLong() else 0L
        positionMs = seconds * 1000L
        if (playbackRate != rate || kotlin.math.abs(positionMs - expected) > 1500) {
            rate = playbackRate
            published = now
            session.setPlaybackState(playbackState(playing, positionMs, rate))
        } else {
            positionMs = expected
        }
        val ms = duration * 1000L
        if (ms > 0 && ms != durationMs) {
            durationMs = ms
            meta?.let { session.setMetadata(MediaMetadata.Builder(it).putLong(MediaMetadata.METADATA_KEY_DURATION, ms).build()) }
        }
    }

    private fun setMeta(title: String, artist: String, art: String) {
        val epoch = SessionManager.currentEpoch()
        if (!SessionManager.isCurrent(epoch)) return
        val key = "$title|$artist|$art"
        if (key == metaKey) return
        metaKey = key
        durationMs = 0L
        fun publish(bmp: Bitmap?) {
            if (!SessionManager.isCurrent(epoch) || metaKey != key || !lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) return
            meta = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .apply { bmp?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .apply { if (durationMs > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs) }
                .build()
            session.setMetadata(meta)
            updateCover()
        }
        publish(null)
        if (!UrlPolicy.isAllowedThumbUrl(art)) return
        AppExecutors.executeIo {
            if (!SessionManager.isCurrent(epoch) || metaKey != key) return@executeIo
            val bmp = runCatching {
                val bytes = SecureHttp.getBytes(
                    url = art,
                    isAllowed = UrlPolicy::isAllowedThumbUrl,
                    maxBytes = ThumbCache.MAX_FILE_BYTES,
                )
                if (!SessionManager.isCurrent(epoch) || metaKey != key) return@runCatching null
                val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                val (w, h) = artSize(full.width, full.height)
                if (w != full.width || h != full.height) {
                    Bitmap.createScaledBitmap(full, w, h, true).also { if (it !== full) full.recycle() }
                } else full
            }.getOrNull()
            AppExecutors.postMain { publish(bmp) }
        }
    }

    private fun icon(id: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, id)).build()

    private fun goTo(url: String) {
        pageUrl = UrlPolicy.safeCarUrl(url)
        webView?.loadUrl(pageUrl)
        screenManager.popToRoot()
    }

    private fun mapAction(key: String): Action {
        val isSeekMode = wheelMode(carContext) == WheelMode.SEEK
        return when (key) {
            "previous" -> Action.Builder()
                .setIcon(icon(if (isSeekMode) R.drawable.ic_rewind else R.drawable.ic_skip_previous))
                .setOnClickListener {
                    if (isSeekMode) seekByStep(-seekStepSeconds(carContext)) else js(previousJs(hasPrevious))
                }.build()
            "next" -> Action.Builder()
                .setIcon(icon(if (isSeekMode) R.drawable.ic_forward else R.drawable.ic_skip_next))
                .setOnClickListener {
                    if (isSeekMode) seekByStep(seekStepSeconds(carContext)) else js(JS_NEXT)
                }.build()
            "playlist" -> Action.Builder().setIcon(icon(R.drawable.ic_video_library)).setOnClickListener {
                stopEnd()
                openPlaylist()
            }.build()
            "goto" -> Action.Builder().setIcon(icon(R.drawable.ic_video_library))
                .setOnClickListener { screenManager.push(HomeMenuScreen(carContext, ::goTo)) }.build()
            else -> Action.Builder()
                .setIcon(icon(R.drawable.ic_settings))
                .setOnClickListener {
                    stopEnd()
                    val wv = webView ?: return@setOnClickListener openSettings(emptyList())
                    wv.evaluateJavascript(JS_AUDIO_TRACKS) { r ->
                        val a = runCatching { org.json.JSONArray(r) }.getOrNull()
                        openSettings(if (a == null) emptyList() else List(a.length(), a::getString))
                    }
                }
                .build()
        }
    }

    private fun openPlaylist() {
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val wv = webView ?: return screenManager.push(PlaylistScreen(carContext, null, limit) {})
        wv.evaluateJavascript(JS_PLAYLIST) { r ->
            screenManager.push(PlaylistScreen(carContext, parsePlaylistPanel(r, videoIdFromUrl(pageUrl)), limit) { url ->
                if (url == null) screenManager.popToRoot() else goTo(url)
            })
        }
    }

    /** Shows a 6-second sample turn card on the car screen to test position, size, and visibility. */
    override fun previewNavCard() {
        AppExecutors.postMain {
            val card = nav ?: return@postMain
            ui.removeCallbacks(navExpire)
            ui.removeCallbacks(navPreviewEnd)
            navPreviewActive = true
            card.configure(choice(carContext, NAV_POSITION), choice(carContext, NAV_SIZE))
            val sample = NavInstruction(
                distance = carContext.getString(R.string.nav_preview_distance),
                maneuver = carContext.getString(R.string.nav_preview_maneuver),
                app = "com.waze",
            )
            val badge = runCatching { carContext.packageManager.getApplicationIcon("com.waze") }.getOrNull()
            card.show(sample, badge)
            ui.postDelayed(navPreviewEnd, 6_000L)
        }
    }

    private fun openSettings(tracks: List<String>) {
        screenManager.push(
            SettingsScreen(
                ctx = carContext,
                onGo = ::goTo,
                tracks = tracks,
                onTrack = { js(jsSetAudioTrack(it)) },
                pageUrl = pageUrl,
                onPlaylist = ::openPlaylist,
                onToggleFullscreen = ::toggleFullscreen,
                onPreviewNav = ::previewNavCard,
            ) {
                webView?.settings?.textZoom = choice(carContext, TEXT_ZOOM).toInt()
                applyPlayback()
                listenSpeed()
                updateCover()
                showNav()
                session.setPlaybackState(playbackState(playing, positionMs, rate))
                invalidate()
            }
        )
    }

    private fun ActionStrip.Builder.add(a: Action) =
        addAction(if (layout.pin) Action.Builder(a).setFlags(Action.FLAG_IS_PERSISTENT).build() else a)

    override fun onGetTemplate(): Template {
        layout.stripsShown()
        val pinned = stripsPinned(onWatch, playing, carContext.carAppApiLevel)
        if (pinned != layout.pin) {
            layout.pin = pinned
            layout.fitToArea()
        }
        if (layout.collapsed && playing && onWatch) {
            toggleShown = true
            stripWatch = onWatch
            stripList = playlistRowShown(pageUrl)
            return NavigationTemplate.Builder()
                .setActionStrip(ActionStrip.Builder().addAction(
                    Action.Builder().setIcon(icon(R.drawable.ic_pause)).setOnClickListener { js(JS_TOGGLE) }.build()
                ).build())
                .build()
        }
        return NavigationTemplate.Builder()
            .setActionStrip(
                ActionStrip.Builder()
                    .add(Action.Builder().setIcon(icon(R.drawable.ic_arrow_back)).setOnClickListener {
                        stopEnd()
                        exitFullscreen?.onCustomViewHidden() ?: webView?.goBack()
                    }.build())
                    .add(Action.Builder().setIcon(icon(R.drawable.ic_home)).setOnClickListener {
                        stopEnd()
                        pageUrl = UrlPolicy.safeCarUrl(choice(carContext, HOME_PAGE))
                        webView?.loadUrl(pageUrl)
                    }.build())
                    .apply {
                        toggleShown = playToggleShown(pageUrl, playing)
                        if (toggleShown) {
                            add(Action.Builder().setIcon(icon(if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow)).setOnClickListener { js(JS_TOGGLE) }.build())
                        }
                    }
                    .add(Action.Builder().setIcon(icon(R.drawable.ic_search)).setOnClickListener {
                        stopEnd()
                        screenManager.push(SearchScreen(carContext) { query ->
                            pageUrl = UrlPolicy.safeCarUrl(searchUrl(query))
                            webView?.loadUrl(pageUrl)
                        })
                    }.build())
                    .build()
            )
            .setMapActionStrip(
                ActionStrip.Builder().apply {
                    stripWatch = onWatch
                    stripList = playlistRowShown(pageUrl)
                    for (key in mapStrip(onWatch, hasNext, stripList, wheelMode(carContext) == WheelMode.SEEK)) add(mapAction(key))
                }.build()
            )
            .build()
    }

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        val size = listOf(container.width, container.height, container.dpi)
        if (display != null && size == layout.displaySize) {
            display?.surface = surface
            return
        }
        teardown()
        val dm = carContext.getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay("youtube", container.width, container.height, container.dpi, surface, 0)
        display = vd
        layout.displaySize = size
        presentation = Presentation(carContext, vd.display, android.R.style.Theme_DeviceDefault_NoActionBar).apply {
            val frame = FrameLayout(context)
            val offline = offlineView(context, car = true)
            val wv = WebView(context).apply {
                hardenWebViewSettings(settings)
                settings.mediaPlaybackRequiresUserGesture = false
                settings.textZoom = choice(carContext, TEXT_ZOOM).toInt()
                if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    WebViewCompat.addWebMessageListener(
                        this,
                        "yta",
                        setOf(UrlPolicy.YOUTUBE_MOBILE_ORIGIN),
                    ) { _, message, sourceOrigin, isMainFrame, _ ->
                        val epoch = SessionManager.currentEpoch()
                        if (!SessionManager.isCurrent(epoch)) return@addWebMessageListener
                        val parsed = BridgeMessages.parseCarMessage(message.data, isMainFrame, sourceOrigin.toString())
                            ?: return@addWebMessageListener
                        AppExecutors.postMain {
                            if (!SessionManager.isCurrent(epoch)) return@postMain
                            when (parsed) {
                                is CarMessage.Playing -> setPlaying(parsed.playing)
                                is CarMessage.Time -> setTime(parsed.id, parsed.seconds, parsed.duration, parsed.rate)
                                is CarMessage.Meta -> setMeta(parsed.title, parsed.artist, parsed.art)
                                is CarMessage.Neighbors -> setNeighbors(parsed.previous, parsed.next)
                                is CarMessage.Ended -> setEnded(parsed.ended, parsed.autonav, parsed.video)
                                is CarMessage.SaveQuality -> setChoice(carContext, QUALITY, parsed.quality)
                                is CarMessage.SaveSpeed -> setChoice(carContext, SPEED, parsed.speed)
                            }
                        }
                    }
                }
                webViewClient = object : OfflineRetry(carContext, offline) {
                    override fun onLoaded(view: WebView) {
                        pushConfig()
                        view.evaluateJavascript(PAGE_JS, null)
                        layout.fitToArea()
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        val url = request.url.toString()
                        if (isCarSignIn(url)) {
                            if (screenManager.top !is SignInScreen) screenManager.push(SignInScreen(carContext))
                            return true
                        }
                        return !UrlPolicy.isAllowedCarUrl(url)
                    }

                    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                        url ?: return
                        pageUrl = url
                        if (videoIdFromUrl(url) != neighborsOf) {
                            neighborsOf = videoIdFromUrl(url)
                            setNeighbors(false, false)
                        }
                        if (playToggleShown(url, playing) != toggleShown || stripStale(url, stripWatch, stripList)) invalidate()
                        if (videoIdFromUrl(url) == null) layout.expand()
                        layout.armCollapse()
                        dropVideoIfGone()
                    }
                }
                client = webViewClient as OfflineRetry
                webChromeClient = object : WebChromeClient() {
                    private var custom: View? = null

                    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                        custom = view
                        exitFullscreen = callback
                        frame.addView(view, 1)
                        layout.fitToArea()
                    }

                    override fun onHideCustomView() {
                        custom?.let(frame::removeView)
                        custom = null
                        exitFullscreen = null
                    }
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    val start = carContext.assets.open("page_start.js").bufferedReader().use { it.readText() }
                    val flags = FLAGS.associate { it.key to flag(carContext, it.key) }
                    val cfg = jsUpdateConfig(choice(carContext, QUALITY), choice(carContext, SPEED), choice(carContext, ASPECT), flags)
                    WebViewCompat.addDocumentStartJavaScript(this, "$cfg;$start", setOf(UrlPolicy.YOUTUBE_MOBILE_ORIGIN))
                }
                applyAutoplay()
                loadUrl(UrlPolicy.safeCarUrl(withResume(pageUrl, resumeAt)))
            }
            webView = wv
            layout.root = frame
            frame.addView(wv)
            frame.addView(SkipBubble(context, ui).also { gestures.skip = it }.view)
            frame.addView(DragPanel(context).also { gestures.drag = it }.view)
            frame.addView(GestureHint(context, ui).also { gestures.hint = it }.view)
            frame.addView(offline)
            frame.addView(AudioCover(context).also { cover = it }.view)
            frame.addView(NavCard(context).also { nav = it }.view)
            frame.addView(EndPanel(context).also { end = it }.view)
            onNavChanged = navChanged
            prefs(carContext).registerOnSharedPreferenceChangeListener(navPref)
            showNav()
            updateCover()
            layout.fitToArea()
            setContentView(frame)
            show()
            notifyCarLinkChanged()
        }
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        display?.surface = null
        stopEnd()
        if (!flag(carContext, "background")) js(JS_PAUSE)
    }

    private fun teardown() {
        client?.release()
        client = null
        webView?.destroy()
        presentation?.dismiss()
        display?.release()
        webView = null
        cover = null
        ui.removeCallbacks(wheelTick)
        ui.removeCallbacks(goHome)
        ui.removeCallbacks(navExpire)
        ui.removeCallbacks(navPreviewEnd)
        navPreviewActive = false
        endCounting = false
        end = null
        if (onNavChanged === navChanged) onNavChanged = null
        prefs(carContext).unregisterOnSharedPreferenceChangeListener(navPref)
        nav = null
        exitFullscreen = null
        presentation = null
        display = null
        gestures.release()
        layout.release()
        notifyCarLinkChanged()
    }

    override fun onStableAreaChanged(stableArea: android.graphics.Rect) =
        layout.onStableAreaChanged(stableArea.left, stableArea.top, stableArea.right, stableArea.bottom)

    override fun onVisibleAreaChanged(visibleArea: android.graphics.Rect) =
        layout.onVisibleAreaChanged(visibleArea.left, visibleArea.top, visibleArea.right, visibleArea.bottom)

    private fun showNav() {
        val card = nav ?: return
        if (navPreviewActive) {
            card.configure(choice(carContext, NAV_POSITION), choice(carContext, NAV_SIZE))
            return
        }
        ui.removeCallbacks(navExpire)
        card.configure(choice(carContext, NAV_POSITION), choice(carContext, NAV_SIZE))
        val now = System.currentTimeMillis()
        val turn = navToShow(prefs(carContext), navFeed, now)
        card.show(turn, turn?.let { runCatching { carContext.packageManager.getApplicationIcon(it.app) }.getOrNull() })
        if (turn != null) {
            navFeed.remainingMs(now)?.let { ui.postDelayed(navExpire, it + 50L) }
        }
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) = gestures.onScale(focusX, focusY, scaleFactor)
    override fun onScroll(distanceX: Float, distanceY: Float) = gestures.onScroll(distanceX, distanceY)
    override fun onFling(velocityX: Float, velocityY: Float) = gestures.onFling(velocityY)
    override fun onClick(x: Float, y: Float) = gestures.onClick(x, y)
}
