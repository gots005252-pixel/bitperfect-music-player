package jp.tokan.bitperfect

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 利用者が歌詞の文を渡す手段（LRCLIB に無い曲用）。アプリはサイトから歌詞を自動で取り出さない：
 *  - 貼り付け：利用者がコピーした文（どこからでも）
 *  - Genius で探す：曲のページをブラウザで開くところまで。歌詞は利用者がコピーして戻り、貼り付ける。
 *    Genius の API は歌詞の本文を返さない（曲の情報とページの URL だけ）。API の鍵（GitHub のリポジトリの秘密
 *    GENIUS_ACCESS_TOKEN）があれば曲のページを直接開き、無ければ Genius の検索結果を開く
 *  - 写真：歌詞カード（持っている CD）の写真を端末内の文字認識（ML Kit 日本語）で読む
 * 時刻は付いていないので、端末内の曲なら LyricsStore.align が曲の歌声から時刻を付ける。
 */
object LyricsInput {
    fun clipboard(ctx: Context): String? = runCatching {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip ?: return null
        (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).coerceToText(ctx)?.toString().orEmpty() }.trim().ifEmpty { null }
    }.getOrNull()

    /**
     * 貼り付け・写真の文を歌詞として整える（時刻付きの LRC はそのまま）：Genius などのページから一緒にコピーされやすい
     * 節の見出し（[Chorus]・[サビ] など）、「Embed」「You might also like」「Contributors」などの飾りの行を除き、
     * 3 行以上続く空行を 1 行にする。
     */
    fun clean(text: String): String {
        if (Lrc.isSynced(text)) return text
        val junk = Regex("""(?i)^(you might also like|\d+\s*contributors?.*|translations?|embed|see .* live|get tickets.*|.*lyrics)$""")
        // 角かっこの行は見出しとみなす。丸かっこの行は合いの手の歌詞のことも多いので、見出しの言葉のときだけ除く（版195）
        val header = Regex("""^[\[［【][^\]］】]{1,40}[\]］】]$|(?i)^[(（]\s*(verse|chorus|pre-?chorus|bridge|intro|outro|hook|refrain|interlude|サビ|大サビ|間奏|前奏|後奏|[A-DＡ-Ｄ]メロ)[^)）]{0,20}[)）]$""")
        val out = text.replace("\r\n", "\n").replace('\r', '\n').lines().map { it.trim().replace(Regex("""\d*\s*Embed$"""), "").trim() }
            .filterNot { header.matches(it) || junk.matches(it) }
        return out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
    }

    /** 写真を文字認識に向く大きさ（長い辺 2,400 px まで）で読む。 */
    fun decode(ctx: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2400) sample *= 2
        return ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }

    private fun query(t: Track): String {
        val title = t.title?.trim().orEmpty().ifEmpty { t.displayTitle }
        val artist = t.artist?.takeIf { it.isNotBlank() && it != Track.UNKNOWN_ARTIST }.orEmpty()
        return "$title $artist".trim()
    }

    /** Genius API で曲のページを探す（鍵が無い・見つからないときは null）。 */
    private fun geniusPage(t: Track): String? {
        val token = BuildConfig.GENIUS_TOKEN.takeIf { it.isNotBlank() } ?: return null
        val url = "https://api.genius.com/search?q=" + URLEncoder.encode(query(t), "UTF-8")
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 12000
            setRequestProperty("Authorization", "Bearer $token"); setRequestProperty("User-Agent", "Tuneingam/1.1")
        }
        try {
            if (c.responseCode != 200) { DiagLog.add("lyrics", "Genius search: HTTP ${c.responseCode}"); return null }
            val hits = JSONObject(c.inputStream.bufferedReader().readText()).optJSONObject("response")?.optJSONArray("hits") ?: return null
            val want = norm(t.title?.trim().orEmpty().ifEmpty { t.displayTitle })
            val artist = norm(t.artist.orEmpty())
            var first: String? = null
            for (i in 0 until hits.length()) {
                val r = hits.getJSONObject(i).optJSONObject("result") ?: continue
                val u = r.optString("url").takeIf { it.startsWith("https://") } ?: continue
                if (first == null) first = u
                val ti = norm(r.optString("title")); val ar = norm(r.optJSONObject("primary_artist")?.optString("name").orEmpty())
                if (want.isNotEmpty() && (ti.contains(want) || want.contains(ti)) && (artist.isEmpty() || ar.contains(artist) || artist.contains(ar))) return u
            }
            DiagLog.add("lyrics", "Genius search: ${hits.length()} hits, no exact match")
            return first
        } finally { c.disconnect() }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[\\s\\p{Punct}「」『』・〜～ー—–'’\"]+"), "")

    /** 曲の Genius のページ（無ければ Genius の検索）をブラウザで開く。 */
    suspend fun openGenius(ctx: Context, t: Track) {
        val page = withContext(Dispatchers.IO) { runCatching { geniusPage(t) }.onFailure { DiagLog.add("lyrics", "Genius search failed: ${it.message}") }.getOrNull() }
        val url = page ?: ("https://genius.com/search?q=" + URLEncoder.encode(query(t), "UTF-8"))
        DiagLog.add("lyrics", "open Genius: ${if (page != null) "song page" else "search"}")
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
