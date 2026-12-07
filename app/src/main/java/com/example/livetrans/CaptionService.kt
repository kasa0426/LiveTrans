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
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 高精度版：SenseVoice（多言語・自動判定）で一文ずつ認識 → 端末内翻訳で即表示 →（任意）Geminiの訳で上書き
 * ・音声モデル(約230MB)は初回だけダウンロード（アプリ本体を軽くするため）
 * ・遅れをためない：最新N行だけ表示、Geminiが混んでいたら古い発言は送らない
 */
class CaptionService : Service() {
    companion object {
        @Volatile var active = false
        const val STOP = "stop"
        private const val BASE = "https://github.com/kasa0426/LiveTrans/releases/download/models/"
        private val MODEL_FILES = listOf("model.int8.onnx", "tokens.txt")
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
    private var hearing = false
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
        try {
            start(intent)
        } catch (e: Throwable) {
            Crash.save(this, "開始処理", e)
            main.post { android.widget.Toast.makeText(this, "開始に失敗: ${e.message}", android.widget.Toast.LENGTH_LONG).show() }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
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
        Thread {
            // 裏の処理で例外が出てもアプリごと落とさず、字幕帯に原因を表示する
            try { listenLoop() } catch (e: Throwable) {
                Crash.save(this, "聞き取り処理", e)
                show("エラー: ${e.javaClass.simpleName}: ${e.message}\n（この画面のスクショを送ってください）")
            }
        }.start()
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
                hearing = false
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
                MotionEvent.ACTION_UP -> prefs.edit().putInt("y", lp.y).apply()
            }
            true
        }
        wm.addView(box, lp)
        root = box
    }

    // 初回だけ音声モデルをダウンロード（進み具合を字幕帯に表示）
    private fun ensureModel(): File? {
        val dir = File(filesDir, "sv").apply { mkdirs() }
        for (name in MODEL_FILES) {
            val f = File(dir, name)
            if (f.exists() && f.length() > 0) continue
            show("初回のみ：音声モデルをダウンロード中…（約230MB、Wi-Fi推奨）")
            val tmp = File(dir, "$name.part")
            try {
                val c = URL(BASE + name).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                c.instanceFollowRedirects = true
                if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
                val total = c.contentLengthLong
                var done = 0L
                var lastPct = -1
                c.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (running) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != lastPct && pct % 2 == 0) {
                                lastPct = pct
                                show("初回のみ：音声モデルをダウンロード中… $pct%（${done shr 20}MB）")
                            }
                        }
                    }
                }
                if (!running) { tmp.delete(); return null }
                if (total > 0 && done != total) throw RuntimeException("途中で切れました")
                tmp.renameTo(f)
            } catch (e: Exception) {
                tmp.delete()
                show("ダウンロード失敗：${e.message}\n✕で閉じて、通信を確認してからもう一度開始してください")
                return null
            }
        }
        return dir
    }

    @SuppressLint("MissingPermission")
    private fun listenLoop() {
        val dir = ensureModel() ?: return
        show("音声モデルを読み込み中…")
        val vad: Vad
        val asr: OfflineRecognizer
        try {
            vad = Vad(assets, VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    minSilenceDuration = 0.25f,
                    maxSpeechDuration = 4f, // しゃべり続けても4秒で区切る
                ),
                numThreads = 1,
            ))
            asr = OfflineRecognizer(null, OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(model = "$dir/model.int8.onnx", language = "auto"),
                    tokens = "$dir/tokens.txt",
                    numThreads = 4,
                )
            ))
        } catch (e: Throwable) {
            // ファイルが壊れている可能性 → 次回取り直す
            File(dir, "model.int8.onnx").delete()
            show("音声モデルの読み込みに失敗: ${e.message}\nもう一度開始すると取り直します"); return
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
        show(if (key.isEmpty()) "聞き取り中…（翻訳：端末内）" else "聞き取り中…（翻訳：端末内→Geminiで補正）")

        val buf = ShortArray(512)
        while (running) {
            val n = ar.read(buf, 0, buf.size)
            if (n <= 0) continue
            if (paused) { vad.reset(); continue }
            vad.acceptWaveform(FloatArray(n) { buf[it] / 32768f })
            val speaking = vad.isSpeechDetected()
            if (speaking != hearing) main.post { if (!paused) { hearing = speaking; render() } }
            while (!vad.empty()) {
                val seg = vad.front(); vad.pop()
                if (!vad.empty()) continue // 処理が追いつかないときは古い区切りを捨てて最新を優先
                val s = asr.createStream()
                s.acceptWaveform(seg.samples, 16000)
                asr.decode(s)
                val r = asr.getResult(s)
                s.release()
                val lang = (r.lang ?: "").replace(Regex("[<|>]"), "")
                val text = (r.text ?: "").trim()
                if (!isFiller(text)) commit(lang, text)
            }
        }
        ar.stop(); ar.release(); vad.release(); asr.release()
    }

    private val fillers = setOf("yeah", "yes", "oh", "uh", "um", "hmm", "ok", "okay", "the", "嗯", "啊", "哦", "呃", "哈", "唉", "对")
    private fun isFiller(t: String): Boolean {
        val core = t.lowercase().replace(Regex("[\\p{P}\\s]"), "")
        return core.isEmpty() || (core.length < 2 && core.none { it.code > 0x2E80 }) ||
            core in fillers || core.all { it.toString() in fillers }
    }

    private fun label(lang: String) = when (lang) {
        "zh" -> "中"; "yue" -> "粤"; "en" -> "英"; "ko" -> "韓"; "ja" -> "日"; else -> lang
    }

    private fun translator(lang: String): Translator {
        val src = when (lang) {
            "en" -> TranslateLanguage.ENGLISH
            "ko" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.CHINESE
        }
        return mlkit.getOrPut(src) {
            Translation.getClient(TranslatorOptions.Builder()
                .setSourceLanguage(src).setTargetLanguage(TranslateLanguage.JAPANESE).build())
        }
    }

    // 一文確定 → 端末内翻訳ですぐ出す → Geminiの訳が来たら同じ行を差し替え
    private fun commit(lang: String, text: String) = main.post {
        val line = Line(++lineId, lang, if (lang == "ja") text else "…")
        lines.addLast(line)
        while (lines.size > maxLines) lines.removeFirst()
        render()
        if (lang == "ja") return@post
        val t = translator(lang)
        t.downloadModelIfNeeded().continueWithTask { t.translate(text) }
            .addOnSuccessListener { if (line.text == "…") { line.text = it; render() } }
            .addOnFailureListener { if (line.text == "…") { line.text = text; render() } }
        askGemini(line, text)
    }

    private fun askGemini(line: Line, text: String) {
        val k = key
        if (k.isEmpty() || geminiBusy || System.currentTimeMillis() < pausedUntil) return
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
        c.connectTimeout = 5000; c.readTimeout = 8000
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
        if (hearing) out.add("🎙…")
        caption.text = out.joinToString("\n") { if (it.length > 70) "…" + it.takeLast(70) else it }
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
