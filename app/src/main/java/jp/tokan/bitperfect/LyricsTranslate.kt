package jp.tokan.bitperfect

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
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
 *  2. 生成 AI（版 152〜）：Claude（Anthropic）→ OpenAI 互換の窓口（OpenAI・OpenRouter・Groq・DeepSeek・Mistral など。
 *     URL とモデル名を利用者が指定）→ Gemini（無料枠では送った文が Google の改善に使われることがある）
 *  3. MyMemory（登録不要。1 日 5,000 文字まで・1 回 500 バイトまで。品質は控えめ）
 * どの場合も、送るのは歌詞の行と言語の指定だけ。
 */
object LyricsTranslate {
    private const val PREFS = "translate"
    /** 設定の項目：deepl・claude・openai（OpenAI 互換の鍵）・openaiUrl・openaiModel・gemini。 */
    fun get(ctx: Context, name: String): String {
        val v = raw(ctx, name)
        return when (name) { "openaiUrl" -> fixUrl(v); "openaiModel" -> fixModel(v, fixUrl(raw(ctx, "openaiUrl"))); else -> v }
    }
    private fun raw(ctx: Context, name: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(name, "").orEmpty().trim()

    /** よくある入力の誤りを直した窓口の住所（例：https://openai.com → https://api.openai.com/v1）。空なら空のまま。 */
    fun fixUrl(v: String): String {
        if (v.isEmpty()) return v
        val u = if ("://" in v) v else "https://$v"
        val host = runCatching { URL(u).host.lowercase() }.getOrNull() ?: return v
        val path = runCatching { URL(u).path.trimEnd('/') }.getOrNull().orEmpty()
        return when {
            host in setOf("openai.com", "www.openai.com", "platform.openai.com", "chatgpt.com", "chat.openai.com") -> OPENAI_URL
            host == "api.openai.com" && !path.startsWith("/v1") -> OPENAI_URL
            host.endsWith("groq.com") && path != "/openai/v1" -> "https://api.groq.com/openai/v1"
            host.endsWith("openrouter.ai") && path != "/api/v1" -> "https://openrouter.ai/api/v1"
            else -> u.trimEnd('/')
        }
    }
    /** モデル名の欄にサービス名などが入っていたら、その窓口の標準のモデルにする。 */
    fun fixModel(v: String, url: String): String {
        val host = runCatching { URL(url.ifEmpty { OPENAI_URL }).host }.getOrNull().orEmpty()
        val def = when { "openai.com" in host -> "gpt-4o-mini"; "groq.com" in host -> "llama-3.3-70b-versatile"; "openrouter" in host -> "openrouter/auto"; else -> "" }
        val bad = v.isEmpty() || v.lowercase().replace(" ", "") in setOf("openai", "chatgpt", "gpt", "groq", "openrouter", "default", "model")
        return if (bad) def else v
    }
    fun set(ctx: Context, values: Map<String, String>) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
        values.forEach { (k, v) -> putString(k, v.trim()) }
    }.apply().also { synchronized(memo) { memo.clear() } }
    fun deeplKey(ctx: Context) = get(ctx, "deepl")
    fun geminiKey(ctx: Context) = get(ctx, "gemini")
    const val OPENAI_URL = "https://api.openai.com/v1"
    const val CLAUDE_MODEL = "claude-haiku-5-5"

    /** 鍵のあるサービス（使う順）。最後は鍵の要らない MyMemory。 */
    fun providers(ctx: Context): List<String> = buildList {
        if (get(ctx, "deepl").isNotEmpty()) add("DeepL")
        if (get(ctx, "claude").isNotEmpty()) add("Claude")
        if (get(ctx, "openai").isNotEmpty() && get(ctx, "openaiModel").isNotEmpty()) add(openAiName(ctx))
        if (get(ctx, "gemini").isNotEmpty()) add("Gemini")
        add("MyMemory")
    }
    /** OpenAI 互換の窓口の表示名（URL から：OpenAI・OpenRouter・Groq・DeepSeek・Mistral など）。 */
    fun openAiName(ctx: Context): String {
        val host = runCatching { URL(get(ctx, "openaiUrl").ifEmpty { OPENAI_URL }).host }.getOrNull().orEmpty()
        return when { "openai.com" in host -> "OpenAI"; "openrouter" in host -> "OpenRouter"; "groq" in host -> "Groq"; "deepseek" in host -> "DeepSeek"; "mistral" in host -> "Mistral"; "x.ai" in host -> "Grok"; else -> host.ifEmpty { "OpenAI" } }
    }

