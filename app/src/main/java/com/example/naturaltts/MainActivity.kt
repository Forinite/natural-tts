package com.example.naturaltts

import android.app.Activity
import android.media.MediaPlayer
import android.os.Bundle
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val input = findViewById<EditText>(R.id.input)
        val spinner = findViewById<Spinner>(R.id.voice)
        val speed = findViewById<SeekBar>(R.id.speed)
        val speedLabel = findViewById<TextView>(R.id.speedLabel)
        val status = findViewById<TextView>(R.id.status)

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
            var voice = voices[spinner.selectedItemPosition].second
            if (voice.isEmpty()) {
                val cjk = text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
                voice = if (cjk) "zh-CN-XiaoxiaoNeural" else "en-US-JennyNeural"
            }
            val r = rate()
            job = scope.launch {
                try {
                    status.text = "Generating voice…"
                    val bytes = withContext(Dispatchers.IO) { EdgeTts.synthesize(text, voice, r) }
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
                    status.text = "Error: ${e.message} (check internet)"
                }
            }
        }
        findViewById<Button>(R.id.stop).setOnClickListener { stopAll(); status.text = "Stopped" }
    }

    private fun stopAll() {
        job?.cancel()
        player?.release(); player = null
    }

    override fun onDestroy() { stopAll(); scope.cancel(); super.onDestroy() }
}
