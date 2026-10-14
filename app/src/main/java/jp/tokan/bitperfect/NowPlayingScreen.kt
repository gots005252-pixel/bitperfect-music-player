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
                        Box(Modifier.size(7.dp).clip(CircleShape).background(badgeColors(s.badgeLevel).first))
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

@Composable
private fun badgeColors(level: BadgeLevel): Pair<Color, Color> = when (level) {
    BadgeLevel.OK -> Color(0xFF2E7D32) to Color(0xFFC8E6C9)
    BadgeLevel.WARN -> Color(0xFF8D6200) to Color(0xFFFFE0A3)
    BadgeLevel.FX -> Color(0xFF1E5AA8) to Color(0xFFD6E4FF)
    BadgeLevel.NONE -> MaterialTheme.colorScheme.outline to MaterialTheme.colorScheme.onSurfaceVariant
}

// ---------------------------------------------------------------- 再生画面（全画面）

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(s: UiState, art: Bitmap?, vm: PlayerEngine, actions: TrackActions, onClose: () -> Unit, onArtist: (String) -> Unit, onAlbum: (Track) -> Unit) {
    var showDetails by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    val t = s.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Down, "閉じる") }
            Spacer(Modifier.weight(1f))
            DacChip(s) { showDetails = true }
            IconButton(onClick = { showDetails = true }) { Icon(Icons.Info, "出力の詳細") }
        }
        AlbumArt(t?.albumId ?: 0, Modifier.padding(horizontal = 28.dp, vertical = 8.dp).fillMaxWidth().aspectRatio(1f), 20.dp, bitmap = art)

        Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp)) {
            Text(t?.displayTitle ?: "曲が選ばれていません", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (t != null) {
                Text(t.displayArtist, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { onArtist(t.groupArtist) })
                Text(t.displayAlbum, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable { onAlbum(t) })
            }
        }
        SignalBadge(s) { showDetails = true }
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

        SoundModeRow(s, vm)
        VolumeRow(s.volumeDb, vm::setVolumeDb)

        s.banner?.let { msg ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = vm::dismissBanner) { Text("閉じる") }
                }
            }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { showQueue = true }) { Icon(Icons.Queue, null); Spacer(Modifier.width(8.dp)); Text("再生キュー（${s.queue.size}）") }
            if (t != null) TextButton(onClick = { actions.addToPlaylist(t) }) { Icon(Icons.PlaylistAdd, null); Spacer(Modifier.width(8.dp)); Text("プレイリストへ") }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (showDetails) ModalBottomSheet(onDismissRequest = { showDetails = false }) { DetailsSheet(s, vm::setStrictMode) }
    if (showQueue) ModalBottomSheet(onDismissRequest = { showQueue = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        QueueSheet(s, vm)
    }
}

@Composable
private fun DacChip(s: UiState, onClick: () -> Unit) {
    val connected = s.usbName != null
    Surface(
        shape = RoundedCornerShape(50),
        color = if (connected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (connected) Color(0xFF34C759) else MaterialTheme.colorScheme.outline))
            Spacer(Modifier.width(6.dp))
            Text(s.usbName ?: "DAC 未接続", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp))
        }
    }
}

