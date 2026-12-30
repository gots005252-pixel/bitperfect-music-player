package jp.tokan.bitperfect

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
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
    var showQueue by remember { mutableStateOf(false) }
    var showOutput by remember { mutableStateOf(false) }
    val t = s.current
    val lyricsOk = t != null && !t.live && !t.podcast
    // 歌詞と訳を先に用意しておく（いまの曲と次の曲。歌詞の面を開いたときに待たずに済む）
    run {
        val ctx0 = androidx.compose.ui.platform.LocalContext.current
        val next = s.queue.getOrNull(s.index + 1)
        LaunchedEffect(t?.uri, next?.uri) {
            val trOn = ctx0.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE).getBoolean("lyricsTrans", true)
            for (tr0 in listOfNotNull(t, next)) {
                if (tr0.live || tr0.podcast) continue
                val ly = LyricsStore.cached(tr0) ?: runCatching { LyricsStore.load(ctx0, tr0, online = true) }.getOrNull()
                if (trOn && ly != null) LyricsTranslate.prefetch(ctx0, tr0, ly.lines)
            }
        }
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 再生画面は 3 面：① ジャケットと曲の情報 ② 音色・音量・出力先 ③ 歌詞。横のフリックか、上のピクトグラムで移る。
    // シークと再生の操作は 3 面に共通で下に置く。最後に開いていた面を覚えておく
    val prefs = remember { ctx.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = prefs.getInt("npPage", 0).coerceIn(0, 2)) { 3 }
    LaunchedEffect(pager.currentPage) { prefs.edit().putInt("npPage", pager.currentPage).apply() }
    // 歌詞の面を出している間は画面を消さない
    val view = androidx.compose.ui.platform.LocalView.current
    val lyricsShown = pager.currentPage == 2 && lyricsOk
    androidx.compose.runtime.DisposableEffect(lyricsShown) {
        view.keepScreenOn = lyricsShown
        onDispose { view.keepScreenOn = false }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Down, "Close") }
            Spacer(Modifier.weight(1f))
            // 面の切り替え（いまの面は主色の丸）
            listOf(Icons.Album to "Cover and track", Icons.Tune to "Sound and output", Icons.Lyrics to "Lyrics").forEachIndexed { i, (ic, label) ->
                val on = pager.currentPage == i
                IconButton(onClick = { scope.launch { pager.animateScrollToPage(i) } }, Modifier.size(44.dp)) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent), contentAlignment = Alignment.Center) {
                        Icon(ic, label, Modifier.size(22.dp), tint = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { showQueue = true }) { Icon(Icons.Queue, "Queue") }
            // 右上の 3 つ（検索・メニュー・設定）。メニューにはこの画面の項目を先に並べる
            TopActions(listOfNotNull(
                ("Add to playlist" to { actions.addToPlaylist(t!!) }).takeIf { t != null && !t.podcast && !t.live },
                ("Go to album" to { onAlbum(t!!) }).takeIf { t != null && !t.isRemote },
                ("Edit tags…" to { actions.editTags?.invoke(t!!) ?: Unit }).takeIf { t != null && actions.editTags != null && TagEditor.editable(t) },
            ))
        }
        androidx.compose.foundation.pager.HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { page ->
            when (page) {
                // ① ジャケットと曲の情報
                0 -> Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                        AlbumArt(t?.albumId ?: 0, Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true), 20.dp, bitmap = art)
                    }
                    TrackInfo(t, big = true, onArtist = onArtist, onAlbum = onAlbum)
                    TasteAndSleep(s, t, vm)
                }
                // ② 音量・音色・出力先
                1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                    if (s.castName == null) VolumeRow(s.volumeDb, vm::setVolumeDb)
                    else if (s.amp != null) AmpVolumeRow(s.castName, s.amp, vm::ampSetVolume, vm::ampToggleMute)
                    else Text(
                        I18n.f("Playing on {0}. Use the amp’s volume control.", s.castName ?: ""),
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                    )
                    // 音色はアンプへ送るときも使える（スマホで音色をかけた WAV で送る）
                    SoundPage(s, vm, onOutput = { showOutput = true })
                }
                // ③ 歌詞
                else -> if (lyricsOk && t != null) LyricsPanel(t, s, vm, actions, Modifier.fillMaxSize())
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Lyrics, "No lyrics for this", Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                }
            }
        }
        // ①以外の面では、曲名とアーティストを 1 行ずつ小さく出す
        if (pager.currentPage != 0) TrackInfo(t, big = false, onArtist = onArtist, onAlbum = onAlbum)
        s.banner?.let { msg ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = vm::dismissBanner) { Icon(Icons.Close, "Dismiss") }
                }
            }
        }
        SeekBar(s, vm::seekTo)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            ToggleIcon(Icons.Shuffle, "Shuffle", s.shuffle, vm::toggleShuffle)
            IconButton(onClick = vm::previous, enabled = t != null, modifier = Modifier.size(56.dp)) { Icon(Icons.Prev, "Previous", Modifier.size(36.dp)) }
            FilledIconButton(onClick = vm::togglePlay, enabled = t != null, modifier = Modifier.size(56.dp)) {
                Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, "Play/Pause", Modifier.size(32.dp))
            }
            IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex || s.repeat == Repeat.ALL, modifier = Modifier.size(56.dp)) { Icon(Icons.Next, "Next", Modifier.size(36.dp)) }
            ToggleIcon(if (s.repeat == Repeat.ONE) Icons.RepeatOne else Icons.Repeat, "Repeat", s.repeat != Repeat.OFF, vm::cycleRepeat)
        }
        Spacer(Modifier.height(12.dp))
    }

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

