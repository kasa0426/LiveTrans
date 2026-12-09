package com.example.livetrans

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * ユーザー補助サービス：今どのアプリが前面にあるかだけを見る（画面の中身は読まない）。
 * ・YouTube / TikTok を開いたら → 共有の確認画面を自動で出す（1タップで翻訳開始）
 * ・それらを離れて15秒たったら → 翻訳を自動で終了（設定でオン/オフ）
 */
class AutoStartService : AccessibilityService() {
    companion object {
        val TARGETS = setOf(
            "com.google.android.youtube",
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", // TikTok
        )
        // 切り替わりとして数えないもの（確認ダイアログ・通知パネル・キーボード・自分）
        private val IGNORE = setOf("com.android.systemui", "android", "com.android.permissioncontroller")
    }

    private val main = Handler(Looper.getMainLooper())
    private var current = ""
    private val stopLater = Runnable {
        if (CaptionService.active && current !in TARGETS) {
            startService(Intent(this, CaptionService::class.java).setAction(CaptionService.STOP))
        }
    }

    private val prefs get() = getSharedPreferences("cfg", MODE_PRIVATE)

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || pkg in IGNORE || pkg.contains("inputmethod") || pkg.contains("keyboard")) return
        if (pkg == current) return
        val before = current
        current = pkg

        if (pkg in TARGETS) {
            main.removeCallbacks(stopLater)
            // 別のアプリから YouTube/TikTok に入ったときだけ聞く（キャンセルしたら次に入り直すまで聞かない）
            if (before !in TARGETS && !CaptionService.active && prefs.getBoolean("autoStart", true)) {
                main.postDelayed({
                    if (current in TARGETS && !CaptionService.active) {
                        startActivity(Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                    }
                }, 800) // アプリの起動アニメが落ち着いてから
            }
        } else if (CaptionService.active && prefs.getBoolean("autoStop", true)) {
            main.removeCallbacks(stopLater)
            main.postDelayed(stopLater, 15_000)
        }
    }

    override fun onInterrupt() {}
}
