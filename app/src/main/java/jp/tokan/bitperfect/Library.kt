package jp.tokan.bitperfect

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale

/** 1曲。タグが無い項目は null（表示時にファイル名や「不明な〜」で補う）。 */
data class Track(
    val uri: Uri,
    val fileName: String,
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val albumId: Long = 0,
    val trackNo: Int = 0,
    val discNo: Int = 0,
    val year: Int = 0,
    val folder: String = "",
    val durationMs: Long = 0,
    val artUrl: String? = null,           // DLNA などネットワークの曲のジャケット URL
    val podcast: Boolean = false,         // ポッドキャストのエピソード（再生位置を記憶・曲全体の解析はしない）
    val live: Boolean = false,            // ネットラジオ（終わりのない生放送。シーク・曲全体の解析はしない）
    val bitrate: Int = 0,                 // ビットレート（bps、分からなければ 0）
    val bits: Int = 0,                    // 量子化ビット数（分からなければ 0）
    val sampleRate: Int = 0,              // 標本化周波数（Hz、分からなければ 0）
    val genre: String? = null,            // ジャンル（Android 11 から）
    val added: Long = 0,                  // 端末に入った日時（秒）
) {
    val isRemote: Boolean get() = uri.scheme == "http" || uri.scheme == "https"
    val displayTitle: String get() = title ?: fileName.substringBeforeLast('.')
    val displayArtist: String get() = artist ?: albumArtist ?: UNKNOWN_ARTIST
    val displayAlbum: String get() = album ?: UNKNOWN_ALBUM
    val groupArtist: String get() = albumArtist ?: artist ?: UNKNOWN_ARTIST
    val subtitle: String get() = "$displayArtist — $displayAlbum"
    val ext: String get() = fileName.substringAfterLast('.', "").uppercase()
    /** 圧縮で音を間引く形式か（MP3・AAC など。M4A はビットレートが高ければ ALAC とみなす）。 */
    val lossy: Boolean get() = when (ext) {
        "MP3", "AAC", "OGG", "OPUS", "WMA" -> true
        "M4A", "MP4" -> bitrate in 1..499_999
        else -> false
    }
    /** 一覧に出す形式（例「FLAC 24bit」「MP3」）と、ビットレート（例「912kbps」）。 */
    val formatLabel: String get() = listOfNotNull(ext.ifEmpty { null }, if (!lossy && bits > 0) "${bits}bit" else null).joinToString(" ")
    val bitrateLabel: String get() = if (bitrate > 0) "${(bitrate + 500) / 1000}kbps" else ""

    companion object {
        const val UNKNOWN_ARTIST = "Unknown artist"
        const val UNKNOWN_ALBUM = "Unknown album"
    }
}

data class Album(val id: Long, val title: String, val artist: String, val year: Int, val tracks: List<Track>)
data class Artist(val name: String, val albums: List<Album>) {
    val trackCount: Int get() = albums.sumOf { it.tracks.size }
    val tracks: List<Track> get() = albums.flatMap { it.tracks }
}
data class Folder(val path: String, val tracks: List<Track>) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
}
data class Playlist(val id: Long, val name: String, val uris: List<Uri>)

object Library {
    /** 日本語の読み順に近い並べ替え。 */
    private val collator: Collator = Collator.getInstance(Locale.JAPANESE).apply { strength = Collator.SECONDARY }
    fun <T> List<T>.sortedByName(key: (T) -> String): List<T> = sortedWith { a, b -> collator.compare(key(a), key(b)) }

    // ------------------------------------------------ 端末の音楽インデックス（MediaStore）

