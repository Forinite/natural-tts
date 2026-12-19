package com.example.naturaltts.desktop

import com.example.naturaltts.EdgeTts
import javazoom.jl.player.advanced.AdvancedPlayer
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.io.ByteArrayInputStream
import java.io.File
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
        job = scope.launch {
            try {
                ui { status.text = "Generating voice (${EdgeTts.segment(text).size} part(s))…" }
                val bytes = EdgeTts.synthesize(text, en, zh, rate)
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
                ui { status.text = "Error: ${e.message} (check internet)" }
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