/** ①の面の「好き」「今後出さない」「スリープタイマー」（版191）。 */
@Composable
private fun TasteAndSleep(s: UiState, t: Track?, vm: PlayerEngine) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (t != null && !t.live && !t.podcast) {
            val v = Taste.version
            val liked = remember(v, t) { Taste.liked(ctx, t) }; val blocked = remember(v, t) { Taste.blocked(ctx, t) }
            ToggleIcon(if (liked) Icons.Heart else Icons.HeartLine, "Like", liked) { Taste.toggle(ctx, t, "liked") }
            ToggleIcon(Icons.Block, "Don’t recommend again", blocked) {
                if (Taste.toggle(ctx, t, "blocked")) { vm.notify(tr("This song won’t be recommended again. Tap again to undo.")); }
            }
        }
        Spacer(Modifier.weight(1f))
        // ポッドキャストの再生速度（アンプへ送っている間はアンプが再生するので使えない）
        if (t?.podcast == true && s.castName == null) Box {
            var open by remember { mutableStateOf(false) }
            fun label(v: Float) = "%.2f".format(java.util.Locale.US, v).trimEnd('0').trimEnd('.') + "×"
            TextButton(onClick = { open = true }, Modifier.semantics { contentDescription = tr("Playback speed") + " " + label(s.podSpeed) }) { androidx.compose.material3.Text(label(s.podSpeed)) }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                Text("Playback speed", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                for (v in listOf(0.8f, 1f, 1.2f, 1.5f, 1.75f, 2f)) DropdownMenuItem(
                    text = { androidx.compose.material3.Text(label(v), fontWeight = if (v == s.podSpeed) FontWeight.Bold else null) }, onClick = { open = false; vm.setPodSpeed(v) })
            }
        }
        Box {
            var open by remember { mutableStateOf(false) }
            // 残り時間（分）。タイマーが動いている間だけ 10 秒ごとに見直す
            var left by remember { mutableStateOf(0L) }
            LaunchedEffect(s.sleepAt) { while (s.sleepAt > 0) { left = s.sleepAt - android.os.SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(10_000) } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (s.sleepAt > 0) Text(if (left > 0) I18n.f("{0} min", (left + 59_999) / 60_000) else tr("End of song"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                ToggleIcon(Icons.Moon, "Sleep timer", s.sleepAt > 0) { open = true }
            }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                Text("Sleep timer (stops at the end of a song)", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                if (s.sleepAt > 0) DropdownMenuItem(text = { Text("Turn off") }, onClick = { open = false; vm.setSleep(null) })
                DropdownMenuItem(text = { Text("End of this song") }, onClick = { open = false; vm.setSleep(0) })
                for (m in listOf(15, 30, 45, 60, 90)) DropdownMenuItem(text = { Text(I18n.f("{0} min", m)) }, onClick = { open = false; vm.setSleep(m) })
            }
        }
    }
}

