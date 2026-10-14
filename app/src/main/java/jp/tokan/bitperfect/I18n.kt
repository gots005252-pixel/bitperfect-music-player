package jp.tokan.bitperfect

import android.content.Context
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import java.util.Locale

/**
 * 表示言語。"system"（端末に合わせる）/ "en" / "ja"。選んだ値は保存する。
 * 画面の文字は英語で書き、日本語のときは下の対訳表で置き換える（Text が自動で行う）。
 */
object I18n {
    /** 選べる言語（コード → その言語での名前）。 */
    val languages = listOf(
        "en" to "English", "zh" to "中文（简体）", "zh-TW" to "中文（繁體）", "hi" to "हिन्दी", "es" to "Español",
        "ar" to "العربية", "fr" to "Français", "bn" to "বাংলা", "pt" to "Português", "ru" to "Русский",
        "ur" to "اردو", "id" to "Bahasa Indonesia", "de" to "Deutsch", "ja" to "日本語", "sw" to "Kiswahili",
        "tr" to "Türkçe", "vi" to "Tiếng Việt", "ko" to "한국어", "it" to "Italiano", "th" to "ไทย",
        "fa" to "فارسی", "pl" to "Polski", "uk" to "Українська", "ms" to "Bahasa Melayu", "fil" to "Filipino",
        "nl" to "Nederlands", "ro" to "Română", "el" to "Ελληνικά", "hu" to "Magyar", "cs" to "Čeština",
        "sv" to "Svenska", "he" to "עברית", "da" to "Dansk", "fi" to "Suomi", "nb" to "Norsk",
    )

    /** 言語選択の分類（地域別・8 分類）。 */
    val languageGroups: List<Pair<String, List<String>>> = listOf(
        "Western Europe" to listOf("en", "fr", "de", "nl", "es", "pt", "it"),
        "Northern Europe" to listOf("sv", "da", "nb", "fi"),
        "Central & Eastern Europe" to listOf("pl", "cs", "hu", "ro", "el", "ru", "uk"),
        "Middle East" to listOf("ar", "fa", "he", "tr"),
        "Africa" to listOf("sw"),
        "South Asia" to listOf("hi", "bn", "ur"),
        "Southeast Asia" to listOf("id", "ms", "vi", "th", "fil"),
        "East Asia" to listOf("ja", "zh", "zh-TW", "ko"),
    )

    /** 右から左に書く言語（画面の並びも左右反転）。 */
    val rtl: Boolean get() = lang in setOf("ar", "fa", "he", "ur")

    var mode by mutableStateOf("system")
        private set
    private var prefs: android.content.SharedPreferences? = null
    private var table: Map<String, Map<String, String>> = emptyMap()

    /** 実際に使う言語。「端末に合わせる」で端末の言語が一覧になければ英語。 */
    val lang: String get() = if (mode != "system") mode else systemLang()

    /** 端末の言語を一覧のコードに合わせる（古い言語コードや繁体字の判定も含む）。 */
    private fun systemLang(): String {
        val l = Locale.getDefault()
        val code = when (val c = l.language) {
            "iw" -> "he"; "in" -> "id"; "no", "nn" -> "nb"; "tl" -> "fil"
            "zh" -> if (l.script == "Hant" || l.country in setOf("TW", "HK", "MO")) "zh-TW" else "zh"
            else -> c
        }
        return code.takeIf { c -> languages.any { it.first == c } } ?: "en"
    }

    fun locale(): Locale = Locale.forLanguageTag(when (lang) { "zh" -> "zh-CN"; else -> lang })

    fun init(ctx: Context) {
        if (prefs != null) return
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        mode = prefs?.getString("language", "system") ?: "system"
        // 対訳表（assets/i18n.json：言語 → 英語の文 → 訳）
        table = try {
            val root = org.json.JSONObject(ctx.assets.open("i18n.json").bufferedReader().use { it.readText() })
            root.keys().asSequence().associateWith { l ->
                val o = root.getJSONObject(l)
                o.keys().asSequence().associateWith { k -> o.getString(k) }
            }
        } catch (_: Exception) { emptyMap() }
    }

    fun choose(m: String) {
        mode = m
        prefs?.edit()?.putString("language", m)?.apply()
        Podcasts.followLanguage(lang) // ポッドキャストの地域・検索言語も合わせる
    }

    fun tr(s: String): String = if (lang == "en") s else table[lang]?.get(s) ?: s

