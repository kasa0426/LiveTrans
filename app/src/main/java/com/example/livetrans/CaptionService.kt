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
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 再生中アプリの音声 → VAD(区切り) → SenseVoice(言語自動判定+認識) → 翻訳(Gemini or ML Kit)
 */
class CaptionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private var projection: MediaProjection? = null
    @Volatile private var running = false
    private lateinit var wm: WindowManager
    private lateinit var overlay: TextView
    private val mlkit = HashMap<String, Translator>()
    private val lines = ArrayDeque<String>()
    private val history = ArrayDeque<String>() // Geminiに渡す直前の文脈
    private var hearing = false
    private var geminiKey = ""

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        startForegroundNotice()
        geminiKey = getSharedPreferences("cfg", MODE_PRIVATE).getString("gemini", "")!!.trim()
        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION") val data = intent.getParcelableExtra<Intent>("data")!!
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data).apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, main)
        }
        showOverlay()
        show("準備中…（初回は翻訳モデルのDLで数十秒）")
        running = true
        Thread { listenLoop() }.start()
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

    @SuppressLint("MissingPermission")
    private fun listenLoop() {
        val vad: Vad
        val asr: OfflineRecognizer
        try {
            vad = Vad(assets, VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    minSilenceDuration = 0.3f,
                    maxSpeechDuration = 8f, // 喋り続けても8秒で区切る
                ),
                numThreads = 1,
            ))
            asr = OfflineRecognizer(assets, OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(model = "sv/model.int8.onnx", language = "auto"),
                    tokens = "sv/tokens.txt",
                    numThreads = 4,
                )
            ))
        } catch (e: Throwable) {
            show("音声モデルの読み込みに失敗: ${e.message}"); return
        }

        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val ar = AudioRecord.Builder()
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build())
            .setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(32000)
            .build()
        ar.startRecording()
        show(if (geminiKey.isEmpty()) "聞き取り中…（翻訳：端末内）" else "聞き取り中…（翻訳：Gemini）")

        val buf = ShortArray(512)
        while (running) {
            val n = ar.read(buf, 0, buf.size)
            if (n <= 0) continue
            vad.acceptWaveform(FloatArray(n) { buf[it] / 32768f })
            val speaking = vad.isSpeechDetected()
            if (speaking != hearing) main.post { hearing = speaking; render() }
            while (!vad.empty()) {
                val seg = vad.front(); vad.pop()
                val s = asr.createStream()
                s.acceptWaveform(seg.samples, 16000)
                asr.decode(s)
                val r = asr.getResult(s)
                s.release()
                val lang = r.lang.replace(Regex("[<|>]"), "")
                val text = r.text.trim()
                if (text.length >= 2) translate(lang, text)
            }
        }
        ar.stop(); ar.release(); vad.release(); asr.release()
    }

    private fun label(lang: String) = when (lang) {
        "zh" -> "中"; "yue" -> "粤"; "en" -> "英"; "ko" -> "韓"; "ja" -> "日"; else -> lang
    }

    private fun translate(lang: String, text: String) {
        if (lang == "ja") { add("[日] $text"); return }
        if (geminiKey.isNotEmpty()) {
            net.execute {
                val ja = runCatching { gemini(text) }.getOrNull()
                if (ja != null) add("[${label(lang)}] $ja") else mlkitTranslate(lang, text, "※Gemini失敗")
            }
        } else mlkitTranslate(lang, text, "")
    }

    // Gemini（無料枠のAPIキー）：直前の文脈つきで、誤認識も補正させて訳す
    private fun gemini(text: String): String {
        val prompt = """以下は外国語ライブ配信（中国の露店・ショップの実況など）の音声認識結果です。
認識ミスがあれば文脈から補正し、自然な日本語に訳してください。値段・数量・商品名は正確に。訳文のみを1〜2文で出力。
直前の発言: ${history.joinToString(" / ")}
今回の発言: $text"""
        val body = JSONObject().put("contents", JSONArray().put(
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )).toString()
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 5000; c.readTimeout = 10000
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", geminiKey)
        c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
        val res = JSONObject(c.inputStream.bufferedReader().readText())
        history.addLast(text); while (history.size > 3) history.removeFirst()
        return res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts").getJSONObject(0).getString("text").trim()
    }

    private fun mlkitTranslate(lang: String, text: String, note: String) {
        val src = when (lang) {
            "zh", "yue" -> TranslateLanguage.CHINESE
            "en" -> TranslateLanguage.ENGLISH
            "ko" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.CHINESE
        }
        main.post {
            val t = mlkit.getOrPut(src) {
                Translation.getClient(TranslatorOptions.Builder()
                    .setSourceLanguage(src).setTargetLanguage(TranslateLanguage.JAPANESE).build())
            }
            t.downloadModelIfNeeded()
                .continueWithTask { t.translate(text) }
                .addOnSuccessListener { add("[${label(lang)}] $it $note".trim()) }
                .addOnFailureListener { add("[${label(lang)}] $text（翻訳失敗）") }
        }
    }

    private fun add(s: String) = main.post {
        lines.addLast(s)
        while (lines.size > 3) lines.removeFirst()
        render()
    }

    private fun render() {
        val all = lines.toMutableList()
        if (hearing) all.add("🎙…")
        overlay.text = all.joinToString("\n")
    }

    private fun show(s: String) { main.post { overlay.text = s } }

    override fun onDestroy() {
        running = false
        projection?.stop()
        runCatching { wm.removeView(overlay) }
        mlkit.values.forEach { it.close() }
        net.shutdown()
        super.onDestroy()
    }
}