/** 曲名・アーティスト・アルバムを 1 行ずつ。big = ①の面（大きめ）、それ以外は曲名とアーティストだけ小さく。 */
@Composable
private fun TrackInfo(t: Track?, big: Boolean, onArtist: (String) -> Unit, onAlbum: (Track) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = if (big) 8.dp else 2.dp)) {
        Text(t?.displayTitle ?: "Nothing playing", style = if (big) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (t == null) return@Column
        // ネットラジオ：いま流れている曲名（放送局が送ってくる場合）
        if (t.live) Radio.nowTitle.value?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Text(t.displayArtist, style = if (big) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { onArtist(t.groupArtist) })
        if (big) t.album?.takeIf { it.isNotBlank() && !t.live && !t.podcast }?.let { al ->
            Text(al, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = !t.isRemote) { onAlbum(t) })
        }
    }
}

/**
 * ②の面のボタン群（版 147〜）。どのボタンも同じ大きさの丸に、下に短い名前を 1 行。左端に欄の名前をそろえて置く。
 * 欄：音源・アンプ・スピーカー・ボーカル（音色）／補正（音の処理）／出力。選んでいる（オン）間は主色で塗る。
 * 長押しで説明。横幅に合わせて 6 列の格子で大きさを決める（いちばん多い欄「音源」が 6 個）。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SoundPage(s: UiState, vm: PlayerEngine, onOutput: () -> Unit) {
    val t = s.tone
    val c = MaterialTheme.colorScheme
    var info by remember { mutableStateOf<Pair<String, String>?>(null) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        val labelW = 60.dp
        val cell = (maxWidth - labelW) / 6
        val btn = (cell - 14.dp).coerceIn(36.dp, 50.dp)
        @Composable fun Cell(ic: androidx.compose.ui.graphics.vector.ImageVector, caption: String, on: Boolean, badge: String? = null, help: Pair<String, String>? = null, onClick: () -> Unit) {
            Column(Modifier.width(cell), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(btn).clip(CircleShape).background(if (on) c.primary else c.surfaceVariant)
                    .combinedClickable(onClickLabel = tr(caption), onClick = onClick, onLongClick = { if (help != null) info = help })
                    .semantics { contentDescription = tr(caption); stateDescription = tr(if (on) "On" else "Off") }, contentAlignment = Alignment.Center) {
                    val tint = if (on) c.onPrimary else c.onSurfaceVariant
                    if (badge == null) Icon(ic, null, Modifier.size(btn * 0.52f), tint = tint)
                    else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(ic, null, Modifier.size(btn * 0.38f), tint = tint)
                        androidx.compose.material3.Text(badge, color = tint, fontWeight = FontWeight.Bold, fontSize = (btn.value * 0.22f).sp, lineHeight = (btn.value * 0.24f).sp)
                    }
                }
                FitCaption(tr(caption), if (on) c.primary else c.onSurfaceVariant)
            }
        }
        @Composable fun GridRow(label: String, content: @Composable () -> Unit) {
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.width(labelW), style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant, maxLines = 2)
                content()
            }
        }
        val tone = "Character" to tr(CHARACTER_INFO)
        Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceVariant.copy(alpha = 0.35f)) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 8.dp)) {
                GridRow("Source") {
                    Cell(Icons.Original, "Off", t.source == ToneSettings.ORIGINAL, help = tone) { vm.setTone(t.copy(source = ToneSettings.ORIGINAL)) }
                    Cell(Icons.LevelWave, "20 Hz–20 kHz", t.source == ToneSettings.BAND, "20k", tone) { vm.setTone(t.copy(source = ToneSettings.BAND)) }
                    Cell(Icons.Radio, "AM", t.source == ToneSettings.AM, "AM", tone) { vm.setTone(t.copy(source = ToneSettings.AM)) }
                    Cell(Icons.Radio, "FM", t.source == ToneSettings.FM, "FM", tone) { vm.setTone(t.copy(source = ToneSettings.FM)) }
                    Cell(Icons.Cassette, "Cassette", t.source == ToneSettings.CASSETTE, help = tone) { vm.setTone(t.copy(source = ToneSettings.CASSETTE)) }
                    Cell(Icons.Vinyl, "Vinyl", t.source == ToneSettings.VINYL, help = tone) { vm.setTone(t.copy(source = ToneSettings.VINYL)) }
                }
                GridRow("Amp") {
                    Cell(Icons.Original, "Off", t.amp == ToneSettings.ORIGINAL, help = tone) { vm.setTone(t.copy(amp = ToneSettings.ORIGINAL)) }
                    Cell(Icons.Boombox, "Boombox", t.amp == ToneSettings.BOOMBOX, help = tone) { vm.setTone(t.copy(amp = ToneSettings.BOOMBOX)) }
                    Cell(Icons.Car, "Car", t.amp == ToneSettings.CAR, help = tone) { vm.setTone(t.copy(amp = ToneSettings.CAR)) }
                    Cell(Icons.Tube, "Tube", t.amp == ToneSettings.TUBE, help = tone) { vm.setTone(t.copy(amp = ToneSettings.TUBE)) }
                }
                GridRow("Speaker") {
                    Cell(Icons.Stereo, "Stereo", t.speaker == ToneSettings.STEREO, help = tone) { vm.setTone(t.copy(speaker = ToneSettings.STEREO)) }
                    Cell(Icons.Mono, "Mono", t.speaker == ToneSettings.MONO, help = tone) { vm.setTone(t.copy(speaker = ToneSettings.MONO)) }
                    Cell(Icons.Earphones, "Earbuds", t.speaker == ToneSettings.EARPHONES, help = tone) { vm.setTone(t.copy(speaker = ToneSettings.EARPHONES)) }
                    Cell(Icons.Headphones, "Phones", t.speaker == ToneSettings.HEADPHONES, help = tone) { vm.setTone(t.copy(speaker = ToneSettings.HEADPHONES)) }
                }
                GridRow("Vocal") {
                    Cell(Icons.Original, "Off", !t.karaoke, help = tone) { vm.setTone(t.copy(karaoke = false)) }
                    Cell(Icons.Karaoke, "Karaoke", t.karaoke && !t.karaokeGuide, help = tone) { vm.setTone(t.copy(karaoke = true, karaokeGuide = false)) }
                    Cell(Icons.Karaoke, "Guide", t.karaoke && t.karaokeGuide, badge = "½", help = tone) { vm.setTone(t.copy(karaoke = true, karaokeGuide = true)) }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = c.outlineVariant.copy(alpha = 0.5f))
                // 補正：音量をそろえる（曲ごと／連続。どちらか 1 つかオフ）・帯域・クロスフィード・ラウドネス
                GridRow("Process") {
                    val per = s.normalize && s.wholeTrack; val ada = s.normalize && !s.wholeTrack
                    Cell(Icons.Level, "Track", per, help = "Volume leveling" to tr("Evens out loudness between tracks to −14 LUFS (the level used by major streaming services).")) {
                        if (per) vm.setNormalize(false) else { vm.setWholeTrack(true); vm.setNormalize(true) }
                    }
                    Cell(Icons.LevelWave, "Auto", ada, help = "Volume leveling" to tr("Evens out loudness between tracks to −14 LUFS (the level used by major streaming services).")) {
                        if (ada) vm.setNormalize(false) else { vm.setWholeTrack(false); vm.setNormalize(true) }
                    }
                    Cell(Icons.Band, "Band", s.bandOpt, help = "Band optimization" to tr("Analyzes each track and removes the empty sub-bass and ultrasonic ranges with 4th-order filters, so the amplifier and headphones spend nothing on bands that carry no music.")) { vm.setBandOpt(!s.bandOpt) }
                    Cell(Icons.Crossfeed, "X-feed", s.crossfeed, help = "Crossfeed" to tr("For headphones: mixes a little of each channel into the other below 700 Hz (Bauer method, 4.5 dB), so hard-panned sounds feel less “inside your head”, closer to listening to speakers.")) { vm.setCrossfeed(!s.crossfeed) }
                    Cell(Icons.Loud, "Loud", s.loudComp, help = "Loudness compensation" to tr("Our ears lose bass at low volume. When on, lowering the in-app volume raises bass (below 180 Hz) and a little treble to about 70% of the ISO 226 equal-loudness correction. When off, the volume changes without changing the tonal balance.")) { vm.setLoudComp(!s.loudComp) }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = c.outlineVariant.copy(alpha = 0.5f))
                // 出力：再生先（このスマホ／アンプ）・つながっている機器（USB DAC 直結なら主色）・経路の状態（読むだけ）
                // 再生先：このスマホ（自動）・Wi-Fi のアンプ（DLNA）・つながっている Bluetooth 機器を並べ、押すとすぐ切り替える
                GridRow("Output") {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.Top) {
                        Cell(Icons.Phone, "Phone", s.castName == null && s.btChosen == null,
                            help = "Phone" to tr("Plays from this phone. Picks the output automatically: USB DAC, then wired headphones, then Bluetooth.")) { vm.selectBluetooth(null) }
                        s.renderers.forEach { r ->
                            Cell(Icons.Wifi, r.name, s.castName == r.name, help = r.name to (r.model.ifBlank { tr("Network player") } + "\n" + tr("Network player (DLNA). The amp receives the original file and decodes it itself."))) { vm.selectRenderer(r) }
                        }
                        s.btOutputs.forEach { n ->
                            Cell(Icons.Bluetooth, n, s.castName == null && s.usbName == "BT: $n", help = n to tr("Bluetooth. Sound is compressed by the Bluetooth codec.")) { vm.selectBluetooth(n) }
                        }
                        Cell(Icons.More, "More", false, help = "Play on" to tr("Search again for network players, or see all outputs.")) { onOutput() }
                    }
                }
                GridRow("Device") {
                    val bitPerfect = s.dacFormats.isNotEmpty()
                    Cell(Icons.Headphones, s.usbName ?: "Built-in", bitPerfect) {
                        info = (s.usbName ?: tr("No device connected")) to ((s.usbDevice ?: tr("Connect a USB DAC, wired headphones or a Bluetooth device.")) +
                            if (bitPerfect) "\n\n" + tr("Bit-perfect formats:") + "\n" + s.dacFormats.joinToString("\n") { "• $it" }
                            else "\n\n" + tr("This device plays through the system mixer (Bluetooth always does)."))
                    }
                    val dot = when { s.routeOk == true -> Color(0xFF34C759); s.routeOk == false -> Color(0xFFFFB020); else -> c.outline }
                    val playing = s.current != null && s.route.isNotEmpty() && s.routeOk != null
                    val routeText = if (playing) routeLabel(s.route) + (s.bitExact?.let { "\n" + tr(if (it) "Unprocessed" else "Processed") } ?: "") else routeLabel(s.usbName ?: "No output device")
                    Row(Modifier.width(cell * 3).padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                        Spacer(Modifier.width(6.dp))
                        androidx.compose.material3.Text(routeText, style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    info?.let { (title, body) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { info = null },
            confirmButton = { TextButton(onClick = { info = null }) { Text("OK") } },
            title = { Text(title) },
            text = { androidx.compose.material3.Text(body, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) },
        )
    }
}

/** ボタンの下の名前：1 行。入らなければ収まるまで文字を小さくする。 */
@Composable
private fun FitCaption(text: String, color: Color) {
    var size by remember(text) { mutableStateOf(11f) }
    androidx.compose.material3.Text(text, Modifier.fillMaxWidth().padding(top = 3.dp).clipToBounds(), color = color, fontSize = size.sp, lineHeight = (size + 2).sp,
        maxLines = 1, softWrap = false, textAlign = TextAlign.Center, overflow = TextOverflow.Clip,
        onTextLayout = { r -> if (r.didOverflowWidth && size > 7f) size -= 0.5f })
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

/**
 * 歌詞（再生画面のジャケットの場所）。版 144〜：操作ボタンは置かず、歌詞だけを広く出す。時刻合わせは自動
 * （LyricsStore.align：時刻付きの歌詞はそのまま、時刻の無い歌詞は歌声から推定）。右上の小さな「⋮」に、
 * 歌詞の入手（貼り付け・Genius・写真）とタグへの保存・自動補正を外す、だけをまとめる。
 * 行をタップするとその時刻へ移る。行の長押しは「いまこの行」として固定し、ほかの行も合わせ直す（隠れた補助）。
 * 横にはみ出す行は文字を小さくして収める。位置は 250 ms ごとに届くので、その間を時計で補う（出力の遅れも差し引く）。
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
    // 手で合わせたずれ（ネットの曲で行を長押ししたときだけ使う）
    var adj by remember(t.uri) { mutableStateOf(LyricsStore.adjustOf(t)) }
    fun setAdj(v: Long) { adj = v; LyricsStore.setAdjust(t, v); saved = false }
    LaunchedEffect(t.uri, tried) {
        if (!tried) { loading = true; lyr = LyricsStore.load(ctx, t, online = true); loading = false; tried = true }
        lyr?.let { l -> if (!l.aligned && !t.isRemote) { aligning = true; lyr = LyricsStore.align(ctx, t, l); aligning = false } }
        // AI の鍵があれば、言葉を聞き取って合わせ直す（数十秒。その間は今の時刻で表示）
        lyr?.let { l -> if (!t.isRemote && l.byAi == null && AiClient.useFor(ctx, "timing") && (AiClient.canTranscribe(ctx) || AiClient.canListen(ctx))) {
            aligning = true; lyr = LyricsStore.aiAlign(ctx, t, l); aligning = false
        } }
    }
    LaunchedEffect(note) { if (note != null) { kotlinx.coroutines.delay(6000); note = null } }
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
    val paste = { useText(LyricsInput.clipboard(ctx), "Pasted") }
    val genius = { scope.launch { LyricsInput.openGenius(ctx, t) }; note = tr("Copy the lyrics on the page, come back here and tap Paste"); Unit }
    val fromPhoto = { photo.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val playing = s.playState == PlayState.PLAYING
    var pos by remember { mutableStateOf(s.positionMs) }
    LaunchedEffect(s.positionMs, playing) {
        // 耳に届いている位置 = 渡した位置 − 出力の遅れ（Bluetooth では数百ミリ秒になることがある）
        val base = s.positionMs - s.outputLatencyMs; val t0 = android.os.SystemClock.elapsedRealtime()
        pos = base
        while (playing) { kotlinx.coroutines.delay(40); pos = base + (android.os.SystemClock.elapsedRealtime() - t0) }
    }
    val l = lyr
    // 表示言語と違う言葉の行には訳を付ける（⋮ で切り替え、次回も残す）
    val uiPrefs = remember { ctx.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    var showTrans by remember { mutableStateOf(uiPrefs.getBoolean("lyricsTrans", true)) }
    // 行の文が変わったときだけ訳し直す（時刻を合わせ直しても訳はそのまま）。DeepL の訳が先に届けばすぐ出し、生成 AI の訳で差し替える
    val lineKey = l?.lines?.joinToString("\n") { it.text }
    var trans by remember(t.uri) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(lineKey, showTrans) {
        if (showTrans && l != null) {
            trans = LyricsTranslate.translate(ctx, t, l.lines) { trans = it }
            if (trans.isEmpty()) LyricsTranslate.problem?.let { note = tr("Could not translate") + "\n" + it }
        }
    }
    Box(modifier.padding(horizontal = 20.dp)) {
        if (l == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (loading || aligning) androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp))
                else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Lyrics, "No lyrics found", Modifier.size(40.dp), tint = c.onSurfaceVariant.copy(alpha = 0.4f))
                    Spacer(Modifier.height(12.dp))
                    // 歌詞の入手：貼り付け・Genius で探す・写真から・探し直す（ピクトグラム。長押しで名前）
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        listOf(Triple(Icons.Paste, "Paste lyrics", paste), Triple(Icons.Globe, "Search on Genius", genius),
                            Triple(Icons.Photo, "Read lyrics from a photo", fromPhoto), Triple(Icons.Search, "Retry") { LyricsStore.forget(t); tried = false }).forEach { (ic, label, act) ->
                            FilledTonalIconButton(onClick = act, Modifier.size(52.dp)) { Icon(ic, label, Modifier.size(24.dp)) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    note?.let { androidx.compose.material3.Text(it, style = MaterialTheme.typography.labelSmall, color = c.primary, textAlign = TextAlign.Center) }
                }
            }
            return@Box
        }
        val list = rememberLazyListState()
        val shown = remember(l) { if (l.synced) Lrc.display(l.lines) else l.lines }
        val cur = if (l.synced) Lrc.current(shown, pos - adj) else -1
        LaunchedEffect(cur) { if (cur >= 0) list.animateScrollToItem((cur - 2).coerceAtLeast(0)) }
        fun pinLine(line: LyricLine) {
            val at = pos
            if (t.isRemote) { setAdj(at - line.timeMs); return }
            scope.launch {
                aligning = true
                val i = l.lines.indexOf(line)
                val nl = if (i >= 0) LyricsStore.pin(ctx, t, l, l.lines[i], at) else null
                aligning = false
                if (nl != null) { lyr = nl; saved = false; setAdj(0) } else setAdj(at - line.timeMs)
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            item { Spacer(Modifier.height(8.dp)) }
            itemsIndexed(shown) { i, line ->
                val now = i == cur
                val past = l.synced && i < cur
                val text = when (line.text) {
                    Lrc.INTRO -> "♪ " + tr("Intro"); Lrc.INTERLUDE -> "♪ " + tr("Interlude"); Lrc.OUTRO -> "♪"
                    else -> line.text
                }
                val style = if (now) MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.bodyLarge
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
                    FitLine(ann, mod, style, c.primary)
                } else FitLine(androidx.compose.ui.text.AnnotatedString(text), mod, style, col)
                // 訳（表示言語と違う言葉の行だけ）
                if (showTrans) trans[line.text.trim()]?.let { tx ->
                    androidx.compose.material3.Text(tx, Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        style = if (now) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                        color = (if (now) c.primary else c.onSurfaceVariant).copy(alpha = if (past) 0.5f else 0.8f))
                }
            }
            item { Spacer(Modifier.height(120.dp)) }
        }
        // 右上：小さな「⋮」と、合わせている間の印
        Row(Modifier.align(Alignment.TopEnd), verticalAlignment = Alignment.CenterVertically) {
            if (aligning || loading) androidx.compose.material3.CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { open = true }, Modifier.size(32.dp)) { Icon(Icons.More, "Lyrics", Modifier.size(18.dp), tint = c.onSurfaceVariant.copy(alpha = 0.7f)) }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("Paste lyrics") }, leadingIcon = { Icon(Icons.Paste, null) }, onClick = { open = false; paste() })
                    DropdownMenuItem(text = { Text("Search on Genius") }, leadingIcon = { Icon(Icons.Globe, null) }, onClick = { open = false; genius() })
                    DropdownMenuItem(text = { Text("Read lyrics from a photo") }, leadingIcon = { Icon(Icons.Photo, null) }, onClick = { open = false; fromPhoto() })
                    DropdownMenuItem(text = { Text(if (showTrans) "Hide translation" else "Show translation") }, leadingIcon = { Icon(Icons.Globe, null) },
                        onClick = { open = false; showTrans = !showTrans; uiPrefs.edit().putBoolean("lyricsTrans", showTrans).apply() })
                    if ((!l.fromTag || l.changed || adj != 0L) && !aligning && !saved && actions.saveLyrics != null && TagEditor.editable(t))
                        DropdownMenuItem(text = { Text("Save to tags") }, leadingIcon = { Icon(Icons.Save, null) }, onClick = {
                            open = false
                            val lines = if (adj != 0L) l.lines.map { if (it.timeMs < 0) it else it.copy(timeMs = (it.timeMs + adj).coerceAtLeast(0), words = it.words.map { (w, x) -> (w + adj).coerceAtLeast(0) to x }) } else l.lines
                            val text = if (l.synced && (adj != 0L || l.changed)) LyricsAlign.toLrc(lines) else l.text
                            LyricsStore.logSaved(t, lines)
                            actions.saveLyrics.invoke(t, text)
                            val nl = l.copy(lines = lines, text = text, fromTag = true, source = "Tag", changed = false, original = null)
                            LyricsStore.remember(t, nl); lyr = nl; setAdj(0); saved = true
                        })
                    if ((l.original != null || adj != 0L) && !aligning)
                        DropdownMenuItem(text = { Text("Undo auto-correction") }, leadingIcon = { Icon(Icons.Undo, null) }, onClick = {
                            open = false; l.original?.let { o -> lyr = o; LyricsStore.remember(t, o) }; setAdj(0); saved = false
                        })
                }
            }
        }
        note?.let { androidx.compose.material3.Text(it, Modifier.align(Alignment.BottomCenter).background(c.surface.copy(alpha = 0.9f)).padding(6.dp),
            style = MaterialTheme.typography.labelSmall, color = c.primary) }
    }
}

/**
 * 歌詞の 1 行。横にはみ出す（1 語が長い）・3 行を超えるときは、収まるまで文字を小さくする（元の 55% まで）。
 */
@Composable
private fun FitLine(text: androidx.compose.ui.text.AnnotatedString, modifier: Modifier, style: androidx.compose.ui.text.TextStyle, color: Color) {
    var scale by remember(text, style) { mutableStateOf(1f) }
    androidx.compose.material3.Text(
        text, modifier, color = color, style = style.copy(fontSize = if (style.fontSize != androidx.compose.ui.unit.TextUnit.Unspecified) style.fontSize * scale else style.fontSize, lineHeight = if (style.lineHeight != androidx.compose.ui.unit.TextUnit.Unspecified) style.lineHeight * scale else style.lineHeight),
        softWrap = true,
        onTextLayout = { r -> if ((r.didOverflowWidth || r.lineCount > 3) && scale > 0.56f) scale *= 0.9f },
    )
}

private const val CHARACTER_INFO = "Each button follows the signal path of a typical product or broadcast standard of the time, not just an equalizer. Like real tapes, stations and machines, every track gets its own unit within the ranges below (the same track always gets the same one). AM, FM and cassette end up at the same overall loudness as the original (the processing’s ups and downs stay). It also works when sending to an amp.\n" +
    "\n" +
    "SOUND SOURCE\n" +
    "20 Hz–20 kHz: only what is outside human hearing is cut (4th-order filters at 20 Hz and 20 kHz); tone, level and stereo stay as they are. Useful for hi-res files with ultrasonic noise.\n" +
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
    "Karaoke: removes sound placed in the centre (usually the lead vocal) between about 120 Hz and 9 kHz. Instead of plain L−R, it compares left and right for each frequency every 12 ms and subtracts only the centre component, so bass, drums and instruments panned to the sides remain. Reverb on the vocal and backing vocals spread left and right stay. Recordings that are already mono are left untouched. Adds about 46 ms of delay. Karaoke ½ (guide vocal): the same, but leaves the vocal about 8 dB quieter instead of removing it, so you can still follow the melody.\n" +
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
        // 右端のつまみを上下に動かして並べ替える。動かしている間は画面の中だけで並べ替え、離したときに確定する
        val rows = remember(s.queue) { androidx.compose.runtime.mutableStateListOf<Pair<Int, Track>>().apply { addAll(s.queue.mapIndexed { i, t -> i to t }) } }
        var dragId by remember(s.queue) { mutableStateOf(-1) }
        var dragY by remember(s.queue) { androidx.compose.runtime.mutableFloatStateOf(0f) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        fun onDrag(dy: Float) {
            dragY += dy
            val cur = rows.indexOfFirst { it.first == dragId }; val info = listState.layoutInfo
            val me = info.visibleItemsInfo.firstOrNull { it.index == cur } ?: return
            val top = me.offset + dragY; val mid = top + me.size / 2
            val to = info.visibleItemsInfo.firstOrNull { it.index != cur && mid >= it.offset && mid < it.offset + it.size }
            if (to != null) {
                // 一番上の行が入れ替わると一覧がその行を追いかけて動くので、今の位置に留める
                if (cur == listState.firstVisibleItemIndex || to.index == listState.firstVisibleItemIndex)
                    listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                rows.add(to.index, rows.removeAt(cur))
                dragY += me.offset - to.offset
            }
            // 上下の端まで動かしたら一覧を送る
            val by = if (top < info.viewportStartOffset) -24f else if (top + me.size > info.viewportEndOffset) 24f else 0f
            if (by != 0f) scope.launch { dragY += listState.scrollBy(by) }
        }
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 32.dp)) {
            itemsIndexed(rows, key = { _, r -> "${r.first}/${r.second.uri}" }) { i, (id, t) ->
                val dragging = dragId == id
                Row(
                    Modifier.zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = if (dragging) dragY else 0f }
                        .background(if (dragging) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        TrackRow(
                            t, { vm.playAt(i) },
                            TrackActions({ vm.playNext(listOf(it)) }, { vm.enqueue(listOf(it)) }, {}),
                            highlighted = id == s.index, selectable = false,
                            extraMenu = listOfNotNull(
                                ("Move up" to { vm.moveInQueue(i, i - 1) }).takeIf { i > 0 },
                                ("Move down" to { vm.moveInQueue(i, i + 1) }).takeIf { i < rows.lastIndex },
                                "Remove from queue" to { vm.removeFromQueue(i) },
                            ),
                        )
                    }
                    Icon(Icons.Drag, "Drag to reorder", Modifier.size(48.dp).pointerInput(id, s.queue) {
                        detectDragGestures(
                            onDragStart = { dragId = id; dragY = 0f },
                            onDrag = { ch, d -> ch.consume(); onDrag(d.y) },
                            onDragEnd = { val to = rows.indexOfFirst { it.first == id }; dragId = -1; dragY = 0f; vm.moveInQueue(id, to) },
                            onDragCancel = { val to = rows.indexOfFirst { it.first == id }; dragId = -1; dragY = 0f; vm.moveInQueue(id, to) },
                        )
                    }.padding(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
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
        SettingRow(Icons.Phone, "This phone", s.usbName ?: "Speaker", active = s.castName == null, onClick = { vm.selectBluetooth(null); onPicked() }) {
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
