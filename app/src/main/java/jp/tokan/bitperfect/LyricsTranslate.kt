package jp.tokan.bitperfect

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 歌詞の訳（版 151〜）：表示言語（アプリの言語）と違う言葉の行に、表示言語の訳を付ける。
 * 翻訳は DeepL API（外部のサービス）。歌詞の行をまとめて 1 回で送り、行ごとに DeepL が判定した元の言語を見て、
 * 表示言語と同じ行は使わない（日本語の歌の中の英語の行だけに訳を付ける、などもできる）。
 *  - 鍵：GitHub のリポジトリの秘密 DEEPL_AUTH_KEY（無料プランの鍵は末尾が ":fx" で api-free.deepl.com、それ以外は api.deepl.com）
 *  - 鍵が無い・表示言語が DeepL に無い・通信できないときは訳を出さない（理由は動作記録へ）
 *  - 結果はアプリが動いている間だけメモリに持つ（同じ曲を何度も訳して無料枠を使わないように、直近 50 曲ぶん）
 * 端末内の翻訳（ML Kit）は部品が大きく APK が約 20 MB 増えるため、版 151 でやめた。
 */
object LyricsTranslate {
    private val memo = object : LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 50
    }

    /** 表示言語 → DeepL の訳先の言語コード（DeepL に無い言語は null）。 */
    fun target(): String? = when (val l = I18n.lang) {
        "en" -> "EN-US"; "pt" -> "PT-BR"; "zh" -> "ZH-HANS"; "zh-TW" -> "ZH-HANT"; "nb" -> "NB"
        "ja", "ko", "de", "fr", "es", "it", "nl", "sv", "da", "fi", "pl", "cs", "hu", "ro", "ru", "uk", "el", "tr", "ar", "id",
        "he", "vi", "th" -> l.uppercase()
        else -> null
    }

    private fun base(key: String) = if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"

    /**
     * 行の文 → 訳（訳の要らない行は入らない）。key は曲ごとの覚え先。
     * 鍵が無い・訳の要る行が無い・訳せない言語なら空の表。
     */
    suspend fun translate(key: String, lines: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        val auth = BuildConfig.DEEPL_KEY.takeIf { it.isNotBlank() } ?: return@withContext emptyMap()
        val to = target() ?: return@withContext emptyMap<String, String>().also { DiagLog.add("lyrics", "translation: ${I18n.lang} is not offered by DeepL") }
        synchronized(memo) { memo["$key/$to"]?.let { return@withContext it } }
        val texts = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('\u0000') && it.any(Char::isLetter) }.distinct()
        if (texts.isEmpty()) return@withContext emptyMap()
        val out = HashMap<String, String>()
        try {
            val url = base(auth) + "/v2/translate"
            Lan.require(url)
            val body = texts.joinToString("&") { "text=" + URLEncoder.encode(it, "UTF-8") } + "&target_lang=$to&split_sentences=0"
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 8000; readTimeout = 20000
                setRequestProperty("Authorization", "DeepL-Auth-Key $auth")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", "Tuneingam/1.1")
            }
            try {
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                if (c.responseCode != 200) {
                    DiagLog.add("lyrics", "translation: DeepL HTTP ${c.responseCode}" + when (c.responseCode) { 403 -> " (key rejected)"; 456 -> " (monthly quota used up)"; 429 -> " (too many requests)"; else -> "" })
                    return@withContext emptyMap()
                }
                val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("translations")
                val toBase = to.substringBefore('-')
                val langs = HashMap<String, Int>()
                for (i in 0 until minOf(arr.length(), texts.size)) {
                    val o = arr.getJSONObject(i)
                    val src = o.optString("detected_source_language").uppercase()
                    langs[src] = (langs[src] ?: 0) + 1
                    if (src.substringBefore('-') == toBase) continue // もともと表示言語の行
                    val tx = o.optString("text").trim()
                    if (tx.isNotEmpty() && tx != texts[i]) out[texts[i]] = tx
                }
                DiagLog.add("lyrics", "translation to $to: ${texts.size} lines (${langs.entries.joinToString { "${it.key} ${it.value}" }}), ${out.size} translated, ${body.length} chars sent")
            } finally { c.disconnect() }
        } catch (e: Exception) {
            DiagLog.add("lyrics", "translation failed: ${e.message}")
            return@withContext out
        }
        synchronized(memo) { memo["$key/$to"] = out }
        out
    }
}
