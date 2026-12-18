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

    // Frame-to-frame motion buffer
    private var prevLuma: ByteArray? = null
    private var hasPrevFrame = false

    @Volatile private var running = false
    private var targetScore = 50
    private var paddleRatio = 0.83f

    // Tracking & physics state
    private var prevX = -1f
    private var prevY = -1f
    private var prevTimeNs = 0L
    private var lastCapX = -1
    private var lastCapY = -1
    private var lastSeenMs = 0L
    private var vx = 0f
    private var vy = 0f
    private var smoothTargetX = -1f
    private var bounces = 0
    private var wasFallingLow = false
    private var lastBounceMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData: Intent? = intent?.getParcelableExtra("data")
        targetScore = (intent?.getIntExtra("targetScore", 50) ?: 50).coerceAtLeast(1)
        val pct = (intent?.getIntExtra("paddlePct", 83) ?: 83).coerceIn(65, 95)
        paddleRatio = pct / 100f

        startForegroundNotification()

        if (resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        readScreenSize()
        showFloatingOverlay()
        statusText?.text = "0 / $targetScore"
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
        prevLuma = ByteArray(((capW + 1) / 2) * ((capH + 1) / 2))
        hasPrevFrame = false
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
                    prevY = -1f
                    lastCapX = -1
                    lastCapY = -1
                    lastSeenMs = 0L
                    smoothTargetX = -1f
                    vx = 0f
                    vy = 0f
                    hasPrevFrame = false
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
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        bgThread?.quitSafely()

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

        val yStart = (capH * 0.18f).toInt()
        val yEnd = (capH * (paddleRatio - 0.035f)).toInt().coerceAtLeast(yStart + 40)

        // Score text zone (top-center): yahan static text ignore hoga, sirf moving emoji track hoga
        val scoreZoneYEnd = (capH * 0.34f).toInt()
        val scoreZoneXStart = (capW * 0.24f).toInt()
        val scoreZoneXEnd = (capW * 0.76f).toInt()

        // 1. Dynamic Background Color (left & right edges median — 24 samples)
        val samples = 24
        val rArr = IntArray(samples)
        val gArr = IntArray(samples)
        val bArr = IntArray(samples)
        val stepY = max(1, (yEnd - yStart) / 12)
        var sIdx = 0
        for (i in 0 until 12) {
            val sy = yStart + i * stepY
            for (sx in intArrayOf(5, capW - 6)) {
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

        // 2. Motion + Color Hybrid Grid Detection
        val cell = 12
        val gridW = (capW / cell) + 1
        val gridH = (capH / cell) + 1
        val colorGrid = IntArray(gridW * gridH)
        val motionGrid = IntArray(gridW * gridH)

        val lumaBuf = prevLuma ?: ByteArray(((capW + 1) / 2) * ((capH + 1) / 2)).also { prevLuma = it }
        val halfW = (capW + 1) / 2

        var scannedPixels = 0
        var movedPixels = 0

        var y = yStart
        while (y < yEnd) {
            val rowOff = y * rowStride
            val gy = y / cell
            val hy = (y shr 1) * halfW
            var x = 4
            while (x < capW - 4) {
                val off = rowOff + x * pixelStride
                if (off + 2 < bufLimit) {
                    val r = buf.get(off).toInt() and 0xFF
                    val g = buf.get(off + 1).toInt() and 0xFF
                    val b = buf.get(off + 2).toInt() and 0xFF

                    val luma = (r + g + b) / 3
                    val lIdx = hy + (x shr 1)
                    var isMoving = false
                    if (lIdx < lumaBuf.size) {
                        if (hasPrevFrame) {
                            val oldLuma = lumaBuf[lIdx].toInt() and 0xFF
                            if (abs(luma - oldLuma) > 13) {
                                isMoving = true
                                movedPixels++
                            }
                        }
                        lumaBuf[lIdx] = luma.toByte()
                    }
                    scannedPixels++

                    val colorDiff = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
                    val inScoreTextZone = (y < scoreZoneYEnd && x in scoreZoneXStart..scoreZoneXEnd)
                    val gIdx = gy * gridW + (x / cell)

                    if (isMoving) {
                        motionGrid[gIdx]++
                    }
                    if (colorDiff > 34 && !inScoreTextZone) {
                        colorGrid[gIdx]++
                    }
                }
                x += 2
            }
            y += 2
        }
        hasPrevFrame = true

        // Agar >22% screen ek saath badla (score 10/20/30 color flash), toh is frame mein sirf colorGrid use karo
        val isBgFlash = scannedPixels > 0 && movedPixels > (scannedPixels * 22 / 100)
        val motionWeight = if (isBgFlash) 0 else 5

        val nowNs = System.nanoTime()
        val nowMs = nowNs / 1_000_000L
        val hasRecentLock = (lastCapX >= 0 && (nowMs - lastSeenMs) < 220L)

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
                    sum += colorGrid[base - 1] + colorGrid[base] + colorGrid[base + 1]
                    if (motionWeight > 0) {
                        sum += (motionGrid[base - 1] + motionGrid[base] + motionGrid[base + 1]) * motionWeight
                    }
                }
                if (sum <= 0) continue

                // Continuity bonus: pichle frame ke emoji ke paas wale blob ko priority do
                if (hasRecentLock) {
                    val cx = gx * cell + cell / 2
                    val cy = gy * cell + cell / 2
                    if (abs(cx - lastCapX) < 55 && abs(cy - lastCapY) < 65) {
                        sum = (sum * 3) / 2
                    }
                }

                if (sum > bestScore) {
                    bestScore = sum
                    bestGx = gx
                    bestGy = gy
                }
            }
        }

        if (bestScore < 14 || bestGx < 0) return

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
                    if (dr + dg + db > 30) {
                        sumX += cx
                        sumY += cy
                        count++
                    }
                }
                cx += 2
            }
            cy += 2
        }

        val capCx = if (count >= 6) (sumX.toFloat() / count) else peakX.toFloat()
        val capCy = if (count >= 6) (sumY.toFloat() / count) else peakY.toFloat()
        lastCapX = capCx.toInt()
        lastCapY = capCy.toInt()
        lastSeenMs = nowMs

        val screenCx = capCx * scale
        val screenCy = capCy * scale
        val paddleY = screenH * paddleRatio

        // 3. Velocity + Instant Bounce Reset + Score Counter
        if (prevX >= 0f) {
            val dt = (nowNs - prevTimeNs) / 1_000_000_000f
            if (dt in 0.004f..0.18f) {
                val instVx = (screenCx - prevX) / dt
                val instVy = (screenCy - prevY) / dt

                // Wall ya paddle bounce pe direction palat'te hi turant reset (zero lag)
                vx = if (vx * instVx < 0f) instVx else (0.72f * instVx + 0.28f * vx)
                vy = if (vy * instVy < 0f) instVy else (0.72f * instVy + 0.28f * vy)

                if (screenCy > screenH * 0.45f && vy > 120f) {
                    wasFallingLow = true
                }
                if (wasFallingLow && vy < -160f && (nowMs - lastBounceMs) > 180L) {
                    bounces++
                    lastBounceMs = nowMs
                    wasFallingLow = false

                    val currentScore = bounces
                    mainHandler.post {
                        statusText?.text = "$currentScore / $targetScore"
                    }

                    // Emoji upar ja raha hai -> safe time pe stroke refresh check karo
                    BotAccessibilityService.instance?.refreshStrokeIfOld()

                    // 4. Target Hit -> Opposite corner dodge & Auto-Out!
                    if (currentScore >= targetScore) {
                        running = false
                        val dodgeX = if (screenCx > screenW / 2f) 35f else (screenW - 35f)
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

        // 5. Full-Trajectory Landing Prediction (Wall Bounces included)
        val margin = screenW * 0.07f
        val rawTargetX = if (vy > 100f) {
            val dist = (paddleY - screenCy).coerceAtLeast(0f)
            val timeToHit = (dist / vy).coerceIn(0f, 0.65f)
            reflectX(screenCx + vx * timeToHit, margin, screenW - margin)
        } else {
            // Emoji upar ja raha hai toh center ki taraf ready raho
            screenCx * 0.65f + (screenW * 0.5f) * 0.35f
        }

        val clampedRaw = rawTargetX.coerceIn(30f, screenW - 30f)
        // Paas aate hi instant snap, door ho toh halka smooth taaki jitter na ho
        val alpha = if (screenCy > screenH * 0.50f) 0.85f else 0.55f
        smoothTargetX = if (smoothTargetX < 0f) clampedRaw else (alpha * clampedRaw + (1f - alpha) * smoothTargetX)

        BotAccessibilityService.instance?.updateTarget(smoothTargetX, paddleY)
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
