package jp.tokan.bitperfect

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import org.json.JSONObject
import java.text.Collator
import java.util.Locale

/** 1曲。タグが無い項目は null（表示時に「不明な〜」やファイル名で補う）。 */
data class Track(
    val uri: Uri,
    val fileName: String,
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val trackNo: Int = 0,
    val discNo: Int = 0,
    val year: Int = 0,
    val durationMs: Long = 0,
) {
    val displayTitle: String get() = title ?: fileName.substringBeforeLast('.')
    val displayArtist: String get() = artist ?: albumArtist ?: UNKNOWN_ARTIST
    val displayAlbum: String get() = album ?: UNKNOWN_ALBUM
    /** アルバムをまとめる単位のアーティスト（アルバムアーティスト優先）。 */
    val groupArtist: String get() = albumArtist ?: artist ?: UNKNOWN_ARTIST
    val subtitle: String get() = "$displayArtist — $displayAlbum"

    fun toJson(): JSONObject = JSONObject()
        .put("u", uri.toString()).put("f", fileName)
        .putOpt("t", title).putOpt("a", artist).putOpt("aa", albumArtist).putOpt("al", album)
        .put("n", trackNo).put("d", discNo).put("y", year).put("ms", durationMs)

    companion object {
        const val UNKNOWN_ARTIST = "不明なアーティスト"
        const val UNKNOWN_ALBUM = "不明なアルバム"

        fun fromJson(o: JSONObject) = Track(
            uri = Uri.parse(o.getString("u")), fileName = o.optString("f"),
            title = o.optStringOrNull("t"), artist = o.optStringOrNull("a"),
            albumArtist = o.optStringOrNull("aa"), album = o.optStringOrNull("al"),
            trackNo = o.optInt("n"), discNo = o.optInt("d"), year = o.optInt("y"), durationMs = o.optLong("ms"),
        )

        private fun JSONObject.optStringOrNull(k: String) = if (has(k)) getString(k) else null
    }
}

data class Album(val title: String, val artist: String, val year: Int, val tracks: List<Track>) {
    val key: String get() = "$artist\u0000$title"
    val durationMs: Long get() = tracks.sumOf { maxOf(0, it.durationMs) }
}

data class Artist(val name: String, val albums: List<Album>) {
    val tracks: List<Track> get() = albums.flatMap { it.tracks }
    val trackCount: Int get() = albums.sumOf { it.tracks.size }
}

data class Playlist(val id: Long, val name: String, val uris: List<Uri>)

object Library {
    private val AUDIO_EXT = setOf(
        "wav", "wave", "flac", "mp3", "m4a", "aac", "mp4", "ogg", "oga", "opus",
        "alac", "aif", "aiff", "amr", "3gp", "wma", "ape", "wv", "mka", "webm", "dsf", "dff",
    )

    /** 日本語の読み順に近い並べ替え（ひらがな・カタカナ・英字混在に対応）。 */
    val collator: Collator = Collator.getInstance(Locale.JAPANESE).apply { strength = Collator.SECONDARY }

    // ------------------------------------------------ MediaStore（端末の音楽インデックス）

    /** Android が既に読み取っているタグをまとめて取得する（高速・追加のファイル読み込み不要）。 */
    fun queryMediaStore(ctx: Context): List<Track> {
        val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM_ARTIST, MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.YEAR, MediaStore.Audio.Media.DURATION,
        )
        val out = mutableListOf<Track>()
        ctx.contentResolver.query(base, cols, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)?.use { c ->
            while (c.moveToNext()) {
                val track = c.getInt(6) // MediaStore は「ディスク番号×1000＋曲番号」で持つ
                out += Track(
                    uri = ContentUris.withAppendedId(base, c.getLong(0)),
                    fileName = c.getString(1) ?: "",
                    title = clean(c.getString(2)),
                    artist = clean(c.getString(3)),
                    albumArtist = clean(c.getString(4)),
                    album = clean(c.getString(5)),
                    trackNo = track % 1000,
                    discNo = track / 1000,
                    year = c.getInt(7),
                    durationMs = c.getLong(8),
                )
            }
        }
        return out
    }

    private fun clean(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown>" }

    // ------------------------------------------------ 追加フォルダ（SD カードなど。タグは自前で読む）

    /** フォルダ（サブフォルダ含む）内の音声ファイルの URI と名前を列挙する。 */
    fun listTree(ctx: Context, tree: Uri, limit: Int = 20000): List<Pair<Uri, String>> {
        val out = mutableListOf<Pair<Uri, String>>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val pending = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree)))
        while (pending.isNotEmpty() && out.size < limit) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, pending.removeFirst())
            ctx.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    when {
                        mime == DocumentsContract.Document.MIME_TYPE_DIR -> pending += id
                        mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in AUDIO_EXT ->
                            out += DocumentsContract.buildDocumentUriUsingTree(tree, id) to name
                    }
                }
            }
        }
        return out
    }

    /** ファイルからタグを読む。読めない項目は null。 */
    fun readTags(ctx: Context, uri: Uri, fileName: String): Track {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            fun k(key: Int) = clean(r.extractMetadata(key))
            fun num(key: Int) = k(key)?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0
            Track(
                uri = uri, fileName = fileName,
                title = k(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = k(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                albumArtist = k(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = k(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                trackNo = num(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
                discNo = num(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER),
                year = num(MediaMetadataRetriever.METADATA_KEY_YEAR),
                durationMs = k(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
            )
        } catch (_: Exception) {
            Track(uri, fileName)
        } finally {
            r.release()
        }
    }

    // ------------------------------------------------ 分類

    fun buildAlbums(tracks: List<Track>): List<Album> =
        tracks.groupBy { it.groupArtist to it.displayAlbum }
            .map { (k, ts) ->
                Album(
                    title = k.second, artist = k.first,
                    year = ts.maxOf { it.year },
                    tracks = ts.sortedWith(compareBy<Track>({ it.discNo }, { it.trackNo }).thenBy(collator) { it.displayTitle }),
                )
            }
            .sortedWith(compareBy(collator) { it.title })

    fun buildArtists(albums: List<Album>): List<Artist> =
        albums.groupBy { it.artist }
            .map { (name, als) -> Artist(name, als.sortedWith(compareBy<Album> { if (it.year == 0) Int.MAX_VALUE else it.year }.thenBy(collator) { it.title })) }
            .sortedWith(compareBy(collator) { it.name })
}

/** ジャケット画像のキャッシュ（メモリ上限つき）。 */
object ArtCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val missing = HashSet<String>()

    fun peek(uri: Uri, px: Int): Bitmap? = cache.get("$px:$uri")

    /** 呼び出しは IO スレッドで。MediaStore の曲はサムネイル API、それ以外は埋め込み画像を縮小して読む。 */
    fun load(ctx: Context, uri: Uri, px: Int): Bitmap? {
        val key = "$px:$uri"
        cache.get(key)?.let { return it }
        synchronized(missing) { if (key in missing) return null }
        val bmp = try {
            if (uri.authority == MediaStore.AUTHORITY) ctx.contentResolver.loadThumbnail(uri, Size(px, px), null)
            else embedded(ctx, uri, px)
        } catch (_: Exception) {
            null
        }
        if (bmp != null) cache.put(key, bmp) else synchronized(missing) { missing += key }
        return bmp
    }

    private fun embedded(ctx: Context, uri: Uri, px: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val bytes = r.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally {
            r.release()
        }
    }
}
