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
        private const val MAX_IPC_CALLS = 25
        private const val SCAN_BUDGET_NANOS = 400_000_000L
        private val wordRegex = Regex("[\\p{L}\\p{M}\\p{N}\\p{Cf}]+(?:['’\\-][\\p{L}\\p{M}\\p{N}\\p{Cf}]+)*")
        private val formatCharsRegex = Regex("\\p{Cf}+")
    }

    // Limits how much work one scan may do. Once spent, nodes fall back to estimated boxes.
    private class ScanBudget(private val deadlineNanos: Long) {
        var ipcCalls = 0
        var incomplete = false

        fun exhausted(): Boolean =
            ipcCalls >= MAX_IPC_CALLS || System.nanoTime() > deadlineNanos
    }

    private val maxWordHeight = 96f * density
    private val edgeTolerancePx = 8f * density
    private val singleLineMaxHeight = 56f * density

    @Volatile
    var words: List<WordBox> = emptyList()
        private set

    var onUpdated: (() -> Unit)? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val clearEpoch = AtomicInteger(0)
    private val lock = Any()
    private var scanRunning = false
    private var pendingPkg: String? = null
    private var pendingClip: RectF? = null

    // Only one scan runs at a time. A request that arrives during a scan replaces the queued one,
    // and the latest request runs as soon as the current scan finishes.
    fun refreshAsync(pkg: String, clip: RectF) {
        synchronized(lock) {
            if (scanRunning) {
                pendingPkg = pkg
                pendingClip = RectF(clip)
                return
            }
            scanRunning = true
        }
        val clipCopy = RectF(clip)
        executor.execute { runScans(pkg, clipCopy) }
    }

    private fun runScans(firstPkg: String, firstClip: RectF) {
        var pkg = firstPkg
        var clip = firstClip
        while (true) {
            val epoch = clearEpoch.get()
            val fresh = try {
                scan(pkg, clip, epoch)
            } catch (e: RuntimeException) {
                null
            }
            if (fresh != null && epoch == clearEpoch.get()) {
                words = fresh
                main.post { onUpdated?.invoke() }
            }
            synchronized(lock) {
                val nextPkg = pendingPkg
                val nextClip = pendingClip
                pendingPkg = null
                pendingClip = null
                if (nextPkg == null || nextClip == null) {
                    scanRunning = false
                    return
                }
                pkg = nextPkg
                clip = nextClip
            }
        }
    }

    fun clear() {
        clearEpoch.incrementAndGet()
        synchronized(lock) {
            pendingPkg = null
            pendingClip = null
        }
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

    private fun scan(pkg: String, clip: RectF, epoch: Int): List<WordBox> {
        val out = ArrayList<WordBox>()
        val windows = service.windows ?: return out
        val budget = ScanBudget(System.nanoTime() + SCAN_BUDGET_NANOS)
        for (w in windows) {
            try {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                try {
                    if (root.packageName?.toString() == pkg) collect(root, clip, out, epoch, budget)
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
        epoch: Int,
        budget: ScanBudget
    ) {
        if (epoch != clearEpoch.get() || !node.isVisibleToUser) return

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
        val str: String? = if (!text.isNullOrBlank() && RectF.intersects(nodeRect, childClip)) {
            text.toString()
        } else {
            null
        }

        val exact = if (str != null) exactWordBoxes(node, str, childClip, budget) else null
        if (exact != null && exact.isNotEmpty()) {
            out.addAll(exact)
            visitChildren(node, childClip, out, epoch, budget)
            return
        }

        // No usable exact data: keep what the children produce, otherwise estimate from this node
        val before = out.size
        visitChildren(node, childClip, out, epoch, budget)
        if (str != null && out.size == before) {
            out.addAll(estimateWordBoxes(str, nodeRect, childClip))
        }

        if (DEBUG_LOG && node.packageName?.toString() == "com.whatsapp" && str != null) {
            Log.d(
                TAG,
                "class=${node.className} len=${str.length} exact=${exact?.size} " +
                    "children=${node.childCount} bounds=$nodeRect"
            )
        }
    }

    private fun visitChildren(
        node: AccessibilityNodeInfo,
        clip: RectF,
        out: MutableList<WordBox>,
        epoch: Int,
        budget: ScanBudget
    ) {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collect(child, clip, out, epoch, budget)
            } finally {
                child.recycleCompat()
            }
        }
    }

    // Exact per-character boxes from the app. Returns null when the data is missing, unusable, or over budget.
    private fun exactWordBoxes(
        node: AccessibilityNodeInfo,
        text: String,
        clip: RectF,
        budget: ScanBudget
    ): List<WordBox>? {
        if (!node.availableExtraData.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)) {
            return null
        }
        if (budget.exhausted()) return null
        val rects = charBounds(node, text, budget)
        if (budget.incomplete) return null
        if (!hasValidCharRects(rects)) return null

        val matches = ArrayList<WordBox>()
        for (m in wordRegex.findAll(text)) {
            val word = cleanWord(m.value)
            if (word.isEmpty()) continue
            val r = unionLine(rects, m.range.first, m.range.last, clip) ?: continue
            if (!RectF.intersects(r, clip)) continue
            if (isWordSized(r, word)) matches.add(WordBox(r, word))
        }
        if (hasDuplicateBoxes(matches)) return null
        return matches
    }

    // Requests character bounds in whitespace-aligned chunks. Stops at the first failed chunk.
    @Suppress("DEPRECATION")
    private fun charBounds(node: AccessibilityNodeInfo, text: String, budget: ScanBudget): Array<RectF?> {
        val length = text.length
        val rects = arrayOfNulls<RectF>(length)
        var start = 0
        while (start < length) {
            if (budget.exhausted()) {
                budget.incomplete = true
                break
            }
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
            budget.ipcCalls++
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
                budget.incomplete = true
                break
            }
            for (i in 0 until minOf(end - start, raw.size)) {
                rects[start + i] = raw[i] as? RectF
            }
            start = end
        }
        return rects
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

    // Two different words with almost the same box means the app returned line-level data. O(n).
    private fun hasDuplicateBoxes(boxes: List<WordBox>): Boolean {
        val seen = HashMap<String, String>(boxes.size * 2 + 1)
        for (b in boxes) {
            val key = "${(b.rect.left / 4f).toInt()},${(b.rect.right / 4f).toInt()}," +
                "${(b.rect.centerY() / 4f).toInt()}"
            val prev = seen[key]
            if (prev == null) {
                seen[key] = b.word
            } else if (prev != b.word) {
                return true
            }
        }
        return false
    }

    private fun usable(r: RectF?): Boolean = r != null && r.width() > 0f && r.height() > 0f

    // Unions the character rects of one word on its own line
    private fun unionLine(rects: Array<RectF?>, from: Int, to: Int, clip: RectF): RectF? {
        val count = to - from + 1
        val chars = ArrayList<RectF>(count)
        for (i in from..to) {
            val r = rects.getOrNull(i)
            if (usable(r)) chars.add(r!!)
        }
        if (chars.isEmpty()) return null
        if (count <= 4) {
            if (chars.size < count) return null
        } else if (chars.size.toFloat() / count < 0.90f) {
            return null
        }

        val tops = chars.map { it.top }.sorted()
        val bottoms = chars.map { it.bottom }.sorted()
        val medianTop = tops[tops.size / 2]
        val medianBottom = bottoms[bottoms.size / 2]

        var out: RectF? = null
        for (c in chars) {
            // Keep characters whose vertical extent overlaps the common line band
            if (minOf(c.bottom, medianBottom) <= maxOf(c.top, medianTop)) continue
            val acc = out
            if (acc == null) out = RectF(c) else acc.union(c)
        }
        val box = out ?: return null

        val leftMissing = !usable(rects.getOrNull(from))
        val rightMissing = !usable(rects.getOrNull(to))
        if (leftMissing && box.left > clip.left + edgeTolerancePx) return null
        if (rightMissing && box.right < clip.right - edgeTolerancePx) return null
        return box
    }

    private fun isWordSized(r: RectF, word: String): Boolean {
        if (r.width() <= 0f || r.height() <= 0f) return false
        if (r.height() > maxWordHeight) return false
        val maxByLength = r.height() * word.length * 1.15f + 16f * density
        val maxWidth = minOf(screenWidth() * 0.75f, maxByLength)
        return r.width() <= maxWidth
    }

    // Removes invisible format characters (soft hyphens, zero-width spaces) from the stored word only
    private fun cleanWord(raw: String): String = raw.replace(formatCharsRegex, "")

    // Fallback for text nodes that expose no character bounds (WhatsApp bubbles and similar)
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

    // Uses real text widths, so narrow and wide letters get correct spacing
    private fun proportionalBoxes(line: String, rect: RectF, top: Float, height: Float): List<WordBox> {
        if (line.isEmpty()) return emptyList()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT
            textSize = height * 0.8f
        }
        val total = paint.measureText(line)
        if (total <= 0f) return emptyList()
        val width = rect.width()
        val out = ArrayList<WordBox>()
        for (m in wordRegex.findAll(line)) {
            val word = cleanWord(m.value)
            if (word.isEmpty()) continue
            val l = rect.left + width * (paint.measureText(line, 0, m.range.first) / total)
            val r = rect.left + width * (paint.measureText(line, 0, m.range.last + 1) / total)
            out.add(WordBox(RectF(l, top, r, top + height), word))
        }
        return out
    }

    // Wrapped text: find the text size whose layout height best matches the node, then measure words
    private fun wrappedBoxes(text: String, rect: RectF): List<WordBox> {
        val width = rect.width().toInt().coerceAtLeast(1)
        val target = rect.height()
        var lo = 8f * density
        var hi = 40f * density
        repeat(12) {
            val mid = (lo + hi) / 2f
            if (buildLayout(text, width, mid).height < target) lo = mid else hi = mid
        }
        val layout = buildLayout(text, width, lo)
        val out = ArrayList<WordBox>()
        for (m in wordRegex.findAll(text)) {
            val word = cleanWord(m.value)
            if (word.isEmpty()) continue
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
                    word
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
