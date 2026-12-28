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
import android.widget.TextView

class ReaderAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ReaderAccessibilityService? = null

        // Highlighting and the button work only in these apps.
        // Add your PDF viewer's package name here.
        val READING_APPS = setOf(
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
    private var toggle: TextView? = null
    private var toggleLp: WindowManager.LayoutParams? = null
    private var overlay: HighlightOverlay? = null
    private var currentPackage: String? = null
    private var lastSnap = 0L
    private var maxWordHeight = 0f
    private var maxWordWidth = 0f

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = resources.displayMetrics
        maxWordHeight = 48f * dm.density
        maxWordWidth = dm.widthPixels * 0.5f
        addToggle()
        updateForeground()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        currentPackage = pkg
        updateForeground()
        if (!isReadingApp()) return

        val now = SystemClock.uptimeMillis()
        if (now - lastSnap < 300) return
        lastSnap = now
        snapshot()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        removeOverlay()
        toggle?.let { wm.removeView(it) }
        instance = null
        super.onDestroy()
    }

    // Layers 1 and 3: show the button and allow highlighting only in reading apps.
    // Leaving a reading app removes the overlay and hides the button.
    private fun isReadingApp() = currentPackage in READING_APPS

    private fun updateForeground() {
        val reading = isReadingApp()
        toggle?.visibility = if (reading) View.VISIBLE else View.GONE
        if (!reading) {
            removeOverlay()
            toggle?.text = "Highlight"
        }
    }

    // Rebuilds the word map from the active window, but only if it belongs to a reading app
    fun snapshot() {
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != currentPackage) {
            root.recycle()
            return
        }
        val fresh = ArrayList<WordBox>()
        collect(root, fresh)
        words = fresh
        root.recycle()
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
            collect(child, out)
            child.recycle()
        }
    }

    // A single word is never a whole line or paragraph
    private fun isWordSized(r: RectF) =
        r.width() > 0f && r.height() > 0f &&
            r.height() <= maxWordHeight && r.width() <= maxWordWidth

    // Exact per-character screen bounds. Apps often compute these only for the
    // node with accessibility focus, so request focus while highlighting is on.
    private fun charBounds(node: AccessibilityNodeInfo, length: Int): Array<RectF?>? {
        if (length == 0) return null
        if (overlay != null) {
            node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        }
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

    private fun addToggle() {
        val tv = TextView(this).apply {
            text = "Highlight"
            textSize = 13f
            setPadding(28, 16, 28, 16)
            setBackgroundColor(0xDD1D1A15.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            visibility = View.GONE
            setOnClickListener { onToggleClicked(this) }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            y = 200
        }
        wm.addView(tv, lp)
        toggle = tv
        toggleLp = lp
    }

    private fun onToggleClicked(label: TextView) {
        if (!isReadingApp()) return
        if (overlay == null) {
            val ov = HighlightOverlay(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(ov, lp)
            overlay = ov
            snapshot()
            // Rebuild once more after the focus request has settled
            handler.postDelayed({ if (overlay != null) snapshot() }, 150)
            // Re-add the button so it sits above the overlay and stays tappable
            toggleLp?.let { wm.removeView(label); wm.addView(label, it) }
            label.text = "Done"
        } else {
            removeOverlay()
            label.text = "Highlight"
        }
    }

    private fun removeOverlay() {
        overlay?.let { wm.removeView(it) }
        overlay = null
    }
}
