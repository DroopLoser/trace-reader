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

    enum class Mode { OFF, ACTIVE, PAUSED }

    lateinit var settings: SettingsStore
        private set

    lateinit var renderer: HighlightRenderer
        private set

    private lateinit var snapshotter: WordSnapshotter
    private lateinit var wm: WindowManager
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private var buttonAttached = false
    private var overlay: HighlightOverlay? = null

    private var mode = Mode.OFF
    private var foregroundPkg: String? = null
    private var gestureInFlight = false
    private var lastThrottle = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = Runnable {
        if (mode == Mode.ACTIVE) snapshot()
    }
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
        snapshotter.onUpdated = { overlay?.invalidate() }
        settings.register(prefsListener)
        createButton()
        refreshForeground()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::settings.isInitialized) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> refreshForeground()

            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (mode == Mode.ACTIVE) scheduleRefresh(300L)
                val now = SystemClock.uptimeMillis()
                if (now - lastThrottle >= 250L) {
                    lastThrottle = now
                    refreshForeground()
                }
            }
        }
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::buttonLp.isInitialized) return
        clampButton()
        if (buttonAttached) safeUpdate(button, buttonLp)
        overlay?.let { safeUpdate(it, overlayParams()) }
        overlay?.invalidate()
        snapshotter.clear()
        if (mode == Mode.ACTIVE) snapshot()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::settings.isInitialized) settings.unregister(prefsListener)
        removeOverlay()
        if (::button.isInitialized) removeButton()
        if (::snapshotter.isInitialized) snapshotter.shutdown()
        if (::renderer.isInitialized) renderer.release()
        mode = Mode.OFF
        super.onDestroy()
    }

    // ---- Public API for the overlay ----

    fun wordAt(x: Float, y: Float): WordBox? = snapshotter.findNear(x, y, dp(20f))

    fun pauseForInteraction() {
        if (mode == Mode.ACTIVE) setMode(Mode.PAUSED)
    }

    fun replayTap(x: Float, y: Float) {
        val p = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        dispatchReplay(p, 60L, 0L)
    }

    fun replayLongPress(x: Float, y: Float) {
        val p = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        dispatchReplay(p, ViewConfiguration.getLongPressTimeout().toLong() + 150L, 0L)
    }

    fun replaySwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val p = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        dispatchReplay(p, durationMs.coerceIn(120L, 900L), 300L)
    }

    // ---- Gesture replay ----

    // Hides the overlay from hit-testing for about 2 frames, then dispatches the gesture.
    private fun dispatchReplay(path: Path, durationMs: Long, refreshAfterMs: Long) {
        if (gestureInFlight) return
        gestureInFlight = true
        setOverlayTouchable(false)
        handler.postDelayed({
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    finishReplay(refreshAfterMs)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishReplay(refreshAfterMs)
                }
            }
            if (!dispatchGesture(gesture, callback, null)) finishReplay(0L)
        }, 32L)
    }

    private fun finishReplay(refreshAfterMs: Long) {
        gestureInFlight = false
        if (mode == Mode.ACTIVE) {
            setOverlayTouchable(true)
            if (refreshAfterMs > 0L) scheduleRefresh(refreshAfterMs)
        }
    }

    private fun setOverlayTouchable(on: Boolean) {
        val ov = overlay ?: return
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
        when (next) {
            Mode.OFF -> {
                removeOverlay()
                snapshotter.clear()
                button.text = "Highlight"
            }
            Mode.ACTIVE -> {
                attachOverlay()
                snapshot()
                button.text = "Done"
            }
            Mode.PAUSED -> {
                removeOverlay()
                snapshotter.clear()
                button.text = "Resume"
            }
        }
    }

    // ---- Foreground and system-panel detection ----

    private fun refreshForeground() {
        val list = windows ?: return
        val blocked = list.any { isBlockingSystemWindow(it) }
        val pkg = if (blocked) null else frontmostAppPackage(list)
        list.forEach { it.recycleCompat() }

        val show = pkg != null && pkg in settings.readingApps
        if (!show) {
            foregroundPkg = null
            if (mode != Mode.OFF) setMode(Mode.OFF)
            setButtonVisible(false)
            return
        }
        if (pkg != foregroundPkg) {
            foregroundPkg = pkg
            if (mode != Mode.OFF) setMode(Mode.OFF)
        }
        setButtonVisible(true)
    }

    // Notification shade, Quick Settings, brightness panel (large system windows) and keyboard
    private fun isBlockingSystemWindow(w: AccessibilityWindowInfo): Boolean {
        if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true
        if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        val r = Rect()
        w.getBoundsInScreen(r)
        val s = screenSize()
        val area = r.width().toDouble() * r.height().toDouble()
        return area >= 0.25 * s.x.toDouble() * s.y.toDouble()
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

    // ---- Snapshots ----

    private fun snapshot() {
        val pkg = foregroundPkg ?: return
        val ov = overlay ?: return
        val lp = ov.layoutParams as? WindowManager.LayoutParams ?: return
        val clip = RectF(
            lp.x.toFloat(),
            lp.y.toFloat(),
            (lp.x + lp.width).toFloat(),
            (lp.y + lp.height).toFloat()
        )
        snapshotter.refreshAsync(pkg, clip)
    }

    private fun scheduleRefresh(delayMs: Long) {
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, delayMs)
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

    // ---- Overlay ----

    private fun attachOverlay() {
        if (overlay != null) return
        val ov = HighlightOverlay(this)
        // Re-add the button after the overlay so it stays on top and tappable
        if (buttonAttached) safeRemove(button)
        buttonAttached = false
        if (safeAdd(ov, overlayParams())) overlay = ov
        addButton()
    }

    private fun removeOverlay() {
        overlay?.let { safeRemove(it) }
        overlay = null
    }

    // Covers the reading area, leaving the status bar, nav bar and screen-edge gesture strips free
    private fun overlayParams(): WindowManager.LayoutParams {
        val s = screenSize()
        val bars = systemBarRect()
        val gestures = gestureRect()
        val edge = dp(20f).toInt()
        val left = maxOf(bars.left, gestures.left, edge)
        val right = maxOf(bars.right, gestures.right, edge)
        val top = bars.top
        val bottom = bars.bottom
        return WindowManager.LayoutParams(
            s.x - left - right,
            s.y - top - bottom,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = top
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

    // ---- Configuration and prefs ----

    private fun onPrefChanged(key: String?) {
        when (key) {
            SettingsStore.KEY_APPS -> refreshForeground()
            SettingsStore.KEY_STYLE,
            SettingsStore.KEY_COLOR,
            SettingsStore.KEY_RANDOMIZER -> {
                renderer.reload()
                overlay?.invalidate()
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
