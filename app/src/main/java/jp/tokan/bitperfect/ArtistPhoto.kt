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
            val f = File(dir(ctx), "$k.jpg"); val none = File(dir(ctx), "$k.none2")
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

    /** Wikidata に登録された写真（MusicBrainz から Wikidata をたどる）。 */
    private fun wikidata(name: String): String? {
        val id = CoverArt.mbid(name) ?: return null
        CoverArt.throttle("mb", 1100)
        val rels = CoverArt.json("https://musicbrainz.org/ws/2/artist/$id?inc=url-rels&fmt=json")?.optJSONArray("relations") ?: return null
        val q = (0 until rels.length()).map { rels.getJSONObject(it) }.firstOrNull { it.optString("type") == "wikidata" }
            ?.optJSONObject("url")?.optString("resource")?.substringAfterLast('/')?.takeIf { it.startsWith("Q") } ?: return null
        val e = CoverArt.json("https://www.wikidata.org/wiki/Special:EntityData/$q.json")?.optJSONObject("entities")?.optJSONObject(q) ?: return null
        val file = e.optJSONObject("claims")?.optJSONArray("P18")?.optJSONObject(0)?.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optString("value") ?: return null
        return "https://commons.wikimedia.org/wiki/Special:FilePath/" + URLEncoder.encode(file.replace(' ', '_'), "UTF-8").replace("+", "%20") + "?width=600"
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
    fun forgetMissing(ctx: Context) { missing.clear(); dir(ctx).listFiles { f -> f.name.endsWith(".none") || f.name.endsWith(".none2") }?.forEach { it.delete() } }
}

/** アーティストの丸い写真。無ければ頭文字。 */
@Composable
fun ArtistAvatar(name: String, modifier: Modifier, px: Int = 160, letterSize: TextUnit = TextUnit.Unspecified) {
    val ctx = LocalContext.current
    // 読み込み済みならすぐ表示（頭文字がちらつかない）
    val bm by produceState(ArtistPhotos.peek(name, px), name, px) { if (value == null) value = withContext(Dispatchers.IO) { ArtistPhotos.get(ctx, name, px) } }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val b = bm
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else androidx.compose.material3.Text(name.take(1), style = MaterialTheme.typography.titleMedium, fontSize = letterSize, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}
