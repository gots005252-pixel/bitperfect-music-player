package jp.tokan.bitperfect

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/**
 * 名前の統一ルール（例：「Hikaru Utada」→「宇多田ヒカル」）。アーティスト名の統一で作られ、
 * これからの CD 取り込みでネットから得た名前にも当てはめる。設定として端末内に保存（解析結果ではない）。
 */
object NameRules {
    private const val KEY = "rules"
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("names", Context.MODE_PRIVATE)

    fun load(ctx: Context): Map<String, String> = runCatching {
        val o = JSONObject(prefs(ctx).getString(KEY, "{}")!!)
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())

    private fun save(ctx: Context, m: Map<String, String>) =
        prefs(ctx).edit().putString(KEY, JSONObject(m as Map<*, *>).toString()).apply()

    fun add(ctx: Context, variants: Collection<String>, canonical: String) {
        val m = load(ctx).toMutableMap()
        variants.filter { it != canonical }.forEach { m[it] = canonical }
        // 置き換え先が別のルールの置き換え元なら外す（行ったり来たりしないように）
        m.remove(canonical)
        m.keys.toList().forEach { k -> if (m[k] in variants && m[k] != canonical) m[k] = canonical }
        save(ctx, m)
    }

    fun remove(ctx: Context, variant: String) = save(ctx, load(ctx) - variant)

    /** 名前にルールを当てはめる。完全一致（大文字小文字・前後の空白は無視）を優先し、無ければ「A feat. B」などの中の一致も置き換える。 */
    fun apply(rules: Map<String, String>, name: String): String {
        if (name.isBlank() || rules.isEmpty()) return name
        val n = name.trim()
        rules.entries.firstOrNull { it.key.equals(n, true) }?.let { return it.value }
        var out = n
        rules.entries.sortedByDescending { it.key.length }.forEach { (k, v) ->
            if (k.length >= 4) out = out.replace(Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE), Regex.escapeReplacement(v))
        }
        return out
    }

    fun apply(ctx: Context, i: DiscInfo): DiscInfo {
        val r = load(ctx)
        if (r.isEmpty()) return i
        return i.copy(albumArtist = apply(r, i.albumArtist), artists = i.artists.mapValues { apply(r, it.value) })
    }
}

/** タグ編集の対象（画面の間で受け渡す。一覧が長くなるので画面の行き先には入れない）。 */
object TagSession {
    var tracks: List<Track> = emptyList()
}

/** 端末内の曲のタグを書き換える。書き換えた後は Android の音楽一覧（MediaStore）に読み直させる。 */
object TagEditor {
    /** 編集できる曲か（端末内の音楽一覧の曲で、対応している形式）。 */
    fun editable(t: Track): Boolean =
        !t.isRemote && !t.podcast && !t.live && t.uri.authority == MediaStore.AUTHORITY &&
            t.fileName.substringAfterLast('.', "").lowercase() in setOf("flac", "mp3", "m4a", "mp4", "aac", "wav", "wave", "alac")

    sealed class Grant {
        class Intent(val sender: IntentSender) : Grant()
        class Permission(val name: String) : Grant()
    }

    /** 「すべてのファイルへのアクセス」が許可されているか（あれば曲のファイルを直接書き換える）。 */
    fun allFiles(): Boolean = Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()

