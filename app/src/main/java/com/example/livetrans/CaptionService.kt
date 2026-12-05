package com.example.livetrans

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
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
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 案A：ストリーミング認識（中国語・英語）→ 端末内翻訳で即表示 →（任意）Geminiの訳で後から上書き
 * ・しゃべっている途中の訳を「▸」行にリアルタイム表示
 * ・確定した行は最新N行だけ残し、古いものは捨てる（遅れをためない）
 */
class CaptionService : Service() {
    companion object {
        @Volatile var active = false
        const val STOP = "stop"
    }

    private class Line(val id: Int, val lang: String, var text: String)

    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private var projection: MediaProjection? = null
    @Volatile private var running = false
    @Volatile private var paused = false
    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private lateinit var caption: TextView
    private val mlkit = HashMap<String, Translator>()
    private val lines = ArrayDeque<Line>()
    private var live = ""          // しゃべり途中の訳
    private var liveSeq = 0        // 古い途中訳が後から届いても無視するための番号
    private var lineId = 0
    private val history = ArrayDeque<String>()
    @Volatile private var geminiBusy = false
    private var geminiModel: String? = null
    private var thinkMode = 0
    private var pausedUntil = 0L

    private val prefs get() = getSharedPreferences("cfg", MODE_PRIVATE)
    private val key get() = if (prefs.getBoolean("useGemini", true)) prefs.getString("gemini", "")!!.trim() else ""
    private val maxLines get() = prefs.getInt("lines", 2)

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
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
        show("準備中…")
        running = true
        active = true
        refreshTile()
        Thread { listenLoop() }.start()
        return START_NOT_STICKY
    }

    private fun refreshTile() =
        TileService.requestListeningState(this, ComponentName(this, TranslateTile::class.java))

    private fun startForegroundNotice() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("c", "ライブ翻訳", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 0, Intent(this, CaptionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "c")
            .setContentTitle("ライブ翻訳中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(Notification.Action.Builder(null, "終了", stopPi).build())
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        wm = getSystemService(WindowManager::class.java)
        fun btn(t: String, f: (TextView) -> Unit) = TextView(this).apply {
            text = t; textSize = 16f; setTextColor(Color.WHITE)
            setPadding(28, 2, 28, 2)
            setOnClickListener { f(this) }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(btn("⏸") { b ->
                paused = !paused
                b.text = if (paused) "▶" else "⏸"
                live = ""
                if (paused) show("一時停止中（▶で再開）") else render()
            })
            addView(btn("⚙") {
                startActivity(Intent(this@CaptionService, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            })
            addView(btn("✕") { stopSelf() })
        }
        caption = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = prefs.getInt("font", 15).toFloat()
            setPadding(24, 0, 24, 12)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xAA000000.toInt())
            addView(bar); addView(caption)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP; y = prefs.getInt("y", 300) }
        var startY = 0
        var touchY = 0f
        caption.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startY = lp.y; touchY = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = startY + (e.rawY - touchY).toInt()
                    wm.updateViewLayout(box, lp)
                }
                MotionEvent.ACTION_UP -> prefs.edit().putInt("y", lp.y).apply() // 位置を覚える
            }
            true
        }
        wm.addView(box, lp)
        root = box
    }

    @SuppressLint("MissingPermission")
    private fun listenLoop() {
        val dir = "asr"
        val asr = try {
            OnlineRecognizer(assets, OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$dir/encoder.int8.onnx",
                        decoder = "$dir/decoder.int8.onnx",
                        joiner = "$dir/joiner.int8.onnx",
                    ),
                    tokens = "$dir/tokens.txt",
                    modelType = "zipformer",
                    numThreads = 2,
                ),
                // 0.8秒黙ったら確定。しゃべり続けても6秒で強制的に区切る
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.0f, 0f),
                    rule2 = EndpointRule(true, 0.8f, 0f),
                    rule3 = EndpointRule(false, 0f, 6f),
                ),
                enableEndpoint = true,
            ))
        } catch (e: Throwable) {
            show("音声モデルの読み込みに失敗: ${e.message}"); return
        }
        val stream = asr.createStream()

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
        show(if (key.isEmpty()) "聞き取り中…（翻訳：端末内）" else "聞き取り中…（翻訳：端末内→Geminiで補正）")

        val buf = ShortArray(1600) // 0.1秒ずつ
        var lastPartial = ""
        var lastPartialAt = 0L
        while (running) {
            val n = ar.read(buf, 0, buf.size)
            if (n <= 0) continue
            if (paused) { asr.reset(stream); lastPartial = ""; continue }
            stream.acceptWaveform(FloatArray(n) { buf[it] / 32768f }, 16000)
            while (asr.isReady(stream)) asr.decode(stream)
            val text = clean(asr.getResult(stream).text)
            if (asr.isEndpoint(stream)) {
                asr.reset(stream)
                lastPartial = ""
                if (!isFiller(text)) commit(text) else main.post { live = ""; render() }
            } else if (text != lastPartial && System.currentTimeMillis() - lastPartialAt > 500) {
                // しゃべり途中も0.5秒ごとに訳して表示
                lastPartial = text
                lastPartialAt = System.currentTimeMillis()
                if (text.length >= 2) translateLive(text)
            }
        }
        ar.stop(); ar.release(); stream.release(); asr.release()
    }

    private fun clean(t: String): String {
        val s = t.trim()
        // 英語は大文字で返るので小文字に。中国語の間の空白は詰める
        return if (s.any { it.code > 0x2E80 }) s.replace(Regex("(?<=[\\u2E80-\\uFFFF]) (?=[\\u2E80-\\uFFFF])"), "")
        else s.lowercase()
    }

    private fun langOf(t: String) = if (t.any { it.code > 0x2E80 }) "zh" else "en"
    private fun label(lang: String) = if (lang == "zh") "中" else "英"

    private val fillers = setOf("yeah", "yes", "oh", "uh", "um", "hmm", "ok", "okay", "the", "嗯", "啊", "哦", "呃", "哈", "唉", "对")
    private fun isFiller(t: String): Boolean {
        val core = t.lowercase().replace(Regex("[\\p{P}\\s]"), "")
        return core.isEmpty() || (core.length < 2 && core.none { it.code > 0x2E80 }) ||
            core in fillers || core.all { it.toString() in fillers }
    }

    private fun translator(lang: String): Translator = mlkit.getOrPut(lang) {
        Translation.getClient(TranslatorOptions.Builder()
            .setSourceLanguage(if (lang == "zh") TranslateLanguage.CHINESE else TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.JAPANESE).build())
    }

    private fun translateLive(text: String) = main.post {
        val seq = ++liveSeq
        val t = translator(langOf(text))
        t.downloadModelIfNeeded().continueWithTask { t.translate(text) }
            .addOnSuccessListener { if (seq == liveSeq && !paused) { live = it; render() } }
    }

    // 発言が確定したら：端末内翻訳ですぐ出す → Geminiの訳が来たら同じ行を差し替え
    private fun commit(text: String) = main.post {
        liveSeq++ // 途中訳の遅れて届く分は捨てる
        live = ""
        val lang = langOf(text)
        val line = Line(++lineId, lang, "…")
        lines.addLast(line)
        while (lines.size > maxLines) lines.removeFirst()
        render()
        val t = translator(lang)
        t.downloadModelIfNeeded().continueWithTask { t.translate(text) }
            .addOnSuccessListener { if (line.text == "…") { line.text = it; render() } }
            .addOnFailureListener { if (line.text == "…") { line.text = text; render() } }
        askGemini(line, text)
    }

    private fun askGemini(line: Line, text: String) {
        val k = key
        if (k.isEmpty() || geminiBusy || System.currentTimeMillis() < pausedUntil) return // 混んでいたら待たずに諦める
        geminiBusy = true
        net.execute {
            try {
                val ja = gemini(k, text)
                main.post { if (ja.isNotEmpty() && lines.any { it.id == line.id }) { line.text = "$ja ✦"; render() } }
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                if (msg.startsWith("HTTP 429")) {
                    pausedUntil = System.currentTimeMillis() + 60_000
                    flash("Gemini回数上限：1分間は端末内翻訳のみ")
                } else if (msg.startsWith("HTTP")) flash("Gemini: ${msg.take(60)}")
            } finally {
                geminiBusy = false
            }
        }
    }

    private fun flash(s: String) = main.post {
        lines.addLast(Line(++lineId, "", "⚠$s"))
        while (lines.size > maxLines) lines.removeFirst()
        render()
    }

    private fun pickModel(k: String): String {
        geminiModel?.let { return it }
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200").openConnection() as HttpURLConnection
        c.setRequestProperty("x-goog-api-key", k)
        c.connectTimeout = 5000; c.readTimeout = 8000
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
        return pick
    }

    private fun errBody(c: HttpURLConnection) = runCatching {
        JSONObject(c.errorStream.bufferedReader().readText()).getJSONObject("error").getString("message")
    }.getOrDefault("")

    private fun gemini(k: String, text: String): String {
        val model = pickModel(k)
        val prompt = """外国語ライブ配信（中国の露店・ショップの実況など）の音声認識結果を日本語に訳してください。
認識ミスは文脈から補正。値段・数量・商品名は正確に。訳文だけを短く1文で。
直前: ${history.joinToString(" / ")}
今回: $text"""
        val gen = JSONObject().put("maxOutputTokens", 200)
        when (thinkMode) {
            0 -> gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            1 -> gen.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
        }
        val body = JSONObject().put("contents", JSONArray().put(
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )).put("generationConfig", gen).toString()
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 5000; c.readTimeout = 8000 // 8秒で来なければ諦める（もう古い）
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", k)
        c.doOutput = true
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode == 400 && thinkMode < 2) { thinkMode++; return gemini(k, text) }
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode} ${errBody(c)}")
        val res = JSONObject(c.inputStream.bufferedReader().readText())
        history.addLast(text); while (history.size > 2) history.removeFirst()
        val parts = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        return (0 until parts.length()).map { parts.getJSONObject(it) }
            .filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }.trim()
    }

    private fun render() {
        if (root == null || paused) return
        val out = lines.map { if (it.lang.isEmpty()) it.text else "[${label(it.lang)}] ${it.text}" }.toMutableList()
        if (live.isNotEmpty()) out.add("▸ $live")
        // 1行が長すぎると画面を埋めるので末尾60文字だけ
        caption.text = out.joinToString("\n") { if (it.length > 60) "…" + it.takeLast(60) else it }
    }

    private fun show(s: String) { main.post { if (root != null) caption.text = s } }

    override fun onDestroy() {
        running = false
        active = false
        projection?.stop()
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        mlkit.values.forEach { it.close() }
        net.shutdownNow()
        refreshTile()
        super.onDestroy()
    }
}
