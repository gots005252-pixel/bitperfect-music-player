package jp.tokan.bitperfect

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.net.Uri
import android.os.Build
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

enum class PlayState { IDLE, LOADING, PLAYING, PAUSED }

/** 仕様5の3段階。C はアプリ単体では到達できない（外部測定が必要）。 */
enum class Verification(val label: String, val detail: String) {
    A("A. 未検証", "出力設定を確認しただけ、または要求が通っていません。"),
    B("B. 条件付き", "API 上はビットパーフェクト出力を要求でき、読み戻しも一致。ただし DAC に届いた実データの一致は未確認です。"),
}

/** 再生画面の「信号経路バッジ」の色分け。 */
enum class BadgeLevel { NONE, OK, WARN }

data class UiState(
    val deviceInfo: String = "",
    // キュー
    val queue: List<Track> = emptyList(),
    val index: Int = -1,
    // 再生
    val playState: PlayState = PlayState.IDLE,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    // 信号経路バッジ
    val sourceShort: String? = null,
    val badge: String = "",
    val badgeLevel: BadgeLevel = BadgeLevel.NONE,
    // USB
    val usbName: String? = null,
    val usbDevice: String? = null,
    val supportedMixer: List<String> = emptyList(),
    // 詳細（技術情報）
    val sourceFormat: String? = null,
    val decoder: String? = null,
    val decodedFormat: String? = null,
    val conversion: String? = null,
    val requestedFormat: String? = null,
    val requestResult: String? = null,
    val apiReadback: String? = null,
    val trackFormat: String? = null,
    val routedDevice: String? = null,
    val outputMode: String = "未再生",
    val verification: Verification = Verification.A,
    val verificationReasons: List<String> = emptyList(),
    val strictMode: Boolean = true,
    val messages: List<String> = emptyList(),
    val banner: String? = null,
) {
    val current: Track? get() = queue.getOrNull(index)
}

