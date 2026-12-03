package com.example.livetrans

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** 字幕帯の ⚙ から開く設定。保存した内容は次の翻訳からすぐ反映される */
class SettingsActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val key = EditText(this).apply {
            hint = "Gemini APIキー（空なら端末内翻訳）"
            setText(prefs.getString("gemini", ""))
            setSingleLine()
        }
        val save = Button(this).apply {
            text = "保存して戻る"
            setOnClickListener {
                prefs.edit().putString("gemini", key.text.toString().trim()).apply()
                Toast.makeText(this@SettingsActivity, "保存しました", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(TextView(this@SettingsActivity).apply { text = "ライブ翻訳の設定"; textSize = 20f })
            addView(key); addView(save)
        })
    }
}
