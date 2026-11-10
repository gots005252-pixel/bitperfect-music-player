package jp.tokan.bitperfect

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

// ---------------------------------------------------------------- ミニプレーヤー（ライブラリ画面の下部）

@Composable
fun MiniPlayer(s: UiState, art: Bitmap?, vm: PlayerEngine, onOpen: () -> Unit) {
    val t = s.current ?: return
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column {
            LinearProgressIndicator(
                progress = { if (s.durationMs > 0) (s.positionMs.toFloat() / s.durationMs).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
            )
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                AlbumArt(t.albumId, Modifier.size(44.dp), 6.dp, bitmap = art)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(routeColors(s.routeOk).first))
                        Spacer(Modifier.width(6.dp))
                        Text(t.displayArtist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                IconButton(onClick = vm::togglePlay) { Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, "Play/Pause") }
                IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex || s.repeat == Repeat.ALL) { Icon(Icons.Next, "Next") }
            }
        }
    }
}

/** 出力経路の色：緑 = OS が変換しない（DAC 直結）、黄 = OS ミキサー経由、灰 = 未再生。 */
@Composable
private fun routeColors(ok: Boolean?): Pair<Color, Color> = when (ok) {
    true -> Color(0xFF2E7D32) to Color(0xFFC8E6C9)
    false -> Color(0xFF8D6200) to Color(0xFFFFE0A3)
    null -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
}

// ---------------------------------------------------------------- 再生画面（全画面）
// 画面に常に出すのは「曲・シーク・操作・音量・音色ボタン・出力の状態」だけ。音質の切替は「サウンド」シート、技術情報は「詳細」シートへ。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(s: UiState, art: Bitmap?, vm: PlayerEngine, actions: TrackActions, onClose: () -> Unit, onArtist: (String) -> Unit, onAlbum: (Track) -> Unit) {
    var showDetails by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showSound by remember { mutableStateOf(false) }
    var showOutput by remember { mutableStateOf(false) }
    var showLyrics by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val t = s.current
    val lyricsOk = t != null && !t.live && !t.podcast

    // 縦にスクロールさせない：ジャケット画像は、ほかの部品を置いて残った高さに収まる大きさまで縮める。
    // 画面の高さがどうしても足りないとき（横向きなど）だけスクロールにする
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val fits = maxHeight >= 680.dp
    Column(if (fits) Modifier.fillMaxSize() else Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Down, "Close") }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { showOutput = true }) {
                Icon(Icons.Speaker, "Output", tint = if (s.castName != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            if (lyricsOk) IconButton(onClick = { showLyrics = !showLyrics }) {
                Icon(Icons.Lyrics, "Lyrics", tint = if (showLyrics) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
            IconButton(onClick = { showQueue = true }) { Icon(Icons.Queue, "Queue") }
            // 右上の 3 つ（検索・メニュー・設定）。メニューにはこの画面の項目を先に並べる
            TopActions(listOfNotNull(
                ("Add to playlist" to { actions.addToPlaylist(t!!) }).takeIf { t != null && !t.podcast && !t.live },
                ("Go to album" to { onAlbum(t!!) }).takeIf { t != null && !t.isRemote },
                ("Edit tags…" to { actions.editTags?.invoke(t!!) ?: Unit }).takeIf { t != null && actions.editTags != null && TagEditor.editable(t) },
                "Playback details" to { showDetails = true },
            ))
        }
        // 歌詞を開いている間は、ジャケットの場所に歌詞を出す
        if (showLyrics && lyricsOk && t != null) {
            LyricsPanel(t, s, vm, actions, if (fits) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth().height(360.dp))
        } else if (fits) Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            AlbumArt(t?.albumId ?: 0, Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true), 20.dp, bitmap = art)
        } else AlbumArt(t?.albumId ?: 0, Modifier.padding(horizontal = 28.dp, vertical = 8.dp).fillMaxWidth().aspectRatio(1f), 20.dp, bitmap = art)

        Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp)) {
            Text(t?.displayTitle ?: "Nothing playing", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (t != null) {
                // ネットラジオ：いま流れている曲名（放送局が送ってくる場合）
                if (t.live) Radio.nowTitle.value?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                Text(t.displayArtist, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { onArtist(t.groupArtist) })
            }
        }
        SeekBar(s, vm::seekTo)

        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            ToggleIcon(Icons.Shuffle, "Shuffle", s.shuffle, vm::toggleShuffle)
            IconButton(onClick = vm::previous, enabled = t != null, modifier = Modifier.size(56.dp)) { Icon(Icons.Prev, "Previous", Modifier.size(36.dp)) }
            FilledIconButton(onClick = vm::togglePlay, enabled = t != null, modifier = Modifier.size(76.dp)) {
                Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, "Play/Pause", Modifier.size(40.dp))
            }
            IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex || s.repeat == Repeat.ALL, modifier = Modifier.size(56.dp)) { Icon(Icons.Next, "Next", Modifier.size(36.dp)) }
            ToggleIcon(if (s.repeat == Repeat.ONE) Icons.RepeatOne else Icons.Repeat, "Repeat", s.repeat != Repeat.OFF, vm::cycleRepeat)
        }

        if (s.castName == null) VolumeRow(s.volumeDb, vm::setVolumeDb)
        else if (s.amp != null) AmpVolumeRow(s.castName, s.amp, vm::ampSetVolume, vm::ampToggleMute)
        else Text(
            I18n.f("Playing on {0}. Use the amp’s volume control.", s.castName ?: ""),
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
        )
        // 音色はアンプへ送るときも使える（スマホで音色をかけた WAV で送る）
        CharacterButtons(s.tone, vm::setTone)
        StatusRow(s, onRoute = { showDetails = true }, onSound = { showSound = true })

        s.banner?.let { msg ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = vm::dismissBanner) { Text("Dismiss") }
                }
            }
        }
        Spacer(Modifier.height(if (fits) 8.dp else 24.dp))
    }
    }

    if (showDetails) ModalBottomSheet(onDismissRequest = { showDetails = false }) { DetailsSheet(s) }
    if (showSound) ModalBottomSheet(onDismissRequest = { showSound = false }) { SoundSheet(s, vm) }
    if (showOutput) ModalBottomSheet(onDismissRequest = { showOutput = false }) {
        Column(Modifier.padding(bottom = 32.dp)) {
            Text("Play on", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            OutputPicker(s, vm) { showOutput = false }
        }
    }
    if (showQueue) ModalBottomSheet(onDismissRequest = { showQueue = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        QueueSheet(s, vm)
    }
}

/** 下部の 1 行：左＝出力先と経路（色付きの点。タップで詳細）、右＝サウンド設定（有効な処理の数）。 */
@Composable
private fun StatusRow(s: UiState, onRoute: () -> Unit, onSound: () -> Unit) {
    val dot = when {
        s.routeOk == null && s.usbName == null -> MaterialTheme.colorScheme.outline
        s.routeOk == true -> Color(0xFF34C759)
        s.routeOk == false -> Color(0xFFFFB020)
        else -> MaterialTheme.colorScheme.outline
    }
    val playing = s.current != null && s.route.isNotEmpty() && s.routeOk != null
    // 経路（OS が変換するか）と、アプリが値を変えているか（加工なし / 加工あり）は別のこと。両方を並べて出す
    val routeText = when {
        playing -> routeLabel(s.route) + (s.bitExact?.let { " · " + tr(if (it) "Unprocessed" else "Processed") } ?: "")
        else -> routeLabel(s.usbName ?: "No output device")
    }
    val active = listOf(s.bandOpt, s.normalize, s.crossfeed, s.loudComp).count { it }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(50)).clickable(onClick = onRoute).padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Text(routeText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = onSound) {
            Icon(Icons.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
            Text(if (active > 0) "${tr("Sound")} · $active" else "Sound")
        }
    }
}

