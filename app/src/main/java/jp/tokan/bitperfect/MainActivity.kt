package jp.tokan.bitperfect

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val ctx = LocalContext.current
            // Pixel の壁紙に合わせた Material You 配色
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) { PlayerScreen(vm) }
            }
        }
    }
}

// ---------------------------------------------------------------- 再生画面

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(vm: PlayerViewModel) {
    val s by vm.state.collectAsState()
    val art by vm.artwork.collectAsState()
    var showDetails by remember { mutableStateOf(false) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.addFiles(it) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::addFolder) }
    val openFiles = { pickFiles.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopBar(s, onDetails = { showDetails = true })
        LazyColumn(Modifier.weight(1f), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
            item { Artwork(art, Modifier.padding(horizontal = 32.dp, vertical = 8.dp)) }
            item { TrackHeader(s.current) }
            item { SignalBadge(s, onClick = { showDetails = true }) }
            item { SeekBar(s, vm::seekTo) }
            item { Controls(s, vm, onEmpty = openFiles) }
            s.banner?.let { msg -> item { Banner(msg, onDismiss = vm::dismissBanner) } }
            item { QueueHeader(s.queue.size, onAddFiles = openFiles, onAddFolder = { pickFolder.launch(null) }, onClear = vm::clearQueue) }
            if (s.queue.isEmpty()) item { EmptyQueue(openFiles) { pickFolder.launch(null) } }
            itemsIndexed(s.queue, key = { i, t -> "$i:${t.uri}" }) { i, t ->
                QueueRow(t, current = i == s.index, playing = i == s.index && s.playState == PlayState.PLAYING) { vm.playIndex(i) }
            }
        }
    }

    if (showDetails) {
        ModalBottomSheet(onDismissRequest = { showDetails = false }) { DetailsSheet(s, vm::setStrictMode) }
    }
}

@Composable
private fun TopBar(s: UiState, onDetails: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("BP Player", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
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
        IconButton(onClick = onDetails) { Icon(Icons.Info, "詳細") }
    }
}

