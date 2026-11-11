package jp.tokan.bitperfect

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 利用者が入れた AI の鍵（設定の「AI と翻訳」。LyricsTranslate と同じ保存先）を使う共通の部品（版 153〜）。
 * 鍵が無ければ何もしない（使えるかは available）。どこへ何を送ったかは動作記録の [ai] の行に残す（中身は書かない）。
 *  - text：文を送って文の返事をもらう（Claude → OpenAI 互換 → Gemini の順に、使えるものを試す）
 *  - transcribeWords：歌声の音声を送り、言葉と時刻をもらう（OpenAI の whisper-1、Groq の whisper-large-v3）
 *  - geminiAlign：歌声の音声と歌詞の行を送り、行ごとの歌い出しの時刻をもらう（Gemini。音声を聞ける）
 * Claude は音声を聞けないので、時刻合わせには使わない（プレイリストと訳だけ）。
 */
object AiClient {
    private fun key(ctx: Context, n: String) = LyricsTranslate.get(ctx, n)
    private fun base(ctx: Context) = key(ctx, "openaiUrl").ifEmpty { LyricsTranslate.OPENAI_URL }.trimEnd('/')
    private fun host(ctx: Context) = runCatching { URL(base(ctx)).host }.getOrNull().orEmpty()

    /** 機能ごとのオンオフ（設定。鍵が無ければどれも使われない）。 */
    fun useFor(ctx: Context, what: String) = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE).getBoolean("ai_$what", true)
    fun setUseFor(ctx: Context, what: String, on: Boolean) = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE).edit().putBoolean("ai_$what", on).apply()

    /** 文のやり取りができる AI があるか。 */
    fun available(ctx: Context) = key(ctx, "claude").isNotEmpty() || (key(ctx, "openai").isNotEmpty() && key(ctx, "openaiModel").isNotEmpty()) || key(ctx, "gemini").isNotEmpty()

    /** 歌声を書き起こせる窓口（OpenAI・Groq）か。 */
    fun canTranscribe(ctx: Context) = key(ctx, "openai").isNotEmpty() && ("openai.com" in host(ctx) || "groq.com" in host(ctx))
    fun canListen(ctx: Context) = key(ctx, "gemini").isNotEmpty()

    private fun http(url: String, body: ByteArray?, contentType: String?, headers: Map<String, String>, timeoutMs: Int = 60_000): String {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = timeoutMs
            setRequestProperty("User-Agent", "Tuneingam/1.1")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) { requestMethod = "POST"; doOutput = true; contentType?.let { setRequestProperty("Content-Type", it) }; setFixedLengthStreamingMode(body.size) }
        }
        try {
            body?.let { c.outputStream.use { o -> o.write(it) } }
            val code = c.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code " + (c.errorStream?.bufferedReader()?.readText()?.take(300) ?: ""))
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private fun json(url: String, body: JSONObject, headers: Map<String, String>, timeoutMs: Int = 60_000) =
        JSONObject(http(url, body.toString().toByteArray(), "application/json", headers, timeoutMs))

    /** 文を送って返事の文をもらう。使える AI を順に試し、全部だめなら null。tag は記録用の用途名。 */
    fun text(ctx: Context, prompt: String, tag: String): String? {
        val tries = buildList<Pair<String, () -> String>> {
            key(ctx, "claude").takeIf { it.isNotEmpty() }?.let { k -> add("Claude" to {
                val r = json("https://api.anthropic.com/v1/messages", JSONObject().put("model", LyricsTranslate.CLAUDE_MODEL).put("max_tokens", 8192)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt))), mapOf("x-api-key" to k, "anthropic-version" to "2023-06-01"))
                val parts = r.getJSONArray("content")
                (0 until parts.length()).map { parts.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
            }) }
            val ok = key(ctx, "openai"); val om = key(ctx, "openaiModel")
            if (ok.isNotEmpty() && om.isNotEmpty()) add(LyricsTranslate.openAiName(ctx) to {
                val r = json(base(ctx) + "/chat/completions", JSONObject().put("model", om)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt))), mapOf("Authorization" to "Bearer $ok"))
                r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            })
            key(ctx, "gemini").takeIf { it.isNotEmpty() }?.let { k -> add("Gemini" to {
                val r = json("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent",
                    JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                        .put("generationConfig", JSONObject().put("temperature", 0.2)), mapOf("x-goog-api-key" to k))
                r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            }) }
        }
        for ((name, run) in tries) {
            val t0 = System.currentTimeMillis()
            val r = runCatching { run() }
            r.exceptionOrNull()?.let { DiagLog.add("ai", "$tag via $name failed: ${it.message?.take(200)}") }
            r.getOrNull()?.takeIf { it.isNotBlank() }?.let { DiagLog.add("ai", "$tag via $name: ${prompt.length} chars sent, ${System.currentTimeMillis() - t0} ms"); return it }
        }
        return null
    }

    /** 返事の文から JSON の配列だけを取り出す（前後の説明や ``` を除く）。 */
    fun array(text: String?): JSONArray? {
        val t = text?.trim() ?: return null
        val a = t.indexOf('['); val b = t.lastIndexOf(']')
        if (a < 0 || b <= a) return null
        return runCatching { JSONArray(t.substring(a, b + 1)) }.getOrNull()
    }

    /** 16 kHz・モノラル・16bit の WAV にする。 */
    fun wav(pcm: ShortArray, rate: Int): ByteArray {
        val o = ByteArrayOutputStream(44 + pcm.size * 2)
        fun i32(v: Int) { o.write(v and 255); o.write(v shr 8 and 255); o.write(v shr 16 and 255); o.write(v ushr 24) }
        fun i16(v: Int) { o.write(v and 255); o.write(v shr 8 and 255) }
        o.write("RIFF".toByteArray()); i32(36 + pcm.size * 2); o.write("WAVEfmt ".toByteArray()); i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        o.write("data".toByteArray()); i32(pcm.size * 2)
        val b = ByteArray(pcm.size * 2); for (i in pcm.indices) { b[2 * i] = (pcm[i].toInt() and 255).toByte(); b[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() }
        o.write(b)
        return o.toByteArray()
    }

    /** 書き起こし（言葉と歌い出しの時刻）。OpenAI は whisper-1、Groq は whisper-large-v3。language は "ja" など（null で自動）。 */
    fun transcribeWords(ctx: Context, wav: ByteArray, language: String?): List<Pair<Long, String>>? {
        val k = key(ctx, "openai").takeIf { it.isNotEmpty() } ?: return null
        val model = if ("groq.com" in host(ctx)) "whisper-large-v3" else "whisper-1"
        val boundary = "----tuneingam" + System.nanoTime()
        val o = ByteArrayOutputStream(wav.size + 1024)
        fun field(name: String, value: String) { o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()) }
        field("model", model); field("response_format", "verbose_json"); field("timestamp_granularities[]", "word")
        language?.let { field("language", it) }
        o.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"vocals.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        o.write(wav); o.write("\r\n--$boundary--\r\n".toByteArray())
        val t0 = System.currentTimeMillis()
        return runCatching {
            val r = JSONObject(http(base(ctx) + "/audio/transcriptions", o.toByteArray(), "multipart/form-data; boundary=$boundary", mapOf("Authorization" to "Bearer $k"), 180_000))
            val words = r.optJSONArray("words") ?: JSONArray()
            (0 until words.length()).map { words.getJSONObject(it) }.map { (it.optDouble("start") * 1000).toLong() to it.optString("word") }
        }.onFailure { DiagLog.add("ai", "transcription ($model) failed: ${it.message?.take(200)}") }
            .getOrNull()?.also { DiagLog.add("ai", "transcription ($model): ${wav.size / 1024} KB sent, ${it.size} words, ${System.currentTimeMillis() - t0} ms") }
    }

    /** Gemini に歌声と歌詞の行を渡し、行ごとの歌い出し（ミリ秒）をもらう。行の番号 → 時刻。 */
    fun geminiAlign(ctx: Context, wav: ByteArray, lines: List<String>): Map<Int, Long>? {
        val k = key(ctx, "gemini").takeIf { it.isNotEmpty() } ?: return null
        val list = JSONArray(); lines.forEachIndexed { i, s -> list.put(JSONObject().put("i", i).put("line", s)) }
        val prompt = "This audio is the vocal track of a song. Here are its lyric lines in order (JSON). For each line, give the time in seconds " +
            "when the singer starts singing it. Lines may be repeated in the song exactly as listed; skip lines you cannot hear. " +
            "Reply with a JSON array of {\"i\": number, \"t\": seconds} only.\n" + list.toString()
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("temperature", 0.0).put("responseMimeType", "application/json"))
        val t0 = System.currentTimeMillis()
        return runCatching {
            val r = json("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent", body, mapOf("x-goog-api-key" to k), 240_000)
            val text = r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            val arr = array(text) ?: JSONArray()
            val out = HashMap<Int, Long>()
            for (j in 0 until arr.length()) { val o = arr.optJSONObject(j) ?: continue; val i = o.optInt("i", -1); val t = o.optDouble("t", -1.0); if (i in lines.indices && t >= 0) out[i] = (t * 1000).toLong() }
            out
        }.onFailure { DiagLog.add("ai", "Gemini timing failed: ${it.message?.take(200)}") }
            .getOrNull()?.also { DiagLog.add("ai", "Gemini timing: ${wav.size / 1024} KB sent, ${it.size} of ${lines.size} lines, ${System.currentTimeMillis() - t0} ms") }
    }
}