@Composable
private fun ToggleIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, on: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(icon, desc, tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

@Composable
private fun SeekBar(s: UiState, onSeek: (Long) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val dur = s.durationMs.coerceAtLeast(1)
    val value = dragging ?: (s.positionMs.toFloat() / dur).coerceIn(0f, 1f)
    Column(Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
        Slider(
            value = value, onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { onSeek((it * dur).toLong()) }; dragging = null },
            enabled = s.current != null && s.durationMs > 0,
        )
        Row {
            Text(fmtTime(if (dragging != null) (value * dur).toLong() else s.positionMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(if (s.current?.live == true) "● LIVE" else if (s.durationMs > 0) fmtTime(s.durationMs) else "--:--", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** サウンド設定シート：処理ごとにスイッチと一行説明。 */
@Composable
private fun SoundSheet(s: UiState, vm: PlayerEngine) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        Text("Sound", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        SoundSettings(s, vm)
    }
}

/** Sound processing switches (shared by the Sound sheet and Settings). Long explanations live behind ⓘ. */
@Composable
fun SoundSettings(s: UiState, vm: PlayerEngine) {
    Column(Modifier.fillMaxWidth()) {
        SwitchRow(
            Icons.Level, "Volume leveling", if (!s.normalize) "Off" else if (s.wholeTrack) "Per track" else "Adaptive", s.normalize,
            info = "Volume leveling" to "Evens out loudness between tracks to −14 LUFS (the level used by major streaming services).\n\n" +
                "Per track: starts adaptive, then glides to one fixed gain for the whole track once it has been analyzed (ITU-R BS.1770).\n" +
                "Adaptive: keeps following the loudness over a few seconds.",
            onChange = vm::setNormalize,
        )
        if (s.normalize) Row(Modifier.fillMaxWidth().padding(start = 70.dp, end = 16.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = s.wholeTrack, onClick = { vm.setWholeTrack(true) }, label = { FitText("Per track") })
            FilterChip(selected = !s.wholeTrack, onClick = { vm.setWholeTrack(false) }, label = { FitText("Adaptive") })
        }
        SwitchRow(
            Icons.Band, "Band optimization", null, s.bandOpt,
            info = "Band optimization" to "Analyzes each track and removes the empty sub-bass and ultrasonic ranges with 4th-order filters, so the amplifier and headphones spend nothing on bands that carry no music.",
            onChange = vm::setBandOpt,
        )
        SwitchRow(
            Icons.Headphones, "Crossfeed", null, s.crossfeed,
            info = "Crossfeed" to "For headphones: mixes a little of each channel into the other below 700 Hz (Bauer method, 4.5 dB), so hard-panned sounds feel less “inside your head”, closer to listening to speakers.",
            onChange = vm::setCrossfeed,
        )
        SwitchRow(
            Icons.Loud, "Loudness compensation", null, s.loudComp,
            info = "Loudness compensation" to "Our ears lose bass at low volume. When on, lowering the in-app volume raises bass (below 180 Hz) and a little treble to about 70% of the ISO 226 equal-loudness correction. When off, the volume changes without changing the tonal balance.",
            onChange = vm::setLoudComp,
        )
        if (!s.fxInfo.isNullOrEmpty()) Text(
            s.fxInfo, Modifier.padding(start = 70.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * 歌詞（再生画面のジャケットの場所）。曲のタグにあればそれを、無ければ LRCLIB で探す。見つからないときや違うときは、
 * 利用者が歌詞の文を渡せる：コピーした文の貼り付け、Genius で探す（ブラウザで開き、歌詞をコピーして戻る）、歌詞カードの写真。
 * 端末内の曲なら、歌詞は曲の歌声に合わせる（時刻の無い歌詞もここで時刻付きになる。LyricsStore.align）。
 * 時刻付きなら、歌っている行を大きく・主色で示し、自動で送る。単語ごとの時刻（拡張 LRC）があれば単語ごとに色が変わる。
 * 行をタップするとその時刻へ移る。行の長押しは「いまこの行」：その行を固定してほかの行を合わせ直す（端末内の曲）。
 * 音から決めきれなかった行（信頼度が低い行）は薄く出す。位置は 250 ms ごとに届くので、その間を時計で補う。
 */
@Composable
private fun LyricsPanel(t: Track, s: UiState, vm: PlayerEngine, actions: TrackActions, modifier: Modifier) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val c = MaterialTheme.colorScheme
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var lyr by remember(t.uri) { mutableStateOf(LyricsStore.cached(t)) }
    var loading by remember(t.uri) { mutableStateOf(false) }
    var tried by remember(t.uri) { mutableStateOf(lyr != null) }
    var saved by remember(t.uri) { mutableStateOf(false) }
    var aligning by remember(t.uri) { mutableStateOf(false) }
    var note by remember(t.uri) { mutableStateOf<String?>(null) }
    // 手で合わせたずれ（歌詞の時刻に足す）。ボタンで 0.5 秒ずつ。ネットの曲では行の長押しもこれ
    var adj by remember(t.uri) { mutableStateOf(LyricsStore.adjustOf(t)) }
    fun setAdj(v: Long) { adj = v; LyricsStore.setAdjust(t, v); saved = false }
    LaunchedEffect(t.uri, tried) {
        if (!tried) { loading = true; lyr = LyricsStore.load(ctx, t, online = true); loading = false; tried = true }
        // 曲の歌声に合わせる（曲全体を見るので数秒かかる。その間は元の時刻で表示）
        lyr?.let { l -> if (!l.aligned && !t.isRemote) { aligning = true; lyr = LyricsStore.align(ctx, t, l); aligning = false } }
    }
    // 利用者が渡した歌詞の文を使う
    fun useText(text: String?, source: String) {
        if (text.isNullOrBlank()) { note = tr(if (source == "Pasted") "Copy the lyrics first, then tap Paste" else "No text was found in the photo"); return }
        scope.launch {
            aligning = !t.isRemote; note = null
            val nl = LyricsStore.useText(ctx, t, text, source)
            aligning = false
            if (nl == null) note = tr("The text could not be used as lyrics") else { lyr = nl; saved = false; setAdj(0); tried = true }
        }
    }
    val photo = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            note = tr("Reading the photo…")
            val text = runCatching {
                val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { LyricsInput.decode(ctx, uri) } ?: return@runCatching null
                TextScan.read(ctx, bmp).joinToString("\n") { it.text }
            }.getOrNull()
            note = null
            useText(text, "Photo")
        }
    }
    // 「音から自動で合わせる（試験的）」：時刻付きの歌詞を音だけで合わせ直す（元に戻せる）
    fun autoMatch() {
        val cur = lyr ?: return
        scope.launch {
            aligning = true
            val nl = LyricsStore.autoAlign(ctx, t, cur)
            aligning = false
            lyr = nl; saved = false; setAdj(0)
            note = tr(if (nl.changed && nl !== cur) "Timing changed — if it got worse, use Undo auto-correction" else "The vocals gave no clear better timing; kept as it was")
        }
    }
    val sources: @Composable (Boolean) -> Unit = { inMenu ->
        val paste = { useText(LyricsInput.clipboard(ctx), "Pasted") }
        val genius = { scope.launch { LyricsInput.openGenius(ctx, t) }; note = tr("Copy the lyrics on the page, come back here and tap Paste"); Unit }
        val fromPhoto = { photo.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        if (inMenu) {
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { open = true }, Modifier.size(36.dp)) { Icon(Icons.More, "Lyrics sources", Modifier.size(20.dp), tint = c.onSurfaceVariant) }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("Paste lyrics") }, onClick = { open = false; paste() })
                    DropdownMenuItem(text = { Text("Search on Genius") }, onClick = { open = false; genius() })
                    DropdownMenuItem(text = { Text("Read lyrics from a photo") }, onClick = { open = false; fromPhoto() })
                    if (lyr?.synced == true && lyr?.estimated == false && !t.isRemote)
                        DropdownMenuItem(text = { Text("Match to the vocals automatically (experimental)") }, onClick = { open = false; autoMatch() })
                }
            }
        } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            TextButton(onClick = paste) { Text("Paste lyrics") }
            TextButton(onClick = genius) { Text("Search on Genius") }
            TextButton(onClick = fromPhoto) { Text("Read lyrics from a photo") }
        }
    }
    val playing = s.playState == PlayState.PLAYING
    var pos by remember { mutableStateOf(s.positionMs) }
    LaunchedEffect(s.positionMs, playing) {
        // 耳に届いている位置 = 渡した位置 − 出力の遅れ（Bluetooth では数百ミリ秒になることがある）
        val base = s.positionMs - s.outputLatencyMs; val t0 = android.os.SystemClock.elapsedRealtime()
        pos = base
        while (playing) { kotlinx.coroutines.delay(40); pos = base + (android.os.SystemClock.elapsedRealtime() - t0) }
    }
    val l = lyr
    Column(modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Text(
                tr(when {
                    loading -> "Looking for lyrics…"; l == null -> "No lyrics found"; l.fromTag -> "Lyrics from the song’s tags"
                    l.source == "Pasted" -> "Pasted lyrics"; l.source == "Photo" -> "Lyrics from a photo"; else -> "Lyrics from LRCLIB"
                }) +
                    when {
                        l == null -> ""
                        aligning -> " · " + tr("matching to the vocals…")
                        !l.synced -> " · " + tr("not timed")
                        l.byListening > 0 -> " · " + I18n.f("matched by listening ({0} words)", l.byListening)
                        l.pinned > 0 -> " · " + I18n.f("{0} lines pinned", l.pinned)
                        l.estimated -> " · " + tr("timing estimated from the vocals")
                        l.changed -> " · " + I18n.f("matched to the vocals ({0})", "%+.1f s".format(l.shiftMs / 1000.0) + if (l.moved > 0) ", " + I18n.f("{0} lines adjusted", l.moved) else "")
                        else -> ""
                    } + if (adj != 0L) " · " + I18n.f("manual {0}", "%+.1f s".format(adj / 1000.0)) else "",
                Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            // ネットの歌詞、または歌声に合わせて時刻を直した歌詞は、タグに保存できる
            if (l != null && (!l.fromTag || l.changed || adj != 0L) && !aligning && !saved && actions.saveLyrics != null && TagEditor.editable(t))
                TextButton(onClick = {
                    // 手で合わせたずれも時刻に入れて保存する（保存後はずれ 0 に戻す）
                    val lines = if (adj != 0L) l.lines.map { if (it.timeMs < 0) it else it.copy(timeMs = (it.timeMs + adj).coerceAtLeast(0), words = it.words.map { (w, s) -> (w + adj).coerceAtLeast(0) to s }) } else l.lines
                    val text = if (l.synced && (adj != 0L || l.changed)) LyricsAlign.toLrc(lines) else l.text
                    LyricsStore.logSaved(t, lines)
                    actions.saveLyrics.invoke(t, text)
                    val nl = l.copy(lines = lines, text = text, fromTag = true, source = "Tag", changed = false, original = null)
                    LyricsStore.remember(t, nl); lyr = nl; setAdj(0); saved = true
                }) { Text("Save to tags") }
            if (!loading && l == null) TextButton(onClick = { LyricsStore.forget(t); tried = false }) { Text("Retry") }
            if (!loading && l != null) sources(true)
        }
        note?.let { androidx.compose.material3.Text(it, style = MaterialTheme.typography.labelSmall, color = c.primary) }
        if (l == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (loading || aligning) androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp))
                else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Lyrics are read from the song’s tags (FLAC LYRICS, MP3 USLT/SYLT, M4A ©lyr) or looked up on LRCLIB.",
                        style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    sources(false)
                }
            }
            return@Column
        }
        if (l.synced) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { setAdj(adj - 500) }) { Text("Lyrics earlier") }
            TextButton(onClick = { setAdj(adj + 500) }) { Text("Lyrics later") }
            Spacer(Modifier.weight(1f))
            // 自動補正を外す（元の時刻に戻す）
            if (l.original != null && !aligning) TextButton(onClick = { l.original?.let { o -> lyr = o; LyricsStore.remember(t, o) }; saved = false }) { Text("Undo auto-correction") }
            else if (adj != 0L) TextButton(onClick = { setAdj(0) }) { Text("Reset") }
        }
        // 歌声を聞き取って合わせる（端末内の音声認識。曲の長さほどかかる）
        if (LyricsAsr.supported() && !t.isRemote) {
            var listening by remember(t.uri) { mutableStateOf<Float?>(null) }
            var listenMsg by remember(t.uri) { mutableStateOf<String?>(null) }
            var askMic by remember { mutableStateOf(false) }
            fun runListen() {
                scope.launch {
                    listening = 0f; listenMsg = null
                    val (nl, msg) = LyricsStore.alignByListening(ctx, t, l) { p -> listening = p }
                    listening = null
                    if (nl != null) { lyr = nl; saved = false; setAdj(0) } else listenMsg = tr(msg)
                }
            }
            val mic = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
                if (ok) runListen() else listenMsg = tr("Microphone permission was not granted")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = listening == null, onClick = {
                    if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) runListen() else askMic = true
                }) { Text("Match by listening to the vocals") }
                androidx.compose.material3.Text(
                    listening?.let { I18n.f("listening… {0}%", (it * 100).toInt()) } ?: listenMsg ?: "",
                    Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (askMic) androidx.compose.material3.AlertDialog(
                onDismissRequest = { askMic = false },
                confirmButton = { TextButton(onClick = { askMic = false; mic.launch(android.Manifest.permission.RECORD_AUDIO) }) { Text("Continue") } },
                dismissButton = { TextButton(onClick = { askMic = false }) { Text("Cancel") } },
                title = { Text("Microphone permission") },
                text = { Text("Android’s speech recognition asks for the microphone permission. The microphone is not used: the app passes the vocals taken out of the song to the phone’s own (offline) speech recognition.") },
            )
        }
        if (l.synced && !t.isRemote) androidx.compose.material3.Text(tr(if (l.estimated) "Timing was estimated from the vocals and is rough. Long-press the line being sung to pin it; the other lines follow." else "If the timing is off, long-press the line being sung (once near the start, once near the end); the other lines follow."),
            style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant)
        val list = rememberLazyListState()
        val shown = remember(l) { if (l.synced) Lrc.display(l.lines) else l.lines }
        val cur = if (l.synced) Lrc.current(shown, pos - adj) else -1
        LaunchedEffect(cur) { if (cur >= 0) list.animateScrollToItem((cur - 2).coerceAtLeast(0)) }
        // 長押し：その行を「いま」に固定して合わせ直す。曲の特徴が無ければ（ネットの曲）全体をずらす
        fun pinLine(line: LyricLine) {
            val at = pos
            if (t.isRemote) { setAdj(at - line.timeMs); return }
            scope.launch {
                aligning = true
                val i = l.lines.indexOf(line)
                val base = if (adj != 0L) l.copy(lines = l.lines.map { if (it.timeMs < 0) it else it.copy(timeMs = (it.timeMs + adj).coerceAtLeast(0), words = it.words.map { (w, x) -> (w + adj).coerceAtLeast(0) to x }) }) else l
                val nl = if (i >= 0) LyricsStore.pin(ctx, t, base, base.lines[i], at) else null
                aligning = false
                if (nl != null) { lyr = nl; saved = false; setAdj(0) } else setAdj(at - line.timeMs)
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
            itemsIndexed(shown) { i, line ->
                val now = i == cur
                val past = l.synced && i < cur
                val text = when (line.text) {
                    Lrc.INTRO -> "♪ " + tr("Intro"); Lrc.INTERLUDE -> "♪ " + tr("Interlude"); Lrc.OUTRO -> "♪"
                    else -> (if (line.pinned) "📌 " else "") + line.text
                }
                val style = if (now) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge
                // 音から決めきれなかった行は薄く
                val unsure = l.synced && l.estimated && line.conf < 0.5f && !line.pinned
                val col = when {
                    !l.synced -> c.onSurface; now -> c.primary
                    past -> c.onSurfaceVariant.copy(alpha = if (unsure) 0.4f else 0.6f)
                    else -> c.onSurface.copy(alpha = if (unsure) 0.5f else 0.85f)
                }
                val mod = Modifier.fillMaxWidth().then(if (l.synced) Modifier.pointerInput(line, adj, l) {
                    detectTapGestures(onTap = { vm.seekTo((line.timeMs + adj).coerceAtLeast(0)) }, onLongPress = { if (!line.text.startsWith('\u0000') && !aligning) pinLine(line) })
                } else Modifier).padding(vertical = if (now) 6.dp else 4.dp)
                if (now && line.words.isNotEmpty()) {
                    val ann = androidx.compose.ui.text.buildAnnotatedString {
                        line.words.forEach { (wt, w) ->
                            pushStyle(androidx.compose.ui.text.SpanStyle(color = if (wt + adj <= pos) c.primary else c.onSurface.copy(alpha = 0.55f)))
                            append(w); pop()
                        }
                    }
                    androidx.compose.material3.Text(ann, mod, style = style, fontWeight = FontWeight.Bold)
                } else androidx.compose.material3.Text(text, mod, style = style, color = col, fontWeight = if (now) FontWeight.Bold else FontWeight.Normal)
            }
            item { Spacer(Modifier.height(120.dp)) }
        }
    }
}

