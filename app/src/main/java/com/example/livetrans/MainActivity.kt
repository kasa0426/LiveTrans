package com.example.livetrans

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast

/**
 * 画面なしの起動役。アイコン（またはクイック設定タイル）をタップ →
 * 必要な許可を確認 → 字幕帯を出して自分は閉じる。動作中にタップしたら終了する。
 */
class MainActivity : Activity() {
    private val reqCapture = 1
    private var askedOverlay = false
    private var waiting = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (CaptionService.active) {
            startService(Intent(this, CaptionService::class.java).setAction(CaptionService.STOP))
            Toast.makeText(this, "ライブ翻訳を終了しました", Toast.LENGTH_SHORT).show()
            finish(); return
        }
        // 前回落ちていたら原因を表示（コピーしてClaudeに貼れる）
        Crash.report(this)?.let { r ->
            waiting = true
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("前回、異常終了しました")
                .setMessage(r)
                .setPositiveButton("コピーして開始") { _, _ ->
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("crash", r))
                    Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
                    waiting = false; next()
                }
                .setNegativeButton("閉じる") { _, _ -> finish() }
                .setCancelable(false)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && !waiting) next()
    }

    private fun next() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 0)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            if (askedOverlay) { finish(); return } // 許可されずに戻ってきた
            askedOverlay = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), reqCapture)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) finish()
    }

    @Deprecated("simple")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == reqCapture && res == RESULT_OK && data != null) {
            startForegroundService(Intent(this, CaptionService::class.java).putExtra("code", res).putExtra("data", data))
        }
        finish()
    }
}
