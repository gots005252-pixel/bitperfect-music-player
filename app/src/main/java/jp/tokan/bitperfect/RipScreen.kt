package jp.tokan.bitperfect

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

/** CD の取り込み画面。 */
@Composable
fun RipScreen(nav: LibNav, modeSwitch: @Composable () -> Unit = {}, onSaved: () -> Unit) {
    val ctx = LocalContext.current
    val s by Ripper.state.collectAsState()
    var verify by remember { mutableStateOf(Ripper.verify) }
    var quiet by remember { mutableStateOf(Ripper.quiet) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var settings by remember { mutableStateOf(false) }
    var offsetShown by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { Ripper.start(ctx, keep = true); verify = Ripper.verify; quiet = Ripper.quiet; offsetShown = Ripper.readOffset }
    // ディスク待ちの間は 3 秒ごとに確かめる
    LaunchedEffect(s.phase) {
        if (s.phase == RipState.Phase.NO_DISC) { delay(3000); Ripper.start(ctx) }
    }
    // 取り込み中は画面を消さない（読み取りを止めないため）
    val view = LocalView.current
    DisposableEffect(s.phase) {
        view.keepScreenOn = s.phase == RipState.Phase.RIPPING
        onDispose { view.keepScreenOn = false }
    }
    // 画面を離れたらドライブを手放す（回転などで画面が作り直されるだけのときは手放さない）
    DisposableEffect(Unit) { onDispose { if ((ctx as? android.app.Activity)?.isChangingConfigurations != true) Ripper.close() } }

    // 曲名の読み取り（写真・ブラウザ）。カメラから戻ったときも受け取れるよう、画面のいちばん外側に置く
    val trackNumbers = s.toc?.tracks?.filter { it.audio }?.map { it.number }.orEmpty()
    val scan = rememberScanLaunchers(trackNumbers.size)
    // 写真の文字の読み取りに使うデータを先に用意してもらう（初回だけ取り寄せ）
    LaunchedEffect(Unit) { TextScan.prepare(ctx) }
    ScanDialog(scan, trackNumbers)
    ScanBrowser(trackNumbers.size)
    // アプリに戻ってきたとき：コピーした文字に曲目があれば自動で読み取る（Amazon などで曲目をコピーして戻るだけで入る）
    val lifecycle = @Suppress("DEPRECATION") androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, s.phase, trackNumbers.size) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && Ripper.state.value.phase == RipState.Phase.READY)
                ScanJob.checkClipboard(ctx, trackNumbers.size)
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // コピーした文字は、画面に入力の焦点が戻ってからでないと読めない（Android 10 以降）。焦点が戻ったときにも確かめる
    val rootView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(rootView, trackNumbers.size) {
        val l = android.view.ViewTreeObserver.OnWindowFocusChangeListener { has ->
            if (has && Ripper.state.value.phase == RipState.Phase.READY) rootView.postDelayed({ ScanJob.checkClipboard(ctx, trackNumbers.size) }, 300)
        }
        rootView.viewTreeObserver.addOnWindowFocusChangeListener(l)
        onDispose { runCatching { rootView.viewTreeObserver.removeOnWindowFocusChangeListener(l) } }
    }
    // 「共有」・コピーで受け取った文字：曲目を読む（ページのアドレスだけならアプリ内のブラウザで開く）
    LaunchedEffect(ScanJob.shared, s.phase) {
        val t = ScanJob.shared ?: return@LaunchedEffect
        if (s.phase != RipState.Phase.READY) return@LaunchedEffect
        ScanJob.shared = null
        val url = Regex("https?://\\S+").find(t)?.value
        // Amazon の共有リンクは、商品の番号が分かればブラウザ用の商品ページを直接開く
        if (url != null && t.lines().count { it.isNotBlank() } <= 3) ScanJob.browsing = ScanJob.amazonPage(url) ?: url
        else ScanJob.readText(t, trackNumbers.size)
    }

    // Android 9 以前は保存先への書き込み許可が要る
    val writePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) Ripper.rip(ctx, onSaved) }
    fun startRip() {
        if (Ripper.needsWritePermission() &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) writePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else Ripper.rip(ctx, onSaved)
    }

    // ドライブ・ディスク待ちの案内の下に、設定できる項目をそのまま並べる
    val withSettings: @Composable (@Composable () -> Unit) -> Unit = { guide ->
        RipSettingsList(verify, quiet, { verify = it; Ripper.verify = it }, { quiet = it; Ripper.quiet = it }) {
            item { guide() }
            item { HorizontalDivider() }
        }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("CD") {
            modeSwitch()
            if (s.toc != null && s.phase != RipState.Phase.RIPPING) {
                IconButton(onClick = { Ripper.eject() }) { Icon(Icons.Eject, "Eject") }
            }
        }
        if (s.driveName.isNotEmpty()) Text(s.driveName, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when (s.phase) {
            RipState.Phase.IDLE, RipState.Phase.LOADING -> withSettings {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(); Spacer(Modifier.height(12.dp)); Text(s.step.ifEmpty { "Looking for a CD drive…" })
                }
            }
            RipState.Phase.NO_DRIVE -> withSettings { Guide(Icons.Disc, "Connect a USB CD drive", listOf(
                "Any USB CD/DVD drive made for PCs works.",
                "Use a USB-C OTG adapter (or a drive with a USB-C cable).",
                "If the disc doesn't spin, give the drive more power: a drive with its own power supply, a Y cable, or a powered USB hub.",
            ), "Search again") { Ripper.start(ctx) } }
            RipState.Phase.NEED_PERMISSION -> withSettings { Guide(Icons.Disc, "Allow access to the drive", listOf("Tap “OK” in the dialog to let Tokan Player use the USB drive."), "Search again") { Ripper.start(ctx) } }
            RipState.Phase.NOT_CD_DRIVE -> withSettings { Guide(Icons.Warn, "This USB device isn't a CD drive", listOf("Connect a USB CD/DVD drive, then search again."), "Search again") { Ripper.start(ctx) } }
            RipState.Phase.NO_DISC -> withSettings { Guide(Icons.Disc, "Insert a music CD", listOf("The disc is read automatically once it's in the drive."), "Read disc") { Ripper.start(ctx) } }
            RipState.Phase.ERROR -> withSettings { Guide(Icons.Warn, "Couldn't read the disc", listOfNotNull(s.message, tr("Check the cable and the drive's power, then try again.")), "Try again") { Ripper.start(ctx) } }
            else -> Disc(s, verify, quiet, scan, offsetShown, onSettings = { settings = true },
                onVerify = { verify = it; Ripper.verify = it }, onQuiet = { quiet = it; Ripper.quiet = it }, onEdit = { editing = it }, onStart = ::startRip)
        }
    }

    if (settings) RipSettingsSheet(
        verify, quiet, onVerify = { verify = it; Ripper.verify = it }, onQuiet = { quiet = it; Ripper.quiet = it },
    ) { settings = false; offsetShown = Ripper.readOffset }

    editing?.let { n ->
        var text by remember(n) { mutableStateOf(s.titles[n].orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(I18n.f("Track {0}", n)) },
            text = { OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { Ripper.editTitle(n, text); editing = null }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }
}

/** 取り込みの設定（画面下から出る一覧）。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun RipSettingsSheet(verify: Boolean, quiet: Boolean, onVerify: (Boolean) -> Unit, onQuiet: (Boolean) -> Unit, onDismiss: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss) {
        RipSettingsList(verify, quiet, onVerify, onQuiet) { item { SheetTitle("Import settings") } }
    }
}

/**
 * 取り込みの設定項目（項目ごとに ⓘ で説明）。[header] の後に並べる。
 * ドライブやディスクがなくても、何を設定できるか分かるように CD 画面の最初からも表示する。
 */
@Composable
private fun RipSettingsList(
    verify: Boolean, quiet: Boolean, onVerify: (Boolean) -> Unit, onQuiet: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    expandable: Boolean = false,      // true：見出し行を押すと設定を開閉（ディスク読み込み後の画面）
    enabled: Boolean = true,
    footer: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
    header: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var cover by remember { mutableStateOf(Ripper.embedCover) }
    var fmt by remember { mutableStateOf(Ripper.format) }
    var flacLevel by remember { mutableStateOf(Ripper.flacLevel) }
    var aacKbps by remember { mutableStateOf(Ripper.aacKbps) }
    var mp3Mode by remember { mutableStateOf(Ripper.mp3Mode) }
    var withArtist by remember { mutableStateOf(Ripper.nameWithArtist) }
    var eject by remember { mutableStateOf(Ripper.ejectWhenDone) }
    var offset by remember { mutableStateOf(Ripper.readOffset) }
    var offsetText by remember { mutableStateOf(Ripper.readOffset.toString()) }
    run {
        LazyColumn(modifier, contentPadding = PaddingValues(bottom = if (expandable) 12.dp else 32.dp)) {
            header()
            if (expandable) item {
                // 見出し：今の設定の要約。押すとこの場で設定が開く
                SettingRow(
                    Icons.Tune, "Import settings",
                    listOfNotNull(
                        formatShort(), tr(if (verify) "Verify" else "Read once (faster)"), tr("Quiet drive").takeIf { quiet },
                        offset.takeIf { it != 0 }?.let { (if (it > 0) "+" else "") + it + " " + tr("offset") },
                    ).joinToString(" · "),
                    active = enabled,
                    onClick = if (enabled) ({ open = !open }) else null,
                ) {
                    Icon(Icons.Down, if (open) "Close" else "Open", Modifier.size(24.dp).graphicsLayer { rotationZ = if (open && enabled) 180f else 0f },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!expandable || (open && enabled)) {
            item { GroupLabel("Format") }
            item {
                SettingRow(
                    Icons.Note, formatTitle(fmt), formatSub(fmt, flacLevel, aacKbps, mp3Mode),
                    info = "Format" to tr("FLAC: lossless. Decodes to exactly the data on the CD, about half the size of WAV. Best for keeping your collection.") + "\n\n" +
                        tr("AAC (.m4a): small files with very good sound; 256 kbps is hard to tell from the CD. Plays on phones, cars and iTunes.") + "\n\n" +
                        tr("MP3: plays almost everywhere, including older car stereos. Choose 320 kbps or V0 for good sound.") + "\n\n" +
                        tr("WAV: the CD data uncompressed. Largest files; some players can't show its tags.") + "\n\n" +
                        tr("Files are saved to Music/Tokan Player/Artist/Album."),
                )
            }
            item {
                ChipRow(listOf("flac" to "FLAC", "aac" to "AAC", "mp3" to "MP3", "wav" to "WAV"), fmt) { fmt = it; Ripper.format = it }
            }
            item {
                when (fmt) {
                    "flac" -> ChipRow(listOf("0" to tr("Fast"), "1" to tr("Standard"), "2" to tr("Smallest")), flacLevel.toString(), label = "Compression") {
                        flacLevel = it.toInt(); Ripper.flacLevel = flacLevel
                    }
                    "aac" -> ChipRow(listOf(128, 160, 192, 256, 320).map { "$it" to "$it" }, aacKbps.toString(), label = "kbps") {
                        aacKbps = it.toInt(); Ripper.aacKbps = aacKbps
                    }
                    "mp3" -> ChipRow(listOf("128", "192", "256", "320", "V2", "V0").map { it to it }, mp3Mode, label = "kbps / VBR") {
                        mp3Mode = it; Ripper.mp3Mode = it
                    }
                    else -> {}
                }
            }
            item {
                SwitchRow(Icons.Disc, "Embed cover art", if (cover) "Album art saved inside each file" else "No artwork in files", cover,
                    info = "Embed cover art" to "When the album is found online, its front cover (500 px JPEG) is stored in every file so other players show it too.",
                ) { cover = it; Ripper.embedCover = it }
            }
            item {
                SwitchRow(Icons.Folder, "Artist in file names", if (withArtist) "01 Artist - Title.flac" else "01 Title.flac", withArtist,
                    info = "Artist in file names" to "Useful for compilations with a different artist on each track. Folders are always Artist / Album.",
                ) { withArtist = it; Ripper.nameWithArtist = it }
            }
            item { GroupLabel("Accuracy") }
            item {
                SwitchRow(
                    Icons.Check, "Verify", if (verify) "Read twice and compare" else "Read once (faster)", verify,
                    info = "Verify" to "Each track is read twice and compared. Where the reads differ (scratches, dust), those parts are read again until two reads agree. Takes about twice as long.",
                    onChange = onVerify,
                )
            }
            item {
                SettingRow(
                    Icons.Tune, "Drive read offset", if (offset == 0) tr("Not corrected") else I18n.f("{0} samples", (if (offset > 0) "+" else "") + offset),
                    info = "Drive read offset" to "Every CD drive model reads audio a fixed number of samples early or late. Enter your drive's value from the AccurateRip drive offset list (search the model name, e.g. \"+6\") so the files match the disc exactly. Leave 0 if unsure — the sound is the same either way.",
                ) {
                    androidx.compose.material3.OutlinedTextField(
                        offsetText, { v ->
                            offsetText = v.filter { it.isDigit() || it == '-' || it == '+' }.take(6)
                            offsetText.removePrefix("+").toIntOrNull()?.let { offset = it.coerceIn(-3000, 3000); Ripper.readOffset = offset }
                        },
                        singleLine = true, modifier = Modifier.width(96.dp),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                    )
                }
            }
            item { GroupLabel("Drive") }
            item {
                SwitchRow(
                    Icons.Loud, "Quiet drive", if (quiet) "Slower spin (8×)" else "Full speed", quiet,
                    info = "Quiet drive" to "Asks the drive to spin slower so it makes less noise. Some drives ignore this.",
                    onChange = onQuiet,
                )
            }
            item {
                SwitchRow(Icons.Eject, "Eject when done", if (eject) "Opens the tray after the last track" else "Disc stays in the drive", eject) {
                    eject = it; Ripper.ejectWhenDone = it
                }
            }
            }
            footer()
        }
    }
}

/** 横並びの選択肢（1 行に収まらなければ横に流す）。[label] は左端の小さな見出し。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ChipRow(options: List<Pair<String, String>>, selected: String, label: String? = null, onSelect: (String) -> Unit) {
    // 1 行の区切りボタン（折り返さない・幅いっぱいに等分）。label は上の行の見出しで分かるので表示しない
    Segmented(options, selected, Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp), onSelect = onSelect)
}

private fun formatTitle(f: String) = when (f) { "aac" -> "AAC (.m4a)"; "mp3" -> "MP3"; "wav" -> "WAV"; else -> "FLAC (lossless)" }

/** 形式の説明と、CD 1 時間ぶんのおおよその大きさ。 */
private fun formatSub(f: String, level: Int, aac: Int, mp3: String): String {
    val mbPerHour = when (f) {
        "aac" -> aac * 450 / 1000
        "mp3" -> when (mp3) { "V0" -> 110; "V2" -> 85; else -> (mp3.toIntOrNull() ?: 320) * 450 / 1000 }
        "wav" -> 635
        else -> when (level) { 0 -> 370; 2 -> 340; else -> 350 }
    }
    val kind = when (f) { "aac", "mp3" -> tr("Compressed (lossy)"); "wav" -> tr("Uncompressed"); else -> tr("Same as the CD") }
    return kind + " · " + I18n.f("about {0} MB per hour", mbPerHour)
}

private fun formatShort(): String = when (Ripper.format) {
    "aac" -> "AAC ${Ripper.aacKbps}k"; "mp3" -> "MP3 " + Ripper.mp3Mode.let { if (it.startsWith("V")) it else "${it}k" }
    "wav" -> "WAV"; else -> "FLAC"
}

@Composable
private fun Center(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { content() }
}

@Composable
internal fun Guide(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, lines: List<String>, button: String, onClick: () -> Unit) {
    // 1 行にまとめた案内：絵記号・見出し（＋1 行目の説明）・ⓘ（説明の全文）・ボタン
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Pictogram(icon)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            FitText(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            lines.firstOrNull()?.let { FitText(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (lines.isNotEmpty()) InfoButton(tr(title), lines.joinToString("\n\n") { "• " + tr(it) })
        TextButton(onClick = onClick) { FitText(button) }
    }
}

@Composable
private fun Disc(
    s: RipState, verify: Boolean, quiet: Boolean, scan: ScanLaunchers,
    offset: Int, onSettings: () -> Unit, onVerify: (Boolean) -> Unit, onQuiet: (Boolean) -> Unit, onEdit: (Int) -> Unit, onStart: () -> Unit,
) {
    val toc = s.toc ?: return
    val audio = toc.tracks.filter { it.audio }
    val busy = s.phase == RipState.Phase.RIPPING
    Column(Modifier.fillMaxSize()) {
        // アルバム情報 → 取り込みの設定（その場で開閉）→ 曲の一覧
        RipSettingsList(verify, quiet, onVerify, onQuiet, Modifier.weight(1f), expandable = true, enabled = !busy, footer = {
            item { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
            item {
                val all = audio.all { it.number in s.selected }
                Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { Ripper.selectAll(!all) }.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(all, { Ripper.selectAll(it) }, enabled = !busy)
                    Text(countLabel(audio.size, "song") + " · " + fmt(audio.sumOf { it.durationMs }), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            }
            items(audio, key = { it.number }) { t ->
                Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { onEdit(t.number) }.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(t.number in s.selected, { Ripper.toggle(t.number) }, enabled = !busy)
                    Text("%2d".format(t.number), Modifier.width(28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(s.titles[t.number].orEmpty().ifBlank { I18n.f("Track {0}", t.number) }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(fmt(t.durationMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // 各トラックの進み具合：読み取り中は %（照合を含む）、読み終えて保存待ちは「保存待ち」、保存済みは ✓
                    Box(Modifier.width(52.dp), contentAlignment = Alignment.CenterEnd) {
                        val p = s.perTrack[t.number]
                        when {
                            s.results[t.number] == RipResult.FAILED || s.results[t.number] == RipResult.ERRORS ->
                                Icon(Icons.Warn, "Errors", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                            s.results[t.number] != null -> Icon(Icons.Check, "Done", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            busy && p != null && p >= 1f -> FitText("Saving", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            busy && p != null -> FitText("${(p * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold, translate = false)
                            busy && t.number in s.selected -> FitText("–", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, translate = false)
                        }
                    }
                }
            }
                }) {

            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val src = when {
                        s.step.isNotEmpty() && s.phase == RipState.Phase.READY -> tr(s.step)
                        s.info?.source == "MusicBrainz*" -> tr("Names from MusicBrainz (a disc with matching track lengths — please check)")
                        s.info?.source != null -> tr("Names from") + " " + s.info.source
                        s.lookupFailed -> tr("Not found online — enter the names")
                        else -> ""
                    }
                    if (src.isNotEmpty()) Text(src, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    // 候補が複数あるとき：別の盤の名前に切り替える
                    if (s.candidates.size > 1 && !busy) androidx.compose.material3.TextButton(onClick = { Ripper.useCandidate((s.candidate + 1) % s.candidates.size) }) {
                        Text(I18n.f("Other candidate ({0}/{1})", s.candidate + 1, s.candidates.size) + " · " +
                            s.candidates[(s.candidate + 1) % s.candidates.size].let { c -> c.albumArtist + " – " + c.album }, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    OutlinedTextField(s.album, { Ripper.edit(album = it) }, label = { FitText("Album") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(s.artist, { Ripper.edit(artist = it) }, label = { FitText("Artist") }, singleLine = true, enabled = !busy, modifier = Modifier.weight(1f))
                        OutlinedTextField(s.year, { Ripper.edit(year = it.filter(Char::isDigit).take(4)) }, label = { FitText("Year") }, singleLine = true, enabled = !busy, modifier = Modifier.width(96.dp))
                    }
                    // 曲名が見つからなかったとき：入れ方の案内（押せばそのまま始まる）
                    var guideClosed by androidx.compose.runtime.saveable.rememberSaveable(s.toc?.leadout) { mutableStateOf(false) }
                    val noNames = s.titles.values.count { it.isNotBlank() } < (s.titles.size + 1) / 2
                    if (!busy && s.phase == RipState.Phase.READY && !guideClosed && (s.lookupFailed || s.info == null) && noNames && !s.searching)
                        NamesGuide(scan, (s.artist + " " + s.album).trim()) { guideClosed = true }
                    // ディスクの ID で見つからないとき：ジャケット・歌詞カードの写真から読む／入力した名前で曲目を探す
                    if (!busy && s.phase == RipState.Phase.READY) {
                        val lctx = androidx.compose.ui.platform.LocalContext.current
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ScanButton(scan, (s.artist + " " + s.album).trim())
                            if (s.album.isNotBlank() || s.artist.isNotBlank()) OutlinedButton(onClick = { Ripper.searchByName(lctx) }, enabled = !s.searching) {
                                if (s.searching) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp)) }
                                FitText(if (s.searching) "Searching…" else "Find track names")
                            }
                        }
                    }
                }
            }
        }
        // 下部：開始 / 進み具合 / 完了
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (s.phase) {
                    RipState.Phase.RIPPING -> {
                        val saving = s.step == "Saving"
                        // 1 行目：いまの曲（何曲目・何をしているか・その曲の %）
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FitText(
                                if (saving) I18n.f("Saving files ({0} / {1})", s.saved, s.trackCount)
                                else listOf(I18n.f("Track {0} / {1}", s.trackPos, s.trackCount), tr(s.step)).filter { it.isNotBlank() }.joinToString(" · "),
                                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, translate = false,
                            )
                            if (!saving) FitText("${(s.trackProgress * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium, translate = false)
                        }
                        if (!saving) LinearProgressIndicator(progress = { s.trackProgress }, modifier = Modifier.fillMaxWidth().height(3.dp))
                        // 2 行目：全体（%・残り時間・速さ）
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FitText(
                                listOfNotNull(
                                    I18n.f("Overall {0}%", (s.progress * 100).toInt()),
                                    if (s.etaSec >= 0 && !saving) I18n.f("about {0} left", etaText(s.etaSec)) else null,
                                    if (s.speed > 0 && !saving) "%.1f×".format(s.speed) else null,
                                    if (s.saved > 0 && !saving) I18n.f("{0} saved", s.saved) else null,
                                ).joinToString(" · "),
                                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, translate = false,
                            )
                            TextButton(onClick = { Ripper.cancel() }) { Text("Cancel") }
                        }
                        FitText("Continues in the background — you can switch apps or turn the screen off.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    RipState.Phase.DONE -> {
                        val bad = s.results.count { it.value == RipResult.ERRORS || it.value == RipResult.FAILED }
                        val fixed = s.results.count { it.value == RipResult.CORRECTED }
                        Text(
                            when {
                                bad > 0 -> I18n.f("Done — {0} tracks may have errors", bad)
                                fixed > 0 -> I18n.f("Done — {0} tracks needed re-reading (fixed)", fixed)
                                s.results.values.all { it == RipResult.VERIFIED } -> tr("Done — every track verified")
                                else -> tr("Done")
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                        s.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { Ripper.eject() }) { Icon(Icons.Eject, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Eject") }
                            OutlinedButton(onClick = onStart) { Text("Import again") }
                        }
                    }
                    else -> {
                        s.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        Button(onClick = onStart, enabled = s.selected.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                            Text(I18n.f("Import {0} tracks", s.selected.size))
                        }
                    }
                }
            }
        }
    }
}

internal fun fmt(ms: Long): String {
    val sec = ms / 1000
    return if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)
}