    /** "{0}" "{1}" を埋める訳文。 */
    fun f(template: String, vararg args: Any): String {
        var r = tr(template)
        args.forEachIndexed { i, a -> r = r.replace("{$i}", a.toString()) }
        return r
    }
}

fun tr(s: String) = I18n.tr(s)

/** 文字表示（選んだ言語へ自動で置き換える）。material3 の Text と同じ使い方。 */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle = LocalTextStyle.current,
) = androidx.compose.material3.Text(
    I18n.tr(text), modifier = modifier, color = color, fontSize = fontSize, fontWeight = fontWeight,
    textAlign = textAlign, overflow = overflow, maxLines = maxLines, style = style,
)

/** "1 song" / "12 songs" を選んだ言語で。 */
fun countLabel(n: Int, noun: String): String {
    val forms: Map<String, Pair<String, String>> = when (I18n.lang) {
        "ja" -> mapOf("song" to ("曲" to "曲"), "album" to ("枚" to "枚"), "server" to ("台" to "台"), "item" to ("件" to "件"), "episode" to ("エピソード" to "エピソード"))
        "es" -> mapOf("song" to ("canción" to "canciones"), "album" to ("álbum" to "álbumes"), "server" to ("servidor" to "servidores"), "item" to ("elemento" to "elementos"), "episode" to ("episodio" to "episodios"))
        "fr" -> mapOf("song" to ("titre" to "titres"), "album" to ("album" to "albums"), "server" to ("serveur" to "serveurs"), "item" to ("élément" to "éléments"), "episode" to ("épisode" to "épisodes"))
        "de" -> mapOf("song" to ("Titel" to "Titel"), "album" to ("Album" to "Alben"), "server" to ("Server" to "Server"), "item" to ("Eintrag" to "Einträge"), "episode" to ("Folge" to "Folgen"))
        "pt" -> mapOf("song" to ("música" to "músicas"), "album" to ("álbum" to "álbuns"), "server" to ("servidor" to "servidores"), "item" to ("item" to "itens"), "episode" to ("episódio" to "episódios"))
        "it" -> mapOf("song" to ("brano" to "brani"), "album" to ("album" to "album"), "server" to ("server" to "server"), "item" to ("elemento" to "elementi"), "episode" to ("episodio" to "episodi"))
        "zh" -> mapOf("song" to ("首" to "首"), "album" to ("张专辑" to "张专辑"), "server" to ("台服务器" to "台服务器"), "item" to ("项" to "项"), "episode" to ("集" to "集"))
        "ko" -> mapOf("song" to ("곡" to "곡"), "album" to ("개 앨범" to "개 앨범"), "server" to ("대 서버" to "대 서버"), "item" to ("개" to "개"), "episode" to ("개 에피소드" to "개 에피소드"))
        else -> mapOf("song" to ("song" to "songs"), "album" to ("album" to "albums"), "server" to ("server" to "servers"), "item" to ("item" to "items"), "episode" to ("episode" to "episodes"))
    }
    // 個別の語形を用意していない言語は「見出し: 数」で表す（複数形の規則が複雑な言語でも誤らない）
    if (I18n.lang !in setOf("en", "ja", "es", "fr", "de", "pt", "it", "zh", "ko")) {
        val heading = when (noun) { "song" -> "Songs"; "album" -> "Albums"; "server" -> "Servers"; "item" -> "Items"; "episode" -> "Episodes"; else -> noun }
        return I18n.tr(heading) + ": " + n
    }
    val (one, many) = forms[noun] ?: (noun to "${noun}s")
    val w = if (n == 1) one else many
    return if (I18n.lang == "ko") "$n$w" else "$n $w"
}

/** 出力経路の表示（エンジンは英語で持ち、表示時に訳す）。 */
fun routeLabel(r: String): String {
    if (I18n.lang == "en") return r
    var x = r
    listOf("Bluetooth (via system)", "Phone speaker", "Via system mixer", "No output device", "Unsupported format", "Loading").forEach { x = x.replace(it, I18n.tr(it)) }
    x = x.replace(Regex("^(DAC|BT) direct"), "$1 " + I18n.tr("direct"))
        .replace(" · original file", " · " + I18n.tr("original file")).replace(" · decoded WAV", " · " + I18n.tr("decoded WAV"))
        .replace(Regex("^Cannot play on (.+)$")) { I18n.tr("Cannot play") + ": " + it.groupValues[1] }
        .replace(Regex("^Cannot play$"), I18n.tr("Cannot play"))
    return x
}
