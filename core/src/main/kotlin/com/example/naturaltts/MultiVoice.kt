package com.example.naturaltts

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Any OpenAI-compatible chat endpoint. Defaults to Google Gemini's free tier. */
data class AiConfig(val baseUrl: String, val model: String, val apiKey: String) {
    companion object {
        const val DEFAULT_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
    }
}

data class Speaker(val id: String, val name: String, val gender: String)
data class Line(val speakerId: String, val text: String)

object VoicePool {
    private val enF = listOf("en-US-JennyNeural", "en-US-AriaNeural", "en-GB-SoniaNeural", "en-US-MichelleNeural")
    private val enM = listOf("en-US-GuyNeural", "en-US-ChristopherNeural", "en-GB-RyanNeural", "en-US-EricNeural")
    private val zhF = listOf("zh-CN-XiaoxiaoNeural", "zh-CN-XiaoyiNeural")
    private val zhM = listOf("zh-CN-YunxiNeural", "zh-CN-YunjianNeural", "zh-CN-YunyangNeural")

    /** speaker id -> (English voice, Chinese voice). Each speaker keeps one voice per language, matching gender. */
    fun assign(speakers: List<Speaker>, narratorEn: String, narratorZh: String): Map<String, Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>()
        val ef = enF.filter { it != narratorEn }.ifEmpty { enF }
        val em = enM.filter { it != narratorEn }.ifEmpty { enM }
        val zf = zhF.filter { it != narratorZh }.ifEmpty { zhF }
        val zm = zhM.filter { it != narratorZh }.ifEmpty { zhM }
        var f = 0; var m = 0; var flip = false
        for (s in speakers) {
            if (s.id == "narrator") { out[s.id] = narratorEn to narratorZh; continue }
            val male = when (s.gender) { "male" -> true; "female" -> false; else -> { flip = !flip; flip } }
            val i = if (male) m++ else f++
            out[s.id] = if (male) em[i % em.size] to zm[i % zm.size] else ef[i % ef.size] to zf[i % zf.size]
        }
        return out
    }

    private fun short(v: String) = v.substringAfterLast('-').removeSuffix("Neural")
    fun castSummary(speakers: List<Speaker>, voices: Map<String, Pair<String, String>>) =
        speakers.joinToString("\n") { s -> voices[s.id]!!.let { "${s.name} — ${short(it.first)} / ${short(it.second)}" } }
}

