package com.example.tracereader

import android.accessibilityservice.AccessibilityService
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

data class WordBox(val rect: RectF, val word: String)

class WordSnapshotter(
    private val service: AccessibilityService,
    private val density: Float,
    private val screenWidth: () -> Int
) {
    companion object {
        private const val TAG = "TraceWordSnap"
        private const val DEBUG_LOG = false
        private const val CHUNK = 160
        private val wordRegex = Regex("[\\p{L}\\p{M}\\p{N}]+(?:['’-][\\p{L}\\p{M}\\p{N}]+)*")
    }

    private val maxWordHeight = 72f * density
    private val edgeTolerancePx = 8f * density
    private val singleLineMaxHeight = 44f * density

    @Volatile
    var words: List<WordBox> = emptyList()
        private set

    var onUpdated: (() -> Unit)? = null

    private class CharBounds(val rects: Array<RectF?>, val failedFrom: Int)

    private val executor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())

    // Scans off the main thread. A newer request makes older results get discarded.
    fun refreshAsync(pkg: String, clip: RectF) {
        val gen = generation.incrementAndGet()
        executor.execute {
            val fresh = try {
                scan(pkg, clip, gen)
            } catch (e: RuntimeException) {
                null
            }
            if (fresh != null && gen == generation.get()) {
                words = fresh
                main.post {
                    if (gen == generation.get()) onUpdated?.invoke()
                }
            }
        }
    }

    fun clear() {
        generation.incrementAndGet()
        words = emptyList()
    }

    fun shutdown() {
        clear()
        executor.shutdownNow()
    }

    // Closest word box to the point, within radius (px)
    fun findNear(x: Float, y: Float, radius: Float): WordBox? {
        var best: WordBox? = null
        var bestD = Float.MAX_VALUE
        for (w in words) {
            val dx = maxOf(w.rect.left - x, 0f, x - w.rect.right)
            val dy = maxOf(w.rect.top - y, 0f, y - w.rect.bottom)
            val d = dx * dx + dy * dy
            if (d < bestD) {
                bestD = d
                best = w
            }
        }
        return if (bestD <= radius * radius) best else null
    }

    private fun scan(pkg: String, clip: RectF, gen: Int): List<WordBox> {
        val out = ArrayList<WordBox>()
        val windows = service.windows ?: return out
        for (w in windows) {
            try {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                try {
                    if (root.packageName?.toString() == pkg) collect(root, clip, out, gen)
                } finally {
                    root.recycleCompat()
                }
            } finally {
                w.recycleCompat()
            }
        }
        return out
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        clip: RectF,
        out: MutableList<WordBox>,
        gen: Int
    ) {
        if (gen != generation.get() || !node.isVisibleToUser) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val nodeRect = RectF(bounds)

        // Scrollable containers clip their children to their own bounds
        val childClip: RectF = if (node.isScrollable && !nodeRect.isEmpty) {
            RectF(clip).takeIf { it.intersect(nodeRect) } ?: return
        } else {
            clip
        }

        val text = node.text
        if (!text.isNullOrEmpty() && RectF.intersects(nodeRect, childClip)) {
            val str = text.toString()
            val exact = exactWordBoxes(node, str, childClip)
            if (exact != null) {
                out.addAll(exact)
            } else if (node.childCount == 0) {
                out.addAll(estimateWordBoxes(str, nodeRect, childClip))
            }
            if (DEBUG_LOG && node.packageName?.toString() == "com.whatsapp") {
                Log.d(
                    TAG,
                    "class=${node.className} len=${str.length} exact=${exact?.size} " +
                        "children=${node.childCount} bounds=$nodeRect"
                )
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collect(child, childClip, out, gen)
            } finally {
                child.recycleCompat()
            }
        }
    }

    // Exact per-character boxes from the app. Returns null when the data is missing or unusable.
    private fun exactWordBoxes(node: AccessibilityNodeInfo, text: String, clip: RectF): List<WordBox>? {
        if (!node.availableExtraData.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)) {
            return null
        }
        val bounds = charBounds(node, text)
        if (!hasValidCharRects(bounds.rects)) return null

        val matches = ArrayList<WordBox>()
        for (m in wordRegex.findAll(text)) {
            if (m.range.last >= bounds.failedFrom) continue
            val r = unionLine(bounds.rects, m.range.first, m.range.last, clip) ?: continue
            if (!RectF.intersects(r, clip)) continue
            if (isWordSized(r, m.value)) matches.add(WordBox(r, m.value))
        }
        if (hasDuplicateBoxes(matches)) return null
        return matches
    }

    // Requests character bounds in whitespace-aligned chunks, so words are never split across calls
    @Suppress("DEPRECATION")
    private fun charBounds(node: AccessibilityNodeInfo, text: String): CharBounds {
        val length = text.length
        val rects = arrayOfNulls<RectF>(length)
        var failedFrom = length
        var start = 0
        while (start < length) {
            var end = minOf(start + CHUNK, length)
            if (end < length) {
                var back = end
                while (back > start && !text[back - 1].isWhitespace()) back--
                if (back > start) end = back
            }
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, end - start)
            }
            val raw = if (node.refreshWithExtraData(
                    AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY,
                    args
                )
            ) {
                node.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
            } else {
                null
            }
            if (raw == null) {
                failedFrom = start
                break
            }
            for (i in 0 until minOf(end - start, raw.size)) {
                rects[start + i] = raw[i] as? RectF
            }
            start = end
        }
        return CharBounds(rects, failedFrom)
    }

    // Rejects data where most characters come back as whole-line or whole-node rectangles
    private fun hasValidCharRects(rects: Array<RectF?>): Boolean {
        var nonNull = 0
        var wide = 0
        for (r in rects) {
            if (r == null) continue
            nonNull++
            if (r.width() > r.height() * 2.5f) wide++
        }
        return nonNull > 0 && wide * 2 < nonNull
    }

    // Two different words with almost the same box means the app returned line-level data
    private fun hasDuplicateBoxes(boxes: List<WordBox>): Boolean {
        val n = minOf(boxes.size, 200)
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val a = boxes[i]
                val b = boxes[j]
                if (a.word == b.word) continue
                if (abs(a.rect.left - b.rect.left) <= 2f &&
                    abs(a.rect.right - b.rect.right) <= 2f &&
                    abs(a.rect.centerY() - b.rect.centerY()) <= 2f
                ) {
                    return true
                }
            }
        }
        return false
    }

    // Unions the character rects of one word on its own line, skipping characters that wrapped
    private fun unionLine(rects: Array<RectF?>, from: Int, to: Int, clip: RectF): RectF? {
        val count = to - from + 1
        val valid = ArrayList<RectF>(count)
        for (i in from..to) {
            rects.getOrNull(i)?.let { valid.add(it) }
        }
        if (valid.isEmpty()) return null
        val coverage = valid.size.toFloat() / count
        if (valid.size < count && (count <= 3 || coverage < 0.75f)) return null

        val medianY = valid.map { it.centerY() }.sorted()[valid.size / 2]
        val medianH = valid.map { it.height() }.sorted()[valid.size / 2]

        var out: RectF? = null
        for (c in valid) {
            if (abs(c.centerY() - medianY) > medianH * 0.55f) continue
            val acc = out
            if (acc == null) out = RectF(c) else acc.union(c)
        }
        val box = out ?: return null

        // A missing edge character is only acceptable when the word is cut off by the clip
        val edgeMissing = rects.getOrNull(from) == null || rects.getOrNull(to) == null
        if (edgeMissing &&
            box.left > clip.left + edgeTolerancePx &&
            box.right < clip.right - edgeTolerancePx
        ) {
            return null
        }
        return box
    }

    private fun isWordSized(r: RectF, word: String): Boolean {
        if (r.width() <= 0f || r.height() <= 0f) return false
        if (r.height() > maxWordHeight) return false
        val maxByLength = r.height() * word.length * 1.15f + 16f * density
        val maxWidth = minOf(screenWidth() * 0.75f, maxByLength)
        return r.width() <= maxWidth
    }

    // Fallback for leaf text nodes that expose no character bounds (WhatsApp bubbles)
    private fun estimateWordBoxes(text: String, rect: RectF, clip: RectF): List<WordBox> {
        val raw: List<WordBox> = when {
            text.contains('\n') -> splitLinesBoxes(text, rect)
            rect.height() <= singleLineMaxHeight -> proportionalBoxes(text, rect, rect.top, rect.height())
            else -> wrappedBoxes(text, rect)
        }
        return raw.filter { RectF.intersects(it.rect, clip) && isWordSized(it.rect, it.word) }
    }

    private fun splitLinesBoxes(text: String, rect: RectF): List<WordBox> {
        val lines = text.split('\n')
        val lineH = rect.height() / lines.size
        val out = ArrayList<WordBox>()
        lines.forEachIndexed { i, line ->
            out.addAll(proportionalBoxes(line, rect, rect.top + i * lineH, lineH))
        }
        return out
    }

    private fun proportionalBoxes(line: String, rect: RectF, top: Float, height: Float): List<WordBox> {
        val len = line.length.toFloat()
        if (len == 0f) return emptyList()
        val width = rect.width()
        return wordRegex.findAll(line).map { m ->
            val l = rect.left + width * (m.range.first / len)
            val r = rect.left + width * ((m.range.last + 1) / len)
            WordBox(RectF(l, top, r, top + height), m.value)
        }.toList()
    }

    // Wrapped text: find the text size whose layout height best matches the node, then measure words
    private fun wrappedBoxes(text: String, rect: RectF): List<WordBox> {
        val width = rect.width().toInt().coerceAtLeast(1)
        val target = rect.height()
        var lo = 8f * density
        var hi = 40f * density
        repeat(10) {
            val mid = (lo + hi) / 2f
            if (buildLayout(text, width, mid).height < target) lo = mid else hi = mid
        }
        val layout = buildLayout(text, width, lo)
        val out = ArrayList<WordBox>()
        for (m in wordRegex.findAll(text)) {
            val line = layout.getLineForOffset(m.range.first)
            if (layout.getLineForOffset(m.range.last) != line) continue
            val x1 = layout.getPrimaryHorizontal(m.range.first)
            val x2 = layout.getPrimaryHorizontal(m.range.last + 1)
            out.add(
                WordBox(
                    RectF(
                        rect.left + minOf(x1, x2),
                        rect.top + layout.getLineTop(line),
                        rect.left + maxOf(x1, x2),
                        rect.top + layout.getLineBottom(line)
                    ),
                    m.value
                )
            )
        }
        return out
    }

    private fun buildLayout(text: String, width: Int, sizePx: Float): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT
            textSize = sizePx
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setIncludePad(false)
            .build()
    }
}

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.recycleCompat() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}

@Suppress("DEPRECATION")
internal fun AccessibilityWindowInfo.recycleCompat() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}
