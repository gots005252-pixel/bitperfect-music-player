package jp.tokan.bitperfect

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PlayState { IDLE, PLAYING, PAUSED }

/** 仕様5の3段階。C はアプリ単体では到達できない（外部測定が必要）。 */
enum class Verification(val label: String, val detail: String) {
    A("A. 未検証", "出力設定を確認しただけ、または要求が通っていません。"),
    B("B. 条件付き", "API 上はビットパーフェクト出力を要求でき、読み戻しも一致。ただし DAC に届いた実データの一致は未確認です。"),
}

data class UiState(
    val deviceInfo: String = "",
    val usbDevice: String? = null,
    val supportedMixer: List<String> = emptyList(),
    val fileName: String? = null,
    val sourceFormat: String? = null,
    val decoder: String? = null,
    val decodedFormat: String? = null,
    val conversion: String? = null,
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val requestedFormat: String? = null,
    val requestResult: String? = null,
    val apiReadback: String? = null,
    val trackFormat: String? = null,
    val routedDevice: String? = null,
    val outputMode: String = "未再生",
    val verification: Verification = Verification.A,
    val verificationReasons: List<String> = emptyList(),
    val strictMode: Boolean = true,
    val loading: Boolean = false,
    val playState: PlayState = PlayState.IDLE,
    val messages: List<String> = emptyList(),
)

