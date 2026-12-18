package com.emojibot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

class ScreenBotService : Service() {

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: LinearLayout? = null
    private var statusText: TextView? = null
    private var toggleBtn: Button? = null

    private var screenW = 1080
    private var screenH = 2340
    private val scale = 4
    private var capW = 270
    private var capH = 585

    @Volatile private var running = false
    private var targetScore = 50
    private var paddleRatio = 0.83f

    // Tracking state
    private var prevX = -1f
    private var prevY = -1f
    private var prevTimeNs = 0L
    private var vx = 0f
    private var vy = 0f
    private var bounces = 0
    private var wasFallingLow = false
    private var lastBounceMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData: Intent? = intent?.getParcelableExtra("data")
        targetScore = (intent?.getIntExtra("targetScore", 50) ?: 50).coerceAtLeast(1)
        val pct = (intent?.getIntExtra("paddlePct", 83) ?: 83).coerceIn(65, 95)
        paddleRatio = pct / 100f

        if (resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        readScreenSize()
        showFloatingOverlay()
        startCapture(resultCode, resultData)

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "emoji_bot_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "EmojiPong Bot", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("EmojiPong Bot Active")
            .setContentText("Target Score: $targetScore")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notif)
        }
    }

    private fun readScreenSize() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            screenW = b.width()
            screenH = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            screenW = dm.widthPixels
            screenH = dm.heightPixels
        }
        capW = (screenW / scale).coerceAtLeast(100)
        capH = (screenH / scale).coerceAtLeast(100)
    }

    private fun showFloatingOverlay() {
        if (overlayView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#DD111111"))
            setPadding(24, 14, 24, 14)
            gravity = Gravity.CENTER_VERTICAL
        }

        statusText = TextView(this).apply {
            text = "0 / $targetScore"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 0, 20, 0)
        }

        toggleBtn = Button(this).apply {
            text = "START"
            textSize = 12f
            setOnClickListener {
                running = !running
                if (running) {
                    bounces = 0
                    wasFallingLow = false
                    prevX = -1f
                    vx = 0f
                    vy = 0f
                    text = "STOP"
                    statusText?.text = "0 / $targetScore"
                } else {
                    text = "START"
                    BotAccessibilityService.instance?.stopImmediate()
                }
            }
        }

        val closeBtn = Button(this).apply {
            text = "X"
            textSize = 12f
            setOnClickListener { stopSelf() }
        }

        container.addView(statusText)
        container.addView(toggleBtn)
        container.addView(closeBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 40
        }

        wm.addView(container, params)
        overlayView = container
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        bgThread = HandlerThread("BotVision").apply { start() }
        bgHandler = Handler(bgThread!!.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, bgHandler)

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (running) processFrame(image)
            } finally {
                image.close()
            }
        }, bgHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "EmojiBotCapture",
            capW,
            capH,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            bgHandler
        )
    }

    private fun processFrame(image: android.media.Image) {
        val plane = image.planes[0]
        val buf = plane.buffer
        val bufLimit = buf.limit()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        // Top 22% (overlay + score text) aur paddle area skip karo
        val yStart = (capH * 0.22f).toInt()
        val yEnd = (capH * (paddleRatio - 0.05f)).toInt().coerceAtLeast(yStart + 40)

        // 1. Dynamic Background Color (left & right edge median)
        val samples = 20
        val rArr = IntArray(samples)
        val gArr = IntArray(samples)
        val bArr = IntArray(samples)
        val stepY = max(1, (yEnd - yStart) / 10)
        var sIdx = 0
        for (i in 0 until 10) {
            val sy = yStart + i * stepY
            for (sx in intArrayOf(6, capW - 7)) {
                val off = sy * rowStride + sx * pixelStride
                if (off + 2 < bufLimit && sIdx < samples) {
                    rArr[sIdx] = buf.get(off).toInt() and 0xFF
                    gArr[sIdx] = buf.get(off + 1).toInt() and 0xFF
                    bArr[sIdx] = buf.get(off + 2).toInt() and 0xFF
                    sIdx++
                }
            }
        }
        rArr.sort()
        gArr.sort()
        bArr.sort()
        val bgR = rArr[samples / 2]
        val bgG = gArr[samples / 2]
        val bgB = bArr[samples / 2]

        // 2. Fast Grid Density Peak Detection (emoji isolation)
        val cell = 12
        val gridW = (capW / cell) + 1
        val gridH = (capH / cell) + 1
        val grid = IntArray(gridW * gridH)

        var y = yStart
        while (y < yEnd) {
            val rowOff = y * rowStride
            val gy = y / cell
            var x = 4
            while (x < capW - 4) {
                val off = rowOff + x * pixelStride
                if (off + 2 < bufLimit) {
                    val dr = abs((buf.get(off).toInt() and 0xFF) - bgR)
                    val dg = abs((buf.get(off + 1).toInt() and 0xFF) - bgG)
                    val db = abs((buf.get(off + 2).toInt() and 0xFF) - bgB)
                    if (max(dr, max(dg, db)) > 34) {
                        grid[gy * gridW + (x / cell)]++
                    }
                }
                x += 2
            }
            y += 2
        }

        // Find densest 3x3 grid block
        var bestGx = -1
        var bestGy = -1
        var bestScore = 0
        val minGy = yStart / cell
        val maxGy = (yEnd / cell).coerceAtMost(gridH - 2)
        for (gy in max(1, minGy) until maxGy) {
            for (gx in 1 until (gridW - 1)) {
                var sum = 0
                for (dy in -1..1) {
                    val base = (gy + dy) * gridW + gx
                    sum += grid[base - 1] + grid[base] + grid[base + 1]
                }
                if (sum > bestScore) {
                    bestScore = sum
                    bestGx = gx
                    bestGy = gy
                }
            }
        }

        if (bestScore < 16 || bestGx < 0) return

        // Exact centroid around peak
        val peakX = bestGx * cell + cell / 2
        val peakY = bestGy * cell + cell / 2
        val x0 = max(4, peakX - 24)
        val x1 = (peakX + 24).coerceAtMost(capW - 4)
        val y0 = max(yStart, peakY - 24)
        val y1 = (peakY + 24).coerceAtMost(yEnd)

        var sumX = 0L
        var sumY = 0L
        var count = 0
        var cy = y0
        while (cy < y1) {
            val rowOff = cy * rowStride
            var cx = x0
            while (cx < x1) {
                val off = rowOff + cx * pixelStride
                if (off + 2 < bufLimit) {
                    val dr = abs((buf.get(off).toInt() and 0xFF) - bgR)
                    val dg = abs((buf.get(off + 1).toInt() and 0xFF) - bgG)
                    val db = abs((buf.get(off + 2).toInt() and 0xFF) - bgB)
                    if (max(dr, max(dg, db)) > 34) {
                        sumX += cx
                        sumY += cy
                        count++
                    }
                }
                cx += 2
            }
            cy += 2
        }

        if (count < 10) return

        val screenCx = (sumX.toFloat() / count) * scale
        val screenCy = (sumY.toFloat() / count) * scale
        val paddleY = screenH * paddleRatio
        val nowNs = System.nanoTime()
        val nowMs = nowNs / 1_000_000L

        // 3. Velocity + Bounce Counter
        if (prevX >= 0f) {
            val dt = (nowNs - prevTimeNs) / 1_000_000_000f
            if (dt in 0.004f..0.2f) {
                val instVx = (screenCx - prevX) / dt
                val instVy = (screenCy - prevY) / dt
                vx = 0.65f * instVx + 0.35f * vx
                vy = 0.65f * instVy + 0.35f * vy

                if (screenCy > screenH * 0.50f && vy > 120f) {
                    wasFallingLow = true
                }
                if (wasFallingLow && vy < -200f && (nowMs - lastBounceMs) > 220L) {
                    bounces++
                    lastBounceMs = nowMs
                    wasFallingLow = false

                    val currentScore = bounces
                    mainHandler.post {
                        statusText?.text = "$currentScore / $targetScore"
                    }

                    // 4. Target Hit -> Dodge & Auto-Out!
                    if (currentScore >= targetScore) {
                        running = false
                        val dodgeX = if (screenCx > screenW / 2f) 40f else (screenW - 40f)
                        BotAccessibilityService.instance?.dodgeAndRelease(dodgeX, paddleY)
                        mainHandler.post {
                            toggleBtn?.text = "START"
                            statusText?.text = "DONE ($currentScore)"
                        }
                        return
                    }
                }
            }
        }
        prevX = screenCx
        prevY = screenCy
        prevTimeNs = nowNs

        // 5. Predict Landing X with Wall Bounce
        val margin = screenW * 0.08f
        val targetX = if (vy > 150f) {
            val dist = (paddleY - screenCy).coerceAtLeast(0f)
            val lookahead = (dist / vy).coerceAtMost(0.18f)
            reflectX(screenCx + vx * lookahead, margin, screenW - margin)
        } else {
            screenCx
        }

        val clampedX = targetX.coerceIn(30f, screenW - 30f)
        BotAccessibilityService.instance?.updateTarget(clampedX, paddleY)
    }

    private fun reflectX(x: Float, minX: Float, maxX: Float): Float {
        val span = maxX - minX
        if (span <= 0f) return minX
        var pos = (x - minX) % (2f * span)
        if (pos < 0f) pos += 2f * span
        if (pos > span) pos = 2f * span - pos
        return minX + pos
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        BotAccessibilityService.instance?.stopImmediate()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        bgThread?.quitSafely()
        overlayView?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
    }
}