    /** 「すべてのファイルへのアクセス」の設定画面を開く。 */
    fun openAllFilesSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure {
            runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /** 失敗の理由が「許可がない」ことか。 */
    fun isPermissionError(why: String) = Regex("(?i)(security|permission|denied|EACCES|EPERM|not allowed|許可)").containsMatchIn(why)

    /** 書き込みの許可が必要なら、その求め方。全部書けるなら null。 */
    suspend fun needsGrant(ctx: Context, uris: List<Uri>): Grant? = withContext(Dispatchers.IO) {
        val cr = ctx.contentResolver
        if (allFiles()) return@withContext null
        if (Build.VERSION.SDK_INT < 29) {
            return@withContext if (ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                Grant.Permission(Manifest.permission.WRITE_EXTERNAL_STORAGE) else null
        }
        val locked = ArrayList<Uri>()
        var recoverable: IntentSender? = null
        for (u in uris) {
            try { cr.openFileDescriptor(u, "rw")?.close() } // 開くだけ（中身は変えない）
            catch (e: SecurityException) {
                locked += u
                if (Build.VERSION.SDK_INT == 29 && recoverable == null && e is RecoverableSecurityException) recoverable = e.userAction.actionIntent.intentSender
            } catch (_: Exception) {
                // 「Permission denied」など別の形で断られることもある。Android 11 以降はまとめて確認を求める
                if (Build.VERSION.SDK_INT >= 30) locked += u
            }
        }
        when {
            locked.isEmpty() -> null
            // Android 11 以降：まとめて 1 回の確認
            Build.VERSION.SDK_INT >= 30 -> Grant.Intent(MediaStore.createWriteRequest(cr, locked).intentSender)
            // Android 10：1 曲ずつの確認
            else -> recoverable?.let { Grant.Intent(it) }
        }
    }

    data class Result(val ok: Int, val failed: List<Pair<Track, String>>)

    /** 曲ごとの変更を書き込む。progress(終わった数)。 */
    suspend fun apply(ctx: Context, jobs: List<Pair<Track, TagChange>>, progress: (Int) -> Unit): Result {
        val m = jobs.toMap()
        return apply(ctx, jobs.map { it.first }, { m[it] }, progress)
    }

    /** 曲ごとの変更をその都度作りながら書き込む（画像を 1 枚ずつ取りに行くときなど）。change が null の曲は飛ばす。 */
    suspend fun apply(ctx: Context, tracks: List<Track>, change: suspend (Track) -> TagChange?, progress: (Int) -> Unit): Result = withContext(Dispatchers.IO) {
        val cr = ctx.contentResolver
        val inF = File(ctx.cacheDir, "tag_in.bin")
        val outF = File(ctx.cacheDir, "tag_out.bin")
        var ok = 0
        val failed = ArrayList<Pair<Track, String>>()
        val paths = ArrayList<String>()
        tracks.forEachIndexed { i, t ->
            try {
                val ch = change(t) ?: throw java.io.IOException("skipped")
                if (ch.isEmpty) { ok++; return@forEachIndexed }
                cr.openInputStream(t.uri)!!.use { inp -> inF.outputStream().use { inp.copyTo(it, 1 shl 16) } }
                TagRewrite.rewrite(inF, outF, ch)
                try {
                    writeBack(ctx, t.uri, outF)
                } catch (e: Exception) {
                    runCatching { writeBack(ctx, t.uri, inF) } // 書きかけで壊れないよう元に戻す
                    throw e
                }
                pathOf(ctx, t.uri)?.let { paths += it }
                ok++
            } catch (e: Exception) {
                // 理由：翻訳できる文はそのまま、ほかは種類（SecurityException など）も付けて原因が分かるように
                val msg = e.message?.takeIf { it.isNotBlank() }
                failed += t to (if (msg != null && tr(msg) != msg) tr(msg) else listOfNotNull(e.javaClass.simpleName, msg).joinToString(": "))
                android.util.Log.w("TagEditor", "failed: ${t.fileName}", e)
            } finally {
                progress(i + 1)
            }
        }
        inF.delete(); outF.delete()
        // 音楽一覧に読み直させる（Android 10 以降は書き込みを閉じた時点でも読み直される）
        if (paths.isNotEmpty()) withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { c ->
                var left = paths.size
                MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null) { _, _ -> synchronized(this) { if (--left == 0 && c.isActive) c.resume(Unit) } }
            }
        }
        Result(ok, failed)
    }

    private fun writeBack(ctx: Context, uri: Uri, src: File) {
        val cr = ctx.contentResolver
        // 「すべてのファイルへのアクセス」があれば、ファイルを直接上書き（どのアプリが保存した曲でも書ける）
        if (allFiles()) pathOf(ctx, uri)?.let(::File)?.takeIf { it.exists() }?.let { f ->
            java.io.RandomAccessFile(f, "rw").use { raf ->
                raf.setLength(0)
                src.inputStream().use { inp -> val b = ByteArray(1 shl 16); while (true) { val n = inp.read(b); if (n <= 0) break; raf.write(b, 0, n) } }
                raf.fd.sync()
            }
            return
        }
        // 上書きの開き方は機種で通るものが違うことがあるので、順に試す
        val first = runCatching {
            cr.openFileDescriptor(uri, "rwt")!!.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { o -> src.inputStream().use { it.copyTo(o, 1 shl 16) }; o.flush(); o.fd.sync() }
            }
        }
        if (first.isSuccess) return
        for (mode in listOf("wt", "w")) {
            val r = runCatching { cr.openOutputStream(uri, mode)!!.use { o -> src.inputStream().use { it.copyTo(o, 1 shl 16) } } }
            if (r.isSuccess) return
        }
        throw first.exceptionOrNull()!!
    }

    @Suppress("DEPRECATION")
    private fun pathOf(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /** 曲の ID から MediaStore の URI。 */
    fun uriOf(id: Long): Uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
}
