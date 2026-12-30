package io.github.guilhermetonin.youauto

import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.OverScroller
import android.widget.Scroller
import androidx.car.app.CarContext

/**
 * Tracks Android Auto surface areas (visible, stable, widest, idle), strip visibility/pinning/collapsing,
 * and schedules layout confirmation refreshes without leaking anonymous Handlers.
 */
internal class CarSurfaceLayout(
    private val ui: Handler,
    private val isAlive: () -> Boolean,
    private val isPlaying: () -> Boolean,
    private val isOnWatch: () -> Boolean,
    private val onInvalidate: () -> Unit,
    private val onJs: (String) -> Unit,
) {
    var displaySize: List<Int>? = null
    var root: FrameLayout? = null
    var area: List<Int>? = null
        private set
    var stable: List<Int>? = null
        private set
    var widest: List<Int>? = null
        private set
    private var idle: List<Int>? = null
    private var areaEverUp = false
    private var areaMoved = false
    private var stripsAt = 0L
    private var confirmAt = 0L

    var pin = false
    var collapsed = false
        private set

    private val stripsTimeout = Runnable { fitToArea() }
    private val confirmRefresh = Runnable { if (isAlive()) onInvalidate() }
    private val collapse = Runnable {
        val (_, h) = displaySize ?: return@Runnable
        if (collapsed || !collapses(isPlaying(), isOnWatch(), bottomBar(h, widest), areaMoved)) return@Runnable
        if (!isAlive()) return@Runnable
        collapsed = true
        fitToArea() // title and progress bar leave with the buttons
        onInvalidate()
    }

    fun onStableAreaChanged(left: Int, top: Int, right: Int, bottom: Int) {
        stable = listOf(left, top, right, bottom)
        fitToArea()
    }

    fun onVisibleAreaChanged(left: Int, top: Int, right: Int, bottom: Int) {
        val before = displaySize?.let { (w, h) -> pageBounds(w, h) }
        val wasHidden = stripsHidden(area, stable)
        val old = area
        area = listOf(left, top, right, bottom)
        if (wasHidden && !stripsHidden(area, stable)) stripsShown()
        if (widest != null && area != old) areaMoved = true
        if (!insideStable(area, stable)) idle = area
        val (w, h) = displaySize ?: return
        widest = widerArea(widest, area)
        fitToArea()
        val now = SystemClock.uptimeMillis()
        if (confirmCard(redesign(w, h, widest), before, pageBounds(w, h), noCardBounds(w, h)) && now - confirmAt > 2000) {
            confirmAt = now
            ui.removeCallbacks(confirmRefresh)
            ui.postDelayed(confirmRefresh, 500)
        }
    }

    fun stripsShown() {
        stripsAt = SystemClock.uptimeMillis()
        ui.removeCallbacks(stripsTimeout)
        ui.postDelayed(stripsTimeout, STRIPS_MS)
        fitToArea()
    }

    fun armCollapse() {
        ui.removeCallbacks(collapse)
        if (isPlaying() && isOnWatch()) ui.postDelayed(collapse, COLLAPSE_AFTER_MS)
    }

    fun expand(): Boolean {
        if (!collapsed) return false
        collapsed = false
        fitToArea()
        onInvalidate()
        return true
    }

    fun resetCollapsedIfStopped() {
        if (collapsed) {
            collapsed = false
            fitToArea()
        }
    }

    fun fitToArea() {
        val frame = root ?: return
        val (w, h) = displaySize ?: return
        val byArea = stripsShown(w, h, area, stable, widest)
        areaEverUp = areaEverUp || byArea
        val onRedesign = stripsKept(
            stripsShownOnRedesign(area, stable, widest, h),
            bottomBar(h, widest),
            pin,
            SystemClock.uptimeMillis() - stripsAt < STRIPS_MS,
        )
        val silent = !bottomBar(h, widest) && !areaMoved
        val pageStrips = if (silent) stripsOnSilent(collapsed, pin)
        else stripsOn(redesign(w, h, widest), !onRedesign, stripsUp(byArea, pin, areaEverUp, pageBounds(w, h) == noCardBounds(w, h)))
        onJs(stripsJs(pageStrips))
        val (l, t, r, b) = pageBounds(w, h)
        for (i in 0 until frame.childCount) {
            frame.getChildAt(i).layoutParams = FrameLayout.LayoutParams(r - l, b - t).apply {
                leftMargin = l
                topMargin = t
            }
        }
    }

    fun pageBounds(
        w: Int,
        h: Int,
        a: List<Int>? = pageArea(redesign(w, h, widest), area, stable, idle),
    ) = webViewBounds(w, h, a, redesign(w, h, widest))

    fun noCardBounds(w: Int, h: Int) = if (redesign(w, h, widest)) pageBounds(w, h, widest) else listOf(0, 0, w, h)

    fun release() {
        ui.removeCallbacks(stripsTimeout)
        ui.removeCallbacks(collapse)
        ui.removeCallbacks(confirmRefresh)
        root = null
        displaySize = null
        widest = null
        areaEverUp = false
        areaMoved = false
        idle = null
        collapsed = false
    }
}

