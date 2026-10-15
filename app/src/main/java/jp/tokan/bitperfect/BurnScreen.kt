package jp.tokan.bitperfect

import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** CD 画面：「取り込み」と「書き込み」を切り替える。 */
@Composable
fun CdScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav) {
    var mode by rememberSaveable { mutableStateOf("rip") }
    val ripping by Ripper.state.collectAsState()
    val burning by Burner.state.collectAsState()
    val locked = ripping.phase == RipState.Phase.RIPPING || burning.busy // 動作中は切り替えない（ドライブを共有するため）
    val switch: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = mode == "rip", enabled = !locked, onClick = { mode = "rip" }, label = { FitText("Import (rip)") })
            FilterChip(selected = mode == "burn", enabled = !locked, onClick = { mode = "burn" }, label = { FitText("Burn a CD") })
        }
    }
    if (mode == "rip") RipScreen(nav, switch) { lvm.refresh() }
    else BurnScreen(lib, lvm, nav, null, showBack = false, modeSwitch = switch)
}

/** プレイリストから音楽 CD を作る画面。 */
@Composable
fun BurnScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, initialPlaylist: Long?, showBack: Boolean, modeSwitch: @Composable () -> Unit = {}) {
    val ctx = LocalContext.current
    val s by Burner.state.collectAsState()
    var pid by rememberSaveable { mutableStateOf(initialPlaylist ?: lib.playlists.firstOrNull()?.id ?: -1L) }
    var speed by remember { mutableStateOf(0) }
    var test by remember { mutableStateOf(false) }
    var eject by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        Ripper.close() // 取り込み側が開いていれば手放す
        Burner.start(ctx); speed = Burner.speed; test = Burner.testFirst; eject = Burner.ejectWhenDone
    }
    LaunchedEffect(s.phase) { if (s.phase == BurnState.Phase.NO_DISC) { delay(3000); Burner.start(ctx) } }
    val view = LocalView.current
    DisposableEffect(s.busy) { view.keepScreenOn = s.busy; onDispose { view.keepScreenOn = false } }
    DisposableEffect(Unit) { onDispose { Burner.close() } }

    val playlist = lib.playlists.firstOrNull { it.id == pid }
    val tracks = remember(playlist, lib.tracks) { playlist?.let { lvm.tracksOf(it) } ?: emptyList() }
    val need = Burner.sectorsNeeded(tracks)
    val cap = s.disc?.capacitySectors ?: 0

    Column(Modifier.fillMaxSize()) {
        if (showBack) DetailTop(nav)
        ScreenTitle(if (showBack) "Burn a CD" else "CD") {
            if (!s.busy && s.disc != null) IconButton(onClick = { Burner.eject() }) { Icon(Icons.Eject, "Eject") }
            if (!s.busy) IconButton(onClick = { Burner.start(ctx) }) { Icon(Icons.Disc, "Check the disc again") }
        }
        modeSwitch()
        if (s.driveName.isNotEmpty()) Text(s.driveName, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
            // ドライブ・ディスクの状態
            item {
                when (s.phase) {
                    BurnState.Phase.IDLE, BurnState.Phase.LOADING -> Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    BurnState.Phase.NO_DRIVE -> Guide(Icons.Disc, "Connect a USB CD drive that can write CDs", listOf(
                        "Most USB DVD writers (the kind sold for PCs) can make audio CDs.",
                        "Use a USB-C OTG adapter. If the drive doesn't spin, give it more power (Y cable or powered hub).",
                    ), "Search again") { Burner.start(ctx) }
                    BurnState.Phase.NEED_PERMISSION -> Guide(Icons.Disc, "Allow access to the drive", listOf("Tap “OK” in the dialog to let Tokan Player use the USB drive."), "Search again") { Burner.start(ctx) }
                    BurnState.Phase.NOT_CD_DRIVE -> Guide(Icons.Warn, "This USB device isn't a CD drive", listOf("Connect a USB CD/DVD drive, then search again."), "Search again") { Burner.start(ctx) }
                    BurnState.Phase.NO_DISC -> Guide(Icons.Disc, "Insert a blank CD-R", listOf("CD-R works in almost every CD player. CD-RW can be erased and reused, but some older players can't read it."), "Check the disc") { Burner.start(ctx) }
                    else -> DiscRow(s)
                }
            }
            if (!s.canWrite) item { Text("⚠ " + tr("This drive may not be able to write CDs."), Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
            if (s.disc?.let { !it.blank && it.erasable } == true && !s.busy) item {
                OutlinedButton(onClick = { Burner.erase(ctx) }, Modifier.padding(horizontal = 20.dp)) { Text("Erase this CD-RW") }
            }
            // プレイリスト
            item { GroupLabel("Playlist") }
            if (lib.playlists.isEmpty()) item { Text("Make a playlist in Music → Playlists first.", Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(lib.playlists, key = { it.id }) { p ->
                val ts = remember(p, lib.tracks) { lvm.tracksOf(p) }
                Row(Modifier.fillMaxWidth().clickable(enabled = !s.busy) { pid = p.id }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = p.id == pid, onClick = { if (!s.busy) pid = p.id })
                    Column(Modifier.weight(1f)) {
                        FitText(p.name, translate = false)
                        FitText(countLabel(ts.size, "song") + " · " + fmt(ts.sumOf { it.durationMs }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, translate = false)
                    }
                }
            }
            // 長さとディスクの容量
            if (tracks.isNotEmpty()) item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    val capText = if (cap > 0) fmt(cap * 1000L / 75) else "74:00 / 80:00"
                    val over = cap > 0 && need > cap
                    LinearProgressIndicator(progress = { if (cap > 0) (need.toFloat() / cap).coerceAtMost(1f) else need / (80f * 60 * 75) }, modifier = Modifier.fillMaxWidth(),
                        color = if (over) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    FitText(fmt(need * 1000L / 75) + " / " + capText + (if (over) "  ⚠ " + tr("Too long for this disc") else ""),
                        Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, translate = false,
                        color = if (over) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // 設定
            item { GroupLabel("Burn settings") }
            item {
                SettingRow(Icons.Tune, "Write speed", if (speed == 0) tr("Fastest") else "${speed}×",
                    info = "Write speed" to "A slower speed can make discs that older CD players and car stereos read more reliably. The drive picks the nearest speed it supports.")
            }
            item { ChipRow(listOf("0" to tr("Fastest"), "24" to "24×", "16" to "16×", "8" to "8×", "4" to "4×"), speed.toString()) { speed = it.toInt(); Burner.speed = speed } }
            item {
                SwitchRow(Icons.Check, "Test write first", if (test) "Simulate, then write for real" else "Write right away", test,
                    info = "Test write first" to "The drive runs the whole burn without turning the laser on, to check that the data keeps up. Then it writes for real. Takes about twice as long.",
                ) { test = it; Burner.testFirst = it }
            }
            item { SwitchRow(Icons.Eject, "Eject when done", if (eject) "Opens the tray after finishing" else "Disc stays in the drive", eject) { eject = it; Burner.ejectWhenDone = it } }
            item {
                SettingRow(Icons.Info2, "How the CD is made", "Audio CD · 2-second gaps between tracks", active = false,
                    info = "How the CD is made" to "Each song is written as a CD audio track (44.1 kHz / 16-bit). Songs already in CD format are written unchanged; others are converted with high-quality resampling and dithering. Tracks are written one at a time (Track-At-Once), so there is a 2-second gap between them, and the disc is closed at the end so ordinary CD players can play it.")
            }
            // 曲
            if (tracks.isNotEmpty()) {
                item { GroupLabel("Tracks") }
                items(tracks.size) { i ->
                    val t = tracks[i]
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("%2d".format(i + 1), Modifier.width(28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(t.displayTitle, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(fmt(t.durationMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                            if (s.busy && s.current == i + 1) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            else if (s.busy && s.current > i + 1 || s.phase == BurnState.Phase.DONE) Icon(Icons.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
        // 下部：開始・進み具合・結果
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    s.busy -> {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FitText(listOf(tr(s.step), if (s.total > 0) "${s.current} / ${s.total}" else "").filter { it.isNotEmpty() }.joinToString(" · "), Modifier.weight(1f), translate = false)
                            if (s.phase != BurnState.Phase.FINALIZING) TextButton(onClick = { Burner.cancel() }) { Text("Cancel") }
                        }
                    }
                    s.phase == BurnState.Phase.DONE -> FitText("Done — the CD is ready to play", fontWeight = FontWeight.SemiBold)
                    else -> {
                        s.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        val ok = s.phase == BurnState.Phase.READY && s.disc?.blank == true && tracks.isNotEmpty() && (cap == 0 || need <= cap)
                        Button(onClick = { Burner.burn(ctx, tracks) }, enabled = ok, modifier = Modifier.fillMaxWidth()) { FitText(I18n.f("Burn {0} tracks", tracks.size), translate = false) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscRow(s: BurnState) {
    val d = s.disc
    val (title, sub) = when {
        s.phase == BurnState.Phase.ERROR && d == null -> tr("Couldn't read the disc") to (s.message ?: "")
        d == null -> tr("Checking the disc…") to ""
        d.blank -> (if (d.erasable) tr("Blank CD-RW") else tr("Blank CD-R")) to I18n.f("{0} available", fmt(d.capacitySectors * 1000L / 75))
        d.appendable || !d.blank -> tr("This disc already has data") to tr(if (d.erasable) "Erase it below, or insert a blank CD-R." else "Insert a blank CD-R.")
        else -> "" to ""
    }
    SettingRow(Icons.Disc, title, sub.ifEmpty { null }, active = d?.blank == true)
}
