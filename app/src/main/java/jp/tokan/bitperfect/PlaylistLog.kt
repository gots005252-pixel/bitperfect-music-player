package jp.tokan.bitperfect

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/**
 * 自動のプレイリストごとの「作り方の記録」。最後に作ったときの 1 回分だけを残す（作るたびに上書き）。
 * テーマの読み取り方・言葉の広げ方・絞り込みで何曲落ちたか・選んだ理由を書き、
 * 「なぜこの曲が入った／入らなかった」を後から確かめられるようにする。端末内だけに置き、「送る」を押したときだけ外へ出る。
 */
object PlaylistLog {
    private val current = ThreadLocal<StringBuilder?>()

    /** 今作っている一覧の記録に 1 行足す（作っている最中でなければ何もしない）。 */
    fun line(s: String) { current.get()?.append(s)?.append('\n') }

    private fun file(ctx: Context, kind: String) =
        File(File(ctx.filesDir, "smart/log").apply { mkdirs() }, "%08x.txt".format(kind.hashCode()))

    /** block の間に書かれた行と、結果のまとめを保存する。 */
    fun record(ctx: Context, kind: String, all: List<Track>, block: () -> SmartLists.Result): SmartLists.Result {
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        sb.append("# ").append(SmartLists.title(kind)).append("  (").append(kind).append(")\n")
        sb.append("made ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(t0)))
            .append(" · library ").append(all.size).append(" songs\n\n")
        current.set(sb)
        val r = try { block() } catch (e: Throwable) { sb.append("ERROR ").append(e).append('\n'); throw e } finally { current.set(null) }
        sb.append("\n## Result: ").append(r.tracks.size).append(" songs (").append(System.currentTimeMillis() - t0).append(" ms)\n")
        if (r.note.isNotEmpty()) sb.append(r.note).append('\n')
        r.tracks.forEachIndexed { i, t ->
            sb.append("%3d. ".format(i + 1)).append(t.displayTitle).append(" / ").append(t.displayArtist)
                .append(" [").append(if (t.year > 0) t.year.toString() else "year?").append(t.genre?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "").append("]")
            r.reasons[t.uri.toString()]?.let { sb.append(" ← ").append(it) }
            sb.append('\n')
        }
        runCatching { file(ctx, kind).writeText(sb.toString()) }
        return r
    }

    fun read(ctx: Context, kind: String): String = runCatching { file(ctx, kind).takeIf { it.exists() }?.readText() }.getOrNull() ?: ""

    fun share(ctx: Context, kind: String) {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Tokan Player playlist log: " + SmartLists.title(kind))
            .putExtra(Intent.EXTRA_TEXT, read(ctx, kind).takeLast(200_000))
        runCatching { ctx.startActivity(Intent.createChooser(i, tr("Send log")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

/** 一覧の作り方の記録を表示・送る。 */
@Composable
fun PlaylistLogSheet(kind: String) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    LaunchedEffect(kind) { text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PlaylistLog.read(ctx, kind) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        SheetTitle("How this list was made")
        Text("How the words were read and widened, how many songs each condition removed, and why each song was picked. Kept on this phone until you send it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { PlaylistLog.share(ctx, kind) }) { Text("Send") }
            OutlinedButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", text.takeLast(100_000)))
            }) { Text("Copy") }
        }
        SelectionContainer {
            androidx.compose.material3.Text(
                text.ifEmpty { tr("No record yet. Press Refresh to make the list again.") },
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp,
            )
        }
    }
}