class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _state = MutableStateFlow(UiState(deviceInfo = deviceInfoText()))
    val state: StateFlow<UiState> = _state

    private var uri: Uri? = null
    private var pcm: PcmFormat? = null          // 選択時に確認したデコーダー出力形式
    private var usb: AudioDeviceInfo? = null
    private var requestedMixer: AudioMixerAttributes? = null
    private var positionJob: Job? = null

    // 公式ガイド: 現状 USB デバイス上の USAGE_MEDIA のみ許可
    private val mediaAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val mixerListener = AudioManager.OnPreferredMixerAttributesChangedListener { _, device, mixer ->
        if (device.id == usb?.id) {
            _state.update { it.copy(apiReadback = mixer?.let(::describeMixer) ?: "設定なし（解除された）") }
            if (_state.value.playState != PlayState.IDLE) evaluate()
        }
    }

    private val player = PcmPlayer(object : PcmPlayer.Listener {
        override fun onRouted(device: AudioDeviceInfo?) {
            _state.update { it.copy(routedDevice = device?.let { d -> "${d.productName}（type=${d.type}, id=${d.id}）" } ?: "不明") }
            evaluate()
        }
        override fun onFinished(inexactSamples: Long) {
            addMessage(
                if (inexactSamples > 0) "再生終了。注意: $inexactSamples サンプルが 24bit 整数で表せず丸められました（音源が 24bit を超える精度）。"
                else "再生が終了しました。"
            )
            stop()
        }
        override fun onError(message: String) {
            addMessage("エラー: $message")
            stop()
        }
    })

    private val monitor = UsbAudioMonitor(audioManager, ::onUsbChanged)

    init {
        audioManager.addOnPreferredMixerAttributesChangedListener(app.mainExecutor, mixerListener)
        monitor.start()
    }

    // ---------- USB ----------

    private fun onUsbChanged(device: AudioDeviceInfo?) {
        val previous = usb
        usb = device
        if (previous != null && device == null && _state.value.playState != PlayState.IDLE) {
            addMessage("USB DAC が切断されたため再生を停止しました。再接続後に再生ボタンを押してください。")
            stop(clearFor = previous)
        }
        val supported = device?.let { d ->
            try { audioManager.getSupportedMixerAttributes(d).map(::describeMixer) }
            catch (e: Exception) { listOf("取得失敗: ${e.message}") }
        } ?: emptyList()
        _state.update { it.copy(usbDevice = device?.let(UsbAudioMonitor::describe), supportedMixer = supported) }
    }

    // ---------- ファイル ----------

    fun onFileSelected(selected: Uri) {
        stop()
        val ctx = getApplication<Application>()
        uri = null
        pcm = null
        _state.update { it.copy(fileName = queryName(ctx, selected), loading = true, messages = emptyList(), positionMs = 0) }
        viewModelScope.launch {
            // ヘッダー解析とデコーダー起動は重いので UI スレッド外で行う
            val result = withContext(Dispatchers.IO) { runCatching { PcmSources.open(ctx, selected).use { Probe(it) } } }
            result.onSuccess { p ->
                uri = selected
                pcm = p.output
                _state.update {
                    it.copy(
                        loading = false,
                        sourceFormat = p.source.describe(),
                        decoder = p.decoder,
                        decodedFormat = p.output.describe(),
                        conversion = p.conversion,
                        durationMs = p.source.durationMs,
                    )
                }
                if (!p.source.lossless) {
                    addMessage("非可逆圧縮のため、ビットパーフェクトの比較対象はファイルではなく「デコード後の PCM」です。デコーダーが違えば PCM も変わりえます。")
                }
                if (p.output.toAudioFormat() == null) {
                    addMessage("この出力形式（${p.output.describe()}）は再生対象外です。")
                }
            }.onFailure { e ->
                _state.update { it.copy(loading = false, sourceFormat = null, decoder = null, decodedFormat = null, conversion = null, durationMs = 0) }
                addMessage("読み込めません: ${e.message}（この端末のデコーダーが対応していない形式の可能性）")
            }
        }
    }

    /** close 前に必要な情報だけ写しておく。 */
    private class Probe(s: PcmSource) {
        val source = s.source
        val output = s.output
        val decoder = s.decoderName
        val conversion = s.conversion
    }

    fun setStrictMode(v: Boolean) = _state.update { it.copy(strictMode = v) }

    // ---------- 再生制御 ----------

    fun play() {
        when (_state.value.playState) {
            PlayState.PAUSED -> { player.resume(); _state.update { it.copy(playState = PlayState.PLAYING) }; return }
            PlayState.PLAYING -> return
            PlayState.IDLE -> Unit
        }
        val u = uri
        val fmt = pcm
        if (u == null || fmt == null) {
            addMessage(if (_state.value.loading) "読み込み中です。" else "先に音源を選択してください。")
            return
        }
        val device = usb ?: monitor.currentUsbOutput()
        if (device == null) {
            addMessage("USB DAC が接続されていないため再生しません（内蔵スピーカー等へ誤って出力しないための安全停止）。")
            return
        }
        usb = device
        val wanted = fmt.toAudioFormat()
        if (wanted == null) {
            addMessage("この形式は再生対象外です。")
            return
        }
        _state.update { it.copy(requestedFormat = fmt.describe() + "（ビットパーフェクト）", messages = emptyList()) }

        // DAC が報告するミキサー属性から、デコーダー出力と完全一致する BIT_PERFECT を探す（変換はしない）
        val supported = try { audioManager.getSupportedMixerAttributes(device) } catch (e: Exception) {
            addMessage("getSupportedMixerAttributes 失敗: ${e.message}")
            emptyList()
        }
        val match = supported.firstOrNull {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT && sameFormat(it.format, wanted)
        }

        val trackFormat: AudioFormat
        if (match != null) {
            val ok = try { audioManager.setPreferredMixerAttributes(mediaAttributes, device, match) } catch (e: Exception) {
                addMessage("setPreferredMixerAttributes 例外: ${e.message}")
                false
            }
            requestedMixer = if (ok) match else null
            _state.update {
                it.copy(
                    requestResult = if (ok) "受理（true）" else "拒否（false）",
                    apiReadback = readback(device),
                    outputMode = if (ok) "ビットパーフェクト要求（MIXER_BEHAVIOR_BIT_PERFECT）" else "通常ミキサー（要求が拒否された）",
                )
            }
            if (!ok && _state.value.strictMode) {
                addMessage("厳密モードのため再生しません: ビットパーフェクト設定が拒否されました。")
                return
            }
            trackFormat = match.format // 公式サンプル同様、受理された属性の format をそのまま使う
        } else {
            val reason = if (supported.none { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT })
                "この端末＋DAC の組み合わせはビットパーフェクトのミキサー属性を1つも報告していません。"
            else
                "ビットパーフェクト属性はありますが、この音源（${fmt.describe()}）と完全一致するものがありません。"
            _state.update { it.copy(requestResult = "要求せず（一致する属性なし）", apiReadback = readback(device), outputMode = "通常ミキサー経由") }
            if (_state.value.strictMode) {
                addMessage("厳密モードのため再生しません: $reason アプリは無断でサンプルレートや形式を変換しません。")
                return
            }
            addMessage("$reason 通常ミキサー経由で再生します。この場合 OS がリサンプル・音量処理・ミックスを行う可能性があります（アプリ側では変換していません）。")
            trackFormat = wanted
        }

        val ctx = getApplication<Application>()
        if (!player.start({ PcmSources.open(ctx, u) }, fmt, mediaAttributes, trackFormat, device)) {
            stop(clearFor = device)
            return
        }
        _state.update { it.copy(playState = PlayState.PLAYING, trackFormat = player.trackFormat()?.let(::describeAudioFormat)) }
        positionJob?.cancel()
        positionJob = viewModelScope.launch {
            while (true) {
                _state.update { it.copy(positionMs = player.positionMs()) }
                delay(250)
            }
        }
        evaluate()
    }

    fun pause() {
        if (_state.value.playState != PlayState.PLAYING) return
        player.pause()
        _state.update { it.copy(playState = PlayState.PAUSED) }
    }

    fun stop() = stop(clearFor = usb)

    private fun stop(clearFor: AudioDeviceInfo?) {
        positionJob?.cancel()
        player.stop()
        if (clearFor != null && requestedMixer != null) {
            try { audioManager.clearPreferredMixerAttributes(mediaAttributes, clearFor) } catch (_: Exception) {}
        }
        requestedMixer = null
        _state.update { it.copy(playState = PlayState.IDLE, positionMs = 0, outputMode = "未再生", routedDevice = null) }
    }

    // ---------- 検証状態の判定 ----------

    private fun evaluate() {
        val reasons = mutableListOf<String>()
        val device = usb
        val requested = requestedMixer
        var b = true
        if (requested == null) { b = false; reasons += "ビットパーフェクトのミキサー属性が設定されていません。" }
        else {
            val rb = device?.let { audioManager.getPreferredMixerAttributes(mediaAttributes, it) }
            when {
                rb == null -> { b = false; reasons += "getPreferredMixerAttributes の読み戻しが空です。" }
                rb.mixerBehavior != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT -> { b = false; reasons += "読み戻しの動作が BIT_PERFECT ではありません。" }
                !sameFormat(rb.format, requested.format) -> { b = false; reasons += "読み戻しの形式が要求と異なります。" }
            }
        }
        val routed = player.routedDevice()
        if (routed == null) { b = false; reasons += "AudioTrack の実際の出力先がまだ確定していません。" }
        else if (routed.id != device?.id) { b = false; reasons += "AudioTrack の出力先が USB DAC ではありません（id=${routed.id}）。" }
        if (b) reasons += "アプリ・API から確認できる範囲では一致。DAC に届いたデータの一致は外部測定が必要です（C は未到達）。"
        _state.update { it.copy(verification = if (b) Verification.B else Verification.A, verificationReasons = reasons) }
    }

    // ---------- 補助 ----------

    private fun sameFormat(a: AudioFormat, b: AudioFormat) =
        a.encoding == b.encoding && a.sampleRate == b.sampleRate && a.channelMask == b.channelMask

    private fun readback(device: AudioDeviceInfo) =
        audioManager.getPreferredMixerAttributes(mediaAttributes, device)?.let(::describeMixer) ?: "設定なし"

    private fun describeMixer(m: AudioMixerAttributes): String {
        val behavior = when (m.mixerBehavior) {
            AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT -> "BIT_PERFECT"
            AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT -> "DEFAULT"
            else -> "behavior=${m.mixerBehavior}"
        }
        return "${describeAudioFormat(m.format)} [$behavior]"
    }

    private fun addMessage(m: String) = _state.update { it.copy(messages = it.messages + m) }

    private fun queryName(ctx: Context, uri: Uri): String =
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "不明"

    private fun deviceInfoText() =
        "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）"

    override fun onCleared() {
        stop()
        monitor.stop()
        audioManager.removeOnPreferredMixerAttributesChangedListener(mixerListener)
    }
}

fun describeAudioFormat(f: AudioFormat): String {
    val ch = when (f.channelMask) {
        AudioFormat.CHANNEL_OUT_MONO -> "モノラル"
        AudioFormat.CHANNEL_OUT_STEREO -> "ステレオ"
        else -> "${f.channelCount}ch"
    }
    return "${encodingName(f.encoding)} / ${f.sampleRate} Hz / $ch"
}
