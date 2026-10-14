package jp.tokan.bitperfect

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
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
import androidx.compose.material3.Text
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
                IconButton(onClick = vm::togglePlay) { Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, "再生/一時停止") }
                IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex || s.repeat == Repeat.ALL) { Icon(Icons.Next, "次の曲") }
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
// 画面に常に出すのは「曲・シーク・操作・音量・出力の状態」だけ。音質の切替は「サウンド」シート、技術情報は「詳細」シートへ。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(s: UiState, art: Bitmap?, vm: PlayerEngine, actions: TrackActions, onClose: () -> Unit, onArtist: (String) -> Unit, onAlbum: (Track) -> Unit) {
    var showDetails by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showSound by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val t = s.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Down, "閉じる") }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { showQueue = true }) { Icon(Icons.Queue, "再生キュー") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.More, "その他") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (t != null && !t.podcast) DropdownMenuItem(text = { Text("プレイリストに追加") }, onClick = { menu = false; actions.addToPlaylist(t) })
                    if (t != null && !t.isRemote) DropdownMenuItem(text = { Text("アルバムへ移動") }, onClick = { menu = false; onAlbum(t) })
                    DropdownMenuItem(text = { Text("再生の詳細") }, onClick = { menu = false; showDetails = true })
                }
            }
        }
        AlbumArt(t?.albumId ?: 0, Modifier.padding(horizontal = 28.dp, vertical = 8.dp).fillMaxWidth().aspectRatio(1f), 20.dp, bitmap = art)

        Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp)) {
            Text(t?.displayTitle ?: "曲が選ばれていません", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (t != null) {
                Text(t.displayArtist, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { onArtist(t.groupArtist) })
            }
        }
        SeekBar(s, vm::seekTo)

        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            ToggleIcon(Icons.Shuffle, "シャッフル", s.shuffle, vm::toggleShuffle)
            IconButton(onClick = vm::previous, enabled = t != null, modifier = Modifier.size(56.dp)) { Icon(Icons.Prev, "前の曲", Modifier.size(36.dp)) }
            FilledIconButton(onClick = vm::togglePlay, enabled = t != null, modifier = Modifier.size(76.dp)) {
                Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, "再生/一時停止", Modifier.size(40.dp))
            }
            IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex || s.repeat == Repeat.ALL, modifier = Modifier.size(56.dp)) { Icon(Icons.Next, "次の曲", Modifier.size(36.dp)) }
            ToggleIcon(if (s.repeat == Repeat.ONE) Icons.RepeatOne else Icons.Repeat, "リピート", s.repeat != Repeat.OFF, vm::cycleRepeat)
        }

        VolumeRow(s.volumeDb, vm::setVolumeDb)
        StatusRow(s, onRoute = { showDetails = true }, onSound = { showSound = true })

        s.banner?.let { msg ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = vm::dismissBanner) { Text("閉じる") }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (showDetails) ModalBottomSheet(onDismissRequest = { showDetails = false }) { DetailsSheet(s) }
    if (showSound) ModalBottomSheet(onDismissRequest = { showSound = false }) { SoundSheet(s, vm) }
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
    val routeText = when {
        playing -> s.route
        else -> s.usbName ?: "出力機器 未接続"
    }
    val active = listOf(s.bandOpt, s.normalize, s.crossfeed).count { it }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(50)).clickable(onClick = onRoute).padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Text(routeText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = onSound) {
            Icon(Icons.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
            Text(if (active > 0) "サウンド・$active" else "サウンド")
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
            Text(if (s.durationMs > 0) fmtTime(s.durationMs) else "--:--", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** サウンド設定シート：処理ごとにスイッチと一行説明。 */
@Composable
private fun SoundSheet(s: UiState, vm: PlayerEngine) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        Text("サウンド", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        SettingSwitch("音量をそろえる", "曲ごとの音量差をなくします（配信サービスと同じ −14 LUFS 基準）", s.normalize, vm::setNormalize)
        if (s.normalize) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = s.wholeTrack, onClick = { vm.setWholeTrack(true) }, label = { Text("曲全体で一定（推奨）") })
                FilterChip(selected = !s.wholeTrack, onClick = { vm.setWholeTrack(false) }, label = { Text("連続可変") })
            }
        }
        SettingSwitch("帯域最適化", "音の入っていない超低域・高域を取り除きます", s.bandOpt, vm::setBandOpt)
        SettingSwitch("クロスフィード", "ヘッドホンで左右の分離を和らげ、スピーカーに近い聴こえ方にします", s.crossfeed, vm::setCrossfeed)
        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        Text(
            "ラウドネス補償は常に有効です（アプリの音量を下げたときだけ、聞こえにくくなる低音を補います）。",
            Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!s.fxInfo.isNullOrEmpty()) Text(
            "いまの処理：${s.fxInfo}", Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun SettingSwitch(title: String, desc: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }.padding(horizontal = 24.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = on, onCheckedChange = onChange)
    }
}

