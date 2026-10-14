package jp.tokan.bitperfect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/** 再生キューの1曲。タグが読めない場合はファイル名を表示する。 */
data class Track(
    val uri: Uri,
    val fileName: String,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long = 0,
) {
    val displayTitle: String get() = title ?: fileName.substringBeforeLast('.')
    val subtitle: String get() = listOfNotNull(artist, album).joinToString(" — ").ifEmpty { fileName.substringAfterLast('.', "").uppercase() }
}

object Library {
    private val AUDIO_EXT = setOf(
        "wav", "wave", "flac", "mp3", "m4a", "aac", "mp4", "ogg", "oga", "opus",
        "alac", "aif", "aiff", "amr", "3gp", "wma", "ape", "wv", "mka", "webm",
    )

    fun fileName(ctx: Context, uri: Uri): String =
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "不明"

    /** タグ（タイトル・アーティスト・アルバム・長さ）を読む。失敗してもファイル名だけの Track を返す。 */
    fun readTags(ctx: Context, t: Track): Track {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, t.uri)
            t.copy(
                title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() },
                artist = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))?.takeIf { it.isNotBlank() },
                album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() },
                durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
            )
        } catch (_: Exception) {
            t
        } finally {
            r.release()
        }
    }

    /** 埋め込みジャケット画像を、表示に十分な大きさ（長辺 ~800px）まで縮小して読む。 */
    fun readArtwork(ctx: Context, uri: Uri): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val bytes = r.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 800) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        } finally {
            r.release()
        }
    }

    /** フォルダ（サブフォルダ含む）内の音声ファイルを名前順で列挙する。 */
    fun scanTree(ctx: Context, tree: Uri, limit: Int = 2000): List<Track> {
        val out = mutableListOf<Track>()
        fun walk(docId: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val dirs = mutableListOf<String>()
            val files = mutableListOf<Track>()
            ctx.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    when {
                        mime == DocumentsContract.Document.MIME_TYPE_DIR -> dirs += id
                        mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in AUDIO_EXT ->
                            files += Track(DocumentsContract.buildDocumentUriUsingTree(tree, id), name)
                    }
                }
            }
            out += files.sortedBy { it.fileName.lowercase() }
            for (d in dirs.sorted()) if (out.size < limit) walk(d)
        }
        walk(DocumentsContract.getTreeDocumentId(tree))
        return out.take(limit)
    }
}