object MultiVoice {
    private val http = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).callTimeout(150, TimeUnit.SECONDS).build()

    private const val SYSTEM = """You are the casting director for a text-to-speech audiobook tool. The user's text is split into numbered units (English, Chinese, or both mixed). It may be prose with quotation marks, a screenplay or chat log with "NAME: line" labels, Chinese text with “ ” or 「 」 quotes, or a mix.

Decide which speaker voices each unit.
- Use the id "narrator" for narration, descriptions, dialogue tags such as "he said", headings, and anything not spoken by a character.
- Each character who speaks gets a short, stable, lowercase id (for example "john", "xiaoming"). The same person must always get the same id, even when they speak again much later. Decide this from context: names, "said X" tags, pronouns, who is being addressed, alternating dialogue, and speakers already identified.
- If a unit starts with a speaker label (like "JOHN: Hello" or "小明：你好") or contains bracketed stage directions, put the text that should actually be spoken in "edits".
- Never invent speakers. If a quoted line's speaker is unclear, choose the most likely one from context.
- Gender is "male", "female" or "unknown" (infer from names and pronouns).

Reply with ONLY a JSON object, no commentary:
{"speakers":[{"id":"narrator","name":"Narrator","gender":"unknown"},{"id":"john","name":"John","gender":"male"}],"units":[[1,3,"narrator"],[4,4,"john"],[5,9,"narrator"]],"edits":[[4,"Hello there"]]}
"units" are inclusive ranges [firstNumber, lastNumber, speakerId] that together cover every unit you were asked to assign, in order. "speakers" lists every speaker you used, including ones already known. "edits" is optional."""

    /** Splits text into paragraphs, then separates quoted speech from the text around it. */
    fun splitUnits(text: String): List<String> {
        val quoted = Regex("[“「『][^”」』]*[”」』]|\"[^\"]*\"")
        val out = mutableListOf<String>()
        for (para in text.split(Regex("\\r?\\n+"))) {
            var last = 0
            for (m in quoted.findAll(para)) {
                if (m.range.first > last) out.add(para.substring(last, m.range.first))
                out.add(m.value); last = m.range.last + 1
            }
            if (last < para.length) out.add(para.substring(last))
        }
        return out.map { it.trim() }.filter { u -> u.any { it.isLetterOrDigit() } }
    }

    /** Asks the AI who speaks each unit. Returns the speakers and the text as ordered (speaker, text) lines. */
    suspend fun analyze(text: String, cfg: AiConfig, onProgress: (String) -> Unit = {}): Pair<List<Speaker>, List<Line>> {
        val units = splitUnits(text)
        val speakers = LinkedHashMap<String, Speaker>()
        speakers["narrator"] = Speaker("narrator", "Narrator", "unknown")
        val assigned = arrayOfNulls<String>(units.size)
        val spoken = units.toMutableList()

        val batches = mutableListOf<IntRange>()
        var start = 0; var chars = 0
        for (i in units.indices) {
            if (i > start && (i - start >= 120 || chars + units[i].length > 6000)) { batches.add(start until i); start = i; chars = 0 }
            chars += units[i].length
        }
        if (units.isNotEmpty()) batches.add(start until units.size)

        for ((bi, r) in batches.withIndex()) {
            if (bi > 0) delay(4000) // stay under free-tier requests/minute
            onProgress("AI is reading the text (part ${bi + 1} of ${batches.size})…")
            val prompt = StringBuilder()
            prompt.append("Speakers identified so far (reuse these ids):\n")
            speakers.values.forEach { prompt.append("- ${it.id}: ${it.name} (${it.gender})\n") }
            if (r.first > 0) {
                prompt.append("\nEarlier context, already assigned (do not output):\n")
                for (i in maxOf(0, r.first - 6) until r.first) prompt.append("[${i + 1}] (${assigned[i]}) ${units[i]}\n")
            }
            prompt.append("\nUnits to assign:\n")
            for (i in r) prompt.append("[${i + 1}] ${units[i]}\n")
            parse(chat(cfg, SYSTEM, prompt.toString()), r, speakers, assigned, spoken)
        }
        val lines = units.indices.map { Line(assigned[it] ?: "narrator", spoken[it]) }
        return speakers.values.toList() to lines
    }

    private fun gender(g: String) = when { g.lowercase().startsWith("f") -> "female"; g.lowercase().startsWith("m") -> "male"; else -> "unknown" }

    private fun parse(reply: String, r: IntRange, speakers: MutableMap<String, Speaker>, assigned: Array<String?>, spoken: MutableList<String>) {
        val json = reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1)
        val obj = JsonParser.parseString(json).asJsonObject
        obj.getAsJsonArray("speakers")?.forEach { e ->
            runCatching {
                val o = e.asJsonObject
                val id = o.get("id").asString.trim().lowercase()
                speakers.putIfAbsent(id, Speaker(id, o.get("name")?.asString ?: id, gender(o.get("gender")?.asString ?: "")))
            }
        }
        obj.getAsJsonArray("units")?.forEach { e ->
            runCatching {
                val a = e.asJsonArray
                val (from, to, id) = if (a.size() >= 3) Triple(a[0].asInt, a[1].asInt, a[2].asString) else Triple(a[0].asInt, a[0].asInt, a[1].asString)
                val sid = id.trim().lowercase()
                speakers.putIfAbsent(sid, Speaker(sid, id.trim(), "unknown"))
                for (n in from..to) if (n - 1 in r) assigned[n - 1] = sid
            }
        }
        obj.getAsJsonArray("edits")?.forEach { e ->
            runCatching {
                val a = e.asJsonArray
                val n = a[0].asInt - 1
                val t = a[1].asString.trim()
                if (n in r && t.isNotEmpty()) spoken[n] = t
            }
        }
    }

    private suspend fun chat(cfg: AiConfig, system: String, user: String): String = withContext(Dispatchers.IO) {
        fun msg(role: String, content: String) = JsonObject().apply { addProperty("role", role); addProperty("content", content) }
        val body = JsonObject().apply {
            addProperty("model", cfg.model)
            addProperty("temperature", 0)
            add("messages", JsonArray().apply { add(msg("system", system)); add(msg("user", user)) })
        }.toString()
        var backoff = 4000L
        repeat(4) {
            val req = Request.Builder().url(cfg.baseUrl.trimEnd('/') + "/chat/completions")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .post(body.toRequestBody("application/json".toMediaType())).build()
            http.newCall(req).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (r.isSuccessful) {
                    return@withContext JsonParser.parseString(txt).asJsonObject.getAsJsonArray("choices")[0]
                        .asJsonObject.getAsJsonObject("message").get("content").asString
                }
                if (r.code != 429 && r.code < 500) error("AI error ${r.code}: ${txt.take(200)}")
            }
            delay(backoff); backoff *= 2
        }
        error("The AI service is busy or rate-limited. Wait a minute and try again.")
    }

    /** Voices each line with its speaker's voice (consecutive lines by one speaker are voiced together) and joins the audio. */
    suspend fun synthesizeLines(
        lines: List<Line>, speakers: List<Speaker>, voices: Map<String, Pair<String, String>>,
        ratePercent: Int, onProgress: (String) -> Unit = {},
    ): ByteArray {
        val groups = mutableListOf<Pair<String, StringBuilder>>()
        for (l in lines) {
            if (groups.isNotEmpty() && groups.last().first == l.speakerId) groups.last().second.append('\n').append(l.text)
            else groups.add(l.speakerId to StringBuilder(l.text))
        }
        val names = speakers.associate { it.id to it.name }
        val all = ByteArrayOutputStream()
        for ((i, g) in groups.withIndex()) {
            onProgress("Voicing ${i + 1} of ${groups.size} (${names[g.first] ?: g.first})…")
            val (en, zh) = voices[g.first] ?: voices.getValue("narrator")
            all.write(EdgeTts.synthesize(g.second.toString(), en, zh, ratePercent))
        }
        return all.toByteArray()
    }
}
