package com.example.naturaltts

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Free neural TTS (Microsoft Edge "Read Aloud" voices) over WebSocket. Needs internet. */
object EdgeTts {
    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val VER = "130.0.2849.68"
    private val client = OkHttpClient()

    private fun gec(): String {
        var t = System.currentTimeMillis() / 1000 + 11644473600L
        t -= t % 300
        val s = (t * 10_000_000L).toString() + TOKEN
        return MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02X".format(it) }
    }

    private fun stamp(): String {
        val f = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date())
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    fun splitText(text: String, max: Int = 800): List<String> {
        val parts = Regex("[^。！？.!?\\n]+[。！？.!?\\n]*").findAll(text).map { it.value }.toList()
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (p in parts) {
            if (cur.length + p.length > max && cur.isNotBlank()) { out.add(cur.toString()); cur.clear() }
            cur.append(p)
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    suspend fun synthesize(text: String, voice: String, ratePercent: Int): ByteArray {
        val all = ByteArrayOutputStream()
        for (chunk in splitText(text)) {
            if (chunk.isBlank()) continue
            all.write(synthChunk(chunk, voice, ratePercent))
        }
        return all.toByteArray()
    }

    private suspend fun synthChunk(text: String, voice: String, rate: Int): ByteArray =
        suspendCancellableCoroutine { cont ->
            val out = ByteArrayOutputStream()
            val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
                "?TrustedClientToken=$TOKEN&Sec-MS-GEC=${gec()}&Sec-MS-GEC-Version=1-$VER" +
                "&ConnectionId=${UUID.randomUUID().toString().replace("-", "")}"
            val req = Request.Builder().url(url)
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0")
                .header("Pragma", "no-cache").build()
            val lang = voice.substring(0, 5)
            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("X-Timestamp:${stamp()}\r\nContent-Type:application/json; charset=utf-8\r\n" +
                        "Path:speech.config\r\n\r\n{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                        "{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                        "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n")
                    val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$lang'>" +
                        "<voice name='$voice'><prosody pitch='+0Hz' rate='${"%+d".format(rate)}%' volume='+0%'>" +
                        "${esc(text)}</prosody></voice></speak>"
                    webSocket.send("X-RequestId:${UUID.randomUUID().toString().replace("-", "")}\r\n" +
                        "Content-Type:application/ssml+xml\r\nX-Timestamp:${stamp()}Z\r\nPath:ssml\r\n\r\n$ssml")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end")) {
                        webSocket.close(1000, null)
                        if (cont.isActive) cont.resume(out.toByteArray())
                    }
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val b = bytes.toByteArray()
                    if (b.size < 2) return
                    val hl = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                    val start = 2 + hl
                    if (start > b.size) return
                    if (!String(b, 2, hl, Charsets.UTF_8).contains("Path:audio")) return
                    out.write(b, start, b.size - start)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            })
            cont.invokeOnCancellation { ws.cancel() }
        }
}