/** アプリ内音量。-60〜0 dB を 1 dB 刻み。 */
@Composable
private fun VolumeRow(db: Float, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Volume, "音量", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            value = db, onValueChange = { onChange(it.roundToInt().toFloat()) },
            valueRange = Gain.MIN_DB..0f, modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        )
        Text(
            when {
                db <= Gain.MIN_DB -> "ミュート"
                db >= 0f -> "最大"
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
            Text("再生キュー", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (s.queue.isNotEmpty()) TextButton(onClick = vm::clearQueue) { Text("すべて消去") }
        }
        if (s.queue.isEmpty()) Text("キューは空です。ライブラリから曲を選んでください。", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 32.dp)) {
            itemsIndexed(s.queue, key = { i, t -> "$i/${t.uri}" }) { i, t ->
                TrackRow(
                    t, { vm.playIndex(i) },
                    TrackActions({ vm.playNext(listOf(it)) }, { vm.enqueue(listOf(it)) }, {}),
                    highlighted = i == s.index,
                    extraMenu = listOf("キューから削除" to { vm.removeFromQueue(i) }),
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
            Text("再生の詳細", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(s.deviceInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Section("出力経路", "DAC 直結：OS のミキサー（リサンプル・音量処理・他アプリとの混合）を通さずに DAC へ送る経路。") {
                Item("経路", if (s.routeOk == true) "${s.route}（OS による変換なし）" else s.route.ifEmpty { "—" })
                Item("DAC へ送る形式", s.outputFormat ?: "—")
                Item("実際の出力先", s.routedDevice ?: "—")
            }
        }
        item {
            Section("音源", null) {
                Item("ファイルの形式", s.sourceFormat ?: "—")
                Item("デコーダー", s.decoder ?: "—")
                Item("デコード後の形式", s.decodedFormat ?: "—")
            }
        }
        item {
            Section("アプリ内の処理", "処理は 64bit 浮動小数点で行い、DAC へは 24bit 以上で送ります（16bit 経路のみの場合はディザ付き）。") {
                Item("帯域最適化", if (s.bandOpt) "ON：音の入っていない超低域・高域を 4 次フィルターで除去" else "OFF")
                Item("音量そろえ", if (!s.normalize) "OFF" else if (s.wholeTrack) "ON：再生開始は連続可変 → 曲全体の解析（ITU-R BS.1770、目標 −14 LUFS）が終わると滑らかに一定へ" else "ON：連続可変（数秒単位で追従）")
                Item("ラウドネス補償", "常時：アプリ内音量を下げた分に応じて低域（180 Hz 以下）と高域を持ち上げ、小音量でも低音が痩せて聞こえないようにする（ISO 226 等ラウドネス曲線の約 7 割）。音量 0 dB では働かない")
                Item("クロスフィード", if (s.crossfeed) "ON：左右の音を 700 Hz 以下で 4.5 dB 混ぜ、スピーカーで聴く自然さに近づける（Bauer 方式）" else "OFF")
                Item("状態", s.fxInfo?.ifEmpty { null } ?: "処理なし")
                Item("アプリ内音量", if (s.volumeDb >= 0f) "0 dB" else "${s.volumeDb.roundToInt()} dB")
            }
        }
        item {
            Section("出力機器（USB DAC / Bluetooth）", null) {
                Text(s.usbDevice ?: "未接続", style = MaterialTheme.typography.bodyMedium)
                if (s.usbDevice != null) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text("OS を通さずに出せる形式", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    if (s.dacFormats.isEmpty()) Text("なし（OS ミキサー経由のみ）", style = MaterialTheme.typography.bodySmall)
                    s.dacFormats.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (s.messages.isNotEmpty()) item {
            Section("ログ", null) { s.messages.asReversed().forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) } }
        }
    }
}
