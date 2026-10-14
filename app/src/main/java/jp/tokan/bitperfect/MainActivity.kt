package jp.tokan.bitperfect

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { PlayerScreen(vm) }
            }
        }
    }
}

@Composable
fun PlayerScreen(vm: PlayerViewModel) {
    val s by vm.state.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.onFileSelected(uri)
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("ビットパーフェクト検証プレーヤー", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(s.deviceInfo, style = MaterialTheme.typography.bodySmall)

        // ---- 操作 ----
        Button(onClick = { picker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) }, Modifier.fillMaxWidth()) {
            Text(if (s.loading) "読み込み中…" else "音源を選択（WAV/FLAC/MP3/AAC/M4A/OGG/Opus など）")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = vm::play, Modifier.weight(1f)) { Text(if (s.playState == PlayState.PAUSED) "再開" else "再生") }
            OutlinedButton(onClick = vm::pause, Modifier.weight(1f)) { Text("一時停止") }
            OutlinedButton(onClick = vm::stop, Modifier.weight(1f)) { Text("停止") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = s.strictMode, onCheckedChange = vm::setStrictMode)
            Spacer(Modifier.width(8.dp))
            Text("厳密モード：ビットパーフェクトを要求できない時は再生しない", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 再生位置 ----
        if (s.durationMs > 0) {
            LinearProgressIndicator(
                progress = { (s.positionMs.toFloat() / s.durationMs).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text("${fmtTime(s.positionMs)} / ${fmtTime(s.durationMs)}　状態: ${stateLabel(s.playState)}")
        }

        // ---- 検証状態 ----
        Section("ビットパーフェクト検証状態", "B でも『OS が加工しないと約束した』段階。本当の一致は C（外部測定）で確認します。") {
            Text(s.verification.label, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(s.verification.detail, style = MaterialTheme.typography.bodySmall)
            s.verificationReasons.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
            Text("C. 実測確認：アプリ単体では判定できません（DAC の S/PDIF 出力等を PC で録って比較）", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 音源 ----
        Section("音源", "PCM：音を数値の列で表した非圧縮データ。デコーダー：圧縮音声を PCM に戻す部品。") {
            Item("曲名", s.fileName ?: "未選択")
            Item("ファイルの形式", s.sourceFormat ?: "—")
            Item("デコーダー", s.decoder ?: "—")
            Item("デコーダー出力のPCM形式", s.decodedFormat ?: "—")
            Item("アプリ内の形式変換", s.conversion ?: "なし")
        }

        // ---- 出力 ----
        Section("出力", "ミキサー：複数アプリの音を混ぜる OS の仕組み。混ぜる時に変換や音量処理が入りうる。") {
            Item("出力モード", s.outputMode)
            Item("アプリが要求した形式", s.requestedFormat ?: "—")
            Item("設定要求の結果", s.requestResult ?: "—")
            Item("API の読み戻し", s.apiReadback ?: "—")
            Item("AudioTrack の形式", s.trackFormat ?: "—")
            Item("実際の出力先", s.routedDevice ?: "—")
        }

        // ---- USB DAC ----
        Section("USB DAC", "DAC：デジタル音声をアナログ信号に変える機器。") {
            Text(s.usbDevice ?: "未接続", style = MaterialTheme.typography.bodyMedium)
            if (s.usbDevice != null) {
                HorizontalDivider()
                Text("端末が報告するミキサー属性（getSupportedMixerAttributes）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                if (s.supportedMixer.isEmpty()) Text("なし", style = MaterialTheme.typography.bodySmall)
                s.supportedMixer.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
            }
        }

        // ---- メッセージ ----
        if (s.messages.isNotEmpty()) {
            Section("エラー・制約の説明", null) {
                s.messages.forEach { Text("・$it", style = MaterialTheme.typography.bodySmall) }
            }
        }

        Section("音量について", null) {
            Text(
                "ビットパーフェクト時、Android は音量によるデジタル加工をしません（音量は DAC 側のハードウェア音量になります）。" +
                    "通常ミキサー経由では端末音量がデジタル演算で PCM を変更します。大きな音に注意し、最初は DAC/アンプの音量を下げてから再生してください。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Section(title: String, hint: String?, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall)
            content()
        }
    }
}

@Composable
private fun Item(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

private fun stateLabel(p: PlayState) = when (p) {
    PlayState.IDLE -> "停止中"
    PlayState.PLAYING -> "再生中"
    PlayState.PAUSED -> "一時停止"
}