/**
 * 再生画面の音色ボタン（ピクトグラム）。4 つの欄から 1 つずつ選ぶ：
 *  音源（原音・AM・FM・カセット・レコード）、アンプ（原音・ラジカセ・カーオーディオ・真空管）、
 *  スピーカー（ステレオ・モノラル・イヤホン・ヘッドホン）、ボーカル（原音・カラオケ）。
 * 「音色」の見出しと今の状態を上に出し、1 つの枠にまとめて、音を変えるボタンだと分かるようにする。
 * どれも再生中にそのまま切り替わり、次回も残る。横幅に合わせてボタンの大きさを変え、スクロールさせない。
 */
@Composable
private fun CharacterButtons(t: ToneSettings, onChange: (ToneSettings) -> Unit) {
    val status = t.parts().map { tr(it) }.ifEmpty { listOf(tr("Original sound")) }.joinToString(" · ")
    // 畳むと見出しの 1 行だけになり、ジャケット・歌詞を大きく出せる。次回も残す
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    var open by remember { mutableStateOf(prefs.getBoolean("toneOpen", true)) }
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Tune, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text("Character", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                androidx.compose.material3.Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                InfoButton("Character", CHARACTER_INFO)
                IconButton(onClick = { open = !open; prefs.edit().putBoolean("toneOpen", open).apply() }, Modifier.size(40.dp)) {
                    Icon(Icons.Down, if (open) "Hide" else "Show", Modifier.size(22.dp).then(if (open) Modifier.graphicsLayer { rotationZ = 180f } else Modifier))
                }
            }
            if (open) BoxWithConstraints(Modifier.fillMaxWidth().padding(end = 10.dp)) {
                val labelW = 56.dp
                val gap = 6.dp
                // いちばんボタンの多い「音源」（5 個）が横幅に収まる大きさ
                val size = ((maxWidth - labelW) / 5 - gap).coerceIn(32.dp, 46.dp)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ToneRow("Sound source", labelW, gap) {
                        listOf(
                            Triple(ToneSettings.ORIGINAL, Icons.Original, null), Triple(ToneSettings.AM, Icons.Radio, "AM"),
                            Triple(ToneSettings.FM, Icons.Radio, "FM"), Triple(ToneSettings.CASSETTE, Icons.Cassette, null),
                            Triple(ToneSettings.VINYL, Icons.Vinyl, null),
                        ).forEach { (k, icon, badge) ->
                            ToneButton(icon, ToneSettings.sourceLabel(k) ?: "Original sound", t.source == k, size, badge) { onChange(t.copy(source = k)) }
                        }
                    }
                    ToneRow("Amplifier", labelW, gap) {
                        listOf(
                            ToneSettings.ORIGINAL to Icons.Original, ToneSettings.BOOMBOX to Icons.Boombox,
                            ToneSettings.CAR to Icons.Car, ToneSettings.TUBE to Icons.Tube,
                        ).forEach { (k, icon) ->
                            ToneButton(icon, ToneSettings.ampLabel(k) ?: "Original sound", t.amp == k, size) { onChange(t.copy(amp = k)) }
                        }
                    }
                    ToneRow("Speaker", labelW, gap) {
                        listOf(
                            ToneSettings.STEREO to Icons.Stereo, ToneSettings.MONO to Icons.Mono,
                            ToneSettings.EARPHONES to Icons.Earphones, ToneSettings.HEADPHONES to Icons.Headphones,
                        ).forEach { (k, icon) ->
                            ToneButton(icon, ToneSettings.speakerLabel(k) ?: "Stereo", t.speaker == k, size) { onChange(t.copy(speaker = k)) }
                        }
                    }
                    ToneRow("Vocal", labelW, gap) {
                        ToneButton(Icons.Original, "Original sound", !t.karaoke, size) { onChange(t.copy(karaoke = false)) }
                        ToneButton(Icons.Karaoke, "Karaoke", t.karaoke, size) { onChange(t.copy(karaoke = true)) }
                    }
                }
            }
        }
    }
}

