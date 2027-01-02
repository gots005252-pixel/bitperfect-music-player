package jp.tokan.bitperfect.program

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import jp.tokan.bitperfect.DetailTop
import jp.tokan.bitperfect.Icons
import jp.tokan.bitperfect.LibNav
import jp.tokan.bitperfect.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** ニュースと音楽の番組。番組は日本語だけなので、画面の言葉も日本語で書く。 */
@Composable
fun ProgramScreen(library: List<Track>, nav: LibNav) {
    val vm = ProgramModel.get(LocalContext.current)
    var screen by rememberSaveable { mutableStateOf("home") }
    // 下のバーと時計の分は、外側の画面が空けている
    Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.systemBars)) {
        when (screen) {
            "settings" -> SettingsPage(vm, { screen = "browser" }) { screen = "home" }
            "browser" -> BrowserScreen(vm) { screen = "settings" }
            "log" -> LogPage { screen = "home" }
            else -> HomePage(vm, library, nav, { screen = "log" }) { screen = "settings" }
        }
    }
}

@Composable
private fun HomePage(vm: ProgramModel, library: List<Track>, nav: LibNav, openLog: () -> Unit, openSettings: () -> Unit) {
    val ctx = LocalContext.current
    // 許可されなくても番組は作る（天気だけ省く）
    val askPlace = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.make(library) }
    val can = vm.blocks.isNotEmpty() && (!vm.busy || vm.ready)
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav, listOf("番組の設定" to openSettings, "ログを見る" to openLog) +
            if (vm.busy || vm.segments.isEmpty()) emptyList() else listOf("音声を作り直す（${vm.delivery.label}）" to { vm.revoice(false) }, "BGMと短い音楽だけ反映する" to { vm.revoice(true) }))
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(ProgramModel.NAME, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                val sub = if (vm.blocks.isEmpty()) "最新のニュースと、あなたの曲を交互に流す番組を作ります。" else {
                    val songs = vm.segments.count { it.song }
                    "ニュース${vm.segments.count { it.news }}本・${songs}曲 · 語り ${vm.blocks.sumOf { it.ms } / 60_000}分"
                }
                Text(sub, Modifier.padding(horizontal = 4.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (can) Button({ vm.play(library) }, Modifier.fillMaxWidth()) { Icon(Icons.Play, null); Spacer(Modifier.width(8.dp)); Text("番組を聴く") }
                    if (vm.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(vm.status, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (vm.ready) "番組はできました。続けて、番組の後に流す予備のニュースを作っています。" else "10分ほどかかります。ほかのアプリを使っていても作成を続けます。", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton({ vm.stop() }) { Text("中止") }
                    } else {
                        val make = {
                            if (vm.prefs.getBoolean("weather", true) && ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) askPlace.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                            else vm.make(library)
                        }
                        if (vm.key.isEmpty()) Button(openSettings, Modifier.fillMaxWidth()) { Text("Gemini APIキーを入れる（無料）") }
                        else if (can) OutlinedButton(make, Modifier.fillMaxWidth()) { Text("新しい番組を作る") }
                        else Button(make, Modifier.fillMaxWidth()) { Text("番組を作る") }
                        val collected by produceState("") { value = withContext(Dispatchers.IO) { vm.collected() } }
                        Text(collected, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
            itemsIndexed(vm.segments) { i, s ->
                var open by remember(s) { mutableStateOf(false) }
                val playable = can && vm.blocks.any { i in it.from until it.from + it.size }
                Card(Modifier.fillMaxWidth().clickable { open = !open }, colors = if (s.song) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors()) {
                    Column(Modifier.padding(14.dp), Arrangement.spacedBy(6.dp)) {
                        Text((if (s.stock && !s.song) "［予備］" else "") + s.title, style = MaterialTheme.typography.titleMedium)
                        val text = listOf(s.script, s.comment).filter { it.isNotEmpty() }.joinToString("\n")
                        Text(Studio.plain(text), maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        if (open) {
                            if (s.note.isNotEmpty()) Text(s.note, style = MaterialTheme.typography.bodySmall)
                            s.sources.forEach { u ->
                                Text(u, Modifier.clickable { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } },
                                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                            }
                            if (playable) TextButton({ vm.play(library, i) }) { Text("ここから聴く") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchLine(label: String, on: Boolean, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.weight(1f)); Switch(on, set)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(all: List<Pair<T, String>>, now: T, set: (T) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    all.forEach { (v, label) -> FilterChip(now == v, { set(v) }, { Text(label) }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPage(vm: ProgramModel, openBrowser: () -> Unit, close: () -> Unit) {
    val ctx = LocalContext.current
    val p = vm.prefs
    var key by remember { mutableStateOf(vm.key) }
    var sites by remember { mutableStateOf(siteText(p)) }
    var model by remember { mutableStateOf(p.getString("model", ProgramModel.MODEL).orEmpty()) }
    var count by remember { mutableIntStateOf(p.getInt("topics", ProgramModel.TOPICS)) }
    var per by remember { mutableIntStateOf(p.getInt("per", ProgramModel.PER)) }
    var songs by remember { mutableStateOf(p.getString("songs", "recommend").orEmpty()) }
    var weather by remember { mutableStateOf(p.getBoolean("weather", true)) }
    var chat by remember { mutableStateOf(p.getBoolean("chat", true)) }
    var two by remember { mutableStateOf(p.getBoolean("two", true)) }
    var yomi by remember { mutableStateOf(p.getString("yomi", "").orEmpty()) }
    var jingles by remember { mutableStateOf(p.getBoolean("jingles", true)) }
    var bgm by remember { mutableIntStateOf(p.getInt("bgm", 2)) }
    var crawl by remember { mutableStateOf(p.getBoolean("crawl", true)) }
    var delivery by remember { mutableStateOf(vm.delivery) }
    var female by remember { mutableStateOf(p.getBoolean("female", true)) }
    val store = {
        if (key.trim() != vm.key) vm.key = key
        p.edit().putString("sites", sites).putString("model", model.trim()).putInt("topics", count).putInt("per", per).putString("songs", songs).putBoolean("weather", weather)
            .putString("delivery", delivery.name).putBoolean("female", female).putBoolean("crawl", crawl)
            .putBoolean("chat", chat).putBoolean("two", two).putString("yomi", yomi).putBoolean("jingles", jingles).putInt("bgm", bgm).apply()
        CrawlJob.schedule(ctx, crawl && key.isNotBlank())
    }
    val save = { store(); close() }
    BackHandler { save() }
    Scaffold(topBar = { TopAppBar({ Text("番組の設定") }, actions = { TextButton(save) { Text("保存") } }) }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("Gemini APIキー") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), supportingText = { Text("「AI と翻訳」の設定と同じ鍵です。") })
            TextButton({ runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))) } }) { Text("無料のキーを取得する") }

            Text("曲の入れ方", style = MaterialTheme.typography.titleMedium)
            Chips(listOf(1 to "ニュース1本ごとに1曲", 2 to "2本ごと", 3 to "3本ごと", 0 to "曲なし"), per) { per = it }
            if (per > 0) Chips(listOf("recommend" to "おすすめ中心", "liked" to "好きな曲中心", "all" to "全曲から"), songs) { songs = it }
            Text("ニュースの数：$count（1本 約30秒）")
            Slider(count.toFloat(), { count = it.toInt() }, valueRange = 2f..12f, steps = 9)
            SwitchLine("掛け合い・雑談・曲紹介の会話を入れる", chat) { chat = it }
            SwitchLine("最後に現在地の天気予報を読む", weather) { weather = it }

            Text("話し方", style = MaterialTheme.typography.titleMedium)
            Chips(Delivery.entries.map { it to it.label }, delivery) { delivery = it }
            if (delivery != Delivery.DEVICE) {
                Chips(listOf(true to "女性の声", false to "男性の声"), female) { female = it }
                Chips(listOf(true to "二人で話す", false to "一人で話す"), two) { two = it }
                Text("原稿をGeminiに送って音声にします。無料枠は1日20回ほどで、ニュース10本・2本ごとに1曲の番組では、予備を含めて9回ほど使います。足りない分は端末の音声になります。曲を多く挟むほど回数が増えます。", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton({ vm.key = key; vm.preview(delivery, female) }, enabled = !vm.busy) { Text(if (vm.busy) vm.status else "試し聞き") }
            vm.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(yomi, { yomi = it }, Modifier.fillMaxWidth(), label = { Text("読み辞書（1行に1つ）") }, placeholder = { Text("飯田市=いいだし") }, minLines = 2,
                supportingText = { Text("読み間違えた語・歌手名・曲名を「漢字=よみ」で登録し、番組の画面の ⋮「音声を作り直す」で反映します。") })

            Text("番組の音楽", style = MaterialTheme.typography.titleMedium)
            SwitchLine("オープニングやニュースの前に短い音楽を流す", jingles) { jingles = it }
            Text("語りの後ろのBGM")
            Chips(LEVELS.mapIndexed { i, (label, _) -> i to label }, bgm) { bgm = it }
            TuneSettings(vm)

            Text("ニュースの集め先", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(sites, { sites = it }, Modifier.fillMaxWidth(), label = { Text("対象サイト（1行に1つ）") }, minLines = 5,
                supportingText = { Text("ニュース一覧のページかRSSのURL。パーソナルラジオの設定から、そのまま貼り付けられます。利用規約で自動取得が禁止されていないサイトを登録してください。") })
            OutlinedButton({ store(); vm.error = null; openBrowser() }) { Text("ブラウザでサイトを選ぶ") }
            val more = MORE_SITES.filter { (_, u) -> u !in sites.lines().map { it.trim() } }
            if (more.isNotEmpty()) {
                OutlinedButton({ sites = (sites.trim().lines() + more.map { it.second }).filter { it.isNotBlank() }.joinToString("\n") }) { Text("手薄な分野のサイトを追加") }
                Text("追加するサイト：" + more.joinToString("、") { it.first } + "。不要なものは上の欄から消してください。", style = MaterialTheme.typography.bodySmall)
            }
            SwitchLine("約3時間おきに記事を集めておく（Wi-Fi接続中のみ）", crawl) { crawl = it }
            OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("Geminiのモデル名") }, singleLine = true)
        }
    }
}

/** 内蔵の音楽を、端末にある曲（音楽生成AIで作った曲など）に差し替える。 */
@Composable
private fun TuneSettings(vm: ProgramModel) {
    val ctx = LocalContext.current
    var target by rememberSaveable { mutableStateOf(Tune.OPEN) }
    var version by remember { mutableIntStateOf(0) } // 差し替えのたびに表示を更新する
    val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            vm.error = withContext(Dispatchers.IO) { runCatching { replaceTune(ctx, target, uri) }.exceptionOrNull()?.let { "この曲は使えません（${it.message}）" } }
            version++
        }
    }
    Text("番組の音楽を差し替える")
    key(version) {
        Tune.entries.forEach { t ->
            val own = t.file(ctx).exists()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.label + if (own) "（差し替え済み）" else "", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (own) TextButton({ t.file(ctx).delete(); version++ }) { Text("元に戻す") }
                TextButton({ target = t; pick.launch(arrayOf("audio/*")) }) { Text("選ぶ") }
            }
        }
    }
    Text("短い音楽は先頭の20秒まで、BGMは90秒までをくり返し流します。できている番組に反映するには、番組の画面の ⋮「BGMと短い音楽だけ反映する」を押してください（AIの無料枠は使いません）。", style = MaterialTheme.typography.bodySmall)
}

private fun replaceTune(ctx: Context, t: Tune, uri: Uri) {
    val f = t.file(ctx).apply { parentFile!!.mkdirs() }
    val tmp = File(f.path + ".tmp")
    try {
        (ctx.contentResolver.openInputStream(uri) ?: throw IOException("開けません")).use { i -> tmp.outputStream().use { i.copyTo(it) } }
        MediaPlayer().run { try { setDataSource(tmp.path); prepare() } finally { release() } } // 再生できる形式か確かめる
        if (!tmp.renameTo(f)) throw IOException("保存できません")
    } finally { tmp.delete() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogPage(close: () -> Unit) {
    val ctx = LocalContext.current
    val lines by produceState(emptyList<String>()) { value = withContext(Dispatchers.IO) { Diary.read(ctx).trim().lines().takeLast(3000) } }
    val list = rememberLazyListState()
    LaunchedEffect(lines) { if (lines.isNotEmpty()) list.scrollToItem(lines.lastIndex) }
    BackHandler { close() }
    Scaffold(topBar = { TopAppBar({ Text("番組のログ") }, actions = {
        TextButton({
            // 一度に渡せる量に上限があるので、新しい方から10万字まで
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, lines.joinToString("\n").takeLast(100_000))
            ctx.startActivity(Intent.createChooser(send, null))
        }, enabled = lines.isNotEmpty()) { Text("共有") }
        TextButton(close) { Text("閉じる") }
    }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), list, PaddingValues(16.dp, 8.dp)) {
            items(lines) { l ->
                val bad = listOf("失敗", "飛ばしました", "取得できません", "注意", "切れました", "止めました", "エラー", "不可", "動かせません").any { it in l }
                Text(l, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
