package jp.tokan.bitperfect

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 歌詞の訳（版 151〜）：表示言語（アプリの言語）と違う言葉の行に、表示言語の訳を付ける。外部の翻訳サービスを使う
 * （端末内の翻訳部品は APK を 20 MB 増やすのでやめた）。訳はメモリにだけ持つ（端末には保存しない）。
 *
 * 使う順番（鍵は利用者が設定で入れる。アプリには埋め込まない＝全利用者で無料枠を分け合わない・鍵を抜かれない）：
 *  1. DeepL API（無料版は月 50 万文字。行ごとに元の言語を判定して返すので、表示言語と同じ行は除ける）
 *  2. Gemini API（生成 AI。無料枠では送った文が Google の改善に使われることがある）
 *  3. MyMemory（登録不要。1 日 5,000 文字まで・1 回 500 バイトまで。品質は控えめ）
 * どの場合も、送るのは歌詞の行と言語の指定だけ。
 */
object LyricsTranslate {
    private const val PREFS = "translate"
    fun deeplKey(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("deepl", "").orEmpty().trim()
    fun geminiKey(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("gemini", "").orEmpty().trim()
    fun setKeys(ctx: Context, deepl: String?, gemini: String?) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
        deepl?.let { putString("deepl", it.trim()) }; gemini?.let { putString("gemini", it.trim()) }
    }.apply().also { synchronized(memo) { memo.clear() } }

    /** いま使われる翻訳サービスの名前（設定画面の表示用）。 */
    fun provider(ctx: Context) = when { deeplKey(ctx).isNotEmpty() -> "DeepL"; geminiKey(ctx).isNotEmpty() -> "Gemini"; else -> "MyMemory" }

    private val memo = object : LinkedHashMap<String, Map<String, String>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 20
    }

    /** 文字の種類から大まかな言語（訳が要るかの判定と MyMemory の元の言語に使う）。分からなければ null。 */
    fun script(s: String): String? {
        var kana = 0; var han = 0; var hangul = 0; var cyr = 0; var latin = 0; var arabic = 0; var thai = 0; var hebrew = 0; var greek = 0; var deva = 0
        for (ch in s) when (ch) {
            in 'ぁ'..'ヿ' -> kana++; in '一'..'鿿' -> han++; in '가'..'힣' -> hangul++; in 'Ѐ'..'ӿ' -> cyr++
            in 'A'..'Z', in 'a'..'z', in 'À'..'ɏ' -> latin++; in '؀'..'ۿ' -> arabic++; in '฀'..'๿' -> thai++
            in '֐'..'׿' -> hebrew++; in 'Ͱ'..'Ͽ' -> greek++; in 'ऀ'..'ॿ' -> deva++
        }
        val m = maxOf(kana + han, hangul, cyr, latin, arabic, thai, hebrew, greek, deva)
        if (m < 2) return null
        return when (m) {
            kana + han -> if (kana > 0) "ja" else "zh"; hangul -> "ko"; cyr -> "ru"; arabic -> "ar"; thai -> "th"; hebrew -> "he"; greek -> "el"; deva -> "hi"
            else -> "latin"
        }
    }

    /** 表示言語と同じ文字の行は訳さない（日本語表示なら、かな・漢字の行。ラテン文字の言語どうしは翻訳サービスの判定に任せる）。 */
    private fun sameAsTarget(line: String, target: String): Boolean {
        val sc = script(line) ?: return true
        return when (target) {
            "ja" -> sc == "ja"; "zh", "zh-TW" -> sc == "zh"; "ko" -> sc == "ko"; "ru", "uk" -> sc == "ru"; "ar", "fa", "ur" -> sc == "ar"
            "th" -> sc == "th"; "he" -> sc == "he"; "el" -> sc == "el"; "hi" -> sc == "hi"
            else -> false
        }
    }