@Composable
private fun ToggleIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, on: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(icon, desc, tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

/** 「FLAC · 24bit · 96kHz → BIT-PERFECT」の信号経路表示。タップで詳細。 */
@Composable
private fun SignalBadge(s: UiState, onClick: () -> Unit) {
    if (s.current == null || s.badge.isEmpty()) return
    val (bg, fg) = badgeColors(s.badgeLevel).let { (c, f) -> if (s.badgeLevel == BadgeLevel.NONE) MaterialTheme.colorScheme.surfaceVariant to f else c.copy(alpha = 0.85f) to f }
    Box(Modifier.fillMaxWidth().padding(horizontal = 28.dp)) {
        Surface(shape = RoundedCornerShape(50), color = bg, modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                s.sourceShort?.let {
                    Text(it, color = fg, style = MaterialTheme.typography.labelLarge)
                    Text("  →  ", color = fg.copy(alpha = 0.7f), style = MaterialTheme.typography.labelLarge)
                }
                Text(s.badge, color = fg, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
        }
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

/** 「原音」⇔「自動最適化」の切替、曲間の音量そろえ、推定結果の表示。 */
@Composable
private fun SoundModeRow(s: UiState, vm: PlayerEngine) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = !s.enhance, onClick = { vm.setEnhance(false) }, label = { Text("原音") })
        FilterChip(selected = s.enhance, onClick = { vm.setEnhance(true) }, label = { Text("自動最適化") })
        if (!s.enhance) FilterChip(selected = s.normalize, onClick = { vm.setNormalize(!s.normalize) }, label = { Text("音量をそろえる") })
    }
    if (s.enhance || s.normalize) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("音量補正", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilterChip(selected = !s.wholeTrack, onClick = { vm.setWholeTrack(false) }, label = { Text(if (s.enhance) "連続可変" else "概算") })
            FilterChip(selected = s.wholeTrack, onClick = { vm.setWholeTrack(true) }, label = { Text("曲全体で一定") })
        }
    }
    val text = when {
        s.wholeTrack && s.loudInfo != null && s.enhance -> (s.fxInfo?.substringBefore(" · 音量補正") ?: "帯域 分析中") + "\n" + s.loudInfo
        s.wholeTrack && s.loudInfo != null -> s.loudInfo
        s.enhance -> s.fxInfo ?: "曲を分析して、音が入っていない帯域を除去・音量をそろえます。"
        s.normalize -> s.normDb?.let { "曲間の音量そろえ：${"%+.1f".format(it)} dB（概算。0 dB 以外はビットパーフェクトではありません）" } ?: "曲間の音量そろえ：分析中"
        else -> "音源のデータをそのまま DAC へ（音量 0 dB ならビットパーフェクト）。"
    }
    Text(
        text, Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.labelSmall,
        color = if (s.enhance || s.normalize) Color(0xFF6EA8FE) else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** アプリ内音量。-60〜0 dB を 1 dB 刻み。0 dB のときだけビットパーフェクト。 */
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
                db >= 0f -> "0 dB"
                else -> "${db.roundToInt()} dB"
            },
            Modifier.width(64.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.labelLarge,
            color = if (db >= 0f) Color(0xFF34C759) else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(
        if (db >= 0f) "0 dB：アプリでは音量を変えません。音量は DAC 側で調整します。"
        else "アプリで音量を下げています（この間はビットパーフェクトではありません）。",
        Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
private fun DetailsSheet(s: UiState, onStrict: (Boolean) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Text("出力の詳細", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(s.deviceInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Section("ビットパーフェクト検証", "B でも「OS が加工しないと約束した」段階。本当の一致は C（外部測定）で確認します。") {
                Text(s.verification.label, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(s.verification.detail, style = MaterialTheme.typography.bodySmall)
                s.verificationReasons.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
                Text("C. 実測確認：アプリ単体では判定できません（DAC の S/PDIF 出力等を PC で録って比較）", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            Section("設定", null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("厳密モード", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Switch(checked = s.strictMode, onCheckedChange = onStrict)
                }
                Text("ON：ビットパーフェクトを要求できない曲は再生しない。OFF：OS のミキサー経由で再生（リサンプル・音量処理が入りうる）。", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            Section("音源", "デコーダー：圧縮音声を PCM（非圧縮の数値列）に戻す部品。") {
                Item("ファイルの形式", s.sourceFormat ?: "—")
                Item("デコーダー", s.decoder ?: "—")
                Item("デコーダー出力のPCM形式", s.decodedFormat ?: "—")
                Item("アプリ内の形式変換", s.conversion ?: "なし")
                Item("音量補正の方式", if (s.wholeTrack) "曲全体で一定（BS.1770 統合ラウドネス、目標 −18 LUFS）" + (s.loudInfo?.let { "\n$it" } ?: "") else if (s.enhance) "連続可変" else "概算（3 か所の下見）")
                Item("サウンド処理", if (s.enhance) "自動最適化：${s.fxInfo ?: "分析中"}（4次バターワースで帯域外を除去、ラウドネス −18 dB 目標、リミッター −0.5 dBFS）" else if (s.normalize) "原音＋音量そろえ（${s.normDb?.let { "%+.1f dB".format(it) } ?: "分析中"}）" else "原音（無加工）")
                Item("アプリ内音量", if (s.volumeDb >= 0f) "0 dB（無加工）" else "${s.volumeDb.roundToInt()} dB（PCM を加工）")
            }
        }
        item {
            Section("出力", "ミキサー：複数アプリの音を混ぜる OS の仕組み。混ぜる時に変換や音量処理が入りうる。") {
                Item("出力モード", s.outputMode)
                Item("アプリが要求した形式", s.requestedFormat ?: "—")
                Item("設定要求の結果", s.requestResult ?: "—")
                Item("API の読み戻し", s.apiReadback ?: "—")
                Item("AudioTrack の形式", s.trackFormat ?: "—")
                Item("実際の出力先", s.routedDevice ?: "—")
            }
        }
        item {
            Section("USB DAC", null) {
                Text(s.usbDevice ?: "未接続", style = MaterialTheme.typography.bodyMedium)
                if (s.usbDevice != null) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text("端末が報告するミキサー属性", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    if (s.supportedMixer.isEmpty()) Text("なし", style = MaterialTheme.typography.bodySmall)
                    s.supportedMixer.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (s.messages.isNotEmpty()) item {
            Section("ログ", null) { s.messages.asReversed().forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) } }
        }
    }
}
