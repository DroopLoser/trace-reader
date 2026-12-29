package com.example.tracereader

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView

class ReaderAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ReaderAccessibilityService? = null

        val DEFAULT_APPS = setOf(
            "com.android.chrome",
            "com.whatsapp",
            "com.google.android.apps.docs",
            "com.adobe.reader",
            "com.amazon.kindle",
            "com.google.android.apps.nbu.files"
        )
    }

    data class WordBox(val rect: RectF, val word: String)

    @Volatile private var words: List<WordBox> = emptyList()
    private val wordRegex = Regex("[\\p{L}\\p{N}]+(?:['’-][\\p{L}\\p{N}]+)*")
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: android.content.SharedPreferences
    private var toggle: TextView? = null
    private var toggleLp: WindowManager.LayoutParams? = null
    private var overlay: HighlightOverlay? = null
    private var foregroundPkg: String? = null
    private var lastCheck = 0L
    private var maxWordHeight = 0f
    private var maxWordWidth = 0f

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        val dm = resources.displayMetrics
        maxWordHeight = 48f * dm.density
        maxWordWidth = dm.widthPixels * 0.5f
        addToggle()
        refreshForeground()
    }

    // Only checks which app is in front. It never reads or scrolls the page.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheck < 250) return
        lastCheck = now
        refreshForeground()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        removeOverlay()
        toggle?.let { wm.removeView(it) }
        toggle = null
        instance = null
        super.onDestroy()
    }

    private fun readingApps(): Set<String> =
        prefs.getStringSet(MainActivity.KEY, DEFAULT_APPS) ?: DEFAULT_APPS

    private fun isReadingApp() = foregroundPkg != null && foregroundPkg in readingApps()

    // The app window in front. Keyboards and system panels are ignored.
    private fun findForegroundPackage(): String? {
        val list = windows ?: return null
        for (w in list) {
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive) {
                val root = w.root ?: continue
                try {
                    return root.packageName?.toString()
                } finally {
                    root.recycle()
                }
            }
        }
        return null
    }

    private fun refreshForeground() {
        val found = findForegroundPackage()
        // Ignore a brief focus loss while highlighting, so the overlay doesn't drop
        if (found == null && overlay != null) return
        if (found == foregroundPkg) return
        foregroundPkg = found
        val show = isReadingApp()
        toggle?.let {
            val want = if (show) View.VISIBLE else View.GONE
            if (it.visibility != want) it.visibility = want
        }
        if (!show) removeOverlay()
    }

    // Reads the word positions of the reading app's page once. Called only when
    // you tap Highlight, so nothing scrolls or loops.
    fun snapshot() {
        val list = windows ?: return
        val fresh = ArrayList<WordBox>()
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = w.root ?: continue
            try {
                if (root.packageName?.toString() == foregroundPkg) collect(root, fresh)
            } finally {
                root.recycle()
            }
        }
        words = fresh
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<WordBox>) {
        val text = node.text
        if (!text.isNullOrBlank() && node.isVisibleToUser) {
            val chars = charBounds(node, text.length)
            if (chars != null) {
                for (m in wordRegex.findAll(text)) {
                    val r = union(chars, m.range.first, m.range.last) ?: continue
                    if (isWordSized(r)) out.add(WordBox(r, m.value))
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collect(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    // A single word is never a whole line or paragraph
    private fun isWordSized(r: RectF) =
        r.width() > 0f && r.height() > 0f &&
            r.height() <= maxWordHeight && r.width() <= maxWordWidth

    // Exact per-character screen positions. No focus action is performed here.
    private fun charBounds(node: AccessibilityNodeInfo, length: Int): Array<RectF?>? {
        if (length == 0) return null
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, length)
        }
        if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) {
            return null
        }
        val raw = node.extras.getParcelableArray(
            AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        ) ?: return null
        return Array(raw.size) { raw[it] as? RectF }
    }

    private fun union(chars: Array<RectF?>, from: Int, to: Int): RectF? {
        var out: RectF? = null
        for (i in from..to) {
            val r = chars.getOrNull(i) ?: continue
            if (out == null) out = RectF(r) else out.union(r)
        }
        return out
    }

    // Nearest word to a screen point, within about 40px
    fun wordAt(x: Float, y: Float): WordBox? {
        var best: WordBox? = null
        var bestD = Float.MAX_VALUE
        for (w in words) {
            val dx = maxOf(w.rect.left - x, 0f, x - w.rect.right)
            val dy = maxOf(w.rect.top - y, 0f, y - w.rect.bottom)
            val d = dx * dx + dy * dy
            if (d < bestD) { bestD = d; best = w }
        }
        return if (bestD <= 40f * 40f) best else null
    }

    private fun buttonParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.END
        x = 24
        y = 140
    }

    private fun overlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    )

    private fun addToggle() {
        val tv = TextView(this)
        tv.text = "Highlight"
        tv.textSize = 13f
        tv.setPadding(28, 16, 28, 16)
        tv.setBackgroundColor(0xDD1D1A15.toInt())
        tv.setTextColor(0xFFFFFFFF.toInt())
        tv.visibility = View.GONE
        tv.setOnClickListener { onToggleClicked(tv) }
        val lp = buttonParams()
        wm.addView(tv, lp)
        toggle = tv
        toggleLp = lp
    }

    private fun onToggleClicked(label: TextView) {
        if (!isReadingApp()) return
        if (overlay != null) {
            removeOverlay()
            return
        }
        snapshot()
        val ov = HighlightOverlay(this)
        wm.addView(ov, overlayParams())
        overlay = ov
        label.text = "Done"
        // Re-add the button above the overlay so it stays tappable
        toggleLp?.let {
            wm.removeView(label)
            wm.addView(label, it)
        }
        // One refresh after the overlay settles, still without touching the page
        handler.postDelayed({ if (overlay != null) snapshot() }, 200)
    }

    private fun removeOverlay() {
        overlay?.let { wm.removeView(it) }
        overlay = null
        toggle?.text = "Highlight"
    }
}
