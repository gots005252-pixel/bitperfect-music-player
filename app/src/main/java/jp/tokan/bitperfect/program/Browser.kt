package jp.tokan.bitperfect.program

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/** AI利用の拒否がなく、本文も取れると測定で確かめたサイト。規約は利用者が確認して登録する。 */
private val SUGGESTED = listOf(
    "FNN" to "https://www.fnn.jp/", "AFPBB News" to "https://www.afpbb.com/",
    "ITmedia" to "https://www.itmedia.co.jp/news/", "Impress Watch" to "https://www.watch.impress.co.jp/", "GIGAZINE" to "https://gigazine.net/",
)

/** 手薄になりやすい分野のサイト。robots.txtの拒否がなく本文が取れることを測定で確かめた（2027-01-01）。 */
val MORE_SITES = listOf(
    "農林水産省" to "https://www.maff.go.jp/j/press/index.html", "文化庁" to "https://www.bunka.go.jp/koho_hodo_oshirase/hodohappyo/index.html",
    "ジェトロ（海外経済）" to "https://www.jetro.go.jp/rss/biznews.xml", "国連広報センター" to "https://www.unic.or.jp/",
    "JSTアジア科学" to "https://spap.jst.go.jp/feed/rss.xml", "美術手帖" to "https://bijutsutecho.com/magazine/news",
    "nippon.com" to "https://www.nippon.com/ja/rss-all/", "飯田経済新聞" to "https://iida.keizai.biz/", "松本経済新聞" to "https://matsumoto.keizai.biz/",
)

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(vm: ProgramModel, close: () -> Unit) {
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    var url by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var added by remember { mutableStateOf("") }
    val web = remember {
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.blockNetworkImage = true // 通信量を抑える。リンクは文字で選べる
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.url.scheme !in listOf("http", "https")
                override fun onPageStarted(v: WebView, u: String, icon: Bitmap?) { url = u; input = u; vm.error = null; added = "" }
                override fun doUpdateVisitedHistory(v: WebView, u: String, reload: Boolean) { url = u; input = u }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { web.destroy() } }
    BackHandler { if (web.canGoBack()) web.goBack() else close() }
    fun go(s: String) {
        val t = s.trim()
        if (t.isEmpty()) return
        focus.clearFocus()
        web.loadUrl(if (t.contains('.') && !t.contains(' ')) Web.https(t) else "https://www.google.com/search?q=" + Uri.encode(t))
    }
    Scaffold(
        topBar = { TopAppBar({ Text("サイトを選ぶ") }, actions = { TextButton(close, enabled = !vm.busy) { Text("設定へ戻る") } }) },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp, 8.dp)) {
                    val msg = if (vm.busy) vm.status else vm.error ?: added.ifEmpty { "ニュースの一覧が並ぶページ（「政治」「国際」など）を開いてください。" }
                    Text(msg, style = MaterialTheme.typography.bodySmall)
                    Button({ added = ""; vm.checkSite(url) }, Modifier.fillMaxWidth(), enabled = !vm.busy && url.startsWith("http")) { Text("このページを巡回する") }
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding()) {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().padding(16.dp, 0.dp), label = { Text("URLか検索語") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go(input) }))
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(16.dp, 0.dp), Arrangement.spacedBy(8.dp)) {
                SUGGESTED.forEach { (name, u) -> SuggestionChip({ go(u) }, { Text(name) }) }
            }
            AndroidView({ web }, Modifier.fillMaxSize().clipToBounds()) // 読み込み前の白い画面が上の欄に重なるのを防ぐ
        }
    }
    vm.candidate?.let { c ->
        AlertDialog({ vm.candidate = null }, title = { Text("${c.count}件の記事が見つかりました") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    c.titles.forEach { Text("・$it", maxLines = 2, style = MaterialTheme.typography.bodyMedium) }
                    Text("本文は平均${c.chars}字" + if (c.chars < 400) "。短めなので短いニュースになります" else "")
                    Text("利用規約で自動取得やAIでの利用が禁止されていないか、登録前に確認してください。", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton({ vm.addSite(c.url); added = "登録しました：${c.url}"; vm.candidate = null }) { Text("登録する") } },
            dismissButton = { TextButton({ vm.candidate = null }) { Text("やめる") } })
    }
}
