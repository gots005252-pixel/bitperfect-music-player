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
    val t = s.current

    // 縦にスクロールさせない：ジャケット画像は、ほかの部品を置いて残った高さに収まる大きさまで縮める。
    // 画面の高さがどうしても足りないとき（横向きなど）だけスクロールにする
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val fits = maxHeight >= 620.dp
    Column(if (fits) Modifier.fillMaxSize() else Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Down, "Close") }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { showOutput = true }) {
                Icon(Icons.Speaker, "Output", tint = if (s.castName != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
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
        if (fits) Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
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
 * 再生画面の音色ボタン（ピクトグラム）：カセット・レコード・真空管（どれか 1 つ。選んでいるボタンをもう一度押すとオフ）と声の明瞭化。
 * 「音色」の見出しと今の状態を上に出し、ボタンを 1 つの枠にまとめて、音を変えるボタンだと分かるようにする。
 * どれも再生中にそのまま切り替わり、次回も残る。カセット・レコードを選んでいる間だけ、ヒス・針音のボタンが出る。
 */
@Composable
private fun CharacterButtons(t: ToneSettings, onChange: (ToneSettings) -> Unit) {
    val name = when (t.character) {
        ToneSettings.CASSETTE -> tr("Cassette"); ToneSettings.VINYL -> tr("Vinyl"); ToneSettings.TUBE -> tr("Tube"); else -> tr("Original sound")
    }
    val status = listOfNotNull(name, tr("Vocal clarity").takeIf { t.vocal }, tr("Mono").takeIf { t.mono },
        tr(if (t.character == ToneSettings.CASSETTE) "Tape hiss" else "Surface noise & crackle").takeIf { t.noise && (t.character == ToneSettings.CASSETTE || t.character == ToneSettings.VINYL) },
    ).joinToString(" · ")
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
            }
            // ボタンは横幅に収まる大きさにする（横にも縦にもスクロールさせない）
            val withNoise = t.character == ToneSettings.CASSETTE || t.character == ToneSettings.VINYL
            BoxWithConstraints(Modifier.fillMaxWidth().padding(end = 10.dp)) {
                val count = if (withNoise) 6 else 5
                val size = ((maxWidth - 17.dp) / count - 6.dp).coerceIn(36.dp, 52.dp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    listOf(Triple(ToneSettings.CASSETTE, Icons.Cassette, "Cassette"), Triple(ToneSettings.VINYL, Icons.Vinyl, "Vinyl"), Triple(ToneSettings.TUBE, Icons.Tube, "Tube")).forEach { (k, icon, label) ->
                        ToneButton(icon, label, t.character == k, size) { onChange(t.copy(character = if (t.character == k) ToneSettings.OFF else k)) }
                    }
                    Box(Modifier.width(1.dp).height(32.dp).background(MaterialTheme.colorScheme.outlineVariant))
                    ToneButton(Icons.Mic, "Vocal clarity", t.vocal, size) { onChange(t.copy(vocal = !t.vocal)) }
                    // ステレオ／モノラル：絵は今の状態（スピーカー 2 台＝ステレオ、1 台＝モノラル）。モノラルのときは塗りつぶし
                    ToneButton(if (t.mono) Icons.Mono else Icons.Stereo, if (t.mono) "Mono" else "Stereo", t.mono, size) { onChange(t.copy(mono = !t.mono)) }
                    if (withNoise)
                        ToneButton(Icons.Noise, if (t.character == ToneSettings.CASSETTE) "Tape hiss" else "Surface noise & crackle", t.noise, size * 0.8f) { onChange(t.copy(noise = !t.noise)) }
                }
            }
        }
    }
}

/** 丸い音色ボタン：選んでいる間は主色で塗りつぶし、それ以外は枠だけ。名前は見出しの状態表示と読み上げで伝える。 */
@Composable
private fun ToneButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(if (on) c.primary else c.surface)
            .then(if (on) Modifier else Modifier.border(1.dp, c.outlineVariant, CircleShape))
            .clickable(onClickLabel = tr(label), role = androidx.compose.ui.semantics.Role.Switch, onClick = onClick)
            .semantics { contentDescription = tr(label); stateDescription = tr(if (on) "On" else "Off") },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(size * 0.54f), tint = if (on) c.onPrimary else c.onSurfaceVariant)
    }
}

private const val CHARACTER_INFO = "Each character reproduces measured behaviour of an everyday device, at the clearly audible end of what real units do. Like real tapes, records and amps, every track gets its own unit within those ranges (the same track always gets the same one). Quiet passages stay almost as they are; louder ones take on the character. It also works when sending to an amp (the phone sends WAV with the character applied).\n" +
    "\n" +
    "Cassette (portable player, normal Type I tape recorded on another machine, no noise reduction): head azimuth off by 8–14 arc minutes, so treble is −3 dB at about 6.5–8 kHz and wavers as the tape runs; head bump +1.5–3 dB around 70 Hz; tape saturation 3–7% 3rd harmonic at −6 dBFS depending on how hot it was recorded, earlier in the treble because of the 120 µs pre-emphasis; wow and flutter 0.27–0.43% WRMS; tape hiss −58 to −52 dBFS (A-weighted); occasional dropouts (1–6 a minute, 1.5–6 dB).\n" +
    "Vinyl (entry-level turntable with a moving-magnet cartridge): bass below 150 Hz in mono; channel separation about 18 dB at 1 kHz and 15 dB at 10 kHz; 2nd-harmonic distortion 1.6–4% (lateral) and 4–9.5% (vertical) on loud grooves, higher toward the inner grooves, plus tracing distortion that roughens sibilants and cymbals; inner-groove treble loss and the stylus resonance peak; phono EQ tolerance ±1 dB in the bass; off-centre wow 0.15–0.4% at 0.56 Hz; surface noise −64 to −54 dBFS with crackle and pops depending on the record’s wear.\n" +
    "Tube (single-ended 300B triode amplifier driving a typical speaker): 2nd harmonic about 3% at −20 dBFS, 7% at −12 dBFS and 12% at −6 dBFS (±15–20% between tubes); output-transformer saturation in the deep bass; power-supply sag compresses sustained loud passages by up to about 1–2 dB; bass +1.5–3 dB around 55 Hz and treble +1.5 dB from the speaker’s impedance curve.\n" +
    "\n" +
    "Vocal clarity: +5 dB around 3 kHz, where speech is easiest to understand, and −2 dB around 250 Hz, where boominess masks it. Useful for podcasts, radio and busy mixes.\n" +
    "\n" +
    "Mono: plays the same sound from left and right. Instead of a plain (L+R)/2, the sound is split into five bands and each band is brought back to the loudness it had in stereo, so instruments panned to one side and spacious reverb don't get quieter, and recordings made with spaced microphones lose less treble to cancellation. Sound that was exactly opposite in phase between the channels cannot be recovered."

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
                Item("Character", when (s.tone.character) {
                    ToneSettings.CASSETTE -> "Cassette" + if (s.tone.noise) "" else " (no hiss)"
                    ToneSettings.VINYL -> "Vinyl" + if (s.tone.noise) "" else " (no crackle)"
                    ToneSettings.TUBE -> "Tube"
                    else -> "Off"
                })
                Item("Channels", if (s.tone.mono) "Mono: left and right mixed equally" else "Stereo")
                Item("Vocal clarity", if (s.tone.vocal) "On: +5 dB around 3 kHz, −2 dB around 250 Hz" else "Off")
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
