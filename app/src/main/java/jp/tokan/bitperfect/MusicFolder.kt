package jp.tokan.bitperfect

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore

/**
 * 利用者が選んだ「音楽フォルダ」へのアクセス（Android のフォルダ選択画面で選んだフォルダとその中だけ）。
 * 選んでおくと、そのフォルダの中の曲は毎回の確認なしでタグ・ジャケットを書き換えられ、
 * アルバムのフォルダにある cover.jpg なども読める。フォルダの外（写真・書類など）には一切触れない。
 * アプリからも、書き換えるのは音声ファイル（FLAC・MP3・M4A・WAV）だけ。
 */
object MusicFolder {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("music_folder", Context.MODE_PRIVATE)

    /** 選んだフォルダ（許可が今も有効なものだけ）。 */
    fun tree(ctx: Context): Uri? {
        val s = prefs(ctx).getString("tree", null) ?: return null
        val u = Uri.parse(s)
        val ok = ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isWritePermission && it.isReadPermission }
        return if (ok) u else null
    }

    fun isSet(ctx: Context) = tree(ctx) != null

    /** 選んだフォルダを覚える（端末を再起動しても有効）。 */
    fun set(ctx: Context, tree: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        prefs(ctx).edit().putString("tree", tree.toString()).apply()
    }

    fun clear(ctx: Context) {
        tree(ctx)?.let { t -> runCatching { ctx.contentResolver.releasePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs(ctx).edit().remove("tree").apply()
    }

    /** 表示用のフォルダ名（例「Music」）。 */
    fun name(ctx: Context): String? = tree(ctx)?.let { DocumentsContract.getTreeDocumentId(it).substringAfter(':').ifEmpty { "/" } }

    /** 曲のある場所（ボリューム, フォルダ「Music/…/」, ファイル名）。 */
    private fun location(ctx: Context, audio: Uri): Triple<String, String, String>? = runCatching {
        ctx.contentResolver.query(audio, arrayOf(MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) Triple(c.getString(0) ?: "", c.getString(1) ?: "", c.getString(2) ?: "") else null
        }
    }.getOrNull()

    /** 選んだフォルダの中で、そのパス（「Music/Artist/」など）を指す文書 ID。フォルダの外なら null。 */
    private fun docIdIn(tree: Uri, volume: String, path: String): String? {
        val root = DocumentsContract.getTreeDocumentId(tree) // 例「primary:Music」
        val vol = if (volume == MediaStore.VOLUME_EXTERNAL_PRIMARY) "primary" else volume
        val rootVol = root.substringBefore(':'); val rootPath = root.substringAfter(':', "").trim('/')
        if (!rootVol.equals(vol, ignoreCase = true)) return null
        val p = path.trim('/')
        if (rootPath.isNotEmpty() && !(p == rootPath || p.startsWith("$rootPath/"))) return null
        return "$rootVol:$p"
    }

    /** 曲のファイルを、選んだフォルダ経由で開くための URI。フォルダの外の曲・音声以外は null。 */
    fun documentFor(ctx: Context, audio: Uri): Uri? {
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        val tree = tree(ctx) ?: return null
        val (vol, rel, name) = location(ctx, audio) ?: return null
        if (name.substringAfterLast('.', "").lowercase() !in setOf("flac", "mp3", "m4a", "mp4", "aac", "wav", "wave")) return null
        val id = docIdIn(tree, vol, rel + name) ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(tree, id)
    }

    /** 曲と同じフォルダにある画像（名前, URI）。選んだフォルダの中だけ。 */
    fun imagesNextTo(ctx: Context, audio: Uri): List<Pair<String, Uri>> {
        if (android.os.Build.VERSION.SDK_INT < 29) return emptyList()
        val tree = tree(ctx) ?: return emptyList()
        val (vol, rel, _) = location(ctx, audio) ?: return emptyList()
        val dir = docIdIn(tree, vol, rel) ?: return emptyList()
        val out = ArrayList<Pair<String, Uri>>()
        runCatching {
            ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val mime = c.getString(2) ?: ""
                    if (mime.startsWith("image/")) out += (c.getString(1) ?: "") to DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        return out
    }
}
