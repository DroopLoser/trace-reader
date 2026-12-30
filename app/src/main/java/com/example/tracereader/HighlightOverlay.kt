package com.example.tracereader

import android.graphics.Canvas
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot

// Touch router for highlight mode. Single-finger drags highlight words.
// Taps, long presses, pinches and vertical swipes are handed off to the service.
class HighlightOverlay(private val service: ReaderAccessibilityService) : View(service) {

    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val swipeMinPx = 48f * resources.displayMetrics.density

    private val loc = IntArray(2)
    private val local = RectF()
    private var activeRect: RectF? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var downTime = 0L
    private var moved = false
    private var multiTouch = false
    private var longPressFired = false

    private val longPressRunnable = Runnable { onLongPress() }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        getLocationOnScreen(loc)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetGesture()
                downRawX = e.rawX
                downRawY = e.rawY
                downTime = e.downTime
                highlightAt(e.rawX, e.rawY)
                postDelayed(longPressRunnable, longPressMs)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                removeCallbacks(longPressRunnable)
                clearHighlight()
                service.pauseForInteraction()
            }
            MotionEvent.ACTION_MOVE -> {
                if (multiTouch || longPressFired) return true
                if (!moved && hypot(e.rawX - downRawX, e.rawY - downRawY) > slop) {
                    moved = true
                    removeCallbacks(longPressRunnable)
                }
                if (moved) highlightAt(e.rawX, e.rawY)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                if (!multiTouch && !longPressFired) finishSingleTouch(e)
                clearHighlight()
                resetGesture()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                clearHighlight()
                resetGesture()
            }
        }
        return true
    }

    private fun finishSingleTouch(e: MotionEvent) {
        if (!moved) {
            if (service.settings.replayTaps) service.replayTap(downRawX, downRawY)
            return
        }
        val dx = e.rawX - downRawX
        val dy = e.rawY - downRawY
        val vertical = abs(dy) > abs(dx) && abs(dy) >= swipeMinPx
        if (vertical && service.settings.replaySwipes) {
            service.replaySwipe(downRawX, downRawY, e.rawX, e.rawY, e.eventTime - downTime)
        }
    }

    private fun onLongPress() {
        if (moved || multiTouch) return
        longPressFired = true
        clearHighlight()
        service.pauseForInteraction()
        service.replayLongPress(downRawX, downRawY)
    }

    private fun highlightAt(x: Float, y: Float) {
        val hit = service.wordAt(x, y)
        if (hit == null) {
            if (activeRect != null) {
                activeRect = null
                invalidate()
            }
            return
        }
        activeRect = hit.rect
        service.renderer.onWordChanged("${hit.word}@${hit.rect.left.toInt()},${hit.rect.top.toInt()}")
        invalidate()
    }

    private fun clearHighlight() {
        activeRect = null
        invalidate()
    }

    private fun resetGesture() {
        removeCallbacks(longPressRunnable)
        moved = false
        multiTouch = false
        longPressFired = false
    }

    override fun onDraw(canvas: Canvas) {
        val r = activeRect ?: return
        // Word rects are screen coordinates. Shift them into this view's coordinates.
        local.set(r)
        local.offset(-loc[0].toFloat(), -loc[1].toFloat())
        service.renderer.draw(canvas, local)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        activeRect = null
        moved = false
        multiTouch = false
        longPressFired = false
        super.onDetachedFromWindow()
    }
}
