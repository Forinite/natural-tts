package com.example.naturaltts

import kotlinx.coroutines.delay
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
    private const val ENDPOINT = "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1"
    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val VER = "155.0.4283.45"
    private const val MAJOR = "155"
    @Volatile private var skew = 0L
    private class RateLimited : Exception("429 Too Many Requests")
    private val cache = object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 60
    }
    @Volatile private var lastStart = 0L
    private class Forbidden(val serverEpoch: Long?) : Exception("403 Forbidden")
    private val client = OkHttpClient()

    private fun gec(): String {
        var t = System.currentTimeMillis() / 1000 + skew + 11644473600L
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

    fun splitText(text: String, maxBytes: Int = 3000): List<String> {
        val parts = Regex("[^。！？.!?\\n]+[。！？.!?\\n]*").findAll(text).map { it.value }
            .flatMap { p -> if (p.toByteArray().size > maxBytes) p.chunked(maxBytes / 3).asSequence() else sequenceOf(p) }
            .toList()
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var bytes = 0
        for (p in parts) {
            val n = p.toByteArray().size
            if (bytes + n > maxBytes && cur.isNotBlank()) { out.add(cur.toString()); cur.clear(); bytes = 0 }
            cur.append(p); bytes += n
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    private fun isZh(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN ||
        c in '\u3000'..'\u303F' || c in '\uFF00'..'\uFFEF'

    /** Splits text, in order, into the fewest runs that are each all-Chinese (true) or all-other/English (false).
     *  Spaces, digits and ASCII punctuation stay with the run they follow. */
    fun segment(text: String): List<Pair<Boolean, String>> {
        val runs = mutableListOf<Pair<Boolean, StringBuilder>>()
        val lead = StringBuilder()
        for (c in text) {
            val zh: Boolean? = when { isZh(c) -> true; c.isLetter() -> false; else -> null }
            if (zh == null) {
                if (runs.isEmpty()) lead.append(c) else runs.last().second.append(c)
            } else if (runs.isEmpty() || runs.last().first != zh) {
                runs.add(zh to StringBuilder(lead).append(c)); lead.clear()
            } else runs.last().second.append(c)
        }
        return runs.map { it.first to it.second.toString() }
    }

    /** Synthesizes each run with its own voice and joins all audio into one MP3 (same format, so bytes concatenate). */
    suspend fun synthesize(text: String, enVoice: String, zhVoice: String, ratePercent: Int): ByteArray {
        val all = ByteArrayOutputStream()
        for ((zh, part) in segment(text)) {
            for (chunk in splitText(part)) {
                if (chunk.isBlank()) continue
                all.write(synthChunk(chunk, if (zh) zhVoice else enVoice, ratePercent))
            }
        }
        return all.toByteArray()
    }

    private suspend fun synthChunk(text: String, voice: String, rate: Int): ByteArray {
        val key = "$voice|$rate|$text"
        synchronized(cache) { cache[key] }?.let { return it }
        var backoff = 2000L
        var forbidden = 0
        repeat(6) {
            val wait = lastStart + 500 - System.currentTimeMillis() // pace: >= 0.5 s between connections
            if (wait > 0) delay(wait)
            lastStart = System.currentTimeMillis()
            try {
                val audio = attempt(text, voice, rate)
                if (audio.isNotEmpty()) synchronized(cache) { cache[key] = audio }
                return audio
            } catch (e: Forbidden) {
                if (++forbidden >= 2) throw Exception("Microsoft rejected the request (403). The free voice service may have changed again.")
                e.serverEpoch?.let { skew = it - System.currentTimeMillis() / 1000 }
            } catch (e: RateLimited) {
                delay(backoff + (0..500).random())
                backoff *= 2
            }
        }
        throw Exception("Microsoft is limiting requests (429). Wait a minute and try again.")
    }

    private suspend fun attempt(text: String, voice: String, rate: Int): ByteArray =
        suspendCancellableCoroutine { cont ->
            val out = ByteArrayOutputStream()
            val url = "$ENDPOINT?Ocp-Apim-Subscription-Key=$TOKEN" +
                "&ConnectionId=${UUID.randomUUID().toString().replace("-", "")}" +
                "&Sec-MS-GEC=${gec()}&Sec-MS-GEC-Version=1-$VER"
            val req = Request.Builder().url(url)
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$MAJOR.0.0.0 Safari/537.36 Edg/$MAJOR.0.0.0")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cache-Control", "no-cache")
                .header("Cookie", "muid=${UUID.randomUUID().toString().replace("-", "").uppercase()};")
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
                    if (!cont.isActive) return
                    if (response?.code == 403) cont.resumeWithException(Forbidden(response.headers.getDate("Date")?.time?.div(1000)))
                    else if (response?.code == 429 || response?.code == 503) cont.resumeWithException(RateLimited())
                    else cont.resumeWithException(t)
                }
            })
            cont.invokeOnCancellation { ws.cancel() }
        }
}
