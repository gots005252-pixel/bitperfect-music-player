package jp.tokan.bitperfect

import android.graphics.Bitmap
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun NowPlayingScreen(s: UiState, art: Bitmap?, vm: PlayerViewModel, onDetails: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { DacBar(s, onDetails) }
        item { BigArtwork(art, Modifier.padding(horizontal = 32.dp, vertical = 8.dp)) }
        item { TrackHeader(s.current) }
        item { SignalBadge(s, onDetails) }
        item { SeekBar(s, vm::seekTo) }
        item { Controls(s, vm) }
        s.banner?.let { msg -> item { Banner(msg, vm::dismissBanner) } }
        item {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("再生キュー", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (s.queue.isNotEmpty()) Text("  ${s.queue.size} 曲", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                if (s.queue.isNotEmpty()) TextButton(onClick = vm::clearQueue) { Text("クリア") }
            }
        }
        if (s.queue.isEmpty()) item {
            Text(
                "ライブラリ（アーティスト・アルバム・曲・プレイリスト）から曲を選ぶと、ここに並びます。",
                Modifier.fillMaxWidth().padding(24.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        itemsIndexed(s.queue, key = { i, t -> "$i:${t.uri}" }) { i, t ->
            val current = i == s.index
            Row(
                Modifier.fillMaxWidth().clickable { vm.playIndex(i) }
                    .background(if (current) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f) else Color.Transparent)
                    .padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    if (current) Icon(AppIcons.Note, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    else Text("${i + 1}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (current) MaterialTheme.colorScheme.primary else Color.Unspecified,
                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal)
                    Text(t.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (t.durationMs > 0) Text(fmtTime(t.durationMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (current) Spacer(Modifier.size(48.dp))
                else IconButton(onClick = { vm.removeFromQueue(i) }) { Icon(AppIcons.Close, "キューから外す", Modifier.size(18.dp)) }
            }
        }
    }
}

@Composable
private fun DacBar(s: UiState, onDetails: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("再生中", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        val connected = s.usbName != null
        Surface(
            shape = RoundedCornerShape(50),
            color = if (connected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onDetails),
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (connected) Color(0xFF34C759) else MaterialTheme.colorScheme.outline))
                Spacer(Modifier.width(6.dp))
                Text(s.usbName ?: "DAC 未接続", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
            }
        }
        IconButton(onClick = onDetails) { Icon(AppIcons.Info, "出力の詳細") }
    }
}

@Composable
private fun BigArtwork(art: Bitmap?, modifier: Modifier) {
    Box(
        modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp)).background(
            Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.tertiaryContainer))
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (art != null) Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(AppIcons.Note, null, Modifier.size(96.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f))
    }
}

@Composable
private fun TrackHeader(t: Track?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t?.displayTitle ?: "曲が選ばれていません", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(t?.displayArtist ?: "ライブラリから曲を選んでください", style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (t != null) Text(t.displayAlbum, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 「FLAC · 24bit · 96kHz → BIT-PERFECT」の信号経路表示。タップで詳細。 */
@Composable
private fun SignalBadge(s: UiState, onClick: () -> Unit) {
    if (s.current == null) return
    val (bg, fg) = when (s.badgeLevel) {
        BadgeLevel.OK -> Color(0xFF1B5E20) to Color(0xFFC8E6C9)
        BadgeLevel.WARN -> Color(0xFF6D4C00) to Color(0xFFFFE0A3)
        BadgeLevel.NONE -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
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
            value = value,
            onValueChange = { dragging = it },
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

@Composable
private fun Controls(s: UiState, vm: PlayerViewModel) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = vm::stop, enabled = s.playState != PlayState.IDLE) { Icon(AppIcons.Stop, "停止") }
        IconButton(onClick = vm::previous, enabled = s.current != null, modifier = Modifier.size(56.dp)) { Icon(AppIcons.Prev, "前の曲", Modifier.size(36.dp)) }
        val playing = s.playState == PlayState.PLAYING
        FilledIconButton(onClick = vm::togglePlay, enabled = s.queue.isNotEmpty(), modifier = Modifier.size(76.dp)) {
            Icon(if (playing) AppIcons.Pause else AppIcons.Play, if (playing) "一時停止" else "再生", Modifier.size(40.dp))
        }
        IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex, modifier = Modifier.size(56.dp)) { Icon(AppIcons.Next, "次の曲", Modifier.size(36.dp)) }
        Spacer(Modifier.size(48.dp))
    }
}

@Composable
private fun Banner(msg: String, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("閉じる") }
        }
    }
}

// ---------------------------------------------------------------- 詳細シート（検証用の技術情報）

@Composable
fun DetailsSheet(s: UiState, onStrict: (Boolean) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Text("出力の詳細", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(s.deviceInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            InfoCard("ビットパーフェクト検証", "B でも「OS が加工しないと約束した」段階。本当の一致は C（外部測定）で確認します。") {
                Text(s.verification.label, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(s.verification.detail, style = MaterialTheme.typography.bodySmall)
                s.verificationReasons.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
                Text("C. 実測確認：アプリ単体では判定できません（DAC の S/PDIF 出力等を PC で録って比較）", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            InfoCard("設定", null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("厳密モード", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Switch(checked = s.strictMode, onCheckedChange = onStrict)
                }
                Text("ON：ビットパーフェクトを要求できない曲は再生しない。OFF：OS のミキサー経由で再生（リサンプル・音量処理が入りうる）。", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            InfoCard("音源", "デコーダー：圧縮音声を PCM（非圧縮の数値列）に戻す部品。") {
                Field("ファイルの形式", s.sourceFormat ?: "—")
                Field("デコーダー", s.decoder ?: "—")
                Field("デコーダー出力のPCM形式", s.decodedFormat ?: "—")
                Field("アプリ内の形式変換", s.conversion ?: "なし")
            }
        }
        item {
            InfoCard("出力", "ミキサー：複数アプリの音を混ぜる OS の仕組み。混ぜる時に変換や音量処理が入りうる。") {
                Field("出力モード", s.outputMode)
                Field("アプリが要求した形式", s.requestedFormat ?: "—")
                Field("設定要求の結果", s.requestResult ?: "—")
                Field("API の読み戻し", s.apiReadback ?: "—")
                Field("AudioTrack の形式", s.trackFormat ?: "—")
                Field("実際の出力先", s.routedDevice ?: "—")
            }
        }
        item {
            InfoCard("USB DAC", null) {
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
            InfoCard("ログ", null) { s.messages.asReversed().forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) } }
        }
        item {
            InfoCard("音量について", null) {
                Text(
                    "ビットパーフェクト時は Android がデジタル音量を掛けないため、端末の音量キーが効かないことがあります（DAC 側の音量で調整）。最初は DAC/アンプの音量を下げてから再生してください。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
fun InfoCard(title: String, hint: String?, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun Field(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
