package jp.tokan.bitperfect

import android.content.Context
import android.content.Intent
import android.os.Build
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
import androidx.compose.material3.TextButton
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 不具合の原因を調べるための動作記録（端末内の 1 ファイル、最大 約 400 KB で古い分から消える）。
 * 曲名が入ることがある（車へ渡した曲の情報・歌詞の時刻合わせなど）。利用者が「送る」を押したときだけ外へ出る。
 */
object DiagLog {
    @Volatile private var file: File? = null
    private val exec = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "diag-log").apply { isDaemon = true } }
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US) // exec のスレッドだけで使う

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, "diag.log")
        file = f
        // 強制終了も記録する（元の処理はそのまま続ける）
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                f.appendText(SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date()) +
                    " [crash] thread=${t.name}\n" + android.util.Log.getStackTraceString(e).take(6000) + "\n")
            }
            prev?.uncaughtException(t, e)
        }
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { "${it.versionName} (${if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()})" } }.getOrDefault("?")
        add("app", "start · Tuneingam $ver · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    }

    fun add(tag: String, msg: String) {
        android.util.Log.i("Tokan/$tag", msg)
        val f = file ?: return
        val t = System.currentTimeMillis()
        exec.execute {
            runCatching {
                if (f.length() > 400_000) f.writeText(f.readText().takeLast(200_000).substringAfter('\n'))
                f.appendText("${fmt.format(Date(t))} [$tag] $msg\n")
            }
        }
    }

    /** 書き込み待ちを済ませてから全文を読む。 */
    fun read(): String = runCatching { exec.submit<String> { file?.takeIf { it.exists() }?.readText() ?: "" }.get() }.getOrDefault("")

    fun clear() { exec.execute { runCatching { file?.delete() } }; add("app", "log cleared") }

    /** 共有（メール・LINE など）で送る。大きすぎると送れないので新しい方から約 200 KB。 */
    fun share(ctx: Context) {
        val text = read().takeLast(200_000)
        val i = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Tuneingam log")
            .putExtra(Intent.EXTRA_TEXT, text)
        runCatching { ctx.startActivity(Intent.createChooser(i, tr("Send log")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

/** 動作記録の表示（新しい順）と、送る・コピー・消去。 */
@Composable
fun DiagLogSheet() {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    var ver by remember { mutableStateOf(0) }
    LaunchedEffect(ver) { text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { DiagLog.read() } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        SheetTitle("Playback log")
        Text("Records output devices, Bluetooth connection changes, sound dropouts and errors. Song names may be included. It stays on this phone until you send it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { DiagLog.share(ctx) }) { Text("Send") }
            OutlinedButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", DiagLog.read().takeLast(100_000)))
            }) { Text("Copy") }
            TextButton(onClick = { ver++ }) { Text("Reload") }
            TextButton(onClick = { DiagLog.clear(); ver++ }) { Text("Clear") }
        }
        val lines = remember(text) { text.trimEnd().lines().asReversed().take(400).joinToString("\n") }
        SelectionContainer {
            androidx.compose.material3.Text(
                lines.ifEmpty { "—" },
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp,
            )
        }
    }
}
