package com.example.tracereader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

// Full-screen layer that exists only in highlight mode.
// Outside highlight mode it is removed, so normal scrolling reaches the app.
class HighlightOverlay(private val service: ReaderAccessibilityService) : View(service as Context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFD23F.toInt() }
    private var current: RectF? = null

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val w = service.wordAt(e.rawX, e.rawY)
                if (w != null && w.rect != current) {
                    current = w.rect
                    invalidate()
                }
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        current?.let { canvas.drawRoundRect(it, 8f, 8f, paint) }
    }
}