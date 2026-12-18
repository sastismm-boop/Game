package com.emojibot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

class BotAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BotAccessibilityService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var desiredX = 540f
    @Volatile private var desiredY = 1800f
    @Volatile private var holding = false
    @Volatile private var dodging = false

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var curX = 540f
    private var curY = 1800f
    private var dispatching = false
    private var jitterToggle = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    fun updateTarget(x: Float, y: Float) {
        desiredX = x.coerceAtLeast(10f)
        desiredY = y.coerceAtLeast(10f)
        if (!holding && !dodging) {
            holding = true
            mainHandler.post { pumpNextStroke() }
        }
    }

    fun dodgeAndRelease(dodgeX: Float, y: Float) {
        desiredX = dodgeX.coerceAtLeast(10f)
        desiredY = y.coerceAtLeast(10f)
        holding = false
        dodging = true
        mainHandler.post { pumpNextStroke() }
    }

    fun stopImmediate() {
        holding = false
        dodging = false
        mainHandler.post { pumpNextStroke() }
    }

    private fun pumpNextStroke() {
        if (dispatching) return

        val stroke = activeStroke
        if (!holding && !dodging) {
            if (stroke != null) {
                val p = Path().apply {
                    moveTo(curX, curY)
                    lineTo(curX, curY)
                }
                val endStroke = stroke.continueStroke(p, 0L, 15L, false)
                activeStroke = null
                dispatching = true
                val ok = dispatchGesture(
                    GestureDescription.Builder().addStroke(endStroke).build(),
                    object : GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription?) { dispatching = false }
                        override fun onCancelled(g: GestureDescription?) { dispatching = false }
                    },
                    null
                )
                if (!ok) dispatching = false
            }
            return
        }

        var nextX = desiredX
        val nextY = desiredY
        val willContinue = holding && !dodging

        val nextStroke = if (stroke == null) {
            val startX = nextX
            val endX = nextX + 1f
            val p = Path().apply {
                moveTo(startX, nextY)
                lineTo(endX, nextY)
            }
            curX = endX
            curY = nextY
            GestureDescription.StrokeDescription(p, 0L, 25L, willContinue)
        } else {
            if (abs(nextX - curX) < 1f && abs(nextY - curY) < 1f) {
                jitterToggle = !jitterToggle
                nextX = (curX + if (jitterToggle) 1f else -1f).coerceAtLeast(10f)
            }
            val p = Path().apply {
                moveTo(curX, curY)
                lineTo(nextX, nextY)
            }
            val s = stroke.continueStroke(p, 0L, 25L, willContinue)
            curX = nextX
            curY = nextY
            s
        }

        activeStroke = if (willContinue) nextStroke else null
        dispatching = true

        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(nextStroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    dispatching = false
                    if (dodging && !willContinue) {
                        dodging = false
                        activeStroke = null
                    } else if (holding || dodging || activeStroke != null) {
                        pumpNextStroke()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    dispatching = false
                    activeStroke = null
                    if (holding) {
                        mainHandler.postDelayed({ pumpNextStroke() }, 30L)
                    } else {
                        dodging = false
                    }
                }
            },
            null
        )

        if (!ok) {
            dispatching = false
            activeStroke = null
            dodging = false
        }
    }
}
