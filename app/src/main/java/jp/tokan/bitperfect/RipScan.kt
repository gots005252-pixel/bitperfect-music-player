package jp.tokan.bitperfect

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * CD の曲名を、ジャケット・歌詞カードの写真や、ブラウザで開いたページの文字から読み取る。
 * 状態はこのオブジェクトに置く（カメラから戻ったときに画面が作り直されても消えないように）。
 */
object ScanJob {
    var reading by mutableStateOf(false); private set
    var show by mutableStateOf(false)
    var titles by mutableStateOf<Map<Int, String>>(emptyMap()); private set
    var others by mutableStateOf<List<String>>(emptyList()); private set
    var error by mutableStateOf<String?>(null); private set
    var browsing by mutableStateOf<String?>(null) // ブラウザで開いているページ（null＝閉じている）
    var shared by mutableStateOf<String?>(null)   // ほかのアプリ（Amazon・ブラウザなど）から「共有」で受け取った文字・ページ
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun reset() { titles = emptyMap(); others = emptyList(); error = null }

    private fun merge(p: TextScan.Parsed) {
        titles = titles + p.titles.filterKeys { it !in titles } // 何枚目かの写真なら、まだ無い番号だけ足す
        others = (others + p.others).distinct().take(30)
    }

    /** 写真を読む（向きを直し、大きすぎる写真は縮めてから）。 */
    fun readImage(ctx: Context, uri: Uri, trackCount: Int, temp: File? = null) {
        val app = ctx.applicationContext
        reading = true; error = null
        scope.launch {
            val r = runCatching { withContext(Dispatchers.Default) { TextScan.parse(TextScan.read(app, load(app, uri)), trackCount) } }
            temp?.delete()
            reading = false
            r.onSuccess { merge(it) }.onFailure { error = it.message ?: it.javaClass.simpleName }
            show = true
        }
    }

    /** ブラウザで選んだ部分・ページの文字を読む。 */
    fun readText(text: String, trackCount: Int) {
        val p = TextScan.parseText(text, trackCount)
        merge(TextScan.Parsed(p.titles, emptyList()))
        if (p.titles.isEmpty()) error = tr("No numbered track list was found on this page. Select the track list and try again.") else error = null
        show = true
    }

    private fun load(ctx: Context, uri: Uri): Bitmap {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: throw java.io.IOException("Couldn't open the picture")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3000) sample *= 2
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: throw java.io.IOException("Couldn't open the picture")
        val rot = runCatching { cr.openInputStream(uri)?.use { when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90; android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0 } } ?: 0 }.getOrDefault(0)
        return if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
    }
}

/** 撮影・画像選択の窓口（画面のいちばん外側に置き、カメラから戻っても受け取れるようにする）。 */
class ScanLaunchers(val takePhoto: () -> Unit, val pickImage: () -> Unit)

@Composable
fun rememberScanLaunchers(trackCount: Int): ScanLaunchers {
    val ctx = LocalContext.current
    var shotPath by rememberSaveable { mutableStateOf<String?>(null) } // 画面が作り直されても覚えておく
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = shotPath?.let(::File)
        if (ok && f != null && f.length() > 0) ScanJob.readImage(ctx, Uri.fromFile(f), trackCount, f) else f?.delete()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) ScanJob.readImage(ctx, u, trackCount) }
    return ScanLaunchers(
        takePhoto = {
            val f = File(File(ctx.cacheDir, "scan").apply { mkdirs() }, "scan_${System.currentTimeMillis()}.jpg")
            shotPath = f.absolutePath
            runCatching { camera.launch(FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)) }
        },
        pickImage = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
    )
}

