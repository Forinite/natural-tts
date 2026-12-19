package com.example.naturaltts.desktop

import com.example.naturaltts.AiConfig
import com.example.naturaltts.EdgeTts
import com.example.naturaltts.MultiVoice
import com.example.naturaltts.VoicePool
import javazoom.jl.player.advanced.AdvancedPlayer
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.io.ByteArrayInputStream
import java.io.File
import java.util.prefs.Preferences
import javax.swing.*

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

private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
private var job: Job? = null
private var player: AdvancedPlayer? = null
private var lastAudio: ByteArray? = null
private val prefs = Preferences.userRoot().node("naturaltts")

fun main() = SwingUtilities.invokeLater { buildUi() }

private fun buildUi() {
    val frame = JFrame("Natural TTS · English / 中文")
    val input = JTextArea().apply { lineWrap = true; wrapStyleWord = true; font = Font("Dialog", Font.PLAIN, 16) }
    val voiceBox = JComboBox(voices.map { it.first }.toTypedArray())
    val speedLabel = JLabel("Speed: +0%")
    val speed = JSlider(-100, 100, 0)
    val status = JLabel("Ready")
    val speak = JButton("Speak")
    val stop = JButton("Stop")
    val save = JButton("Save MP3…")
    val multi = JCheckBox("Multi-voice (AI finds the speakers)", prefs.getBoolean("multi", false))
    val aiSettings = JButton("AI settings…")
    multi.addActionListener { prefs.putBoolean("multi", multi.isSelected) }
    aiSettings.addActionListener {
        val url = JTextField(prefs.get("url", AiConfig.DEFAULT_URL), 36)
        val model = JTextField(prefs.get("model", AiConfig.DEFAULT_MODEL))
        val key = JPasswordField(prefs.get("key", ""))
        val panel = JPanel(GridLayout(0, 1, 0, 4)).apply {
            add(JLabel("Free key: aistudio.google.com/apikey (Google Gemini). Any OpenAI-compatible service works."))
            add(JLabel("Endpoint")); add(url); add(JLabel("Model")); add(model); add(JLabel("API key")); add(key)
        }
        if (JOptionPane.showConfirmDialog(frame, panel, "AI settings", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            prefs.put("url", url.text.trim()); prefs.put("model", model.text.trim()); prefs.put("key", String(key.password).trim())
        }
    }

    speed.addChangeListener { speedLabel.text = "Speed: ${"%+d".format(speed.value)}%" }

    fun ui(block: () -> Unit) = SwingUtilities.invokeLater(block)
    fun stopAll() {
        job?.cancel()
        runCatching { player?.close() }
        player = null
    }

    speak.addActionListener {
        val text = input.text.trim()
        if (text.isEmpty()) return@addActionListener
        stopAll()
        val sel = voices[voiceBox.selectedIndex].second
        var en = "en-US-JennyNeural"
        var zh = "zh-CN-XiaoxiaoNeural"
        if (sel.startsWith("zh")) zh = sel else if (sel.isNotEmpty()) en = sel
        val rate = speed.value
        val useAi = multi.isSelected
        val cfg = AiConfig(prefs.get("url", AiConfig.DEFAULT_URL), prefs.get("model", AiConfig.DEFAULT_MODEL), prefs.get("key", "").trim())
        if (useAi && cfg.apiKey.isEmpty()) { status.text = "Add your AI key under AI settings first"; return@addActionListener }
        job = scope.launch {
            try {
                val bytes = if (useAi) {
                    ui { status.text = "AI is reading the text…" }
                    val (speakers, lines) = MultiVoice.analyze(text, cfg) { m -> ui { status.text = m } }
                    val used = speakers.filter { s -> lines.any { it.speakerId == s.id } }
                    val voiceMap = VoicePool.assign(used, en, zh)
                    val cast = "Cast (${used.size}): " + VoicePool.castSummary(used, voiceMap).replace("\n", "; ")
                    MultiVoice.synthesizeLines(lines, used, voiceMap, rate) { m -> ui { status.text = "<html>$cast<br>$m</html>" } }
                } else {
                    ui { status.text = "Generating voice (${EdgeTts.segment(text).size} part(s))…" }
                    EdgeTts.synthesize(text, en, zh, rate)
                }
                if (bytes.isEmpty()) { ui { status.text = "No audio returned" }; return@launch }
                lastAudio = bytes
                val p = AdvancedPlayer(ByteArrayInputStream(bytes))
                player = p
                ui { status.text = "Speaking…" }
                p.play() // blocks until finished or closed
                ui { status.text = "Done" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui { status.text = "Error: ${e.message}" }
            }
        }
    }
    stop.addActionListener { stopAll(); status.text = "Stopped" }
    save.addActionListener {
        val data = lastAudio
        if (data == null) { status.text = "Nothing to save yet — press Speak first"; return@addActionListener }
        val fc = JFileChooser().apply { selectedFile = File("speech.mp3") }
        if (fc.showSaveDialog(frame) == JFileChooser.APPROVE_OPTION) {
            fc.selectedFile.writeBytes(data)
            status.text = "Saved ${fc.selectedFile.name}"
        }
    }

    val controls = JPanel(GridLayout(0, 1, 0, 6)).apply {
        border = BorderFactory.createEmptyBorder(8, 0, 0, 0)
        add(voiceBox)
        add(JPanel(BorderLayout()).apply { add(multi, BorderLayout.CENTER); add(aiSettings, BorderLayout.EAST) })
        add(speedLabel)
        add(speed)
        add(JPanel(GridLayout(1, 3, 8, 0)).apply { add(speak); add(stop); add(save) })
        add(status)
    }
    frame.contentPane.apply {
        layout = BorderLayout()
        (this as JComponent).border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
        add(JScrollPane(input), BorderLayout.CENTER)
        add(controls, BorderLayout.SOUTH)
    }
    frame.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
    frame.size = Dimension(640, 560)
    frame.setLocationRelativeTo(null)
    frame.isVisible = true
}
