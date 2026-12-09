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
        this.web = web
    }

    private var web: WebView? = null

    // ユーザー補助の設定から戻ってきたら表示を更新
    override fun onResume() {
        super.onResume()
        web?.evaluateJavascript("window.refreshA11y && refreshA11y()", null)
    }

    inner class Bridge {
        private val p get() = getSharedPreferences("cfg", MODE_PRIVATE)

        @JavascriptInterface
        fun load(): String = JSONObject()
            .put("gemini", p.getString("gemini", ""))
            .put("useGemini", p.getBoolean("useGemini", true))
            .put("lines", p.getInt("lines", 2))
            .put("font", p.getInt("font", 15))
            .put("autoStart", p.getBoolean("autoStart", true))
            .put("autoStop", p.getBoolean("autoStop", true))
            .put("a11y", a11yOn())
            .toString()

        // ユーザー補助（自動開始）がオンになっているか
        @JavascriptInterface
        fun a11yOn(): Boolean {
            val list = android.provider.Settings.Secure.getString(
                contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.contains("$packageName/") && list.contains("AutoStartService")
        }

        @JavascriptInterface
        fun openA11y() = runOnUiThread {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        @JavascriptInterface
        fun save(json: String) {
            val j = JSONObject(json)
            p.edit()
                .putString("gemini", j.optString("gemini").trim())
                .putBoolean("useGemini", j.optBoolean("useGemini", true))
                .putInt("lines", j.optInt("lines", 2))
                .putInt("font", j.optInt("font", 15))
                .putBoolean("autoStart", j.optBoolean("autoStart", true))
                .putBoolean("autoStop", j.optBoolean("autoStop", true))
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
