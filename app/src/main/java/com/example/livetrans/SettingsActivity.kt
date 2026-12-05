package com.example.livetrans

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject

/** 設定画面は assets/settings.html（HTML）で表示。保存は JS → Android の橋渡しで行う */
class SettingsActivity : Activity() {
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(Bridge(), "app")
        web.loadUrl("file:///android_asset/settings.html")
        setContentView(web)
    }

    inner class Bridge {
        private val p get() = getSharedPreferences("cfg", MODE_PRIVATE)

        @JavascriptInterface
        fun load(): String = JSONObject()
            .put("gemini", p.getString("gemini", ""))
            .put("useGemini", p.getBoolean("useGemini", true))
            .put("lines", p.getInt("lines", 2))
            .put("font", p.getInt("font", 15))
            .toString()

        @JavascriptInterface
        fun save(json: String) {
            val j = JSONObject(json)
            p.edit()
                .putString("gemini", j.optString("gemini").trim())
                .putBoolean("useGemini", j.optBoolean("useGemini", true))
                .putInt("lines", j.optInt("lines", 2))
                .putInt("font", j.optInt("font", 15))
                .apply()
            runOnUiThread {
                Toast.makeText(this@SettingsActivity, "保存しました（文字サイズは次回開始から反映）", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        @JavascriptInterface
        fun close() = runOnUiThread { finish() }
    }
}
