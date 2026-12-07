package com.example.livetrans

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** 落ちた・止まった原因を記録して、次に開いたときに見せる（PCなしで原因を調べるため） */
object Crash {
    private fun prefs(c: Context) = c.getSharedPreferences("crash", Context.MODE_PRIVATE)

    fun save(c: Context, where: String, e: Throwable) {
        val trace = e.stackTraceToString().lines().take(12).joinToString("\n")
        prefs(c).edit().putString("java", "[$where] $trace").commit()
    }

    /** 前回以降の異常終了があれば説明文を返す（なければnull）。一度返したら消す */
    fun report(c: Context): String? {
        val p = prefs(c)
        val sb = StringBuilder()
        p.getString("java", null)?.let { sb.append(it).append("\n\n") }
        if (Build.VERSION.SDK_INT >= 30) {
            val last = p.getLong("seen", 0)
            val am = c.getSystemService(ActivityManager::class.java)
            val infos = am.getHistoricalProcessExitReasons(c.packageName, 0, 5)
                .filter { it.timestamp > last }
            infos.filter {
                it.reason in setOf(
                    ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY,
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                )
            }.take(2).forEach {
                val kind = when (it.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "アプリの例外"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "ネイティブ(音声認識/翻訳エンジン)の異常終了"
                    ApplicationExitInfo.REASON_ANR -> "応答なし"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "メモリ不足で終了"
                    else -> "異常終了(${it.reason})"
                }
                sb.append("$kind / ${it.description ?: ""} / PSS ${it.pss / 1024}MB\n")
            }
            infos.maxOfOrNull { it.timestamp }?.let { p.edit().putLong("seen", it).apply() }
        }
        p.edit().remove("java").apply()
        return sb.toString().trim().ifEmpty { null }
    }
}