/** 音色の 1 つの欄：左に欄の名前、右に選択肢のボタン（左詰め、どの欄も同じ間隔で縦にそろう）。 */
@Composable
private fun ToneRow(label: String, labelW: androidx.compose.ui.unit.Dp, gap: androidx.compose.ui.unit.Dp, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(labelW), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) { content() }
    }
}

/**
 * 丸い音色ボタン：選んでいる間は主色で塗りつぶし、それ以外は枠だけ。名前は見出しの状態表示と読み上げで伝える。
 * badge があれば絵の下に短い文字（AM / FM）を添える。
 */
@Composable
private fun ToneButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, size: androidx.compose.ui.unit.Dp, badge: String? = null, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val tint = if (on) c.onPrimary else c.onSurfaceVariant
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(if (on) c.primary else c.surface)
            .then(if (on) Modifier else Modifier.border(1.dp, c.outlineVariant, CircleShape))
            .clickable(onClickLabel = tr(label), role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = tr(label); stateDescription = tr(if (on) "On" else "Off") },
        contentAlignment = Alignment.Center,
    ) {
        if (badge == null) Icon(icon, null, Modifier.size(size * 0.54f), tint = tint)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(size * 0.40f), tint = tint)
            androidx.compose.material3.Text(badge, color = tint, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.24f).sp, lineHeight = (size.value * 0.26f).sp)
        }
    }
}