/** 「写真・ページから読む」ボタン。 */
@Composable
fun ScanButton(l: ScanLaunchers, query: String) {
    var menu by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { menu = true }, enabled = !ScanJob.reading) {
            if (ScanJob.reading) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp)) }
            FitText(if (ScanJob.reading) "Reading…" else "Read track names")
        }
        DropdownMenu(menu, { menu = false }) {
            // ジャケットのバーコード（JAN・UPC）から：Google Play 開発者サービスの読み取り画面（カメラの許可は不要）
            val bctx = androidx.compose.ui.platform.LocalContext.current
            DropdownMenuItem(text = { Text("Scan the barcode") }, onClick = {
                menu = false
                runCatching {
                    val opts = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_13,
                            com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_A,
                            com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_8,
                            com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_E).build()
                    com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(bctx, opts).startScan()
                        .addOnSuccessListener { b -> b.rawValue?.filter(Char::isDigit)?.takeIf { it.length >= 8 }?.let { Ripper.searchByBarcode(bctx, it) } }
                }
            })
            DropdownMenuItem(text = { Text("Take a photo") }, onClick = { menu = false; l.takePhoto() })
            DropdownMenuItem(text = { Text("Choose a picture") }, onClick = { menu = false; l.pickImage() })
            DropdownMenuItem(text = { Text("From Amazon") }, onClick = {
                menu = false
                ScanJob.browsing = "https://www.amazon.co.jp/s?i=popular&k=" + java.net.URLEncoder.encode("$query CD".trim(), "UTF-8")
            })
            DropdownMenuItem(text = { Text("From an Amazon page") }, onClick = {
                menu = false
                ScanJob.browsing = "https://www.amazon.co.jp/s?k=" + java.net.URLEncoder.encode("$query CD".trim(), "UTF-8") + "&i=popular"
            })
            val cctx = androidx.compose.ui.platform.LocalContext.current
            DropdownMenuItem(text = { Text("From copied text") }, onClick = {
                menu = false
                val cm = cctx.getSystemService(android.content.ClipboardManager::class.java)
                val t = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(cctx)?.toString().orEmpty()
                ScanJob.shared = t.ifBlank { " " }
            })
            DropdownMenuItem(text = { Text("From a web page (Google)") }, onClick = {
                menu = false
                ScanJob.browsing = "https://www.google.com/search?q=" + java.net.URLEncoder.encode("$query 収録曲".trim(), "UTF-8")
            })
        }
    }
}

/** 読み取った結果の確認（曲名に入れる・アルバム名やアーティスト名に入れる）。 */
@Composable
fun ScanDialog(l: ScanLaunchers, trackNumbers: List<Int>) {
    if (!ScanJob.show) return
    val titles = ScanJob.titles.toSortedMap().entries.toList()
    val others = ScanJob.others
    AlertDialog(
        onDismissRequest = { ScanJob.show = false },
        title = { Text("Read track names") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ScanJob.error?.let { e -> item { Text(tr("Couldn’t read the text:") + " " + tr(e), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } }
                item {
                    Text(I18n.f("Track names: {0} of {1}", titles.size, trackNumbers.size), fontWeight = FontWeight.SemiBold)
                    if (titles.isEmpty()) Text("No numbered track list was found. Photograph the side with “1. title 2. title …”.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(titles.size) { i -> androidx.compose.material3.Text("${titles[i].key}. ${titles[i].value}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                if (others.isNotEmpty()) item { Text("Other text — tap to use as", Modifier.padding(top = 8.dp), fontWeight = FontWeight.SemiBold) }
                items(others.size) { i ->
                    val o = others[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Text(o, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { Ripper.edit(album = o) }) { FitText("Album") }
                        TextButton(onClick = { Ripper.edit(artist = o) }) { FitText("Artist") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = titles.isNotEmpty(), onClick = {
                ScanJob.titles.forEach { (n, t) -> trackNumbers.getOrNull(n - 1)?.let { Ripper.editTitle(it, t) } }
                ScanJob.show = false
            }) { Text("Use track names") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { ScanJob.show = false; l.takePhoto() }) { Text("Another photo") }
                TextButton(onClick = { ScanJob.show = false }) { Text("Close") }
            }
        },
    )
}

/**
 * アプリの中のブラウザ（Google などを開く）。曲目が載ったページを開き、曲目の部分を長押しで選んで（選ばなければページ全体）
 * 「このページから読み取る」を押すと、番号付きの行を曲名として読み取る。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ScanBrowser(trackCount: Int) {
    val url = ScanJob.browsing ?: return
    var web by remember { mutableStateOf<WebView?>(null) }
    Dialog(onDismissRequest = { ScanJob.browsing = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            AndroidView(factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl(url)
                    web = this
                }
            }, modifier = Modifier.weight(1f).fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { if (web?.canGoBack() == true) web?.goBack() else ScanJob.browsing = null }) { Text("Back") }
                Spacer(Modifier.weight(1f))
                Button(onClick = {
                    // 選んだ部分があればそれを、無ければページ全体の文字を読む
                    web?.evaluateJavascript("(function(){var s=window.getSelection().toString();return s&&s.length>5?s:document.body.innerText;})()") { js ->
                        val text = runCatching { org.json.JSONArray("[$js]").getString(0) }.getOrDefault("")
                        ScanJob.browsing = null
                        ScanJob.readText(text, trackCount)
                    }
                }) { FitText("Read this page") }
            }
        }
    }
}
