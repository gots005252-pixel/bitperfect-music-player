package jp.tokan.bitperfect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * アーティストの写真。Deezer（登録不要・無料、https）でアーティスト名を探し、名前が一致する人の写真だけを使う。
 * 送るのはアーティスト名だけ。一度取った写真は端末内（アプリのキャッシュ）に置き、次からは通信しない。
 * 設定でオフにできる。
 */
object ArtistPhotos {
    private val mem = object : LruCache<String, Bitmap>(32 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val missing = java.util.Collections.synchronizedSet(HashSet<String>())
    private var last = 0L

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("artist_photos", true)
    fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("artist_photos", on).apply()

    private fun key(name: String) = MessageDigest.getInstance("SHA-1").digest(name.trim().lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
    private fun dir(ctx: Context) = File(ctx.cacheDir, "artists").apply { mkdirs() }
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** すでに読み込んである写真（すぐ表示できるもの）。 */
    fun peek(name: String, px: Int): Bitmap? = if (name.isBlank()) null else mem.get("$px:${key(name)}")

    /** 写真（無ければ null）。px＝表示の大きさの目安。同じ人を同時に取りに行かない。 */
    fun get(ctx: Context, name: String, px: Int): Bitmap? {
        if (name.isBlank() || name == Track.UNKNOWN_ARTIST || !enabled(ctx)) return null
        val k = key(name)
        mem.get("$px:$k")?.let { return it }
        if (k in missing) return null
        synchronized(locks.getOrPut(k) { Any() }) {
            mem.get("$px:$k")?.let { return it }
            val f = File(dir(ctx), "$k.jpg"); val none = File(dir(ctx), "$k.none3")
            if (!f.exists()) {
                if (none.exists() && System.currentTimeMillis() - none.lastModified() < 14L * 24 * 3600 * 1000) { missing += k; return null }
                val bytes = runCatching { fetch(ctx, name) }.getOrNull()
                if (bytes == null) { runCatching { none.writeText("") }; missing += k; return null }
                f.writeBytes(bytes)
            }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= px) s *= 2
            return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })?.also { mem.put("$px:$k", it) }
        }
    }

    /** ライブラリを読んだ後、裏で全アーティストの写真を先に取っておく（一覧を開いたときにすぐ出るように）。 */
    @Volatile private var prefetching: Thread? = null
    fun prefetch(ctx: Context, names: List<String>) {
        if (!enabled(ctx) || prefetching?.isAlive == true) return
        val app = ctx.applicationContext
        prefetching = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            for (n in names) { if (!enabled(app)) break; runCatching { get(app, n, 160) } }
        }.apply { isDaemon = true; start() }
    }

    /**
     * 写真を探す：
     *  1. Deezer でその名前を探し、名前が一致する人のうち、写真があってファン数の最も多い人（重複した登録を避ける）
     *  2. 見つからなければ、MusicBrainz の別名（ローマ字・漢字など）でも Deezer を探す
     *  3. それでも無ければ、Wikipedia（Wikidata）に登録された写真（長く活動する著名なアーティストはほぼある）
     */
    private fun fetch(ctx: Context, name: String): ByteArray? {
        val rules = NameRules.load(ctx)
        deezer(name, CoverMatch.artistNames(name, rules))?.let { return download(it) }
        val aliases = runCatching { CoverArt.aliases(name) }.getOrDefault(emptyList())
        if (aliases.isNotEmpty()) {
            val names = CoverMatch.artistNames(name, rules, aliases)
            for (a in aliases.filter { it != name }.sortedBy { if (it.any { c -> c.code > 0x2E80 }) 1 else 0 }.take(3)) deezer(a, names)?.let { return download(it) }
        }
        wikidata(name)?.let { return download(it) }
        wikipedia(name)?.let { return download(it) }
        return null
    }

    private fun deezer(query: String, names: Collection<String>): String? {
        CoverArt.throttle("deezer", 200)
        val arr = CoverArt.json("https://api.deezer.com/search/artist?q=${URLEncoder.encode(query, "UTF-8")}&limit=10")?.optJSONArray("data") ?: return null
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { CoverMatch.artistOk(it.optString("name"), names) }
            .map { it.optInt("nb_fan") to it.optString("picture_xl").ifEmpty { it.optString("picture_big") } }
            // 写真の無い人は決まった「人の形」の画像（URL の途中が空）なので除く
            .filter { (_, u) -> u.isNotEmpty() && !u.contains("/artist//") }
            .maxByOrNull { it.first }?.second
    }

    /** Wikidata に登録された写真（MusicBrainz から Wikidata をたどる）。無ければ公式サイトの紹介画像。 */
    private fun wikidata(name: String): String? {
        val id = CoverArt.mbid(name) ?: return null
        CoverArt.throttle("mb", 1100)
        val rels = CoverArt.json("https://musicbrainz.org/ws/2/artist/$id?inc=url-rels&fmt=json")?.optJSONArray("relations") ?: return null
        val q = (0 until rels.length()).map { rels.getJSONObject(it) }.firstOrNull { it.optString("type") == "wikidata" }
            ?.optJSONObject("url")?.optString("resource")?.substringAfterLast('/')?.takeIf { it.startsWith("Q") } ?: return null
        return photoOf(entity(q) ?: return null)
    }

    private fun entity(q: String): JSONObject? = CoverArt.json("https://www.wikidata.org/wiki/Special:EntityData/$q.json")?.optJSONObject("entities")?.optJSONObject(q)

    private fun claim(e: JSONObject, p: String): String? =
        e.optJSONObject("claims")?.optJSONArray(p)?.optJSONObject(0)?.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.opt("value")?.toString()

    /** Wikidata の項目から：写真（P18）→ 無ければ公式サイト（P856）の紹介画像。 */
    private fun photoOf(e: JSONObject): String? {
        claim(e, "P18")?.let { file ->
            return "https://commons.wikimedia.org/wiki/Special:FilePath/" + URLEncoder.encode(file.replace(' ', '_'), "UTF-8").replace("+", "%20") + "?width=600"
        }
        claim(e, "P856")?.let { site -> runCatching { ogImage(site) }.getOrNull()?.let { return it } }
        return null
    }

    /**
     * Wikipedia（日本語→英語）でその名前の記事を探し、音楽のアーティストの記事（Wikidata に MusicBrainz の ID がある）なら
     * その写真を使う。同名の別の記事（「Queen」なら女王など）は使わない。曖昧さ回避の記事なら「（歌手）」「（バンド）」なども試す。
     */
    private fun wikipedia(name: String): String? {
        for ((lang, suffixes) in listOf("ja" to listOf("", " (歌手)", " (バンド)", " (ミュージシャン)", " (音楽グループ)"), "en" to listOf("", " (band)", " (singer)", " (musician)"))) {
            for (sfx in suffixes) {
                CoverArt.throttle("wiki", 200)
                val t = URLEncoder.encode(name + sfx, "UTF-8")
                val pages = CoverArt.json("https://$lang.wikipedia.org/w/api.php?action=query&format=json&redirects=1&prop=pageprops|pageimages&piprop=original&titles=$t")
                    ?.optJSONObject("query")?.optJSONObject("pages") ?: continue
                val page = pages.keys().asSequence().map { pages.getJSONObject(it) }.firstOrNull { !it.has("missing") } ?: continue
                val props = page.optJSONObject("pageprops")
                if (props?.has("disambiguation") == true) continue // 曖昧さ回避 → 次の候補名へ
                val q = props?.optString("wikibase_item")?.takeIf { it.startsWith("Q") } ?: continue
                val e = entity(q) ?: continue
                if (e.optJSONObject("claims")?.has("P434") != true) continue // 音楽のアーティストではない
                photoOf(e)?.let { return it }
                page.optJSONObject("original")?.optString("source")?.takeIf { it.isNotEmpty() }?.let { return it }
                return null // アーティストの記事だが写真が無い
            }
        }
        return null
    }

    /** ページの紹介画像（og:image）。 */
    private fun ogImage(site: String): String? {
        val c = open(site)
        val html = try {
            if (c.responseCode != 200) return null
            val b = c.inputStream.use { inp -> val buf = ByteArray(512 * 1024); var n = 0; while (n < buf.size) { val k = inp.read(buf, n, buf.size - n); if (k <= 0) break; n += k }; String(buf, 0, n, Charsets.UTF_8) }
            b
        } finally { c.disconnect() }
        val m = Regex("<meta[^>]+(?:property|name)=[\"']og:image(?::url)?[\"'][^>]*content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(html)
            ?: Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]*(?:property|name)=[\"']og:image[\"']", RegexOption.IGNORE_CASE).find(html) ?: return null
        val u = java.net.URI(site).resolve(m.groupValues[1].replace("&amp;", "&")).toString()
        return u.takeIf { it.startsWith("https://") }
    }

    private fun open(url: String): HttpURLConnection {
        Lan.require(url)
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TokanPlayer/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )")
        }
    }

    private fun json(url: String): JSONObject? {
        val c = open(url)
        return try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().readText()) else null } finally { c.disconnect() }
    }

    private fun download(url: String): ByteArray? {
        val c = open(url)
        return try { if (c.responseCode == 200) c.inputStream.use { it.readBytes() }.takeIf { it.size < 4 * 1024 * 1024 } else null } finally { c.disconnect() }
    }

    /** 覚えている「写真なし」を忘れる（設定を入れ直したときなど）。 */
    fun forgetMissing(ctx: Context) { missing.clear(); dir(ctx).listFiles { f -> f.name.contains(".none") }?.forEach { it.delete() } }
}

/** アーティストの丸い写真。無ければそのアーティストのアルバムのジャケット、それも無ければ頭文字。 */
@Composable
fun ArtistAvatar(name: String, modifier: Modifier, px: Int = 160, letterSize: TextUnit = TextUnit.Unspecified, albums: List<Album> = emptyList()) {
    val ctx = LocalContext.current
    // 読み込み済みならすぐ表示（頭文字がちらつかない）
    val bm by produceState(ArtistPhotos.peek(name, px) ?: albums.firstNotNullOfOrNull { Library.peekArt(it.id, it.tracks.firstOrNull()?.uri, 320) }, name, px, Library.artGen) {
        val photo = withContext(Dispatchers.IO) { ArtistPhotos.get(ctx, name, px) }
        value = photo ?: value ?: withContext(Dispatchers.IO) {
            albums.take(6).firstNotNullOfOrNull { a -> Library.albumArt(ctx, a.id, a.tracks.firstOrNull()?.uri, 320) }
        }
    }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val b = bm
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else androidx.compose.material3.Text(name.take(1), style = MaterialTheme.typography.titleMedium, fontSize = letterSize, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}