private const val CHARACTER_INFO = "Each button follows the signal path of a typical product or broadcast standard of the time, not just an equalizer. Like real tapes, stations and machines, every track gets its own unit within the ranges below (the same track always gets the same one). AM, FM and cassette end up at the same overall loudness as the original (the processing’s ups and downs stay). It also works when sending to an amp.\n" +
    "\n" +
    "SOUND SOURCE\n" +
    "AM radio (Japanese medium-wave broadcast and a portable receiver): heavy broadcast processing (automatic level control and limiting); broadcast audio band 100 Hz–7.5 kHz; negative peaks cut off at −100% modulation; the receiver’s 455 kHz IF filter narrows it to 2.6–4 kHz; envelope-detector distortion; mono; just enough noise to sound like radio: faint hiss (S/N 54–60 dB), a rare soft crackle and shallow fading.\n" +
    "FM radio (Optimod-FM-style processing): automatic level control and a 2 ms limiter, a high-frequency limiter matched to the 50 µs pre-emphasis (cymbals pull back in loud passages), 15 kHz bandwidth, stereo separation 25–40 dB, a faint stereo hiss (S/N 68–74 dB), just enough to sound like radio.\n" +
    "Cassette (recorded on a radio-cassette with ALC, normal Type I tape, no noise reduction, played on a portable): ALC with the BA3306-type time constants, 0.1 s attack and 22 s recovery (loud parts push the level down for a long time, quiet parts slowly come up together with the hiss); radio-cassette record/playback band 9–12 kHz (Sony CFS-W301: 80 Hz–10 kHz); tape saturation (3% 3rd harmonic at MOL, earlier in the treble because of the 120 µs pre-emphasis); hiss −58 to −52 dBFS (A) and modulation noise; head azimuth off by 6–12 arc minutes, wavering as the tape runs; wow and flutter 0.27–0.43% WRMS; dropouts 1–6 a minute.\n" +
    "Vinyl (entry-level turntable with a moving-magnet cartridge, a well-played record): bass below 150 Hz in mono; channel separation about 18 dB; 2nd-harmonic distortion 1.6–4% (lateral) and 4–9.5% (vertical), more toward the inner grooves, plus tracing distortion on sibilants; inner-groove treble loss; phono EQ tolerance ±1 dB; off-centre wow 0.15–0.4%; rumble; surface noise −62 to −50 dBFS with crackle and pops depending on wear.\n" +
    "\n" +
    "AMPLIFIER (how it is played back, including the speakers)\n" +
    "Boombox (Sony CFS-W301 class, 1987: two 10 cm full-range speakers, 80 Hz–10 kHz, 1.7 W per channel at 10% distortion): small-box bass limit 80–100 Hz, cabinet resonance, cone break-up peak +3–5 dB at 2.5–3.5 kHz, narrow stereo (speakers about 30 cm apart) (the small power IC’s clipping is not reproduced).\n" +
    "Car audio (cassette head unit with built-in amp, 16 cm door speakers, sedan, right-hand drive): cabin gain below 60 Hz, door-mounted bass limit, cabin standing wave +3–5 dB at 90–130 Hz, seat and glass cancellation −3–5 dB at 300–500 Hz, windscreen reflection, treble lost off-axis at knee height, the left speaker 1.6–2.4 ms later and 4 dB quieter than the right, both ears hearing both speakers (the built-in amp’s clipping is not reproduced).\n" +
    "Tube amp (single-ended 300B triode driving a typical speaker): 2nd harmonic about 3% at −20 dBFS, 7% at −12 dBFS and 12% at −6 dBFS (±15–20% between tubes); output-transformer saturation in the deep bass; power-supply sag of 1–2 dB on sustained loud passages; bass +1.5–3 dB around 55 Hz and treble +1.5 dB from the speaker’s impedance.\n" +
    "\n" +
    "SPEAKER\nStereo: as it is.\nMono (one speaker): plays the same sound from left and right. Instead of a plain (L+R)/2, the sound is split into five bands and each band is brought back to the loudness it had in stereo, so instruments panned to one side and spacious reverb don't get quieter, and recordings made with spaced microphones lose less treble to cancellation. Sound that was exactly opposite in phase between the channels cannot be recovered.\nEarphones and headphones (no particular model assumed; only corrections that apply to most models): crossfeed, so each ear also hears the other side as it would from speakers (below 700 Hz, 4.5 dB lower, 0.3 ms later, Bauer’s values; centre sounds unchanged; not added on top of Car audio, which already includes it); bass +3 dB (earphones) or +1.5 dB (headphones) below 120 Hz for the bass that leaks out around the ear (it falls below 300 Hz); earphones only, −2.5 dB around 8 kHz, where sealing the ear canal creates a resonance in place of the open ear’s 2.7 kHz one. The Crossfeed switch in sound settings is not applied on top.\n" +
    "\n" +
    "VOCAL\n" +
    "Karaoke: removes sound placed in the centre (usually the lead vocal) between about 120 Hz and 9 kHz. Instead of plain L−R, it compares left and right for each frequency every 12 ms and subtracts only the centre component, so bass, drums and instruments panned to the sides remain. Reverb on the vocal and backing vocals spread left and right stay. Recordings that are already mono are left untouched. Adds about 46 ms of delay.\n" +
    ""

