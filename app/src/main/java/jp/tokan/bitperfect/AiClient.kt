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

    /** 設定画面の入力欄（保存名・見出し・入力例）。上から精度の高い順。 */
    val FIELDS = listOf(
        Triple("deepl", "DeepL API key (translation; free: 500,000 characters a month)", null),
        Triple("claude", "Claude API key (Anthropic)", null),
        Triple("openai", "OpenAI-compatible API key (OpenAI, Groq, OpenRouter…)", null),
        Triple("openaiUrl", "OpenAI-compatible address", LyricsTranslate.OPENAI_URL),
        Triple("openaiModel", "OpenAI-compatible model name", "gpt-4o-mini"),
        Triple("gemini", "Gemini API key", null),
        Triple("groq", "Groq API key (vocal timing by Whisper; free)", null),
    )
    fun providerOf(field: String) = when (field) { "deepl" -> "DeepL"; "claude" -> "Claude"; "gemini" -> "Gemini"; "groq" -> "Groq"; else -> "OpenAI" }

    // ---- 使い切り・制限の見張り：無料枠・残高を使い切った／鍵が無効なサービスは、しばらく飛ばして次のサービスを使う
    private fun bp(ctx: Context) = ctx.getSharedPreferences("ai_block", Context.MODE_PRIVATE)
    fun blocked(ctx: Context, name: String): Boolean {
        val p = bp(ctx)
        // 古い判定（版 162 まで）で 1 日休ませたものは一度だけ解く（本当に使い切っていれば次の 1 回でまた休む）
        if (!p.getBoolean("rule163", false)) p.edit().apply { p.all.keys.filter { it.startsWith("until_") || it.startsWith("why_") }.forEach { remove(it) } }.putBoolean("rule163", true).apply()
        return p.getLong("until_$name", 0) > System.currentTimeMillis()
    }
    fun clearBlock(ctx: Context, name: String) = bp(ctx).edit().remove("until_$name").remove("why_$name").remove("msg_$name").apply()
    private fun block(ctx: Context, name: String, ms: Long, why: String, detail: String = "") {
        bp(ctx).edit().putLong("until_$name", System.currentTimeMillis() + ms).putString("why_$name", why).putString("msg_$name", detail).apply()
        DiagLog.add("ai", "$name paused for ${ms / 60_000} min: $why")
    }
    /** 設定画面に出す状態（休止中のときだけ）。 */
    fun status(ctx: Context, name: String): String? {
        val until = bp(ctx).getLong("until_$name", 0); if (until <= System.currentTimeMillis()) return null
        val at = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(until))
        return I18n.f(when (bp(ctx).getString("why_$name", "")) { "key" -> "Key not accepted — skipped until {0}"; "address" -> "The address seems wrong (the service redirected it) — skipped until {0}"; "quota" -> "Free credit or quota used up — the next service is used until {0}"; else -> "Too many requests — skipped until {0}" }, at) +
            (bp(ctx).getString("msg_$name", "").orEmpty().takeIf { it.isNotEmpty() }?.let { "\n($it)" } ?: "")
    }
    /** 失敗の理由を見分けて、使い切り（1 日休む）・鍵の誤り（1 日）・混雑（2 分）なら休ませる。 */
    fun noteFailure(ctx: Context, name: String, e: Throwable) {
        val m = (e.message ?: "").lowercase()
        // 設定画面に出す、サービスからの返事（「HTTP 401 Invalid API Key」など）
        val detail = (e.message ?: "").let { msg -> (Regex("\"message\"\\s*:\\s*\"([^\"]{1,120})").find(msg)?.groupValues?.get(1)?.let { "${msg.substringBefore(' ', "")} ${msg.split(' ').getOrNull(1).orEmpty()} $it" } ?: msg.take(100)).trim() }
        // 版 163〜：Gemini の「1 分あたりの上限」も本文に quota・billing の語が入るため、以前は 1 日休ませていた（訳が出なくなる原因）。
        // 1 日の上限・残高切れだけを 1 日休ませ、1 分あたりの上限は返事の待ち時間（retryDelay、無ければ 1 分）だけ休ませる
        val retry = Regex("retry(?:delay\"?\\s*:\\s*\"| in )(\\d+(?:\\.\\d+)?)s").find(m)?.groupValues?.get(1)?.toDoubleOrNull()
        val daily = "perday" in m || "per_day" in m || "insufficient_quota" in m || "http 402" in m || "http 456" in m ||
            ("http 429" !in m && ("quota" in m || "credit" in m || "billing" in m))
        when {
            daily -> block(ctx, name, 24 * 3600_000L, "quota", detail)
            "http 401" in m || "http 403" in m -> block(ctx, name, 24 * 3600_000L, "key", detail)
            "http 429" in m || "resource_exhausted" in m -> block(ctx, name, ((retry ?: 60.0) * 1000).toLong().coerceIn(20_000L, 10 * 60_000L), "busy")
            // 転送（HTTP 301〜308）は住所の誤り（例：https://openai.com）。直すまで毎回失敗するので 1 日休ませる（設定を直すと解ける）
            Regex("http 30[1-8]").containsMatchIn(m) -> block(ctx, name, 24 * 3600_000L, "address", detail)
            // 混雑（503）・応答が遅い（時間切れ）：2 分休ませ、その間は次のサービスへ（毎曲 30 秒待たない）
            "http 503" in m || "http 502" in m || "http 500" in m || "timeout" in m || "timed out" in m -> block(ctx, name, 2 * 60_000L, "busy")
        }
    }
    /** name のサービスで run を試す（休止中なら試さずに null）。失敗は記録して null。 */
    fun <T> attempt(ctx: Context, name: String, tag: String, run: () -> T): T? {
        if (blocked(ctx, name)) { DiagLog.add("ai", "$tag: $name skipped (paused)"); return null }
        return runCatching(run).onFailure { DiagLog.add("ai", "$tag via $name failed: ${it.message?.take(200)}"); noteFailure(ctx, name, it) }.getOrNull()
    }
    private fun base(ctx: Context) = key(ctx, "openaiUrl").ifEmpty { LyricsTranslate.OPENAI_URL }.trimEnd('/')
    private fun host(ctx: Context) = runCatching { URL(base(ctx)).host }.getOrNull().orEmpty()

    /** 機能ごとのオンオフ（設定。鍵が無ければどれも使われない）。 */
    fun useFor(ctx: Context, what: String) = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE).getBoolean("ai_$what", true)
    fun setUseFor(ctx: Context, what: String, on: Boolean) = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE).edit().putBoolean("ai_$what", on).apply()

    /** 文のやり取りができる AI があるか。 */
    fun available(ctx: Context) = (key(ctx, "claude").isNotEmpty() && !blocked(ctx, "Claude")) ||
        (key(ctx, "openai").isNotEmpty() && key(ctx, "openaiModel").isNotEmpty() && !blocked(ctx, "OpenAI")) || (key(ctx, "gemini").isNotEmpty() && !blocked(ctx, "Gemini"))

    /** 歌声を書き起こせる窓口（OpenAI・Groq）か。 */
    fun canTranscribe(ctx: Context) = (key(ctx, "groq").isNotEmpty() && !blocked(ctx, "Groq")) || key(ctx, "openai").isNotEmpty() && ("openai.com" in host(ctx) || "groq.com" in host(ctx)) && !blocked(ctx, "OpenAI")
    fun canListen(ctx: Context) = key(ctx, "gemini").isNotEmpty() && !blocked(ctx, "Gemini")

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
            if (code != 200) throw java.io.IOException("HTTP $code " + (c.errorStream?.bufferedReader()?.readText()?.take(3000) ?: ""))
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
            attempt(ctx, if (name == "Claude" || name == "Gemini") name else "OpenAI", tag, run)?.takeIf { it.isNotBlank() }?.let {
                DiagLog.add("ai", "$tag via $name: ${prompt.length} chars sent, ${System.currentTimeMillis() - t0} ms"); return it
            }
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
        // Groq（無料の Whisper large-v3。速くて正確）→ OpenAI 互換の窓口
        if (key(ctx, "groq").isNotEmpty() && !blocked(ctx, "Groq"))
            transcribe(ctx, wav, language, "https://api.groq.com/openai/v1", key(ctx, "groq"), "whisper-large-v3", "Groq")?.let { return it }
        val k = key(ctx, "openai").takeIf { it.isNotEmpty() && ("openai.com" in host(ctx) || "groq.com" in host(ctx)) && !blocked(ctx, "OpenAI") } ?: return null
        return transcribe(ctx, wav, language, base(ctx), k, if ("groq.com" in host(ctx)) "whisper-large-v3" else "whisper-1", "OpenAI")
    }

    private fun transcribe(ctx: Context, wav: ByteArray, language: String?, url: String, k: String, model: String, svc: String): List<Pair<Long, String>>? {
        val boundary = "----tuneingam" + System.nanoTime()
        val o = ByteArrayOutputStream(wav.size + 1024)
        fun field(name: String, value: String) { o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray()) }
        field("model", model); field("response_format", "verbose_json"); field("timestamp_granularities[]", "word")
        language?.let { field("language", it) }
        o.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"vocals.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        o.write(wav); o.write("\r\n--$boundary--\r\n".toByteArray())
        val t0 = System.currentTimeMillis()
        return runCatching {
            val r = JSONObject(http(url + "/audio/transcriptions", o.toByteArray(), "multipart/form-data; boundary=$boundary", mapOf("Authorization" to "Bearer $k"), 180_000))
            val words = r.optJSONArray("words") ?: JSONArray()
            (0 until words.length()).map { words.getJSONObject(it) }.map { (it.optDouble("start") * 1000).toLong() to it.optString("word") }
        }.onFailure { DiagLog.add("ai", "transcription ($model) failed: ${it.message?.take(200)}"); noteFailure(ctx, svc, it) }
            .getOrNull()?.also { DiagLog.add("ai", "transcription ($svc $model): ${wav.size / 1024} KB sent, ${it.size} words, ${System.currentTimeMillis() - t0} ms") }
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
        }.onFailure { DiagLog.add("ai", "Gemini timing failed: ${it.message?.take(200)}"); noteFailure(ctx, "Gemini", it) }
            .getOrNull()?.also { DiagLog.add("ai", "Gemini timing: ${wav.size / 1024} KB sent, ${it.size} of ${lines.size} lines, ${System.currentTimeMillis() - t0} ms") }
    }
}