class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx: Context get() = getApplication()
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _state = MutableStateFlow(UiState(deviceInfo = deviceInfoText()))
    val state: StateFlow<UiState> = _state
    private val _artwork = MutableStateFlow<Bitmap?>(null)
    val artwork: StateFlow<Bitmap?> = _artwork

    private var pcm: PcmFormat? = null          // 現在の曲のデコーダー出力形式
    private var usb: AudioDeviceInfo? = null
    private var requestedMixer: AudioMixerAttributes? = null
    private var positionBaseMs = 0L             // シーク開始位置（AudioTrack の再生位置に足す）
    private var positionJob: Job? = null
    private var loadJob: Job? = null
    private var tagJob: Job? = null

    // 公式ガイド: 現状 USB デバイス上の USAGE_MEDIA のみ許可
    private val mediaAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val mixerListener = AudioManager.OnPreferredMixerAttributesChangedListener { _, device, mixer ->
        if (device.id == usb?.id) {
            _state.update { it.copy(apiReadback = mixer?.let(::describeMixer) ?: "設定なし（解除された）") }
            if (isActive()) evaluate()
        }
    }

    private val player = PcmPlayer(object : PcmPlayer.Listener {
        override fun onRouted(device: AudioDeviceInfo?) {
            _state.update { it.copy(routedDevice = device?.let { d -> "${d.productName}（type=${d.type}, id=${d.id}）" } ?: "不明") }
            evaluate()
        }
        override fun onFinished(inexactSamples: Long) {
            if (inexactSamples > 0) addMessage("注意: $inexactSamples サンプルが 24bit 整数で表せず丸められました（音源が 24bit を超える精度）。")
            val s = _state.value
            if (s.index < s.queue.lastIndex) playIndex(s.index + 1) else stop()
        }
        override fun onError(message: String) {
            addMessage("エラー: $message", banner = true)
            stop()
        }
    })

    private val monitor = UsbAudioMonitor(audioManager, ::onUsbChanged)

    init {
        audioManager.addOnPreferredMixerAttributesChangedListener(app.mainExecutor, mixerListener)
        monitor.start()
    }

    private fun isActive() = _state.value.playState.let { it == PlayState.PLAYING || it == PlayState.PAUSED }

    // ---------- USB ----------

    private fun onUsbChanged(device: AudioDeviceInfo?) {
        val previous = usb
        usb = device
        if (previous != null && device == null && isActive()) {
            addMessage("USB DAC が切断されたため停止しました。再接続後に再生してください。", banner = true)
            stop(clearFor = previous)
        }
        val supported = device?.let { d ->
            try { audioManager.getSupportedMixerAttributes(d).map(::describeMixer) }
            catch (e: Exception) { listOf("取得失敗: ${e.message}") }
        } ?: emptyList()
        _state.update {
            it.copy(
                usbName = device?.productName?.toString(),
                usbDevice = device?.let(UsbAudioMonitor::describe),
                supportedMixer = supported,
            )
        }
    }

    // ---------- キュー ----------

    /** ファイル選択（複数可）。キューに追加し、何も再生していなければ先頭を再生。 */
    fun addFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        uris.forEach { keepPermission(it) }
        viewModelScope.launch {
            val tracks = withContext(Dispatchers.IO) { uris.map { Track(it, Library.fileName(ctx, it)) } }
            enqueue(tracks)
        }
    }

    /** フォルダ選択。サブフォルダを含む音声ファイルをキューに追加。 */
    fun addFolder(tree: Uri) {
        keepPermission(tree)
        viewModelScope.launch {
            val tracks = withContext(Dispatchers.IO) { runCatching { Library.scanTree(ctx, tree) }.getOrDefault(emptyList()) }
            if (tracks.isEmpty()) addMessage("このフォルダに音声ファイルが見つかりません。", banner = true)
            else enqueue(tracks)
        }
    }

    private fun enqueue(tracks: List<Track>) {
        val start = _state.value.queue.size
        _state.update { it.copy(queue = it.queue + tracks) }
        loadTags()
        if (_state.value.playState == PlayState.IDLE && _state.value.index < 0) playIndex(start)
    }

    fun clearQueue() {
        stop()
        _artwork.value = null
        _state.update { it.copy(queue = emptyList(), index = -1, sourceShort = null, badge = "", durationMs = 0) }
    }

    /** キュー内のタグを順に読み込む（表示用。再生とは独立）。 */
    private fun loadTags() {
        if (tagJob?.isActive == true) return
        tagJob = viewModelScope.launch {
            while (true) {
                val q = _state.value.queue
                val i = q.indexOfFirst { it.title == null && it.durationMs == 0L && it.artist == null }
                    .takeIf { it >= 0 } ?: break
                val t = withContext(Dispatchers.IO) { Library.readTags(ctx, q[i]) }
                // タグが無いファイルの再読込を避けるため durationMs を -1 にしておく
                val done = if (t.title == null && t.artist == null && t.durationMs == 0L) t.copy(durationMs = -1) else t
                _state.update { s -> if (s.queue.getOrNull(i)?.uri == t.uri) s.copy(queue = s.queue.toMutableList().also { it[i] = done }) else s }
            }
        }
    }

    private fun keepPermission(uri: Uri) {
        try { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
    }

    // ---------- 再生制御 ----------

    fun togglePlay() {
        when (_state.value.playState) {
            PlayState.PLAYING -> { player.pause(); _state.update { it.copy(playState = PlayState.PAUSED) } }
            PlayState.PAUSED -> { player.resume(); _state.update { it.copy(playState = PlayState.PLAYING) } }
            PlayState.LOADING -> Unit
            PlayState.IDLE -> {
                val s = _state.value
                if (s.queue.isNotEmpty()) playIndex(s.index.coerceAtLeast(0), s.positionMs)
            }
        }
    }

    fun next() {
        val s = _state.value
        if (s.index < s.queue.lastIndex) playIndex(s.index + 1)
    }

    /** 3 秒以上再生していれば曲の頭へ、そうでなければ前の曲へ。 */
    fun previous() {
        val s = _state.value
        if (s.positionMs > 3000 || s.index <= 0) seekTo(0) else playIndex(s.index - 1)
    }

    fun seekTo(ms: Long) {
        val s = _state.value
        val target = ms.coerceIn(0, maxOf(0, s.durationMs - 500))
        when (s.playState) {
            PlayState.PLAYING, PlayState.PAUSED -> {
                player.stop() // ミキサー属性は維持したまま、新しい位置から開き直す
                startOutput(target, resumePaused = s.playState == PlayState.PAUSED)
            }
            else -> _state.update { it.copy(positionMs = target) }
        }
    }

    fun playIndex(i: Int, startMs: Long = 0) {
        val track = _state.value.queue.getOrNull(i) ?: return
        stop()
        loadJob?.cancel()
        pcm = null
        _artwork.value = null
        _state.update {
            it.copy(
                index = i, playState = PlayState.LOADING, positionMs = startMs, durationMs = maxOf(0, track.durationMs),
                banner = null, sourceShort = null, badge = "読み込み中", badgeLevel = BadgeLevel.NONE,
            )
        }
        loadJob = viewModelScope.launch {
            launch { _artwork.value = withContext(Dispatchers.IO) { Library.readArtwork(ctx, track.uri) } }
            // ヘッダー解析とデコーダー起動は重いので UI スレッド外で行う
            val probe = withContext(Dispatchers.IO) {
                runCatching { PcmSources.open(ctx, track.uri).use { Probe(it) } }
            }
            probe.onSuccess { p ->
                pcm = p.output
                _state.update {
                    it.copy(
                        durationMs = if (p.source.durationMs > 0) p.source.durationMs else it.durationMs,
                        sourceShort = shortLabel(p.source),
                        sourceFormat = p.source.describe(),
                        decoder = p.decoder,
                        decodedFormat = p.output.describe(),
                        conversion = p.conversion,
                    )
                }
                if (!p.source.lossless) {
                    addMessage("非可逆圧縮のため、ビットパーフェクトの比較対象はファイルではなく「デコード後の PCM」です（デコーダー: ${p.decoder}）。")
                }
                startOutput(startMs, resumePaused = false)
            }.onFailure { e ->
                _state.update { it.copy(playState = PlayState.IDLE, badge = "再生できません", badgeLevel = BadgeLevel.WARN) }
                addMessage("読み込めません: ${e.message}（この端末のデコーダーが対応していない形式の可能性）", banner = true)
            }
        }
    }

    /** 出力経路を決めて（BIT_PERFECT 要求含む）、startMs から再生を始める。 */
    private fun startOutput(startMs: Long, resumePaused: Boolean) {
        val track = _state.value.current ?: return
        val fmt = pcm ?: return
        val idle = { badge: String -> _state.update { it.copy(playState = PlayState.IDLE, positionMs = startMs, badge = badge, badgeLevel = BadgeLevel.WARN) } }

        val device = usb ?: monitor.currentUsbOutput()
        if (device == null) {
            addMessage("USB DAC が接続されていないため再生しません（内蔵スピーカー等へ誤って出力しないための安全停止）。", banner = true)
            return idle("DAC 未接続")
        }
        usb = device
        val wanted = fmt.toAudioFormat()
            ?: return idle("非対応の形式").also { addMessage("この出力形式（${fmt.describe()}）は再生対象外です。", banner = true) }
        _state.update { it.copy(requestedFormat = fmt.describe() + "（ビットパーフェクト）") }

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
            var failure: String? = null
            val ok = requestedMixer == match || try {
                audioManager.setPreferredMixerAttributes(mediaAttributes, device, match).also {
                    if (!it) failure = "OS が false を返しました（他のアプリが同じ DAC に出力設定をしている、または端末側の制限）"
                }
            } catch (e: Exception) {
                failure = "${e.javaClass.simpleName}: ${e.message}"
                false
            }
            failure?.let { addMessage("setPreferredMixerAttributes 失敗 — $it") }
            requestedMixer = if (ok) match else null
            _state.update {
                it.copy(
                    requestResult = if (ok) "受理（true）" else "拒否（false）",
                    apiReadback = readback(device),
                    outputMode = if (ok) "ビットパーフェクト要求（MIXER_BEHAVIOR_BIT_PERFECT）" else "通常ミキサー（要求が拒否された）",
                )
            }
            if (!ok && _state.value.strictMode) {
                addMessage("厳密モードのため再生しません: ビットパーフェクト設定が拒否されました。\n理由: $failure", banner = true)
                return idle("BIT-PERFECT 拒否")
            }
            trackFormat = match.format // 公式サンプル同様、受理された属性の format をそのまま使う
        } else {
            val reason = if (supported.none { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT })
                "この端末＋DAC はビットパーフェクトのミキサー属性を1つも報告していません。"
            else
                "この音源（${fmt.describe()}）と完全一致するビットパーフェクト属性がありません。"
            _state.update { it.copy(requestResult = "要求せず（一致する属性なし）", apiReadback = readback(device), outputMode = "通常ミキサー経由") }
            if (_state.value.strictMode) {
                addMessage("厳密モードのため再生しません: $reason 厳密モードは詳細画面で切り替えられます。", banner = true)
                return idle("BIT-PERFECT 不可")
            }
            addMessage("$reason 通常ミキサー経由で再生します（OS がリサンプル・音量処理をする可能性があります）。")
            trackFormat = wanted
        }

        positionBaseMs = startMs
        if (!player.start({ PcmSources.open(ctx, track.uri, startMs) }, fmt, mediaAttributes, trackFormat, device)) {
            return stop(clearFor = device)
        }
        if (resumePaused) player.pause()
        _state.update {
            it.copy(
                playState = if (resumePaused) PlayState.PAUSED else PlayState.PLAYING,
                positionMs = startMs,
                trackFormat = player.trackFormat()?.let(::describeAudioFormat),
            )
        }
        positionJob?.cancel()
        positionJob = viewModelScope.launch {
            while (true) {
                _state.update { it.copy(positionMs = positionBaseMs + player.positionMs()) }
                delay(250)
            }
        }
        evaluate()
    }

    /** close 前に必要な情報だけ写しておく。 */
    private class Probe(s: PcmSource) {
        val source = s.source
        val output = s.output
        val decoder = s.decoderName
        val conversion = s.conversion
    }

    fun stop() = stop(clearFor = usb)

    private fun stop(clearFor: AudioDeviceInfo?) {
        positionJob?.cancel()
        player.stop()
        if (clearFor != null && requestedMixer != null) {
            try { audioManager.clearPreferredMixerAttributes(mediaAttributes, clearFor) } catch (_: Exception) {}
        }
        requestedMixer = null
        _state.update {
            it.copy(
                playState = PlayState.IDLE, outputMode = "未再生", routedDevice = null,
                badge = if (it.badgeLevel == BadgeLevel.WARN) it.badge else "停止中",
                badgeLevel = if (it.badgeLevel == BadgeLevel.WARN) BadgeLevel.WARN else BadgeLevel.NONE,
            )
        }
    }

    fun setStrictMode(v: Boolean) = _state.update { it.copy(strictMode = v) }
    fun dismissBanner() = _state.update { it.copy(banner = null) }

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
        _state.update {
            it.copy(
                verification = if (b) Verification.B else Verification.A,
                verificationReasons = reasons,
                badge = when {
                    b -> "BIT-PERFECT"
                    requested == null -> "ミキサー経由"
                    else -> "未検証"
                },
                badgeLevel = if (b) BadgeLevel.OK else BadgeLevel.WARN,
            )
        }
    }

    // ---------- 補助 ----------

    private fun shortLabel(s: SourceInfo): String {
        val khz = s.sampleRate / 1000.0
        val rate = if (khz % 1.0 == 0.0) "${khz.toInt()}kHz" else "${"%.1f".format(khz)}kHz"
        return listOfNotNull(s.codec.substringBefore(" /").substringBefore("（"), s.bits?.let { "${it}bit" }, rate).joinToString(" · ")
    }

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

    private fun addMessage(m: String, banner: Boolean = false) =
        _state.update { it.copy(messages = (it.messages + m).takeLast(30), banner = if (banner) m else it.banner) }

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
