package com.example.livetrans

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

class CaptionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    @Volatile private var running = false
    private lateinit var wm: WindowManager
    private lateinit var overlay: TextView
    private lateinit var translator: Translator
    private val lines = ArrayDeque<String>()
    private var partial = ""

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        startForegroundNotice()
        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION") val data = intent.getParcelableExtra<Intent>("data")!!
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data).apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, main)
        }
        showOverlay()
        show("翻訳モデル準備中…（初回のみ数十秒）")

        translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.CHINESE)
                .setTargetLanguage(TranslateLanguage.JAPANESE)
                .build()
        )
        running = true
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { Thread { listenLoop() }.start() }
            .addOnFailureListener { show("翻訳モデルの取得に失敗: ${it.message}") }
        return START_NOT_STICKY
    }

    private fun startForegroundNotice() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("c", "ライブ翻訳", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "c")
            .setContentTitle("ライブ翻訳中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    // 上下にドラッグできる字幕帯
    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        wm = getSystemService(WindowManager::class.java)
        overlay = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 16f
            setPadding(24, 16, 24, 16)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP; y = 300 }
        var startY = 0
        var touchY = 0f
        overlay.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startY = lp.y; touchY = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = startY + (e.rawY - touchY).toInt()
                    wm.updateViewLayout(overlay, lp)
                }
            }
            true
        }
        wm.addView(overlay, lp)
    }

    // 再生中アプリの音声 → Vosk（中国語）→ 翻訳
    @SuppressLint("MissingPermission")
    private fun listenLoop() {
        val model = try { Model(prepareModel()) } catch (e: Exception) {
            show("音声モデルが見つかりません（READMEの手順2）"); return
        }
        val rec = Recognizer(model, 16000f)
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val ar = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(32000)
            .build()
        ar.startRecording()
        show("聞き取り中…（YouTubeを再生してください）")

        val buf = ByteArray(4096)
        while (running) {
            val n = ar.read(buf, 0, buf.size)
            if (n <= 0) continue
            if (rec.acceptWaveForm(buf, n)) {
                finish(JSONObject(rec.result).optString("text"))
            } else {
                val p = clean(JSONObject(rec.partialResult).optString("partial"))
                // 息継ぎなしで喋り続ける配信者対策：長くなったら強制で区切る
                if (p.length > 40) finish(JSONObject(rec.finalResult).optString("text"))
                else if (p.isNotEmpty()) main.post { partial = p; render() }
            }
        }
        ar.stop(); ar.release(); rec.close(); model.close()
    }

    private fun clean(s: String) = s.replace(" ", "")

    private fun finish(raw: String) {
        val zh = clean(raw)
        main.post { partial = ""; render() }
        if (zh.isEmpty()) return
        translator.translate(zh).addOnSuccessListener { ja ->
            lines.addLast(ja)
            while (lines.size > 3) lines.removeFirst()
            render()
        }
    }

    private fun render() {
        val all = lines.toMutableList()
        if (partial.isNotEmpty()) all.add("…$partial")
        overlay.text = all.joinToString("\n")
    }

    private fun show(s: String) { main.post { overlay.text = s } }

    // assets/model-cn を内部ストレージへコピー（初回のみ）
    private fun prepareModel(): String {
        val dst = File(filesDir, "model-cn")
        val mark = File(dst, ".done")
        if (!mark.exists()) { copyAsset("model-cn", dst); mark.writeText("1") }
        return dst.absolutePath
    }

    private fun copyAsset(path: String, dst: File) {
        val list = assets.list(path) ?: emptyArray()
        if (list.isEmpty()) {
            dst.parentFile?.mkdirs()
            assets.open(path).use { i -> dst.outputStream().use { i.copyTo(it) } }
        } else {
            dst.mkdirs()
            list.forEach { copyAsset("$path/$it", File(dst, it)) }
        }
    }

    override fun onDestroy() {
        running = false
        projection?.stop()
        runCatching { wm.removeView(overlay) }
        if (::translator.isInitialized) translator.close()
        super.onDestroy()
    }
}