/**
 * アンプへ送っているときの音量（アンプ本体の音量を UPnP で操作）。範囲はアンプが公開している仕様（0〜最大値）。
 * つまみを離したときに送る（動かしている間は送らない）。1 回で上げられるのは範囲の 15% まで（急な大音量の防止）。
 */
@Composable
private fun AmpVolumeRow(name: String, a: AmpState, onSet: (Int) -> Unit, onMute: () -> Unit) {
    var dragging by remember { mutableStateOf(false) }
    var drag by remember { mutableStateOf(a.volume.toFloat()) }
    LaunchedEffect(a.volume) { if (!dragging) drag = a.volume.toFloat() }
    Column(Modifier.fillMaxWidth()) {
        Text(I18n.f("Amp volume: {0}", name), Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1)
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onMute, enabled = a.canMute) {
                Icon(Icons.Volume, if (a.mute) "Unmute" else "Mute", tint = if (a.mute) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(
                value = drag, onValueChange = { dragging = true; drag = it },
                onValueChangeFinished = { dragging = false; onSet(drag.roundToInt()) },
                valueRange = 0f..a.max.toFloat(), enabled = a.canSet, modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
            )
            Text(
                when {
                    a.mute -> "Mute"
                    dragging -> "${drag.roundToInt()}"
                    a.db != null -> "%.1f dB".format(a.db)
                    else -> "${a.volume}"
                },
                Modifier.width(64.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** アプリ内音量。-60〜0 dB を 1 dB 刻み。 */
@Composable
private fun VolumeRow(db: Float, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Volume, "Volume", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            value = db, onValueChange = { onChange(it.roundToInt().toFloat()) },
            valueRange = Gain.MIN_DB..0f, modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        Text(
            when {
                db <= Gain.MIN_DB -> "Mute"
                db >= 0f -> "Max"
                else -> "${db.roundToInt()} dB"
            },
            Modifier.width(56.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun QueueSheet(s: UiState, vm: PlayerEngine) {
    val listState = rememberLazyListState()
    LaunchedEffect(Unit) { if (s.index > 2) listState.scrollToItem(s.index - 2) }
    Column {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (s.queue.isNotEmpty()) TextButton(onClick = vm::clearQueue) { Text("Clear all") }
        }
        if (s.queue.isEmpty()) Text("The queue is empty. Pick something from Music or Podcasts.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 32.dp)) {
            itemsIndexed(s.queue, key = { i, t -> "$i/${t.uri}" }) { i, t ->
                TrackRow(
                    t, { vm.playAt(i) },
                    TrackActions({ vm.playNext(listOf(it)) }, { vm.enqueue(listOf(it)) }, {}),
                    highlighted = i == s.index,
                    extraMenu = listOf("Remove from queue" to { vm.removeFromQueue(i) }),
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 詳細シート（検証用の技術情報）

@Composable
private fun DetailsSheet(s: UiState) {
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Text("Playback details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(s.deviceInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Section("Output path", "DAC direct: audio goes to the DAC without the system mixer (no resampling, volume processing or mixing with other apps).") {
                Item("Path", routeLabel(s.route).ifEmpty { "—" })
                Item("Format sent", s.outputFormat ?: "—")
                Item("App processing", when (s.bitExact) {
                    true -> "None: the decoded samples are sent unchanged (bit-exact)"
                    false -> "On: the app changes the sound (in-app volume below 0 dB, leveling, band optimization or crossfeed)"
                    null -> "—"
                })
                Item("Routed device", s.routedDevice ?: "—")
            }
        }
        item {
            Section("Source", null) {
                Item("File format", s.sourceFormat ?: "—")
                Item("Decoder", s.decoder ?: "—")
                Item("Decoded format", s.decodedFormat ?: "—")
            }
        }
        item {
            Section("Processing", "Processed in 64-bit floating point and sent at 24-bit or better (dithered when only 16-bit is available).") {
                Item("Band optimization", if (s.bandOpt) "On: empty sub-bass/ultrasonic bands removed with 4th-order filters" else "Off")
                Item("Volume leveling", if (!s.normalize) "Off" else if (s.wholeTrack) "On: adaptive at first, then glides to a fixed per-track gain once the whole track is analyzed (ITU-R BS.1770, −14 LUFS)" else "On: adaptive (follows over a few seconds)")
                Item("Loudness compensation", if (s.loudComp) "On: boosts bass (below 180 Hz) and a little treble in proportion to the in-app volume reduction, about 70% of the ISO 226 equal-loudness correction" else "Off")
                Item("Crossfeed", if (s.crossfeed) "On: Bauer method, 700 Hz / 4.5 dB" else "Off")
                Item("Sound source", ToneSettings.sourceLabel(s.tone.source) ?: "Original sound")
                Item("Amplifier", ToneSettings.ampLabel(s.tone.amp) ?: "Original sound")
                Item("Speaker", when (s.tone.speaker) {
                    ToneSettings.MONO -> "Mono: left and right mixed equally"
                    ToneSettings.EARPHONES -> "Earphones: crossfeed, bass +3 dB, 8 kHz −2.5 dB"
                    ToneSettings.HEADPHONES -> "Headphones: crossfeed, bass +1.5 dB"
                    else -> "Stereo"
                })
                Item("Vocal", if (s.tone.karaoke) "Karaoke: centre vocals removed (about 120 Hz–9 kHz)" else "Original sound")
                Item("Status", s.fxInfo?.ifEmpty { null } ?: "No processing")
                Item("In-app volume", if (s.volumeDb >= 0f) "0 dB" else "${s.volumeDb.roundToInt()} dB")
            }
        }
        item {
            Section("Output device", null) {
                Text(s.usbDevice ?: "Not connected", style = MaterialTheme.typography.bodyMedium)
                if (s.usbDevice != null) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text("Bit-perfect formats", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    if (s.dacFormats.isEmpty()) Text("None (system mixer only)", style = MaterialTheme.typography.bodySmall)
                    s.dacFormats.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (s.messages.isNotEmpty()) item {
            Section("Log", null) { s.messages.asReversed().forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) } }
        }
        item {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Section("Playback log", "The full record (device changes, dropouts, errors) is also under Settings → Playback log.") {
                androidx.compose.material3.OutlinedButton(onClick = { DiagLog.share(ctx) }) { Text("Send log") }
            }
        }
    }
}

// ---------------------------------------------------------------- 出力先の選択（このスマホ / AV アンプ等）

/** Output picker: this phone (USB DAC / Bluetooth / speaker) or a network player such as an AV amplifier. */
@Composable
fun OutputPicker(s: UiState, vm: PlayerEngine, onPicked: () -> Unit = {}) {
    LaunchedEffect(Unit) { if (!s.castSearched && !s.castSearching) vm.discoverRenderers() }
    Column(Modifier.fillMaxWidth()) {
        SettingRow(Icons.Phone, "This phone", s.usbName ?: "Speaker", active = s.castName == null, onClick = { vm.selectRenderer(null); onPicked() }) {
            if (s.castName == null) Check()
        }
        s.renderers.forEach { r ->
            SettingRow(Icons.Speaker, r.name, "Network player", active = s.castName == r.name, onClick = { vm.selectRenderer(r); onPicked() }) {
                if (s.castName == r.name) Check()
            }
        }
        SettingRow(
            Icons.Wifi, if (s.castSearching) "Searching…" else "Find network players", null, active = false,
            info = "Network players" to "AV amplifiers and network players (DLNA / UPnP) on the same Wi-Fi. The amp receives the original file and decodes it itself.\n\n" +
                "If yours doesn’t appear, turn it on or enable “network standby”, and check it is on the same Wi-Fi.",
            onClick = { if (!s.castSearching) vm.discoverRenderers() },
        ) { if (s.castSearching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
    }
}

@Composable
private fun Check() = Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