    private val memo = object : LinkedHashMap<String, Map<String, String>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 200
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
            if (code != 200) throw java.io.IOException("HTTP $code " + (c.errorStream?.bufferedReader()?.readText()?.take(3000) ?: ""))
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private fun deeplTarget(t: String) = when (t) { "en" -> "EN-US"; "pt" -> "PT-BR"; "zh" -> "ZH-HANS"; "zh-TW" -> "ZH-HANT"; else -> t.uppercase() }

    private fun deepl(key: String, lines: List<String>, target: String): Map<String, String> {
        val host = if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"
        val out = HashMap<String, String>()
        val tgt = deeplTarget(target)
        // 曲全体を「文脈」として添える（文脈は訳されず、料金にも数えられない）。行ごとの訳でも前後のつながりが分かる
        val context = lines.joinToString("\n").take(4000)
        for (chunk in lines.chunked(50)) {
            val body = JSONObject().put("text", JSONArray(chunk)).put("target_lang", tgt).put("context", context).put("preserve_formatting", true)
                .put("formality", "prefer_less").toString()   // くだけた言葉づかい（です・ます、Sie・vous などを避ける。対応しない言語では無視される）
            val arr = JSONObject(http("$host/v2/translate", body, mapOf("Authorization" to "DeepL-Auth-Key $key"))).getJSONArray("translations")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val src = o.optString("detected_source_language").lowercase()
                if (src == target.substringBefore('-').lowercase()) continue // もともと表示言語の行
                tidy(o.optString("text")).takeIf { it.isNotEmpty() && it != chunk[i].trim() }?.let { out[chunk[i]] = it }
            }
        }
        return out
    }

    /** 生成 AI に渡す指示（行の配列を JSON で渡し、同じ数の訳の配列を JSON で受け取る）。 */
    /** 訳に添える曲の情報（版 158〜）：曲名・歌手・調とテンポ・各行を歌う秒数。 */
    class SongInfo(val title: String, val artist: String, val music: String?, val seconds: Map<String, Double>)
    private val songTl = ThreadLocal<SongInfo>()
    private val song: SongInfo get() = songTl.get() ?: SongInfo("", "", null, emptyMap())

    /**
     * 生成 AI に渡す指示（版 156〜）：直訳ではなく、訳詞として読める言葉にする。曲名・歌手を添え、曲全体（行の配列）を文脈として
     * 渡す。行の数と順番は保ち（再生に合わせて行の下に出すため）、長さも元の行に近づける。
     */
    /**
     * 言語ごとの言葉づかい（版 157〜）：歌詞の訳に丁寧語・敬語・改まった「あなた」は合わない。
     * 歌の中の「君／あなた」に当たる言葉は親しい形にし、語尾は話し言葉・歌の言葉にする（元の歌がもともと改まっている場合だけ合わせる）。
     */
    private fun register(target: String): String = when (target.substringBefore('-')) {
        "ja" -> "Write in Japanese lyric style: plain form only (常体, e.g. 〜だ, 〜る, 〜よ, 〜ね, or noun-ending 体言止め). Never use です/ます/でしょう/ございます or other polite or honorific forms, and avoid stiff written words."
        "ko" -> "Write in Korean lyric style with banmal / plain endings (e.g. -아/어, -지, -네, -야). Never use 합니다/해요 polite endings."
        "zh" -> "Write concise, poetic Chinese as in song lyrics. Use 你, never 您; no formal or bureaucratic wording."
        "de" -> "Use informal du (never Sie) and natural song-lyric German."
        "fr" -> "Use informal tu (never vous for a single person) and natural song-lyric French."
        "es" -> "Use informal tú (never usted) and natural song-lyric Spanish."
        "it" -> "Use informal tu (never Lei) and natural song-lyric Italian."
        "pt" -> "Use informal você/tu as in Brazilian song lyrics (never o senhor/a senhora)."
        "nl" -> "Use informal jij/je (never u)."
        "sv", "da", "nb", "no" -> "Use the everyday informal du/you form, as in song lyrics."
        "fi" -> "Use informal sinä (never Te)."
        "pl" -> "Use informal ty (never Pan/Pani)."
        "cs" -> "Use informal ty (never vy as a polite form)."
        "hu" -> "Use informal te (never ön/maga)."
        "ro" -> "Use informal tu (never dumneavoastră)."
        "ru" -> "Use informal ты (never Вы)."
        "uk" -> "Use informal ти (never Ви)."
        "el" -> "Use informal εσύ (never the polite plural)."
        "tr" -> "Use informal sen (never siz as a polite form)."
        "ar" -> "Use natural, poetic Arabic as in song lyrics; no formal honorifics."
        "he" -> "Use natural spoken Hebrew as in song lyrics; no formal register."
        "fa" -> "Use informal تو (never شما as a polite form)."
        "ur" -> "Use informal تم/تو as in song lyrics (never آپ)."
        "hi" -> "Use informal तुम/तू as in song lyrics (never आप)."
        "bn" -> "Use informal তুমি/তুই as in song lyrics (never আপনি)."
        "th" -> "Use lyric Thai without polite particles (never ครับ/ค่ะ/คะ) and with intimate pronouns (เธอ, ฉัน)."
        "vi" -> "Use intimate pronouns that fit the song (anh/em, tôi/em, mình) and lyric style; no formal politeness markers (ạ, quý vị)."
        "id", "ms" -> "Use informal aku/kamu (never Anda/saya as formal speech)."
        "fil", "tl" -> "Use natural Tagalog lyric style without po/opo."
        "sw" -> "Use natural, everyday Swahili as in song lyrics."
        else -> "Use the informal, intimate register of song lyrics; no polite or honorific forms."
    } + " Only keep a formal register if the original line itself is formal."

    private fun prompt(lines: List<String>, target: String): String {
        val lang = java.util.Locale.forLanguageTag(if (target == "zh") "zh-CN" else target).getDisplayLanguage(java.util.Locale.ENGLISH)
        val info = song
        val about = if (info.title.isNotBlank()) "The song is \"${info.title}\"" + (if (info.artist.isNotBlank()) " by ${info.artist}" else "") + ". " else ""
        // 曲の調・テンポ（雰囲気とリズム）
        val music = info.music?.let { "Music: $it. Let the mood and rhythm of the words match the music (e.g. a minor key or slow tempo calls for softer, more wistful words; a fast tempo for short, punchy phrases). " } ?: ""
        // 歌い手・作詞者の人物像（性別・一人称）
        // 版 160〜：人称と語尾は「この録音のオリジナルのリードボーカル」の性別で決める（作詞者・作曲者ではない）
        val voice = "Voice: choose first-person and second-person words and gendered sentence endings by the gender of the original lead vocalist " +
            "of this recording by " + (info.artist.ifBlank { "the artist" }) + " — not the lyricist or songwriter (for example, a song written by a man " +
            "but sung by a woman uses a woman's words)" + (if (target.startsWith("ja")) " (for Japanese: 私/あたし for a female singer, 僕/俺 for a male singer, with matching endings)" else "") +
            ". If you do not know the vocalist, infer from the lyrics; if still unclear, use neutral forms. Keep the same persona through the whole song. "
        // リズム：各行を歌う秒数
        val timed = info.seconds.isNotEmpty()
        val rhythm = if (timed) "Each input item gives the line and \"sec\", the seconds it is sung. Make each translation singable in that time: " +
            "about the same number of syllables (morae for Japanese) as the original, following its rhythm and stresses, and keep rhymes or repeated sounds where natural. "
            else "Keep each line about as short as the original and follow its rhythm. "
        val items = if (timed) JSONArray(lines.map { l -> JSONObject().put("line", l).apply { info.seconds[l]?.let { put("sec", Math.round(it * 10) / 10.0) } } })
            else JSONArray(lines)
        return "You are a lyricist translating song lyrics into $lang for display under each line while the song plays. $about$music" +
            "Read the whole song first and translate it as lyrics, not word for word: keep the imagery, emotion and the singer's voice, " +
            "follow the artist's known style and the song's story, keep pronouns, tone and repeated phrases consistent across the song, " +
            "and use poetic, natural $lang a native lyricist would write. " + rhythm + voice +
            register(target) + " " +
            "Write your own new translation: do not reuse or quote any existing translation, official localized version (such as a dubbed film version) or cover lyrics of this song, " +
            "and do not add symbols such as ♪. " +
            "Return exactly one translation per input item, in the same order. If an item is already in $lang, return an empty string for it. " +
            "No notes or explanations. Reply with a JSON array of strings only.\n" + items.toString()
    }

    /** 生成 AI の返事（JSON の配列。前後の ``` や説明文は除く）を行の訳に。 */
    private fun parseArray(text: String, lines: List<String>): Map<String, String> {
        val t = text.trim()
        val arr = JSONArray(t.substring(t.indexOf('[').coerceAtLeast(0), (t.lastIndexOf(']') + 1).takeIf { it > 0 } ?: t.length))
        val out = HashMap<String, String>()
        for (i in 0 until minOf(arr.length(), lines.size)) tidy(arr.optString(i)).takeIf { it.isNotEmpty() && it != lines[i].trim() }?.let { out[lines[i]] = it }
        return out
    }

    /** 訳の行の飾りを除く（頭の ♪・♫・「-」・「・」、前後の引用符）。 */
    fun tidy(s: String): String = s.trim().replace(Regex("""^[\s♪♫♬\-–—・*]+"""), "").replace(Regex("""[\s♪♫♬]+$"""), "")
        .removeSurrounding("\"").removeSurrounding("「", "」").trim()

    /** 丁寧語・敬体の行か（日本語：です・ます・ません…、韓国語：해요・습니다…）。 */
    fun polite(s: String, target: String): Boolean = when (target.substringBefore('-')) {
        "ja" -> Regex("""(です|ます|ません|でした|ました|でしょう|ましょう|ございます|ください)(よね|よ|ね|か|わ)?[。．.！!？?、…ー〜\s]*$""").containsMatchIn(s) ||
            Regex("""(です|ます|ません|でした|ました)[。、]""").containsMatchIn(s)
        "ko" -> Regex("""([가-힣]요|니다|니까)[.!?…~\s]*$""").containsMatchIn(s)
        else -> false
    }

    /**
     * 丁寧語の行が混ざったら、その行だけを生成 AI に常体へ直してもらう（数秒。生成 AI が無ければ、です・でした・でしょうだけ機械的に直す）。
     */
    private fun plainify(ctx: Context, out: Map<String, String>, target: String): Map<String, String> {
        val bad = out.filterValues { polite(it, target) }
        if (bad.isEmpty()) return out
        val fixed = HashMap(out)
        val keys = bad.keys.toList()
        val ja = target.startsWith("ja")
        val prompt = "Rewrite each song-lyric translation in the JSON array into the plain lyric style of " +
            (if (ja) "Japanese (常体: no です/ます/ません/でした/でしょう/ください; e.g. 〜だ, 〜ない, 〜た, 〜よ, 体言止め)" else "Korean (반말: no 해요/합니다 endings)") +
            ", keeping the meaning, the person words and the length. Reply with a JSON array of strings only, same order.\n" + JSONArray(keys.map { bad[it] }).toString()
        val arr = if (AiClient.available(ctx)) AiClient.array(AiClient.text(ctx, prompt, "translation style fix")) else null
        if (arr != null) for (i in keys.indices) tidy(arr.optString(i)).takeIf { it.isNotEmpty() && !polite(it, target) }?.let { fixed[keys[i]] = it }
        if (ja) for (k in keys) fixed[k]?.takeIf { polite(it, target) }?.let { v ->
            fixed[k] = v.replace(Regex("でしょう(?=[。！？!?、\\s]*$)"), "だろう").replace(Regex("でした(?=[。！？!?、\\s]*$)"), "だった").replace(Regex("です(?=[。！？!?、\\s]*$)"), "だ")
        }
        DiagLog.add("lyrics", "translation style fix: ${bad.size} polite lines, ${keys.count { fixed[it]?.let { v -> !polite(v, target) } == true }} fixed")
        return fixed
    }

    private fun claude(key: String, lines: List<String>, target: String): Map<String, String> {
        val body = JSONObject().put("model", CLAUDE_MODEL).put("max_tokens", 4096)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt(lines, target)))).toString()
        val res = JSONObject(http("https://api.anthropic.com/v1/messages", body, mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01")))
        val parts = res.getJSONArray("content")
        val text = (0 until parts.length()).map { parts.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
        return parseArray(text, lines)
    }

    /** OpenAI 互換の窓口（OpenAI・OpenRouter・Groq・DeepSeek・Mistral など。/chat/completions）。 */
    private fun openAi(base: String, key: String, model: String, lines: List<String>, target: String): Map<String, String> {
        val body = JSONObject().put("model", model).put("temperature", 0.6)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt(lines, target)))).toString()
        val res = JSONObject(http(base.trimEnd('/') + "/chat/completions", body, mapOf("Authorization" to "Bearer $key")))
        return parseArray(res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content"), lines)
    }

    private fun gemini(key: String, lines: List<String>, target: String): Map<String, String> {
        val prompt = prompt(lines, target)
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.6)
                .put("thinkingConfig", JSONObject().put("thinkingBudget", 0)))   // 考える時間を省く（訳は数秒で返る）
            .toString()
        fun call(model: String): JSONObject {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            return try { JSONObject(http(url, body, mapOf("x-goog-api-key" to key))) } catch (e: java.io.IOException) {
                // 考える時間の指定を受け付けないモデルなら、指定を外してもう一度
                if (e.message?.contains("HTTP 400") != true) throw e
                JSONObject(http(url, JSONObject(body).apply { getJSONObject("generationConfig").remove("thinkingConfig") }.toString(), mapOf("x-goog-api-key" to key)))
            }
        }
        // 上限（無料枠はモデルごと）に達したら、軽いモデル（Flash-Lite。枠が別で多い）で訳す
        val res = try { call("gemini-flash-latest") } catch (e: java.io.IOException) {
            if (e.message?.contains("HTTP 429") != true) throw e
            DiagLog.add("ai", "translation: Gemini Flash at its limit, trying Flash-Lite")
            call("gemini-flash-lite-latest")
        }
        val text = res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        return parseArray(text, lines)
    }

    /** MyMemory は 1 行ずつしか訳せないので、6 行ずつ同時に問い合わせる（40 行で 1 行ずつの 6 分の 1 の時間）。 */
    private suspend fun myMemory(lines: List<String>, target: String): Map<String, String> = kotlinx.coroutines.coroutineScope {
        val tgt = if (target == "zh") "zh-CN" else target
        val gate = kotlinx.coroutines.sync.Semaphore(6)
        val jobs = lines.map { t -> async(Dispatchers.IO) { gate.withPermit {
            val src = when (val sc = script(t)) { "latin" -> "en"; "zh" -> "zh-CN"; null -> return@withPermit null; else -> sc }
            if (src.substringBefore('-') == target.substringBefore('-')) return@withPermit null
            var q = t; while (q.toByteArray().size > 480) q = q.dropLast(1) // 1 回 500 バイトまで
            // 1 行の失敗で、ほかの行の訳まで捨てない（版195）
            val o = try { JSONObject(http("https://api.mymemory.translated.net/get?q=" + URLEncoder.encode(q, "UTF-8") + "&langpair=" + URLEncoder.encode("$src|$tgt", "UTF-8") + "&mt=1", null, emptyMap())) }
                catch (e: java.io.IOException) { if (e.message?.contains("HTTP 429") == true) throw e; return@withPermit null }
            if (o.optInt("responseStatus", 200) == 429) throw java.io.IOException("HTTP 429 MyMemory daily quota reached")
            // 翻訳メモリ（人が登録した訳。歌詞サイトの訳や吹き替え版の歌詞が混ざり、審査されていない）は使わず、機械翻訳の訳だけを使う
            val ms = o.optJSONArray("matches")
            val mt = (0 until (ms?.length() ?: 0)).map { ms!!.getJSONObject(it) }
                .firstOrNull { m -> m.optString("created-by").equals("MT!", true) || m.optString("created-by").contains("machine", true) || m.optInt("machine-translation", 0) == 1 }
                ?.optString("translation")
            mt?.let { tidy(it) }?.takeIf { it.isNotEmpty() && it != t.trim() && !it.startsWith("MYMEMORY WARNING") && '♪' !in it }?.let { t to it }
        } } }
        jobs.mapNotNull { it.await() }.toMap()
    }

    /** 最後に訳せなかったときの理由（歌詞の面に出す）。 */
    @Volatile var problem: String? = null

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inflight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Map<String, String>>>()
    private val partial = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /**
     * 行の文 → 訳（訳の要らない行は入らない）。版 156〜：
     *  - 覚え先は「行の文の集まり」と表示言語で決める（時刻を合わせ直しても訳し直さない）。同じ曲の同時の依頼は 1 つにまとめる
     *  - 生成 AI（訳詞らしい訳。数秒）と DeepL（直訳寄り。1 秒ほど）を同時に頼み、先に届いた DeepL をすぐ出して、
     *    生成 AI の訳が届いたら差し替える（onUpdate）。生成 AI が全部だめなら DeepL、それも無ければ MyMemory（6 行ずつ同時）
     *  - 曲を再生し始めた時点で先に頼んでおける（prefetch）。歌詞の面を開く前に訳ができていることが多い
     */
    suspend fun translate(ctx: Context, title: String?, artist: String?, lines: List<String>, onUpdate: (Map<String, String>) -> Unit = {},
                          music: String? = null, seconds: Map<String, Double> = emptyMap()): Map<String, String> {
        val target = I18n.lang
        val texts = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('\u0000') }.distinct().filterNot { sameAsTarget(it, target) }
        if (texts.isEmpty()) return emptyMap()
        val key = "v3/" + target + "/" + texts.joinToString("\n").hashCode() + "/" + providers(ctx).joinToString(",")
        synchronized(memo) { memo[key]?.let { return it } }
        partial[key]?.let(onUpdate)
        val job = inflight.computeIfAbsent(key) { scope.async { work(ctx.applicationContext, key, SongInfo(title.orEmpty(), artist.orEmpty(), music, seconds), texts, target) } }
        // 途中の訳（DeepL）が出たら知らせる
        val watcher = scope.launch { var shown: Map<String, String>? = null; while (true) { partial[key]?.let { if (it !== shown) { shown = it; onUpdate(it) } }; kotlinx.coroutines.delay(150) } }
        return try { job.await() } finally { watcher.cancel() }
    }

    /** 曲を再生し始めたときに、訳を先に頼んでおく（結果は覚えるだけ）。 */
    fun prefetch(ctx: Context, t: Track, lyrics: List<LyricLine>) { scope.launch { runCatching { translate(ctx, t, lyrics) } } }

    /** 曲の情報（調・テンポは端末内の曲だけ、各行の秒数は時刻付きの歌詞だけ）を添えて訳す。 */
    suspend fun translate(ctx: Context, t: Track, lyrics: List<LyricLine>, onUpdate: (Map<String, String>) -> Unit = {}): Map<String, String> {
        val music = kotlinx.coroutines.withContext(Dispatchers.IO) { MusicProfile.of(ctx, t) }?.describe()
        return translate(ctx, t.title, t.displayArtist, lyrics.map { it.text }, onUpdate, music, secondsOf(lyrics))
    }

    /** 各行を歌う秒数：次の行の始まりまで（最大 12 秒）。時刻の無い歌詞は空。 */
    fun secondsOf(lines: List<LyricLine>): Map<String, Double> {
        val timed = lines.filter { it.timeMs >= 0 }.sortedBy { it.timeMs }
        if (timed.size < 2) return emptyMap()
        val out = HashMap<String, Double>()
        for (i in 0 until timed.size - 1) {
            val txt = timed[i].text.trim(); if (txt.isEmpty() || txt.startsWith('\u0000') || txt in out) continue
            out[txt] = ((timed[i + 1].timeMs - timed[i].timeMs) / 1000.0).coerceIn(0.5, 12.0)
        }
        return out
    }

    private suspend fun work(ctx: Context, key: String, info: SongInfo, texts: List<String>, target: String): Map<String, String> = kotlinx.coroutines.coroutineScope {
        val t0 = System.currentTimeMillis()
        problem = null
        try {
            val llms = buildList<Pair<String, () -> Map<String, String>>> {
                get(ctx, "claude").takeIf { it.isNotEmpty() }?.let { k -> add("Claude" to { run { songTl.set(info); claude(k, texts, target) } }) }
                val ok = get(ctx, "openai"); val om = get(ctx, "openaiModel")
                if (ok.isNotEmpty() && om.isNotEmpty()) add(openAiName(ctx) to { run { songTl.set(info); openAi(get(ctx, "openaiUrl").ifEmpty { OPENAI_URL }, ok, om, texts, target) } })
                geminiKey(ctx).takeIf { it.isNotEmpty() }?.let { k -> add("Gemini" to { run { songTl.set(info); gemini(k, texts, target) } }) }
            }.filterNot { AiClient.blocked(ctx, if (it.first == "Claude" || it.first == "Gemini") it.first else "OpenAI") }
            // DeepL は生成 AI と同時に（早く出す用。生成 AI が無ければこれが最終）
            val fast = deeplKey(ctx).takeIf { it.isNotEmpty() && !AiClient.blocked(ctx, "DeepL") }?.let { k ->
                async { AiClient.attempt(ctx, "DeepL", "translation") { deepl(k, texts, target) }?.also {
                    DiagLog.add("lyrics", "translated ${it.size} of ${texts.size} lines into $target (DeepL, ${System.currentTimeMillis() - t0} ms)")
                    if (it.isNotEmpty()) partial[key] = it
                } }
            }
            // DeepL の鍵が無く生成 AI が 8 秒たっても返さない（混雑・時間切れ）ときは、MyMemory の訳を先に出しておく（版190）
            val started = java.util.concurrent.atomic.AtomicBoolean()
            val stopgap = if (fast == null && llms.isNotEmpty()) scope.async {
                kotlinx.coroutines.delay(8_000); started.set(true)
                AiClient.attempt(ctx, "MyMemory", "translation") { kotlinx.coroutines.runBlocking { myMemory(texts, target) } }.orEmpty().also { if (it.isNotEmpty() && inflight.containsKey(key)) partial[key] = it }
            } else null
            for ((name, run) in llms) {
                val out = AiClient.attempt(ctx, if (name == "Claude" || name == "Gemini") name else "OpenAI", "translation", run)?.takeIf { it.isNotEmpty() }
                    ?.let { plainify(ctx, it, target) } ?: continue
                DiagLog.add("lyrics", "translated ${out.size} of ${texts.size} lines into $target ($name, ${System.currentTimeMillis() - t0} ms)")
                synchronized(memo) { memo[key] = out }
                stopgap?.cancel()
                return@coroutineScope out
            }
            fast?.await()?.takeIf { it.isNotEmpty() }?.let { plainify(ctx, it, target) }?.let { synchronized(memo) { memo[key] = it }; return@coroutineScope it }
            val wait = started.get(); if (!wait) stopgap?.cancel()
            val mm = (if (wait && stopgap != null) stopgap.await()
                else AiClient.attempt(ctx, "MyMemory", "translation") { kotlinx.coroutines.runBlocking { myMemory(texts, target) } }.orEmpty()).let { plainify(ctx, it, target) }
            DiagLog.add("lyrics", "translated ${mm.size} of ${texts.size} lines into $target (MyMemory, ${System.currentTimeMillis() - t0} ms)")
            if (mm.isNotEmpty()) synchronized(memo) { memo[key] = mm }
            else problem = listOf("DeepL", "Claude", "OpenAI", "Gemini", "MyMemory").mapNotNull { n -> AiClient.status(ctx, n)?.let { "$n: $it" } }
                .joinToString("\n").ifEmpty { I18n.tr("No translation service answered. See Log for details.") }
            mm
        } finally { inflight.remove(key); partial.remove(key) }
    }
}