/**
 * Handles car touch gestures (double-tap seek, horizontal drag seek, chip scroll, vertical scroll/fling
 * with home row snapping, progress-bar tap), plus the transient feedback overlays (SkipBubble, DragPanel, GestureHint).
 */
internal class CarGestureController(
    private val carContext: CarContext,
    private val ui: Handler,
    private val layout: CarSurfaceLayout,
    private val pageUrl: () -> String,
    private val onWatch: () -> Boolean,
    private val durationMs: () -> Long,
    private val positionMs: () -> Long,
    private val webView: () -> WebView?,
    private val root: () -> View?,
    private val endCounting: () -> Boolean,
    private val onEndTap: () -> Unit,
    private val onInvalidate: () -> Unit,
    private val onJs: (String) -> Unit,
) {
    var skip: SkipBubble? = null
    var drag: DragPanel? = null
    var hint: GestureHint? = null

    private var tapSpentAt = -STRIPS_MS
    private var dragSeeking: Boolean? = null
    private var dragChips = false
    private var dragId: String? = null
    private var dragStartMs = 0L
    private var dragFingerX = 0f
    private var dragSumX = 0f
    private var dragSumY = 0f
    private var dragLastDy = 0f
    private val dragTimes = ArrayList<Long>()
    private val dragDys = ArrayList<Float>()
    private var dragTargetMs = 0L

    private val fling = OverScroller(carContext, DecelerateInterpolator())
    private val flingProbe = Scroller(carContext)
    private var flingSeq = 0
    private var flingAsking = false
    private val flinging get() = flingAsking || !fling.isFinished

    private val endDrag = Runnable {
        if (dragSeeking == true && dragId == videoIdFromUrl(pageUrl())) onJs(jsSeekTo(dragTargetMs / 1000.0))
        dragSeeking = null
        dragSumX = 0f
        dragSumY = 0f
        dragLastDy = 0f
        dragTimes.clear()
        dragDys.clear()
        drag?.hide()
    }

    private val lift = Runnable {
        val v = dragVelocity(dragTimes, dragDys)
        dragTimes.clear()
        dragDys.clear()
        if (kotlin.math.abs(v) < LIFT_MIN_SPEED) return@Runnable
        startFling(pageFlingY(dragSeeking, dragChips, dragSumX, dragSumY, dragLastDy, v))
    }

    private val flingStep = object : Runnable {
        override fun run() {
            val wv = webView() ?: return
            val y = fling.currY
            if (!fling.computeScrollOffset()) return
            val dy = fling.currY - y
            if (dy != 0 && !wv.canScrollVertically(dy)) return fling.forceFinished(true)
            wv.scrollBy(0, dy)
            wv.postOnAnimation(this)
        }
    }

    fun showSeekFeedback(skipSeconds: Int) {
        val (w, h) = layout.displaySize ?: return
        skip?.show(skipSeconds, layout.pageBounds(w, h), layout.area) { carContext.getString(R.string.seek_seconds, it) }
    }

    fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        touched()
        if (scaleFactor != 2f || !onWatch()) return
        geometry { g ->
            val seconds = doubleTapSkip(onWatch(), scaleFactor, focusX, focusY, g.player)
            if (seconds == 0) return@geometry
            onJs(jsSeekBy(seconds))
            showSeekFeedback(seconds)
        }
    }

    fun onScroll(distanceX: Float, distanceY: Float) {
        touched()
        ui.removeCallbacks(endDrag)
        ui.postDelayed(endDrag, 300)
        if (dragSeeking == null) {
            dragSeeking = dragSeeks(onWatch(), durationMs(), -distanceX, distanceY)
            dragChips = dragScrollsChips(onWatch(), distanceX, distanceY)
            dragId = videoIdFromUrl(pageUrl())
            dragStartMs = positionMs().coerceAtLeast(0)
            dragFingerX = 0f
            stopFling()
            if (dragSeeking == true) geometry { g -> if (dragSeeking == true && g.durationMs > 0) { dragStartMs = g.positionMs; showDrag() } }
        }
        if (dragChips) return onJs(jsScrollChips((distanceX / (webView()?.resources?.displayMetrics?.density ?: 1f)).toInt()))
        if (dragSeeking != true) {
            dragSumX += kotlin.math.abs(distanceX)
            dragSumY += kotlin.math.abs(distanceY)
            dragLastDy = recentDy(dragLastDy, distanceY)
            dragTimes += SystemClock.uptimeMillis()
            dragDys += distanceY
            if (dragTimes.size > 20) {
                dragTimes.removeAt(0)
                dragDys.removeAt(0)
            }
            ui.removeCallbacks(lift)
            ui.postDelayed(lift, liftDelay(dragTimes))
            if (flinging) stopFling()
            webView()?.scrollBy(distanceX.toInt(), distanceY.toInt())
            return
        }
        dragFingerX -= distanceX
        showDrag()
    }

    fun onFling(velocityY: Float) {
        ui.removeCallbacks(lift)
        val vy = pageFlingY(dragSeeking, dragChips, dragSumX, dragSumY, dragLastDy, velocityY)
        if (dragSeeking != true) {
            ui.removeCallbacks(endDrag)
            endDrag.run()
        }
        startFling(vy)
    }

    fun onClick(x: Float, y: Float) {
        touched()
        layout.stripsShown()
        if (flinging) return stopFling()
        if (endCounting()) return onEndTap()
        val expanded = layout.expand()
        val hidden = stripsHidden(layout.area, layout.stable)
        if (hidden && !expanded) onInvalidate()
        val now = SystemClock.uptimeMillis()
        if (!tapActs(hidden, expanded, onWatch(), now - tapSpentAt)) {
            tapSpentAt = now
            return
        }
        if (!onWatch()) return tap(x, y)
        geometry { g ->
            val ms = barTapMs(x, y, g.bar, g.durationMs)
            if (ms == null) tap(x, y) else onJs(jsSeekTo(ms / 1000.0))
        }
    }

    fun touched() {
        hint?.dismiss()
        layout.armCollapse()
    }

    fun release() {
        ui.removeCallbacks(endDrag)
        ui.removeCallbacks(lift)
        dragSeeking = null
        drag = null
        skip?.release()
        skip = null
        hint?.release()
        hint = null
        stopFling()
    }

    private fun startFling(vy: Int) {
        val wv = webView() ?: return
        if (vy == 0) return
        if (!isHomeUrl(pageUrl())) {
            fling.fling(0, 0, 0, vy, 0, 0, -1_000_000, 1_000_000)
            wv.postOnAnimation(flingStep)
            return
        }
        flingProbe.fling(0, 0, 0, vy, 0, 0, -1_000_000, 1_000_000)
        val freePx = flingProbe.finalY
        val ms = flingProbe.duration.coerceAtLeast(250)
        flingProbe.forceFinished(true)
        val seq = ++flingSeq
        flingAsking = true
        wv.postOnAnimation {
            wv.postOnAnimation {
                if (seq != flingSeq || webView() !== wv) return@postOnAnimation
                wv.evaluateJavascript(JS_ROWS) { json ->
                    if (seq != flingSeq || webView() !== wv) return@evaluateJavascript
                    flingAsking = false
                    val snap = rowSnap(json, freePx, wv.resources.displayMetrics.density)
                    if (snap == null) fling.fling(0, 0, 0, vy, 0, 0, -1_000_000, 1_000_000) else fling.startScroll(0, 0, 0, snap, ms)
                    wv.postOnAnimation(flingStep)
                }
            }
        }
    }

    private fun stopFling() {
        flingSeq++
        flingAsking = false
        fling.forceFinished(true)
    }

    private fun showDrag() {
        val (w, h) = layout.displaySize ?: return
        val (l, _, r) = layout.pageBounds(w, h)
        val d = durationMs()
        dragTargetMs = dragTargetMs(dragStartMs, dragFingerX, (r - l).toFloat(), d)
        drag?.show(dragTargetMs, d, dragStartMs)
    }

    private fun geometry(then: (Geometry) -> Unit) {
        val wv = webView() ?: return
        val (w, h) = layout.displaySize ?: return
        val (l, t) = layout.pageBounds(w, h)
        wv.evaluateJavascript(JS_GEOMETRY) { then(parseGeometry(it, wv.resources.displayMetrics.density, l, t)) }
    }

    private fun tap(x: Float, y: Float) {
        val target = root() ?: return
        val t = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(t, t, action, x, y, 0)
            target.dispatchTouchEvent(e)
            e.recycle()
        }
    }
}
