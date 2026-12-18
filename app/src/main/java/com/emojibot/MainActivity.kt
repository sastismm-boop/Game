package com.emojibot

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var scoreInput: EditText
    private lateinit var paddleInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(48, 80, 48, 48)
        }

        val title = TextView(this).apply {
            text = "EmojiPong Auto-Bot"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 36)
        }

        val scoreLabel = TextView(this).apply {
            text = "Target Score (kitne pe out hona hai):"
            setTextColor(Color.LTGRAY)
        }
        scoreInput = EditText(this).apply {
            setText("50")
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
        }

        val paddleLabel = TextView(this).apply {
            text = "Paddle Height % (default 83):"
            setTextColor(Color.LTGRAY)
            setPadding(0, 24, 0, 0)
        }
        paddleInput = EditText(this).apply {
            setText("83")
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
        }

        val overlayBtn = Button(this).apply {
            text = "1. Allow Floating Overlay"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val i = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(i)
                } else {
                    Toast.makeText(this@MainActivity, "Overlay already enabled!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val accBtn = Button(this).apply {
            text = "2. Enable Accessibility Service"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val startBtn = Button(this).apply {
            text = "3. Launch Floating Bot"
            setBackgroundColor(Color.parseColor("#1DB954"))
            setTextColor(Color.BLACK)
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Pehle Step 1 (Overlay) allow karo!", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (BotAccessibilityService.instance == null) {
                    Toast.makeText(this@MainActivity, "Pehle Step 2 (Accessibility -> EmojiPong Bot) ON karo!", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), 1001)
            }
        }

        root.addView(title)
        root.addView(scoreLabel)
        root.addView(scoreInput)
        root.addView(paddleLabel)
        root.addView(paddleInput)
        root.addView(overlayBtn)
        root.addView(accBtn)
        root.addView(startBtn)

        setContentView(root)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            val target = scoreInput.text.toString().toIntOrNull() ?: 50
            val paddlePct = paddleInput.text.toString().toIntOrNull() ?: 83
            val svc = Intent(this, ScreenBotService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("data", data)
                putExtra("targetScore", target)
                putExtra("paddlePct", paddlePct)
            }
            startForegroundService(svc)
            moveTaskToBack(true)
        }
    }
}