    /** Android が既に読み取り済みのタグを一括取得（ファイルを開かないので高速）。 */
    fun queryMediaStore(ctx: Context): List<Track> {
        val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM_ARTIST, MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE,
        ) + (if (android.os.Build.VERSION.SDK_INT >= 30) arrayOf("bitrate") else emptyArray()) +
            (if (android.os.Build.VERSION.SDK_INT >= 34) arrayOf("bits_per_sample", "samplerate") else emptyArray()) +
            arrayOf(MediaStore.Audio.Media.DATE_ADDED) + (if (android.os.Build.VERSION.SDK_INT >= 30) arrayOf("genre") else emptyArray())
        val out = ArrayList<Track>()
        // 機種によって無い列があれば、無しで読み直す（一覧が出なくなるのを防ぐ）
        val cursor = try { ctx.contentResolver.query(base, cols, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null) }
            catch (_: IllegalArgumentException) { ctx.contentResolver.query(base, cols.take(12).toTypedArray(), "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null) }
        cursor?.use { c ->
            while (c.moveToNext()) {
                val track = c.getInt(7) // 「ディスク番号×1000＋曲番号」
                val dur = c.getLong(10)
                fun col(name: String) = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) } ?: 0L
                // ビットレートが記録されていなければ、ファイルの大きさと長さから平均を出す
                val br = col("bitrate").takeIf { it > 0 } ?: if (dur > 0) c.getLong(11) * 8000 / dur else 0L
                out += Track(
                    uri = ContentUris.withAppendedId(base, c.getLong(0)),
                    fileName = c.getString(1) ?: "",
                    title = clean(c.getString(2)),
                    artist = clean(c.getString(3)),
                    albumArtist = clean(c.getString(4)),
                    album = clean(c.getString(5)),
                    albumId = c.getLong(6),
                    trackNo = track % 1000,
                    discNo = track / 1000,
                    year = c.getInt(8),
                    folder = c.getString(9) ?: "",
                    durationMs = dur,
                    bitrate = br.toInt(), bits = col("bits_per_sample").toInt(), sampleRate = col("samplerate").toInt(),
                    genre = c.getColumnIndex("genre").takeIf { it >= 0 }?.let { clean(c.getString(it)) },
                    added = col(MediaStore.Audio.Media.DATE_ADDED),
                )
            }
        }
        return out
    }

    // 文字化けしたタグ（UTF-8 の日本語を Latin-1 などで読んだもの）は直して表示する
    private fun clean(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown>" }?.let(TextFix::repair)

    fun albumsOf(tracks: List<Track>): List<Album> =
        tracks.groupBy { it.albumId to it.displayAlbum }.map { (k, ts) ->
            Album(
                id = k.first, title = k.second,
                artist = ts.map { it.groupArtist }.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key,
                year = ts.maxOf { it.year },
                tracks = ts.sortedWith(compareBy({ it.discNo }, { it.trackNo }, { it.fileName })),
            )
        }.sortedByName { it.title }

    fun artistsOf(albums: List<Album>): List<Artist> =
        albums.groupBy { it.artist }.map { (name, al) -> Artist(name, al.sortedByDescending { it.year }) }.sortedByName { it.name }

    fun foldersOf(tracks: List<Track>): List<Folder> =
        tracks.groupBy { it.folder }.map { (p, ts) -> Folder(p, ts.sortedByName { it.fileName }) }.sortedByName { it.path }

    // ------------------------------------------------ 個別ファイル（ファイル選択で開いたもの）

    fun fromDocument(ctx: Context, uri: Uri): Track {
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "Unknown"
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            fun k(key: Int) = clean(r.extractMetadata(key))
            Track(
                uri = uri, fileName = name,
                title = k(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = k(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                albumArtist = k(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = k(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = k(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                bitrate = k(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0,
                bits = if (android.os.Build.VERSION.SDK_INT >= 31) k(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0 else 0,
                sampleRate = if (android.os.Build.VERSION.SDK_INT >= 31) k(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0 else 0,
            )
        } catch (_: Exception) {
            Track(uri, name)
        } finally {
            r.release()
        }
    }

    // ------------------------------------------------ ジャケット画像

    /** ジャケット画像を差し替えたら増える（一覧の画像を読み直させる）。 */
    var artGen by androidx.compose.runtime.mutableIntStateOf(0)

    /** 覚えている画像を捨てて読み直させる。 */
    fun forgetArt() { thumbCache.evictAll(); noThumb.clear(); embCache.evictAll(); artGen++ }

    /** ジャケット画像を差し替えたアルバム（端末の一覧の画像が古いままのことがあるので、曲に埋め込んだ画像を直接読む）。 */
    val changedAlbums: MutableSet<Long> = java.util.Collections.synchronizedSet(HashSet())
    fun markChanged(ids: Collection<Long>) { changedAlbums += ids; forgetArt() }

    private val embCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }

    /** 曲に埋め込まれた画像（縮小）。 */
    fun embeddedThumb(ctx: Context, uri: Uri, px: Int): Bitmap? {
        val k = "$px:$uri"
        embCache.get(k)?.let { return it }
        val r = MediaMetadataRetriever()
        val bytes = try { r.setDataSource(ctx, uri); r.embeddedPicture } catch (_: Exception) { null } finally { r.release() } ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= px) s *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })?.also { embCache.put(k, it) }
    }

    /** すでに読み込んである画像（すぐ表示できるもの）。 */
    fun peekArt(albumId: Long, track: Uri?, px: Int): Bitmap? =
        (if (track != null && albumId in changedAlbums) embCache.get("$px:$track") else null) ?: thumbCache.get(albumId) ?: track?.let { embCache.get("$px:$it") }

    /** アルバムの画像：差し替えたアルバムは曲の画像を優先、それ以外は端末の一覧の画像、無ければ曲の画像。 */
    fun albumArt(ctx: Context, albumId: Long, track: Uri?, px: Int): Bitmap? {
        if (track != null && albumId in changedAlbums) embeddedThumb(ctx, track, px)?.let { return it }
        return albumThumb(ctx, albumId, px) ?: track?.let { embeddedThumb(ctx, it, px) }
    }

    private val thumbCache = object : LruCache<Long, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val noThumb: MutableSet<Long> = java.util.Collections.synchronizedSet(HashSet())

    /** アルバムのサムネイル（MediaStore が生成・キャッシュ済み）。一覧用。 */
    /** 端末内の音楽を読む権限（Android 13 からは音楽専用の権限）。 */
    val audioPermission: String get() =
        if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE

    fun albumThumb(ctx: Context, albumId: Long, px: Int = 320): Bitmap? {
        if (albumId == 0L || albumId in noThumb) return null
        thumbCache.get(albumId)?.let { return it }
        return try {
            (if (android.os.Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(
                ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId), Size(px, px), null,
            ) else legacyAlbumArt(ctx, albumId, px) ?: throw java.io.FileNotFoundException())
                .also { thumbCache.put(albumId, it) }
        } catch (_: Exception) {
            noThumb += albumId
            null
        }
    }

    /** Android 10 未満：MediaStore のアルバム画像のパス（ALBUM_ART）から縮小して読む。 */
    @Suppress("DEPRECATION")
    private fun legacyAlbumArt(ctx: Context, albumId: Long, px: Int): Bitmap? {
        val path = ctx.contentResolver.query(
            ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId),
            arrayOf(MediaStore.Audio.Albums.ALBUM_ART), null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: return null
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** 再生画面用の大きい画像。埋め込み画像を優先し、無ければアルバムのサムネイル。 */
    private val remoteCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** ネットワーク上のジャケット画像（DLNA サーバーの albumArtURI）。 */
    fun remoteArt(url: String, px: Int = 320): Bitmap? {
        val key = "$px:$url"
        remoteCache.get(key)?.let { return it }
        return try {
            Lan.require(url)
            val bytes = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
                connectTimeout = 4000; readTimeout = 6000
                try { inputStream.use { it.readBytes() } } finally { disconnect() }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?.also { remoteCache.put(key, it) }
        } catch (_: Exception) {
            null
        }
    }

    fun artwork(ctx: Context, t: Track): Bitmap? {
        if (t.isRemote) return t.artUrl?.let { remoteArt(it, 900) }
        val r = MediaMetadataRetriever()
        val embedded = try {
            r.setDataSource(ctx, t.uri)
            r.embeddedPicture?.let { bytes ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 900) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (_: Exception) {
            null
        } finally {
            r.release()
        }
        return embedded ?: albumThumb(ctx, t.albumId, 900)
    }

    // ------------------------------------------------ プレイリスト（アプリ内に JSON で保存）

    private fun playlistFile(ctx: Context) = File(ctx.filesDir, "playlists.json")

    fun loadPlaylists(ctx: Context): List<Playlist> = try {
        val arr = JSONArray(playlistFile(ctx).readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val u = o.getJSONArray("uris")
            Playlist(o.getLong("id"), o.getString("name"), (0 until u.length()).map { Uri.parse(u.getString(it)) })
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun savePlaylists(ctx: Context, lists: List<Playlist>) {
        val arr = JSONArray()
        lists.forEach { p ->
            arr.put(JSONObject().put("id", p.id).put("name", p.name).put("uris", JSONArray(p.uris.map(Uri::toString))))
        }
        val f = playlistFile(ctx)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(f) // 書き込み途中で落ちても既存ファイルを壊さない
    }
}
