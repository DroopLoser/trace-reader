package com.example.tracereader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

// Full-screen layer that exists only while highlighting is on. It sees every touch,
// highlights the word under the finger, and forwards the touch to the page.
class HighlightOverlay(private val service: ReaderAccessibilityService) : View(service) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFD23F.toInt() }
    private var current: RectF? = null

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.rawX
        val y = e.rawY
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                service.forwardStart(x, y)
                highlightAt(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 1) {
                    service.forwardMove(x, y)
                    highlightAt(x, y)
                }
            }
            MotionEvent.ACTION_UP -> service.forwardEnd(x, y)
            MotionEvent.ACTION_CANCEL -> service.forwardCancel()
        }
        return true
    }

    private fun highlightAt(x: Float, y: Float) {
        val w = service.wordAt(x, y) ?: return
        if (w.rect != current) {
            current = w.rect
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        current?.let { canvas.drawRoundRect(it, 8f, 8f, paint) }
    }
}
