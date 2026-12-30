package com.example.tracereader

import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

// Covers only the reading area. Shows a highlight on the word under the finger
// and forwards every touch to the page.
class HighlightOverlay(private val service: ReaderAccessibilityService) : View(service) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFD23F.toInt() }
    private var touching = false
    private var touchX = 0f
    private var touchY = 0f
    private val loc = IntArray(2)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.rawX
        val y = e.rawY
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                service.forwardStart(x, y)
                touching = true
                touchX = x
                touchY = y
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 1) {
                    service.forwardMove(x, y)
                    touchX = x
                    touchY = y
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                service.forwardEnd(x, y)
                touching = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                service.forwardCancel()
                touching = false
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (!touching) return
        val w = service.wordAt(touchX, touchY) ?: return
        // Word rectangles are in screen coordinates; convert to this view's coordinates
        getLocationOnScreen(loc)
        canvas.save()
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        canvas.drawRoundRect(w.rect, 8f, 8f, paint)
        canvas.restore()
    }
}
