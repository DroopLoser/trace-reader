package com.example.tracereader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

// Highlight mode only. Shows the word under the finger. Does not forward touches,
// so nothing is replayed onto the screen.
class HighlightOverlay(private val service: ReaderAccessibilityService) : View(service) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFD23F.toInt() }
    private val loc = IntArray(2)
    private var touching = false
    private var lastRect: RectF? = null

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                touching = true
                // Keep the previous word if nothing is found, so the highlight doesn't flicker
                service.wordAt(e.rawX, e.rawY)?.let { lastRect = it.rect }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                lastRect = null
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val r = lastRect ?: return
        if (!touching) return
        // Word rectangles are in screen coordinates; shift them into this view's coordinates
        getLocationOnScreen(loc)
        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        canvas.drawRoundRect(r, 8f, 8f, paint)
        canvas.restore()
    }
}