@Composable
private fun Artwork(art: android.graphics.Bitmap?, modifier: Modifier) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(
            Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.tertiaryContainer))
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (art != null) {
            Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Note, null, Modifier.size(96.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun TrackHeader(t: Track?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            t?.displayTitle ?: "曲が選ばれていません",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            t?.subtitle ?: "下の「＋」から曲やフォルダを追加",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        )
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
private fun Controls(s: UiState, vm: PlayerViewModel, onEmpty: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = vm::stop, enabled = s.playState != PlayState.IDLE) { Icon(Icons.Stop, "停止") }
        IconButton(onClick = vm::previous, enabled = s.current != null, modifier = Modifier.size(56.dp)) { Icon(Icons.Prev, "前の曲", Modifier.size(36.dp)) }
        FilledIconButton(
            onClick = { if (s.queue.isEmpty()) onEmpty() else vm.togglePlay() },
            modifier = Modifier.size(76.dp),
            colors = IconButtonDefaults.filledIconButtonColors(),
        ) {
            Icon(if (s.playState == PlayState.PLAYING) Icons.Pause else Icons.Play, if (s.playState == PlayState.PLAYING) "一時停止" else "再生", Modifier.size(40.dp))
        }
        IconButton(onClick = vm::next, enabled = s.index < s.queue.lastIndex, modifier = Modifier.size(56.dp)) { Icon(Icons.Next, "次の曲", Modifier.size(36.dp)) }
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

@Composable
private fun QueueHeader(count: Int, onAddFiles: () -> Unit, onAddFolder: () -> Unit, onClear: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("再生キュー", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (count > 0) Text("  $count 曲", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        if (count > 0) TextButton(onClick = onClear) { Text("クリア") }
        IconButton(onClick = onAddFolder) { Icon(Icons.Folder, "フォルダを追加") }
        IconButton(onClick = onAddFiles) { Icon(Icons.Add, "曲を追加") }
    }
}

@Composable
private fun EmptyQueue(onAddFiles: () -> Unit, onAddFolder: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("WAV / FLAC / ALAC / MP3 / AAC / OGG / Opus などを再生できます", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            androidx.compose.material3.Button(onClick = onAddFolder) { Text("フォルダを開く") }
            androidx.compose.material3.OutlinedButton(onClick = onAddFiles) { Text("曲を選ぶ") }
        }
    }
}

@Composable
private fun QueueRow(t: Track, current: Boolean, playing: Boolean, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .background(if (current) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f) else Color.Transparent)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            if (current) Icon(if (playing) Icons.Note else Icons.Pause, null, Modifier.size(20.dp), tint = accent)
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (current) accent else Color.Unspecified, fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal)
            Text(t.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (t.durationMs > 0) Text(fmtTime(t.durationMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------- 詳細シート（検証用の技術情報）

@Composable
private fun DetailsSheet(s: UiState, onStrict: (Boolean) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp)) {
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
        item {
            Section("音量について", null) {
                Text(
                    "ビットパーフェクト時は Android がデジタル音量を掛けないため、端末の音量キーが効かないことがあります（DAC 側の音量で調整）。最初は DAC/アンプの音量を下げてから再生してください。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun Section(title: String, hint: String?, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun Item(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

// ---------------------------------------------------------------- アイコン（アイコンライブラリを使わず軽量に定義）

private object Icons {
    private fun icon(name: String, block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply { path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd, pathBuilder = block) }.build()

    val Play = icon("play") { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }
    val Pause = icon("pause") {
        moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
        moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
    }
    val Stop = icon("stop") { moveTo(6f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(6f, 18f); close() }
    val Next = icon("next") {
        moveTo(6f, 6f); lineTo(14.5f, 12f); lineTo(6f, 18f); close()
        moveTo(16f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(16f, 18f); close()
    }
    val Prev = icon("prev") {
        moveTo(6f, 6f); lineTo(8f, 6f); lineTo(8f, 18f); lineTo(6f, 18f); close()
        moveTo(9.5f, 12f); lineTo(18f, 6f); lineTo(18f, 18f); close()
    }
    val Note = icon("note") {
        moveTo(12f, 3f); lineTo(12f, 13.55f)
        curveTo(11.41f, 13.21f, 10.73f, 13f, 10f, 13f)
        curveTo(7.79f, 13f, 6f, 14.79f, 6f, 17f); curveTo(6f, 19.21f, 7.79f, 21f, 10f, 21f)
        curveTo(12.21f, 21f, 14f, 19.21f, 14f, 17f); lineTo(14f, 7f); lineTo(18f, 7f); lineTo(18f, 3f); close()
    }
    val Folder = icon("folder") {
        moveTo(10f, 4f); lineTo(4f, 4f); curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f); lineTo(2f, 18f)
        curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f); lineTo(20f, 20f); curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
        lineTo(22f, 8f); curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f); lineTo(12f, 6f); close()
    }
    val Add = icon("add") {
        moveTo(11f, 5f); lineTo(13f, 5f); lineTo(13f, 11f); lineTo(19f, 11f); lineTo(19f, 13f); lineTo(13f, 13f)
        lineTo(13f, 19f); lineTo(11f, 19f); lineTo(11f, 13f); lineTo(5f, 13f); lineTo(5f, 11f); lineTo(11f, 11f); close()
    }
    val Info = icon("info") {
        moveTo(12f, 2f); curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f); curveTo(2f, 17.52f, 6.48f, 22f, 12f, 22f)
        curveTo(17.52f, 22f, 22f, 17.52f, 22f, 12f); curveTo(22f, 6.48f, 17.52f, 2f, 12f, 2f); close()
        moveTo(13f, 17f); lineTo(11f, 17f); lineTo(11f, 11f); lineTo(13f, 11f); close()
        moveTo(13f, 9f); lineTo(11f, 9f); lineTo(11f, 7f); lineTo(13f, 7f); close()
    }
}
