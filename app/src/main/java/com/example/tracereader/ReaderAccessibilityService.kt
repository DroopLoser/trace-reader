package com.example.tracereader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import kotlin.math.hypot

class ReaderAccessibilityService : AccessibilityService() {

    companion object {
        const val REFRESH_DEBOUNCE_MS = 280L
        const val REFRESH_MAX_WAIT_MS = 750L
        const val MIN_SCAN_INTERVAL_MS = 450L
        const val SWIPE_EARLY_REFRESH_MS = 250L
        const val SWIPE_SETTLE_REFRESH_MS = 750L
        const val EXIT_GRACE_MS = 900L
        const val ZOOM_IDLE_RESUME_MS = 1200L
        const val ZOOM_MAX_PAUSE_MS = 3500L
        const val LONG_PRESS_IDLE_RESUME_MS = 3500L
        const val LONG_PRESS_MAX_PAUSE_MS = 8000L
    }

    enum class Mode { OFF, ACTIVE, PAUSED }
    enum class PauseReason { ZOOM, LONG_PRESS }

    lateinit var settings: SettingsStore
        private set

    lateinit var renderer: HighlightRenderer
        private set

    private lateinit var snapshotter: WordSnapshotter
    private lateinit var wm: WindowManager
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private var buttonAttached = false

    private var drawView: HighlightDrawView? = null
    private var touchOverlay: HighlightOverlay? = null

    private var mode = Mode.OFF
    private var foregroundPkg: String? = null
    private var gestureInFlight = false
    private var lastThrottle = 0L

    private var pauseReason: PauseReason? = null
    private var pauseStartAt = 0L
    private var pauseIdleDelayMs = ZOOM_IDLE_RESUME_MS
    private var pauseMaxCapMs = ZOOM_MAX_PAUSE_MS

    // Silent zoom: touches pass through to the app, the button stays "Done"
    private var silentZoomPaused = false

    // Height of the on-screen keyboard that overlaps the bottom of the reading area
    private var imeBottomInset = 0

