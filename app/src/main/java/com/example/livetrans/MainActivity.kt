package com.example.livetrans

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout

class MainActivity : Activity() {
    private val reqCapture = 1

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val start = Button(this).apply { text = "翻訳開始"; setOnClickListener { start() } }
        val stop = Button(this).apply {
            text = "停止"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptionService::class.java)) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(start); addView(stop)
        })
    }

    private fun start() {
        // 1. マイク権限（他アプリの音声取得にも必要）
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 0)
            return
        }
        // 2. 他のアプリの上に重ねて表示
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        // 3. 画面（音声）キャプチャの許可
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("simple")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == reqCapture && res == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, CaptionService::class.java).putExtra("code", res).putExtra("data", data)
            )
            moveTaskToBack(true) // ホームに戻ってYouTubeを開く
        }
    }
}
