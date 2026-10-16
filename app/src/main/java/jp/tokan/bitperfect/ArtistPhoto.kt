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
    private val mem = object : LruCache<String, Bitmap>(12 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val missing = java.util.Collections.synchronizedSet(HashSet<String>())
    private var last = 0L

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("artist_photos", true)
    fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("artist_photos", on).apply()

    private fun key(name: String) = MessageDigest.getInstance("SHA-1").digest(name.trim().lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
    private fun dir(ctx: Context) = File(ctx.cacheDir, "artists").apply { mkdirs() }

    /** 写真（無ければ null）。px＝表示の大きさの目安。 */
    fun get(ctx: Context, name: String, px: Int): Bitmap? {
        if (name.isBlank() || name == Track.UNKNOWN_ARTIST || !enabled(ctx)) return null
        val k = key(name)
        mem.get("$px:$k")?.let { return it }
        if (k in missing) return null
        val f = File(dir(ctx), "$k.jpg"); val none = File(dir(ctx), "$k.none")
        if (none.exists() && System.currentTimeMillis() - none.lastModified() < 30L * 24 * 3600 * 1000) { missing += k; return null }
        if (!f.exists()) {
            val bytes = runCatching { fetch(ctx, name) }.getOrNull()
            if (bytes == null) { runCatching { none.writeText("") }; missing += k; return null }
            f.writeBytes(bytes)
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= px) s *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })?.also { mem.put("$px:$k", it) }
    }

    private fun fetch(ctx: Context, name: String): ByteArray? {
        synchronized(this) { val w = last + 150 - System.currentTimeMillis(); if (w > 0) Thread.sleep(w); last = System.currentTimeMillis() } // 混み合わないよう間隔をあける
        val names = CoverMatch.artistNames(name, NameRules.load(ctx))
        val j = json("https://api.deezer.com/search/artist?q=${URLEncoder.encode(name, "UTF-8")}&limit=5") ?: return null
        val arr = j.optJSONArray("data") ?: return null
        for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            if (!CoverMatch.artistOk(a.optString("name"), names)) continue
            val url = a.optString("picture_xl").ifEmpty { a.optString("picture_big") }
            // 写真の無いアーティストは決まった「人の形」の画像（URL の途中が空）なので使わない
            if (url.isEmpty() || url.contains("/artist//")) return null
            return download(url)
        }
        return null
    }

    private fun open(url: String): HttpURLConnection {
        Lan.require(url)
        return (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "TokanPlayer/1.1") }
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
    fun forgetMissing(ctx: Context) { missing.clear(); dir(ctx).listFiles { f -> f.name.endsWith(".none") }?.forEach { it.delete() } }
}

/** アーティストの丸い写真。無ければ頭文字。 */
@Composable
fun ArtistAvatar(name: String, modifier: Modifier, px: Int = 160, letterSize: TextUnit = TextUnit.Unspecified) {
    val ctx = LocalContext.current
    val bm by produceState<Bitmap?>(null, name, px) { value = withContext(Dispatchers.IO) { ArtistPhotos.get(ctx, name, px) } }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val b = bm
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else androidx.compose.material3.Text(name.take(1), style = MaterialTheme.typography.titleMedium, fontSize = letterSize, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}
