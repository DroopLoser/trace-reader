package com.example.tracereader

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

class ReaderAccessibilityService : AccessibilityService() {

    companion object {
        var instance: ReaderAccessibilityService? = null
    }

    data class WordBox(val rect: RectF, val word: String)

    private val words = ArrayList<WordBox>()
    private val wordRegex = Regex("[\\p{L}\\p{N}]+(?:['’-][\\p{L}\\p{N}]+)*")
    private lateinit var wm: WindowManager
    private var toggle: TextView? = null
    private var toggleLp: WindowManager.LayoutParams? = null
    private var overlay: HighlightOverlay? = null
    private var lastSnap = 0L

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        addToggle()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (overlay == null) return
        val now = System.currentTimeMillis()
        if (now - lastSnap > 300) {
            lastSnap = now
            snapshot()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        removeOverlay()
        toggle?.let { wm.removeView(it) }
        instance = null
        super.onDestroy()
    }

    // Reads visible text in the active window and maps each word to screen bounds
    fun snapshot() {
        words.clear()
        rootInActiveWindow?.let { walk(it) }
    }

    private fun walk(node: AccessibilityNodeInfo) {
        val text = node.text
        if (!text.isNullOrBlank() && node.isVisibleToUser) addWords(node, text.toString())
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walk(child)
            child.recycle()
        }
    }

    private fun addWords(node: AccessibilityNodeInfo, text: String) {
        val charRects = charBounds(node, text.length)
        val nodeBox = Rect().also { node.getBoundsInScreen(it) }
        for (m in wordRegex.findAll(text)) {
            val first = m.range.first
            val last = m.range.last
            val rect = if (charRects != null) union(charRects, first, last)
                       else proportional(nodeBox, text.length, first, last)
            if (rect != null) words.add(WordBox(rect, m.value))
        }
    }

    // Per-character bounds, where the app supplies them
    private fun charBounds(node: AccessibilityNodeInfo, length: Int): Array<RectF?>? {
        if (length == 0) return null
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, length)
        }
        node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)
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

    // Fallback when the app gives no character bounds: split the node evenly
    private fun proportional(box: Rect, total: Int, from: Int, to: Int): RectF? {
        if (total == 0) return null
        val w = box.width().toFloat() / total
        return RectF(
            box.left + from * w, box.top.toFloat(),
            box.left + (to + 1) * w, box.bottom.toFloat()
        )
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
        if (overlay == null) {
            snapshot()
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