    private fun http(url: String, body: String?, headers: Map<String, String>): String {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "Tuneingam/1.1")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) { requestMethod = "POST"; doOutput = true; setRequestProperty("Content-Type", "application/json") }
        }
        try {
            body?.let { c.outputStream.use { o -> o.write(it.toByteArray()) } }
            val code = c.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code " + (c.errorStream?.bufferedReader()?.readText()?.take(200) ?: ""))
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private fun deeplTarget(t: String) = when (t) { "en" -> "EN-US"; "pt" -> "PT-BR"; "zh" -> "ZH-HANS"; "zh-TW" -> "ZH-HANT"; else -> t.uppercase() }

    private fun deepl(key: String, lines: List<String>, target: String): Map<String, String> {
        val host = if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"
        val out = HashMap<String, String>()
        val tgt = deeplTarget(target)
        for (chunk in lines.chunked(50)) {
            val body = JSONObject().put("text", JSONArray(chunk)).put("target_lang", tgt).toString()
            val arr = JSONObject(http("$host/v2/translate", body, mapOf("Authorization" to "DeepL-Auth-Key $key"))).getJSONArray("translations")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val src = o.optString("detected_source_language").lowercase()
                if (src == target.substringBefore('-').lowercase()) continue // もともと表示言語の行
                o.optString("text").trim().takeIf { it.isNotEmpty() && it != chunk[i].trim() }?.let { out[chunk[i]] = it }
            }
        }
        return out
    }

    private fun gemini(key: String, lines: List<String>, target: String): Map<String, String> {
        val lang = java.util.Locale.forLanguageTag(if (target == "zh") "zh-CN" else target).getDisplayLanguage(java.util.Locale.ENGLISH)
        val prompt = "Translate each song lyric line in the JSON array into natural $lang. Keep the order and the number of items. " +
            "If a line is already in $lang, return an empty string for it. Reply with a JSON array of strings only.\n" + JSONArray(lines).toString()
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2))
            .toString()
        val res = JSONObject(http("https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent", body, mapOf("x-goog-api-key" to key)))
        val text = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        val arr = JSONArray(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        val out = HashMap<String, String>()
        for (i in 0 until minOf(arr.length(), lines.size)) arr.optString(i).trim().takeIf { it.isNotEmpty() && it != lines[i].trim() }?.let { out[lines[i]] = it }
        return out
    }

    private fun myMemory(lines: List<String>, target: String): Map<String, String> {
        val out = HashMap<String, String>()
        val tgt = if (target == "zh") "zh-CN" else target
        for (t in lines) {
            val src = when (val sc = script(t)) { "latin" -> "en"; "zh" -> "zh-CN"; null -> continue; else -> sc }
            if (src.substringBefore('-') == target.substringBefore('-')) continue
            // 1 回 500 バイトまで
            var q = t; while (q.toByteArray().size > 480) q = q.dropLast(1)
            val o = JSONObject(http("https://api.mymemory.translated.net/get?q=" + URLEncoder.encode(q, "UTF-8") + "&langpair=" + URLEncoder.encode("$src|$tgt", "UTF-8"), null, emptyMap()))
            if (o.optInt("responseStatus", 200) == 429) throw java.io.IOException("MyMemory daily limit reached")
            o.optJSONObject("responseData")?.optString("translatedText")?.trim()?.takeIf { it.isNotEmpty() && it != t.trim() && !it.startsWith("MYMEMORY WARNING") }?.let { out[t] = it }
        }
        return out
    }

    /**
     * 行の文 → 訳（訳の要らない行は入らない）。key は曲ごとの覚え先。失敗したら次のサービスを試し、全部だめなら空。
     */
    suspend fun translate(ctx: Context, key: String, lines: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        val target = I18n.lang
        synchronized(memo) { memo["$key/$target"]?.let { return@withContext it } }
        val texts = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('\u0000') }.distinct().filterNot { sameAsTarget(it, target) }
        if (texts.isEmpty()) return@withContext emptyMap()
        val tries = buildList {
            deeplKey(ctx).takeIf { it.isNotEmpty() }?.let { k -> add("DeepL" to { deepl(k, texts, target) }) }
            geminiKey(ctx).takeIf { it.isNotEmpty() }?.let { k -> add("Gemini" to { gemini(k, texts, target) }) }
            add("MyMemory" to { myMemory(texts, target) })
        }
        for ((name, run) in tries) {
            val r = runCatching { run() }
            r.exceptionOrNull()?.let { DiagLog.add("lyrics", "translation ($name) failed: ${it.message}") }
            val out = r.getOrNull() ?: continue
            DiagLog.add("lyrics", "translated ${out.size} of ${texts.size} lines into $target ($name)")
            synchronized(memo) { memo["$key/$target"] = out }
            return@withContext out
        }
        emptyMap()
    }
}