    private var firstPendingRefreshAt = 0L
    private var lastScanStartAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = Runnable { runScheduledSnapshot() }
    private val settleRunnable = Runnable { if (mode == Mode.ACTIVE) snapshot() }
    private val autoResumeRunnable = Runnable { onAutoResumeTick() }
    private var pendingExitRunnable: Runnable? = null
    private var replayWatchdog: Runnable? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        handler.post { onPrefChanged(key) }
    }

    // ---- Lifecycle ----

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = SettingsStore(this)
        renderer = HighlightRenderer(this, settings)
        snapshotter = WordSnapshotter(this, resources.displayMetrics.density) { screenSize().x }
        snapshotter.onUpdated = {
            drawView?.invalidate()
            touchOverlay?.rehighlightIfActive()
        }
        settings.register(prefsListener)
        createButton()
        refreshForeground()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::settings.isInitialized) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                refreshForeground()
                if (mode == Mode.ACTIVE) scheduleRefresh(150L)
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> refreshForeground()
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (mode == Mode.ACTIVE) scheduleRefresh(REFRESH_DEBOUNCE_MS)
                if (mode == Mode.PAUSED || silentZoomPaused) extendAutoResume()
                throttledRefresh()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (mode == Mode.ACTIVE) scheduleRefresh(REFRESH_DEBOUNCE_MS)
                if (mode == Mode.PAUSED || silentZoomPaused) extendAutoResume()
                throttledRefresh()
            }
        }
    }

    private fun throttledRefresh() {
        val now = SystemClock.uptimeMillis()
        if (now - lastThrottle >= 250L) {
            lastThrottle = now
            refreshForeground()
        }
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::buttonLp.isInitialized) return
        clampButton()
        if (buttonAttached) safeUpdate(button, buttonLp)
        drawView?.let { safeUpdate(it, drawOverlayParams()) }
        touchOverlay?.let { safeUpdate(it, touchOverlayParams()) }
        drawView?.invalidate()
        snapshotter.clear()
        if (mode == Mode.ACTIVE) snapshot()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        pendingExitRunnable = null
        replayWatchdog = null
        if (::settings.isInitialized) settings.unregister(prefsListener)
        removeOverlay()
        if (::button.isInitialized) removeButton()
        if (::snapshotter.isInitialized) snapshotter.shutdown()
        if (::renderer.isInitialized) renderer.release()
        mode = Mode.OFF
        super.onDestroy()
    }

    // ---- Public API for the overlays ----

    fun wordAt(x: Float, y: Float): WordBox? = snapshotter.findNear(x, y, dp(20f))

    fun showHighlight(rect: RectF) {
        drawView?.show(rect)
    }

    fun clearHighlight() {
        drawView?.clear()
    }

    // Tries a real accessibility click first. Falls back to replaying a tap.
    fun performTap(x: Float, y: Float) {
        val s = screenSize()
        val pkg = foregroundPkg
        val list = windows ?: emptyList()
        val clicked = try {
            pkg != null &&
                NodeClickFinder.performClickAt(list, pkg, x, y, s.x.toDouble() * s.y.toDouble())
        } finally {
            list.forEach { it.recycleCompat() }
        }
        if (clicked) {
            scheduleRefresh(300L)
            handler.postDelayed(settleRunnable, 750L)
        } else {
            replayTap(x, y)
        }
    }

    fun replayTap(x: Float, y: Float) {
        val p = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        dispatchReplay(listOf(p), 50L, 300L)
    }

    fun replayLongPress(x: Float, y: Float) {
        val p = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        dispatchReplay(
            listOf(p),
            ViewConfiguration.getLongPressTimeout().toLong() + 150L,
            0L,
            pauseAfter = PauseReason.LONG_PRESS
        )
    }

    fun replaySwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val s = screenSize()
        val maxX = s.x.toFloat()
        val maxY = s.y.toFloat()
        val p = Path().apply {
            moveTo(x1.coerceIn(0f, maxX), y1.coerceIn(0f, maxY))
            lineTo(x2.coerceIn(0f, maxX), y2.coerceIn(0f, maxY))
        }
        dispatchReplay(
            listOf(p),
            durationMs.coerceIn(100L, 280L),
            SWIPE_EARLY_REFRESH_MS,
            scheduleSettle = true
        )
    }

    fun replayPinch(path1: Path, path2: Path, durationMs: Long) {
        dispatchReplay(
            listOf(path1, path2),
            durationMs.coerceIn(120L, 400L),
            0L,
            pauseAfter = PauseReason.ZOOM
        )
    }

    // ---- Gesture replay ----

    private fun dispatchReplay(
        paths: List<Path>,
        durationMs: Long,
        refreshAfterMs: Long,
        pauseAfter: PauseReason? = null,
        scheduleSettle: Boolean = false
    ) {
        if (gestureInFlight || mode != Mode.ACTIVE) return
        gestureInFlight = true
        setOverlayTouchable(false)

        val launch = Runnable {
            val gesture = try {
                val builder = GestureDescription.Builder()
                paths.forEach {
                    builder.addStroke(GestureDescription.StrokeDescription(it, 0L, durationMs))
                }
                builder.build()
            } catch (e: IllegalArgumentException) {
                finishReplay(0L, null, false)
                return@Runnable
            }

            val done = { finishReplay(refreshAfterMs, pauseAfter, scheduleSettle) }

            // Watchdog so gestureInFlight can never stay true if the callback is lost
            val watchdog = Runnable { done() }
            replayWatchdog = watchdog
            handler.postDelayed(watchdog, durationMs + 1500L)

            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = done()
                override fun onCancelled(gestureDescription: GestureDescription?) = done()
            }, null)
            if (!ok) done()
        }

        // Give FLAG_NOT_TOUCHABLE time to take effect before the gesture is dispatched
        val ov = touchOverlay
        if (ov != null) {
            ov.postOnAnimation { handler.postDelayed(launch, 64L) }
        } else {
            handler.postDelayed(launch, 96L)
        }
    }

    private fun finishReplay(refreshAfterMs: Long, pauseAfter: PauseReason?, scheduleSettle: Boolean) {
        if (!gestureInFlight) return
        gestureInFlight = false
        replayWatchdog?.let { handler.removeCallbacks(it) }
        replayWatchdog = null

        if (pauseAfter == PauseReason.ZOOM) {
            enterSilentZoomPassThrough()
            return
        }
        if (pauseAfter == PauseReason.LONG_PRESS) {
            if (mode == Mode.ACTIVE) pauseFor(PauseReason.LONG_PRESS)
            return
        }
        if (mode != Mode.ACTIVE) return

        handler.postDelayed({
            if (mode == Mode.ACTIVE && !silentZoomPaused) setOverlayTouchable(true)
        }, 48L)
        if (refreshAfterMs > 0L) scheduleRefresh(refreshAfterMs)
        if (scheduleSettle) {
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, SWIPE_SETTLE_REFRESH_MS)
        }
    }

    private fun setOverlayTouchable(on: Boolean) {
        val ov = touchOverlay ?: return
        val lp = ov.layoutParams as? WindowManager.LayoutParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = if (on) lp.flags and flag.inv() else lp.flags or flag
        safeUpdate(ov, lp)
    }

    // ---- Modes ----

    private fun onButtonClicked() {
        when (mode) {
            Mode.OFF -> setMode(Mode.ACTIVE)
            Mode.ACTIVE -> setMode(Mode.OFF)
            Mode.PAUSED -> setMode(Mode.ACTIVE)
        }
    }

    private fun setMode(next: Mode) {
        mode = next
        silentZoomPaused = false
        handler.removeCallbacks(autoResumeRunnable)
        when (next) {
            Mode.OFF -> {
                // Cached words are kept so the next "Highlight" press in the same app is instant
                cancelPendingWork()
                removeOverlay()
                button.text = "Highlight"
                pauseReason = null
            }
            Mode.ACTIVE -> {
                attachOverlay()
                snapshot()
                button.text = "Done"
                pauseReason = null
            }
            Mode.PAUSED -> {
                cancelPendingWork()
                removeOverlay()
                snapshotter.clear()
                button.text = "Resume"
            }
        }
    }

    private fun cancelPendingWork() {
        handler.removeCallbacks(refreshRunnable)
        handler.removeCallbacks(settleRunnable)
        firstPendingRefreshAt = 0L
    }

    private fun pauseFor(reason: PauseReason) {
        pauseReason = reason
        pauseStartAt = SystemClock.uptimeMillis()
        pauseIdleDelayMs = LONG_PRESS_IDLE_RESUME_MS
        pauseMaxCapMs = LONG_PRESS_MAX_PAUSE_MS
        setMode(Mode.PAUSED)
        handler.postDelayed(autoResumeRunnable, pauseIdleDelayMs)
    }

    // Zoom without a visible pause: the overlay lets touches through, the button stays "Done"
    private fun enterSilentZoomPassThrough() {
        if (mode != Mode.ACTIVE) return
        silentZoomPaused = true
        pauseReason = PauseReason.ZOOM
        pauseStartAt = SystemClock.uptimeMillis()
        pauseIdleDelayMs = ZOOM_IDLE_RESUME_MS
        pauseMaxCapMs = ZOOM_MAX_PAUSE_MS
        clearHighlight()
        setOverlayTouchable(false)
        handler.removeCallbacks(autoResumeRunnable)
        handler.postDelayed(autoResumeRunnable, pauseIdleDelayMs)
    }

    // Scrolling or content changes during a pause push the resume time back, up to the cap
    private fun extendAutoResume() {
        if (mode != Mode.PAUSED && !silentZoomPaused) return
        val remaining = pauseStartAt + pauseMaxCapMs - SystemClock.uptimeMillis()
        if (remaining <= 0L) return
        handler.removeCallbacks(autoResumeRunnable)
        handler.postDelayed(autoResumeRunnable, minOf(pauseIdleDelayMs, remaining))
    }

    private fun onAutoResumeTick() {
        if (gestureInFlight) {
            handler.postDelayed(autoResumeRunnable, 250L)
            return
        }
        if (silentZoomPaused) {
            silentZoomPaused = false
            pauseReason = null
            if (mode == Mode.ACTIVE) {
                setOverlayTouchable(true)
                snapshot()
            }
            return
        }
        if (mode == Mode.PAUSED) setMode(Mode.ACTIVE)
    }

    // ---- Foreground and system-panel detection ----

    private fun refreshForeground(allowGrace: Boolean = true) {
        val list = windows ?: return
        val blocked = list.any { isBlockingSystemWindow(it) }
        val pkg = if (blocked) null else frontmostAppPackage(list)
        val ime = computeImeInset(list)
        list.forEach { it.recycleCompat() }

        if (ime != imeBottomInset) {
            imeBottomInset = ime
            drawView?.let { safeUpdate(it, drawOverlayParams()) }
            touchOverlay?.let { safeUpdate(it, touchOverlayParams()) }
            if (mode == Mode.ACTIVE) scheduleRefresh(REFRESH_DEBOUNCE_MS)
        }

        if (!blocked && pkg != null && pkg in settings.readingApps) {
            cancelPendingExit()
            applyForeground(pkg)
            return
        }

        // Nothing found and nothing blocking: may be a brief window swap while scrolling.
        // Wait once before leaving highlight mode.
        if (pkg == null && !blocked && allowGrace && mode == Mode.ACTIVE) {
            if (pendingExitRunnable == null) {
                val r = Runnable {
                    pendingExitRunnable = null
                    refreshForeground(allowGrace = false)
                }
                pendingExitRunnable = r
                handler.postDelayed(r, EXIT_GRACE_MS)
            }
            return
        }

        // Confirmed exit: system panel, or a different app
        cancelPendingExit()
        leaveReading()
    }

    private fun cancelPendingExit() {
        pendingExitRunnable?.let { handler.removeCallbacks(it) }
        pendingExitRunnable = null
    }

    // Switching to another reading app clears its cached words. Staying in the same app keeps them.
    private fun applyForeground(pkg: String) {
        if (pkg != foregroundPkg) {
            foregroundPkg = pkg
            snapshotter.clear()
            if (mode != Mode.OFF) setMode(Mode.OFF)
        }
        setButtonVisible(true)
    }

    private fun leaveReading() {
        foregroundPkg = null
        snapshotter.clear()
        if (mode != Mode.OFF) setMode(Mode.OFF)
        setButtonVisible(false)
    }

    // Notification shade, Quick Settings, brightness panel (large system windows).
    // The keyboard is handled separately through imeBottomInset.
    private fun isBlockingSystemWindow(w: AccessibilityWindowInfo): Boolean {
        if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        val r = Rect()
        w.getBoundsInScreen(r)
        val s = screenSize()
        val area = r.width().toDouble() * r.height().toDouble()
        return area >= 0.25 * s.x.toDouble() * s.y.toDouble()
    }

    // Height of the keyboard covering the bottom of the screen, or 0 when hidden
    private fun computeImeInset(list: List<AccessibilityWindowInfo>): Int {
        val s = screenSize()
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = Rect()
            w.getBoundsInScreen(r)
            if (r.height() >= s.y * 0.12f && r.top < s.y && r.bottom > 0) {
                return (s.y - r.top).coerceIn(0, s.y)
            }
        }
        return 0
    }

    private fun frontmostAppPackage(list: List<AccessibilityWindowInfo>): String? {
        val apps = list.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val chosen = apps.firstOrNull { it.isActive || it.isFocused }
            ?: apps.maxByOrNull { it.layer }
            ?: return null
        val root = chosen.root ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycleCompat()
        }
    }

    private fun setButtonVisible(visible: Boolean) {
        val want = if (visible) View.VISIBLE else View.GONE
        if (button.visibility != want) button.visibility = want
    }

    // ---- Snapshots and refresh scheduling ----

    // Area where words are read and drawn: below the status bar, above the nav bar and keyboard
    private fun readingBounds(): Rect {
        val s = screenSize()
        val bars = systemBarRect()
        val top = bars.top
        val left = bars.left
        val right = (s.x - bars.right).coerceAtLeast(left + 1)
        val bottom = (s.y - maxOf(bars.bottom, imeBottomInset)).coerceAtLeast(top + 1)
        return Rect(left, top, right, bottom)
    }

    private fun snapshot() {
        val pkg = foregroundPkg ?: return
        snapshotter.refreshAsync(pkg, RectF(readingBounds()))
    }

    private fun scheduleRefresh(delayMs: Long) {
        val now = SystemClock.uptimeMillis()
        if (firstPendingRefreshAt == 0L) firstPendingRefreshAt = now
        val deadline = firstPendingRefreshAt + REFRESH_MAX_WAIT_MS
        val wait = minOf(delayMs, (deadline - now).coerceAtLeast(0L))
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, wait)
    }

    private fun runScheduledSnapshot() {
        if (mode != Mode.ACTIVE || silentZoomPaused) {
            firstPendingRefreshAt = 0L
            return
        }
        val now = SystemClock.uptimeMillis()
        val sinceLast = now - lastScanStartAt
        if (sinceLast < MIN_SCAN_INTERVAL_MS) {
            handler.postDelayed(refreshRunnable, MIN_SCAN_INTERVAL_MS - sinceLast)
            return
        }
        firstPendingRefreshAt = 0L
        lastScanStartAt = now
        snapshot()
    }

    // ---- Button ----

    private fun createButton() {
        button = TextView(this).apply {
            text = "Highlight"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundResource(R.drawable.toggle_bg)
            setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
            minimumHeight = dp(44f).toInt()
            contentDescription = "Highlight words"
            visibility = View.GONE
            setOnTouchListener(dragListener())
            setOnClickListener { onButtonClicked() }
        }

        buttonLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val s = screenSize()
        val saved = settings.buttonPosDp
        buttonLp.x = saved?.let { dp(it.first).toInt() } ?: (s.x - dp(150f).toInt())
        buttonLp.y = saved?.let { dp(it.second).toInt() } ?: (s.y - dp(220f).toInt())
        clampButton()
        addButton()
    }

    private fun dragListener(): View.OnTouchListener {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        return View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = buttonLp.x
                    startY = buttonLp.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        buttonLp.x = startX + dx.toInt()
                        buttonLp.y = startY + dy.toInt()
                        clampButton()
                        safeUpdate(button, buttonLp)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        settings.buttonPosDp = Pair(buttonLp.x / density(), buttonLp.y / density())
                    } else {
                        v.performClick()
                    }
                }
            }
            true
        }
    }

    private fun clampButton() {
        val s = screenSize()
        val w = if (button.width > 0) button.width else dp(120f).toInt()
        val h = if (button.height > 0) button.height else dp(44f).toInt()
        buttonLp.x = buttonLp.x.coerceIn(0, maxOf(0, s.x - w))
        buttonLp.y = buttonLp.y.coerceIn(0, maxOf(0, s.y - h))
    }

    private fun addButton() {
        buttonAttached = safeAdd(button, buttonLp)
    }

    private fun removeButton() {
        if (buttonAttached) {
            safeRemove(button)
            buttonAttached = false
        }
    }

    // ---- Overlays ----

    private fun attachOverlay() {
        if (drawView != null || touchOverlay != null) return
        // Remove the button first so it is re-added on top of both overlays
        if (buttonAttached) {
            safeRemove(button)
            buttonAttached = false
        }
        val dv = HighlightDrawView(this)
        val ov = HighlightOverlay(this)
        if (safeAdd(dv, drawOverlayParams())) drawView = dv
        if (safeAdd(ov, touchOverlayParams())) touchOverlay = ov
        addButton()
    }

    private fun removeOverlay() {
        touchOverlay?.let { safeRemove(it) }
        drawView?.let { safeRemove(it) }
        touchOverlay = null
        drawView = null
    }

    // Full reading width. Never touchable, so words near the screen edge are drawn in full.
    private fun drawOverlayParams(): WindowManager.LayoutParams {
        val r = readingBounds()
        return WindowManager.LayoutParams(
            r.width().coerceAtLeast(1),
            r.height().coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = r.left
            y = r.top
        }
    }

    // Same vertical area as the drawing layer, inset from the screen sides so gesture-back is not swallowed
    private fun touchOverlayParams(): WindowManager.LayoutParams {
        val r = readingBounds()
        val s = screenSize()
        val bars = systemBarRect()
        val gestures = gestureRect()
        val edge = dp(20f).toInt()
        val left = maxOf(bars.left, gestures.left, edge)
        val right = maxOf(bars.right, gestures.right, edge)
        return WindowManager.LayoutParams(
            (s.x - left - right).coerceAtLeast(1),
            r.height().coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = r.top
        }
    }

    // ---- Window metrics ----

    private fun screenSize(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            val dm = resources.displayMetrics
            Point(dm.widthPixels, dm.heightPixels)
        }

    private fun systemBarRect(): Rect =
        if (Build.VERSION.SDK_INT >= 30) {
            val i = wm.currentWindowMetrics.windowInsets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            Rect(i.left, i.top, i.right, i.bottom)
        } else {
            Rect(0, legacyDimen("status_bar_height"), 0, legacyDimen("navigation_bar_height"))
        }

    private fun gestureRect(): Rect =
        if (Build.VERSION.SDK_INT >= 30) {
            val i = wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.systemGestures())
            Rect(i.left, 0, i.right, 0)
        } else {
            Rect()
        }

    private fun legacyDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    // ---- Preferences ----

    private fun onPrefChanged(key: String?) {
        when (key) {
            SettingsStore.KEY_APPS -> refreshForeground()
            SettingsStore.KEY_STYLE,
            SettingsStore.KEY_COLOR,
            SettingsStore.KEY_RANDOMIZER -> {
                renderer.reload()
                drawView?.invalidate()
            }
        }
    }

    // ---- Safe WindowManager helpers ----

    private fun safeAdd(v: View, lp: WindowManager.LayoutParams): Boolean =
        try {
            wm.addView(v, lp)
            true
        } catch (e: IllegalArgumentException) {
            false
        }

    private fun safeRemove(v: View) {
        try {
            wm.removeView(v)
        } catch (e: IllegalArgumentException) {
            // Already removed
        }
    }

    private fun safeUpdate(v: View, lp: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(v, lp)
        } catch (e: IllegalArgumentException) {
            // Not attached
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun density(): Float = resources.displayMetrics.density
}
