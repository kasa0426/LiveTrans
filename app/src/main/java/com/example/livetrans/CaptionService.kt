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
import java.util.concurrent.TimeUnit

/**
 * 再生中アプリの音声 → VAD(区切り) → SenseVoice(言語自動判定+認識) → 翻訳(Gemini or ML Kit)
 */
class CaptionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadScheduledExecutor()
    private var projection: MediaProjection? = null
    @Volatile private var running = false
    private lateinit var wm: WindowManager
    private lateinit var overlay: TextView
    private val mlkit = HashMap<String, Translator>()
    private val lines = ArrayDeque<String>()
    private val history = ArrayDeque<String>() // Geminiに渡す直前の文脈
    private var hearing = false
    private var geminiKey = ""
    private var geminiModel: String? = null
    private var useThinkOff = true // 「考える」処理を切って速くする（非対応モデルなら自動で外す）
    private val pending = ArrayList<Pair<String, String>>() // (言語, 原文) Geminiへまとめて送る
    private var lastCall = 0L
    private var pausedUntil = 0L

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
        if (geminiKey.isNotEmpty()) net.scheduleWithFixedDelay({ geminiTick() }, 1, 1, TimeUnit.SECONDS)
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
        if (geminiKey.isNotEmpty() && System.currentTimeMillis() > pausedUntil) {
            synchronized(pending) { pending.add(lang to text) }
        } else mlkitTranslate(lang, text, if (geminiKey.isEmpty()) "" else "※端末内")
    }

    // 無料枠の回数制限(1分あたり)に当たらないよう、約7秒ごとにまとめて1回だけ送る
    private fun geminiTick() {
        val now = System.currentTimeMillis()
        if (now - lastCall < 7000) return
        val batch = synchronized(pending) {
            if (pending.isEmpty()) return
            pending.toList().also { pending.clear() }
        }
        lastCall = now
        val text = batch.joinToString(" ") { it.second }
        val lang = batch.last().first
        try {
            add("[${label(lang)}] ${gemini(text)}")
        } catch (e: Exception) {
            val msg = if (e is java.net.SocketTimeoutException) "応答待ちタイムアウト(30秒)" else (e.message ?: e.javaClass.simpleName)
            if (msg.startsWith("HTTP 429")) pausedUntil = now + 60_000 // 上限→1分は端末内翻訳
            add("⚠Gemini: ${msg.take(80)}")
            batch.forEach { mlkitTranslate(it.first, it.second, "※端末内") }
        }
    }

    // キーで使えるモデル一覧から、軽いflash系を自動で選ぶ（モデル名の変更に強くする）
    private fun pickModel(): String {
        geminiModel?.let { return it }
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200").openConnection() as HttpURLConnection
        c.setRequestProperty("x-goog-api-key", geminiKey)
        c.connectTimeout = 5000; c.readTimeout = 10000
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode} ${errBody(c)}")
        val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("models")
        val names = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { m ->
                val ms = m.optJSONArray("supportedGenerationMethods")
                ms != null && (0 until ms.length()).any { ms.getString(it) == "generateContent" }
            }
            .map { it.getString("name").removePrefix("models/") }
            .filter { it.contains("flash") && listOf("image", "tts", "audio", "live", "thinking", "exp").none { x -> it.contains(x) } }
            .sortedDescending()
        val pick = names.firstOrNull { it.contains("lite") && !it.contains("preview") }
            ?: names.firstOrNull { !it.contains("preview") } ?: names.firstOrNull()
            ?: throw RuntimeException("使えるflashモデルなし")
        geminiModel = pick
        add("✓Gemini: $pick")
        return pick
    }

    private fun errBody(c: HttpURLConnection) = runCatching {
        JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").getString("message")
    }.getOrDefault("")

    private fun gemini(text: String): String {
        val model = pickModel()
        val prompt = """以下は外国語ライブ配信（中国の露店・ショップの実況など）の音声認識結果です。
認識ミスがあれば文脈から補正し、自然な日本語に訳してください。値段・数量・商品名は正確に。訳文のみを簡潔に出力。
直前の発言: ${history.joinToString(" / ")}
今回の発言: $text"""
        val gen = JSONObject().put("maxOutputTokens", 300)
        if (useThinkOff) gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        val body = JSONObject().put("contents", JSONArray().put(
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )).put("generationConfig", gen).toString()
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 8000; c.readTimeout = 30000
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", geminiKey)
        c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode == 400 && useThinkOff) {
            val e = errBody(c)
            if (e.contains("thinking", true)) { useThinkOff = false; return gemini(text) }
            throw RuntimeException("HTTP 400 $e")
        }
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode} ${errBody(c)}")
        val res = JSONObject(c.inputStream.bufferedReader().readText())
        history.addLast(text); while (history.size > 3) history.removeFirst()
        val parts = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        return (0 until parts.length()).map { parts.getJSONObject(it) }
            .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }.trim()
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
