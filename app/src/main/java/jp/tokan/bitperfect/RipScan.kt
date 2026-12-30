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
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.systemBarsPadding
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
    var preparing by mutableStateOf(false) // 読み取り用のデータを Google Play 開発者サービスが用意している途中
    var show by mutableStateOf(false)
    var titles by mutableStateOf<Map<Int, String>>(emptyMap()); private set
    var others by mutableStateOf<List<String>>(emptyList()); private set
    var error by mutableStateOf<String?>(null); private set
    var browsing by mutableStateOf<String?>(null) // ブラウザで開いているページ（null＝閉じている）
    var shared by mutableStateOf<String?>(null)   // ほかのアプリ（Amazon・ブラウザなど）から「共有」で受け取った文字・ページ
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun reset() { titles = emptyMap(); others = emptyList(); error = null; lastClip = null; meta = Meta(); runs = emptyList() }

    /** ジャケットのバーコード（JAN・UPC）を読む画面（Google Play 開発者サービス。カメラの許可は不要）→ 見つけた番号で探す。 */
    fun scanBarcode(ctx: Context) {
        runCatching {
            val opts = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_13,
                    com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_A,
                    com.google.mlkit.vision.barcode.common.Barcode.FORMAT_EAN_8,
                    com.google.mlkit.vision.barcode.common.Barcode.FORMAT_UPC_E).build()
            com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(ctx, opts).startScan()
                .addOnSuccessListener { b -> b.rawValue?.filter(Char::isDigit)?.takeIf { it.length >= 8 }?.let { Ripper.searchByBarcode(ctx, it) } }
        }
    }

    /**
     * Amazon のリンク（共有の短いリンク・アプリを開くための dl.amazon… の転送先など）から商品の番号（ASIN）を取り出し、
     * ブラウザでそのまま開ける商品ページのアドレスにする。取り出せなければ null。
     */
    fun amazonPage(link: String): String? {
        var t = link
        repeat(5) { val d = runCatching { java.net.URLDecoder.decode(t, "UTF-8") }.getOrDefault(t); if (d == t) return@repeat; t = d }
        val asin = Regex("(?:/dp/|/gp/product/|/gp/aw/d/|[?&;]asin=|ASIN[=:/])([A-Z0-9]{10})(?![A-Za-z0-9])", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)?.uppercase()
            ?: return null
        return "https://www.amazon.co.jp/dp/$asin"
    }

    /** アプリを開こうとする転送（Amazon の dl.amazon…/fallback・intent:// など）か。 */
    fun isAppRedirect(u: Uri): Boolean {
        val sc = u.scheme ?: return true
        if (sc != "http" && sc != "https") return true
        val h = u.host.orEmpty()
        return h.startsWith("dl.amazon.") || u.path.orEmpty().contains("/fallback")
    }

    /** アプリの中のブラウザで Amazon を開く（商品ページを開くと曲目を自動で探す）。 */
    fun openAmazon(query: String) {
        browsing = "https://www.amazon.co.jp/s?i=popular&k=" + java.net.URLEncoder.encode("$query CD".trim(), "UTF-8")
    }

    /** 最後に確かめたコピーの中身（同じものを何度も尋ねないため）。 */
    var lastClip: String? = null

    /**
     * アプリに戻ってきたとき、コピーされた文字に曲目（「1. 曲名」が曲数の半分以上）があれば、読み取り結果として出す。
     * Amazon などで曲目をコピーしてから戻るだけで入るように。
     */
    fun checkClipboard(ctx: Context, trackCount: Int) {
        if (trackCount <= 0 || show || browsing != null) return
        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java) ?: return
        // 文字以外（画像など）や空なら読まない
        val desc = cm.primaryClipDescription ?: return
        if (!desc.hasMimeType("text/*")) return
        val t = runCatching { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() }.getOrNull().orEmpty()
        if (t.isBlank() || t == lastClip) return
        lastClip = t
        val p = TextScan.parseText(t, trackCount)
        if (p.titles.size >= (trackCount + 1) / 2) { metaFromText(t).let { if (it.album.isNotEmpty()) meta = it }; merge(TextScan.Parsed(p.titles, emptyList())); error = null; found = tr("Found a track list in the copied text."); show = true }
    }

    /** 自動で見つけたときの説明（読み取り結果の上に出す）。 */
    var found by mutableStateOf<String?>(null)

    private fun merge(p: TextScan.Parsed) {
        titles = titles + p.titles.filterKeys { it !in titles } // 何枚目かの写真なら、まだ無い番号だけ足す
        others = (others + p.others).distinct().take(30)
    }

    /** 写真を読む（向きを直し、大きすぎる写真は縮めてから）。 */
    fun readImage(ctx: Context, uri: Uri, trackCount: Int, temp: File? = null) {
        val app = ctx.applicationContext
        reading = true; error = null
        scope.launch {
            val r = runCatching { withContext(Dispatchers.Default) { TextScan.parse(TextScan.read(app, load(app, uri)) { preparing = true }, trackCount) } }
            preparing = false
            temp?.delete()
            reading = false
            r.onSuccess { merge(it) }.onFailure { error = it.message ?: it.javaClass.simpleName }
            show = true
        }
    }

    /** ブラウザで選んだ部分・ページの文字を読む。 */
    /** ページ・共有の文字から分かったアルバムの情報（アルバム名・アーティスト・年・ジャケット画像）。 */
    data class Meta(val album: String = "", val artist: String = "", val year: String = "", val cover: String = "")
    var meta by mutableStateOf(Meta())

    /** 共有された文字「Amazon.co.jp: アルバム名 : アーティスト: ミュージック https://…」などから。 */
    fun metaFromText(t: String): Meta {
        val m = Regex("Amazon\\.co\\.jp[:：]\\s*(.+?)\\s*[:：]\\s*(.+?)\\s*[:：]\\s*(ミュージック|Music|CD)").find(t) ?: return Meta()
        return Meta(album = cleanAlbum(m.groupValues[1]), artist = m.groupValues[2].trim())
    }

    /** 「[CD]」「(Amazon.co.jp限定)」などの売り場の飾りを除く。 */
    fun cleanAlbum(s: String) = s.replace(Regex("\\s*[\\[［](CD|ＣＤ|Blu-spec CD2?|SHM-CD|限定盤?|Limited Edition)[\\]］]\\s*", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\s*[(（]Amazon[^)）]*[)）]"), "").trim()

    /** ページに複数枚ぶんの曲目があるとき（Disc 1・Disc 2 …）、その一覧と選んでいるもの。 */
    var runs by mutableStateOf<List<TextScan.Run>>(emptyList())
    var runIndex by mutableStateOf(0)
    private var runTracks = 0

    /** 別の枚（Disc）の曲目に切り替える。 */
    fun useRun(k: Int) {
        val r = runs.getOrNull(k) ?: return
        runIndex = k
        titles = r.titles.filterKeys { it <= runTracks }
    }

    fun readText(text: String, trackCount: Int) {
        metaFromText(text).let { if (it.album.isNotEmpty() && meta.album.isEmpty()) meta = it }
        val rs = TextScan.runs(text).filter { it.titles.size >= 3 }
        runTracks = trackCount
        if (rs.size > 1) {
            // 複数枚組：曲数が同じ枚を選んでおき、ほかの枚にも切り替えられるようにする
            runs = rs; useRun(TextScan.pickRun(rs, trackCount)); error = null; show = true
            return
        }
        runs = emptyList()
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
            FitText(if (ScanJob.preparing) "Preparing the reader…" else if (ScanJob.reading) "Reading…" else "Read track names")
        }
        DropdownMenu(menu, { menu = false }) {
            val bctx = androidx.compose.ui.platform.LocalContext.current
            DropdownMenuItem(text = { Text("Scan the barcode") }, onClick = { menu = false; ScanJob.scanBarcode(bctx) })
            DropdownMenuItem(text = { Text("Take a photo") }, onClick = { menu = false; l.takePhoto() })
            DropdownMenuItem(text = { Text("Choose a picture") }, onClick = { menu = false; l.pickImage() })
            DropdownMenuItem(text = { Text("Find on Amazon") }, onClick = { menu = false; ScanJob.openAmazon(query) })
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
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ScanDialog(l: ScanLaunchers, trackNumbers: List<Int>) {
    if (!ScanJob.show) return
    val titles = ScanJob.titles.toSortedMap().entries.toList()
    val others = ScanJob.others
    AlertDialog(
        onDismissRequest = { ScanJob.show = false; ScanJob.found = null },
        title = { Text("Read track names") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ScanJob.found?.let { f -> item { Text(f, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) } }
                // 複数枚組：どの枚（Disc）の曲目を使うか
                if (ScanJob.runs.size > 1) item {
                    Column(Modifier.padding(bottom = 6.dp)) {
                        Text(I18n.f("This disc has {0} tracks. Choose which disc's list to use:", trackNumbers.size), style = MaterialTheme.typography.bodySmall)
                        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ScanJob.runs.forEachIndexed { k, r ->
                                val label = (r.label.ifEmpty { I18n.f("List {0}", k + 1) }.let { if (it.startsWith("Disc ")) I18n.f("Disc {0}", it.removePrefix("Disc ")) else it }) +
                                    " · " + countLabel(r.titles.size, "song")
                                androidx.compose.material3.FilterChip(selected = k == ScanJob.runIndex, onClick = { ScanJob.useRun(k) },
                                    label = { androidx.compose.material3.Text(label, maxLines = 1) })
                            }
                        }
                    }
                }
                // アルバム名・アーティスト・年（ページから分かったもの）
                val m = ScanJob.meta
                if (m.album.isNotEmpty() || m.artist.isNotEmpty()) item {
                    Column(Modifier.padding(bottom = 6.dp)) {
                        if (m.album.isNotEmpty()) androidx.compose.material3.Text(tr("Album") + "： " + m.album, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (m.artist.isNotEmpty()) androidx.compose.material3.Text(tr("Artist") + "： " + m.artist, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (m.year.isNotEmpty()) androidx.compose.material3.Text(tr("Year") + "： " + m.year, maxLines = 1)
                    }
                }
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
                // アルバム名・アーティスト・年・ジャケットも入れる
                val m = ScanJob.meta
                Ripper.edit(album = m.album.ifEmpty { null }, artist = m.artist.ifEmpty { null }, year = m.year.ifEmpty { null })
                Ripper.setCoverUrl(m.cover)
                ScanJob.show = false; ScanJob.found = null
            }) { Text(if (ScanJob.meta.album.isNotEmpty() || ScanJob.meta.artist.isNotEmpty()) "Use these names" else "Use track names") }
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
/** Amazon の商品ページの商品名・アーティスト・発売日・画像（JSON の文字列で返す）。 */
private const val META_JS = "(function(){function q(s){var e=document.querySelector(s);return e?(e.innerText||e.textContent||'').trim():'';}" +
    "var t=q('#productTitle')||q('#title');" +
    "var a='';var bl=document.querySelectorAll('#bylineInfo a, #bylineInfo .author a, .contributorNameID');for(var i=0;i<bl.length&&!a;i++){var x=(bl[i].innerText||'').trim();if(x&&!/\\u30b9\\u30c8\\u30a2|store|\\u691c\\u7d22|search/i.test(x))a=x;}" +
    "var d='';var li=document.querySelectorAll('#detailBullets_feature_div li, #productDetails_detailBullets_sections1 tr, #detailBulletsWrapper_feature_div li');for(var j=0;j<li.length;j++){var s=li[j].innerText||'';if(/\\u767a\\u58f2|Release date|Date First Available/.test(s)){d=s;break;}}" +
    "var im=document.querySelector('#landingImage, #imgBlkFront, #main-image');var u=im?(im.getAttribute('data-old-hires')||im.getAttribute('src')||''):'';" +
    "return JSON.stringify({t:t,a:a,d:d,i:u});})()"

/** ページの文字（見えない・畳まれた部分も含む。段落・改行ごとに行を分ける）。 */
private const val PAGE_TEXT_JS = "(function(){var out=[];var B=/^(P|DIV|LI|TR|H1|H2|H3|H4|H5|H6|UL|OL|TABLE|SECTION|ARTICLE|DT|DD|BR)$/;function w(n){if(n.nodeType===3){out.push(n.nodeValue);return;}if(n.nodeType!==1)return;var t=n.tagName;if(t==='SCRIPT'||t==='STYLE'||t==='NOSCRIPT'||t==='SVG')return;if(t==='BR'){out.push('\\n');return;}var b=B.test(t);if(b)out.push('\\n');for(var c=n.firstChild;c;c=c.nextSibling)w(c);if(b)out.push('\\n');}if(document.body)w(document.body);return out.join('').replace(/[ \\t\\u00a0]+/g,' ').replace(/\\n\\s*\\n+/g,'\\n');})()"

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ScanBrowser(trackCount: Int) {
    val url = ScanJob.browsing ?: return
    var web by remember { mutableStateOf<WebView?>(null) }
    var auto by remember { mutableStateOf<Map<Int, String>>(emptyMap()) } // 開いているページで自動で見つけた曲目
    var autoText by remember { mutableStateOf("") }
    var pageMeta by remember { mutableStateOf(ScanJob.Meta()) }
    // 開いているページを 1.5 秒ごとに確かめ、曲目（1 から順の番号付きの行が曲数の半分以上）があれば下に知らせる
    androidx.compose.runtime.LaunchedEffect(web) {
        val w = web ?: return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(1500)
            // 畳まれた「説明」などの見えない部分も含めて読む（行の区切りは段落・改行から）
            w.evaluateJavascript(PAGE_TEXT_JS) { js ->
                val text = runCatching { org.json.JSONArray("[$js]").getString(0) }.getOrDefault("")
                val p = TextScan.parseText(text, trackCount)
                if (p.titles.size >= (trackCount + 1) / 2) { auto = p.titles; autoText = text } else auto = emptyMap()
            }
            // 商品名（アルバム名）・アーティスト・発売年・ジャケット画像
            w.evaluateJavascript(META_JS) { js ->
                runCatching {
                    val o = org.json.JSONObject(org.json.JSONArray("[$js]").getString(0))
                    val album = ScanJob.cleanAlbum(o.optString("t"))
                    if (album.isNotEmpty()) pageMeta = ScanJob.Meta(album, o.optString("a").replace(Regex("\\s*[(（](アーティスト|Artist|演奏|作曲|Composer|Performer)[)）].*$"), "").trim(),
                        Regex("(19|20)\\d{2}").find(o.optString("d"))?.value.orEmpty(), o.optString("i"))
                }
            }
        }
    }
    Dialog(onDismissRequest = { ScanJob.browsing = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // 画面の上下（時計・ナビゲーションバー）に隠れないよう、その分あける
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).systemBarsPadding()) {
            // 使い方（初めての人向け）。曲目が見つかったら、ここに「これを使う」ボタンも出す（いちばん目につく所）
            Row(Modifier.fillMaxWidth().background(if (auto.isEmpty()) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (auto.isEmpty()) "Open the CD's product page. The track list is found automatically (from the description or the track list)."
                    else I18n.f("Track list found ({0} of {1} songs).", auto.size, trackCount),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (auto.isEmpty()) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimaryContainer)
                if (auto.isNotEmpty()) Button(onClick = {
                    ScanJob.meta = pageMeta
                    ScanJob.browsing = null
                    ScanJob.found = tr("Found on the page.")
                    ScanJob.readText(autoText, trackCount)
                }) { FitText(I18n.f("Use these ({0})", auto.size), translate = false) }
                else TextButton(onClick = { ScanJob.browsing = null }) { Text("Close") }
            }
            AndroidView(factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // スマホ版の「アプリで開く」転送を避けるため、パソコン版のページとして開く（曲目リストも載っている）
                    settings.userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
                    settings.useWideViewPort = true; settings.loadWithOverviewMode = true
                    settings.builtInZoomControls = true; settings.displayZoomControls = false
                    webViewClient = object : WebViewClient() {
                        // Amazon などがアプリを開こうとする（intent:// など）ときは、このブラウザのまま読む
                        override fun shouldOverrideUrlLoading(view: WebView, req: android.webkit.WebResourceRequest): Boolean {
                            if (!ScanJob.isAppRedirect(req.url)) return false
                            // Amazon アプリへの転送：中に書かれた商品の番号から、ブラウザ用の商品ページを開き直す
                            ScanJob.amazonPage(req.url.toString())?.let { view.loadUrl(it) }
                            return true
                        }
                        override fun onPageStarted(view: WebView, u: String?, favicon: android.graphics.Bitmap?) {
                            // サーバーからの転送で dl.amazon… に来てしまったときも同じく開き直す
                            val uri = u?.let(Uri::parse) ?: return
                            if (ScanJob.isAppRedirect(uri)) ScanJob.amazonPage(u)?.let { p -> view.stopLoading(); view.loadUrl(p) }
                        }
                    }
                    loadUrl(url)
                    web = this
                }
            }, modifier = Modifier.weight(1f).fillMaxWidth(), onRelease = { it.destroy() }) // 閉じたらページの処理も止める
            Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { if (web?.canGoBack() == true) web?.goBack() else ScanJob.browsing = null }) { Text("Back") }
                Spacer(Modifier.weight(1f))
                if (auto.isNotEmpty()) Button(onClick = {
                    ScanJob.meta = pageMeta
                    ScanJob.browsing = null
                    ScanJob.found = tr("Found on the page.")
                    ScanJob.readText(autoText, trackCount)
                }) { FitText(I18n.f("Use these ({0})", auto.size), translate = false) }
                else OutlinedButton(onClick = {
                    // 選んだ部分があればそれを、無ければページ全体の文字を読む
                    web?.evaluateJavascript("(function(){var s=window.getSelection().toString();return s&&s.length>5?s:null;})()") { sel ->
                      val picked = runCatching { org.json.JSONArray("[$sel]").optString(0, "") }.getOrDefault("").takeIf { it.isNotBlank() && it != "null" }
                      if (picked != null) { ScanJob.browsing = null; ScanJob.readText(picked, trackCount) }
                      else web?.evaluateJavascript(PAGE_TEXT_JS) { js ->
                        val text = runCatching { org.json.JSONArray("[$js]").getString(0) }.getOrDefault("")
                        ScanJob.browsing = null
                        ScanJob.readText(text, trackCount)
                      }
                    }
                }) { FitText("Read this page") }
            }
        }
    }
}

/**
 * 曲名が見つからなかったときの案内：どうすれば入れられるかを、押せば始まるボタンで示す（初めての人向け）。
 */
@Composable
fun NamesGuide(l: ScanLaunchers, query: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    androidx.compose.material3.Card(Modifier.fillMaxWidth(), colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Track names weren't found online", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                TextButton(onClick = onClose) { Text("Close") }
            }
            Text("Choose one of these. The names are filled in automatically.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            @Composable fun Step(title: String, sub: String, onClick: (() -> Unit)?) {
                Row(Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, fontWeight = FontWeight.Medium, color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSecondaryContainer)
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                    if (onClick != null) Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
            Step("Scan the barcode", "Point the camera at the barcode on the back of the case.") { ScanJob.scanBarcode(ctx) }
            Step("Find on Amazon", "Open the CD's page in the app — the track list is read automatically.") { ScanJob.openAmazon(query) }
            Step("Share from the Amazon app", "On the CD's page in the Amazon app: Share → Tuneingam. Or copy the track list and come back here.", null)
            Step("Take a photo", "Photograph the track list on the back cover or the lyric booklet.") { l.takePhoto() }
        }
    }
}
