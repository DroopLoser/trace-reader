package com.example.tracereader

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

data class WordBox(val rect: RectF, val word: String)

class WordSnapshotter(
    private val service: AccessibilityService,
    density: Float,
    private val screenWidth: () -> Int
) {
    companion object {
        private const val CHUNK = 160
        private val wordRegex = Regex("[\\p{L}\\p{N}]+(?:['’-][\\p{L}\\p{N}]+)*")
    }

    private val maxWordHeight = 72f * density

    @Volatile
    var words: List<WordBox> = emptyList()
        private set

    var onUpdated: (() -> Unit)? = null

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
        val childClip: RectF = if (node.isScrollable) {
            RectF(clip).takeIf { it.intersect(nodeRect) } ?: return
        } else {
            clip
        }

        val text = node.text
        if (!text.isNullOrEmpty() &&
            node.availableExtraData.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
        ) {
            val chars = charBounds(node, text.length)
            for (m in wordRegex.findAll(text)) {
                val r = unionLine(chars, m.range.first, m.range.last) ?: continue
                if (!r.intersect(childClip)) continue
                if (isWordSized(r)) out.add(WordBox(r, m.value))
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

    // Requests character bounds in chunks so large paragraphs aren't dropped by Binder limits
    private fun charBounds(node: AccessibilityNodeInfo, length: Int): Array<RectF?> {
        val result = arrayOfNulls<RectF>(length)
        var start = 0
        while (start < length) {
            val len = minOf(CHUNK, length - start)
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len)
            }
            if (!node.refreshWithExtraData(
                    AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args
                )
            ) break
            val raw = node.extras.getParcelableArray(
                AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
            ) ?: break
            for (i in 0 until minOf(len, raw.size)) {
                result[start + i] = raw[i] as? RectF
            }
            start += len
        }
        return result
    }

    // Unions character rects for one word, skipping characters that wrapped to another line
    private fun unionLine(chars: Array<RectF?>, from: Int, to: Int): RectF? {
        var out: RectF? = null
        for (i in from..to) {
            val c = chars.getOrNull(i) ?: continue
            val acc = out
            if (acc == null) {
                out = RectF(c)
                continue
            }
            if (abs(c.centerY() - acc.centerY()) > acc.height() * 0.5f) continue
            acc.union(c)
        }
        return out
    }

    private fun isWordSized(r: RectF): Boolean =
        r.width() > 0f && r.height() > 0f &&
            r.height() <= maxWordHeight &&
            r.width() <= screenWidth() * 0.9f
}

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.recycleCompat() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}

@Suppress("DEPRECATION")
internal fun AccessibilityWindowInfo.recycleCompat() {
    if (Build.VERSION.SDK_INT < 33) recycle()
}
