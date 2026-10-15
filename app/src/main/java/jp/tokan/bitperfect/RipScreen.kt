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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
fun RipScreen(nav: LibNav, onSaved: () -> Unit) {
    val ctx = LocalContext.current
    val s by Ripper.state.collectAsState()
    var verify by remember { mutableStateOf(Ripper.verify) }
    var quiet by remember { mutableStateOf(Ripper.quiet) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var settings by remember { mutableStateOf(false) }
    var offsetShown by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) { Ripper.start(ctx); verify = Ripper.verify; quiet = Ripper.quiet; offsetShown = Ripper.readOffset }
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
    DisposableEffect(Unit) { onDispose { Ripper.close() } }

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
            item { HorizontalDivider(Modifier.padding(top = 8.dp)) }
            item { GroupLabel("Import settings") }
        }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("CD") {
            if (s.toc != null && s.phase != RipState.Phase.RIPPING) {
                IconButton(onClick = { Ripper.eject() }) { Icon(Icons.Eject, "Eject") }
                IconButton(onClick = { Ripper.start(ctx) }) { Icon(Icons.Disc, "Read again") }
            }
            IconButton(onClick = { settings = true }, enabled = s.phase != RipState.Phase.RIPPING) { Icon(Icons.Tune, "Import settings") }
        }
        if (s.driveName.isNotEmpty()) Text(s.driveName, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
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
            else -> Disc(s, verify, quiet, offsetShown, onSettings = { settings = true }, onEdit = { editing = it }, onStart = ::startRip)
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
    header: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    var cover by remember { mutableStateOf(Ripper.embedCover) }
    var withArtist by remember { mutableStateOf(Ripper.nameWithArtist) }
    var eject by remember { mutableStateOf(Ripper.ejectWhenDone) }
    var offset by remember { mutableStateOf(Ripper.readOffset) }
    var offsetText by remember { mutableStateOf(Ripper.readOffset.toString()) }
    run {
        LazyColumn(contentPadding = PaddingValues(bottom = 32.dp)) {
            header()
            item { GroupLabel("Format") }
            item {
                SettingRow(
                    Icons.Note, "FLAC (lossless)", "Same as the CD, about half the size",
                    info = "FLAC (lossless)" to "The music is compressed without losing anything: decoding gives back exactly the data on the CD. Files are saved to Music/Tokan Player/Artist/Album.",
                )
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
    }
}

@Composable
private fun Center(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { content() }
}

@Composable
private fun Guide(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, lines: List<String>, button: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Pictogram(icon)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        lines.forEach { Text("• " + tr(it), Modifier.fillMaxWidth().padding(vertical = 2.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onClick) { Text(button) }
    }
}

@Composable
private fun Disc(
    s: RipState, verify: Boolean, quiet: Boolean,
    offset: Int, onSettings: () -> Unit, onEdit: (Int) -> Unit, onStart: () -> Unit,
) {
    val toc = s.toc ?: return
    val audio = toc.tracks.filter { it.audio }
    val busy = s.phase == RipState.Phase.RIPPING
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
            // アルバム情報（編集できる）
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val src = when {
                        s.step.isNotEmpty() && s.phase == RipState.Phase.READY -> tr(s.step)
                        s.info?.source != null -> tr("Names from") + " " + s.info.source
                        s.lookupFailed -> tr("Not found online — enter the names")
                        else -> ""
                    }
                    if (src.isNotEmpty()) Text(src, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(s.album, { Ripper.edit(album = it) }, label = { Text("Album") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(s.artist, { Ripper.edit(artist = it) }, label = { Text("Artist") }, singleLine = true, enabled = !busy, modifier = Modifier.weight(1f))
                        OutlinedTextField(s.year, { Ripper.edit(year = it.filter(Char::isDigit).take(4)) }, label = { Text("Year") }, singleLine = true, enabled = !busy, modifier = Modifier.width(96.dp))
                    }
                }
            }
            // 設定の要約（押すと設定画面）
            item {
                SettingRow(
                    Icons.Tune, "Import settings",
                    listOfNotNull(
                        "FLAC", tr(if (verify) "Verify" else "Read once (faster)"), tr("Quiet drive").takeIf { quiet },
                        offset.takeIf { it != 0 }?.let { (if (it > 0) "+" else "") + it + " " + tr("offset") },
                    ).joinToString(" · "),
                    onClick = if (busy) null else onSettings,
                ) { Chevron() }
            }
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
                    Box(Modifier.width(32.dp), contentAlignment = Alignment.Center) {
                        when {
                            s.results[t.number] == RipResult.FAILED || s.results[t.number] == RipResult.ERRORS ->
                                Icon(Icons.Warn, "Errors", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                            s.results[t.number] != null -> Icon(Icons.Check, "Done", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            busy && s.current == t.number -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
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
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                listOf(I18n.f("Track {0}", s.current), tr(s.step), if (s.speed > 0) "%.1f×".format(s.speed) else "").filter { it.isNotEmpty() }.joinToString(" · "),
                                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = { Ripper.cancel() }) { Text("Cancel") }
                        }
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

private fun fmt(ms: Long): String {
    val sec = ms / 1000
    return if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60) else "%d:%02d".format(sec / 60, sec % 60)
}
