package com.example.naturaltts

import android.app.Activity
import android.app.AlertDialog
import android.media.MediaPlayer
import android.os.Bundle
import android.text.InputType
import android.widget.*
import kotlinx.coroutines.*
import java.io.File

class MainActivity : Activity() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var job: Job? = null
    private var player: MediaPlayer? = null

    private val voices = listOf(
        "Auto (English / 中文)" to "",
        "Jenny · English (US)" to "en-US-JennyNeural",
        "Aria · English (US)" to "en-US-AriaNeural",
        "Guy · English (US, male)" to "en-US-GuyNeural",
        "Sonia · English (UK)" to "en-GB-SoniaNeural",
        "Xiaoxiao · 中文 (女)" to "zh-CN-XiaoxiaoNeural",
        "Xiaoyi · 中文 (女)" to "zh-CN-XiaoyiNeural",
        "Yunxi · 中文 (男)" to "zh-CN-YunxiNeural",
        "Yunjian · 中文 (男)" to "zh-CN-YunjianNeural",
    )

    private fun prefs() = getSharedPreferences("ai", MODE_PRIVATE)
    private fun aiConfig() = AiConfig(
        prefs().getString("url", AiConfig.DEFAULT_URL)!!,
        prefs().getString("model", AiConfig.DEFAULT_MODEL)!!,
        prefs().getString("key", "")!!.trim(),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val input = findViewById<EditText>(R.id.input)
        val spinner = findViewById<Spinner>(R.id.voice)
        val speed = findViewById<SeekBar>(R.id.speed)
        val speedLabel = findViewById<TextView>(R.id.speedLabel)
        val status = findViewById<TextView>(R.id.status)
        val multi = findViewById<CheckBox>(R.id.multi)

        multi.isChecked = prefs().getBoolean("multi", false)
        multi.setOnCheckedChangeListener { _, c -> prefs().edit().putBoolean("multi", c).apply() }
        findViewById<Button>(R.id.aiSettings).setOnClickListener { showAiSettings() }

        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, voices.map { it.first })
        fun rate() = (speed.progress - 50) * 2 // -100..+100 %
        speed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { speedLabel.text = "Speed: ${"%+d".format(rate())}%" }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<Button>(R.id.speak).setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            stopAll()
            val sel = voices[spinner.selectedItemPosition].second
            var en = "en-US-JennyNeural"
            var zh = "zh-CN-XiaoxiaoNeural"
            if (sel.startsWith("zh")) zh = sel else if (sel.isNotEmpty()) en = sel
            val r = rate()
            val useAi = multi.isChecked
            val cfg = aiConfig()
            if (useAi && cfg.apiKey.isEmpty()) { status.text = "Add your AI key under AI settings first"; return@setOnClickListener }
            job = scope.launch {
                try {
                    val bytes = if (useAi) {
                        status.text = "AI is reading the text…"
                        val (speakers, lines) = MultiVoice.analyze(text, cfg) { status.text = it }
                        val used = speakers.filter { s -> lines.any { it.speakerId == s.id } }
                        val voiceMap = VoicePool.assign(used, en, zh)
                        val cast = "Cast (${used.size}):\n" + VoicePool.castSummary(used, voiceMap)
                        status.text = cast
                        withContext(Dispatchers.IO) {
                            MultiVoice.synthesizeLines(lines, used, voiceMap, r) { m -> runOnUiThread { status.text = "$cast\n$m" } }
                        }
                    } else {
                        status.text = "Generating voice (${EdgeTts.segment(text).size} part(s))…"
                        withContext(Dispatchers.IO) { EdgeTts.synthesize(text, en, zh, r) }
                    }
                    if (bytes.isEmpty()) { status.text = "No audio returned"; return@launch }
                    val f = File(cacheDir, "out.mp3").apply { writeBytes(bytes) }
                    player = MediaPlayer().apply {
                        setDataSource(f.path)
                        setOnCompletionListener { status.text = "Done" }
                        prepare(); start()
                    }
                    status.text = "Speaking…"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.text = "Error: ${e.message}"
                }
            }
        }
        findViewById<Button>(R.id.stop).setOnClickListener { stopAll(); status.text = "Stopped" }
    }

    private fun showAiSettings() {
        val p = prefs()
        fun field(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
            this.hint = hint; setText(value); setSingleLine()
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val url = field("Endpoint (OpenAI-compatible)", p.getString("url", AiConfig.DEFAULT_URL)!!)
        val model = field("Model", p.getString("model", AiConfig.DEFAULT_MODEL)!!)
        val key = field("API key", p.getString("key", "")!!, secret = true)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0)
            addView(TextView(context).apply { text = "Free key: aistudio.google.com/apikey (Google Gemini). Any OpenAI-compatible service works." })
            addView(url); addView(model); addView(key)
        }
        AlertDialog.Builder(this).setTitle("AI settings").setView(box)
            .setPositiveButton("Save") { _, _ ->
                p.edit().putString("url", url.text.toString().trim()).putString("model", model.text.toString().trim())
                    .putString("key", key.text.toString().trim()).apply()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun stopAll() {
        job?.cancel()
        player?.release(); player = null
    }

    override fun onDestroy() { stopAll(); scope.cancel(); super.onDestroy() }
}
