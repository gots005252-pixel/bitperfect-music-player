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
import android.os.SystemClock
import android.content.Intent as AIntent
import android.media.AudioFocusRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

enum class PlayState { IDLE, LOADING, PLAYING, PAUSED }

/** 仕様5の3段階。C はアプリ単体では到達できない（外部測定が必要）。 */
enum class Verification(val label: String, val detail: String) {
    A("A. 未検証", "出力設定を確認しただけ、または要求が通っていません。"),
    B("B. 条件付き", "API 上はビットパーフェクト出力を要求でき、読み戻しも一致。ただし DAC に届いた実データの一致は未確認です。"),
}

enum class Repeat { OFF, ALL, ONE }

/** 再生画面の「信号経路バッジ」の色分け。 */
enum class BadgeLevel { NONE, OK, WARN, FX }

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
    val toast: String? = null,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.OFF,
    val volumeDb: Float = 0f,
    val enhance: Boolean = false,
    val normalize: Boolean = true,
    val normDb: Float? = null,
    val wholeTrack: Boolean = false,
    val loudInfo: String? = null,
    val seekMark: Long = 0,
    val fxInfo: String? = null,
) {
    val current: Track? get() = queue.getOrNull(index)
}

/**
 * 再生エンジン。画面（Activity）とは独立したアプリ全体で1つのオブジェクトなので、
 * 画面を閉じても再生が続く（通知・ロック画面からの操作は PlaybackService 経由）。
 */
class PlayerEngine private constructor(private val app: Application) {
    companion object {
        @Volatile private var instance: PlayerEngine? = null
        fun get(app: Application): PlayerEngine = instance ?: synchronized(this) { instance ?: PlayerEngine(app).also { instance = it } }
    }

    private val ctx: Context get() = app
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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
    private var originalQueue: List<Track>? = null
    private var enhancer: Enhancer? = null       // 自動最適化モードのとき、曲ごとに作る
    private var normDb: Float? = null             // 今の曲の音量そろえ量（dB）
    private val loudCache = HashMap<android.net.Uri, Float>() // 曲ごとの音量そろえ量（分析結果の再利用）
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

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
            when {
                s.repeat == Repeat.ONE -> playIndex(s.index)
                s.index < s.queue.lastIndex -> playIndex(s.index + 1)
                s.repeat == Repeat.ALL && s.queue.isNotEmpty() -> playIndex(0)
                else -> { stop(); _state.update { it.copy(positionMs = 0) } }
            }
        }
        override fun onError(message: String) {
            addMessage("エラー: $message", banner = true)
            stop()
        }
    })

    private val monitor = UsbAudioMonitor(audioManager, ::onUsbChanged)

    init {
        // 初回は耳を守るため -20 dB から
        setVolumeDb(prefs.getFloat("volumeDb", -20f))
        _state.update {
            it.copy(
                strictMode = prefs.getBoolean("strict", true),
                enhance = prefs.getBoolean("enhance", false),
                normalize = prefs.getBoolean("normalize", true),
                wholeTrack = prefs.getBoolean("wholeTrack", false),
            )
        }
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

    /** 一覧（アルバム・プレイリスト等）をキューにして start 番目から再生。shuffle=true なら順番を混ぜる。 */
    fun playList(tracks: List<Track>, start: Int = 0, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        var q = tracks
        var i = start.coerceIn(0, tracks.lastIndex)
        if (shuffle) {
            q = tracks.shuffled()
            i = 0
        }
        _state.update { it.copy(queue = q, index = -1, shuffle = shuffle) }
        playIndex(i)
    }

    /** キューの最後に追加。何も再生していなければ再生を始める。 */
    fun enqueue(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val start = _state.value.queue.size
        _state.update { it.copy(queue = it.queue + tracks) }
        if (_state.value.current == null) playIndex(start)
        else toast("${tracks.size} 曲をキューに追加しました")
    }

    /** 今の曲の次に割り込ませる。 */
    fun playNext(tracks: List<Track>) {
        val s = _state.value
        if (s.current == null) return enqueue(tracks)
        _state.update { it.copy(queue = it.queue.toMutableList().apply { addAll(s.index + 1, tracks) }) }
        toast("次に再生します")
    }

    fun removeFromQueue(i: Int) {
        val s = _state.value
        if (i !in s.queue.indices) return
        if (i == s.index) {
            stop()
            _state.update { it.copy(queue = it.queue.toMutableList().apply { removeAt(i) }, index = -1) }
            if (i <= _state.value.queue.lastIndex) playIndex(i)
            return
        }
        _state.update { it.copy(queue = it.queue.toMutableList().apply { removeAt(i) }, index = if (i < s.index) s.index - 1 else s.index) }
    }

    fun clearQueue() {
        stop()
        _artwork.value = null
        _state.update { it.copy(queue = emptyList(), index = -1, sourceShort = null, badge = "", durationMs = 0, positionMs = 0) }
    }

    /** ライブラリ外のファイルを直接開く（ファイル選択）。 */
    fun openDocuments(uris: List<Uri>, onLoaded: (List<Track>) -> Unit = {}) {
        if (uris.isEmpty()) return
        uris.forEach {
            try { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        scope.launch {
            val tracks = withContext(Dispatchers.IO) { uris.map { Library.fromDocument(ctx, it) } }
            onLoaded(tracks)
            playList(tracks)
        }
    }

    // ---------- シャッフル・リピート・音量 ----------

    fun toggleShuffle() {
        val s = _state.value
        val cur = s.current
        if (cur == null || s.queue.size < 2) return _state.update { it.copy(shuffle = !it.shuffle) }
        if (!s.shuffle) {
            // 今の曲を先頭に残し、残りを混ぜる（元の順番は保存して解除時に戻す）
            originalQueue = s.queue
            val rest = s.queue.toMutableList().apply { removeAt(s.index) }.shuffled()
            _state.update { it.copy(queue = listOf(cur) + rest, index = 0, shuffle = true) }
        } else {
            val orig = originalQueue?.takeIf { o -> s.queue.all { it in o } } ?: s.queue
            _state.update { it.copy(queue = orig, index = orig.indexOf(cur).coerceAtLeast(0), shuffle = false) }
            originalQueue = null
        }
    }

    fun cycleRepeat() = _state.update { it.copy(repeat = Repeat.entries[(it.repeat.ordinal + 1) % Repeat.entries.size]) }

    /** アプリ内音量（dB）。0 dB のときだけビットパーフェクト。 */
    fun setVolumeDb(db: Float) {
        val v = db.coerceIn(Gain.MIN_DB, 0f)
        _state.update { it.copy(volumeDb = v) }
        prefs.edit().putFloat("volumeDb", v).apply()
        applyGain()
    }

    /** 曲間の音量をそろえる（概算のラウドネスで曲ごとに一定のゲインを掛ける）。 */
    fun setNormalize(on: Boolean) {
        _state.update { it.copy(normalize = on) }
        prefs.edit().putBoolean("normalize", on).apply()
        if (on && normDb == null && isActive()) {
            val s = _state.value
            playIndex(s.index, s.positionMs) // 未分析なら分析し直して再開
        } else applyGain()
    }

    /** アプリ内音量と音量そろえを合成して再生スレッドへ渡す。 */
    private fun applyGain() {
        val s = _state.value
        val norm = if (s.normalize && !s.enhance) normDb ?: 0f else 0f
        player.gain = if (s.volumeDb <= Gain.MIN_DB) 0f else Gain.dbToLinear(s.volumeDb + norm)
        _state.update { it.copy(normDb = if (s.normalize && !s.enhance) normDb else null) }
        if (isActive()) evaluate()
    }

    // ---------- 再生制御 ----------

    fun togglePlay() {
        when (_state.value.playState) {
            PlayState.PLAYING -> pause()
            PlayState.PAUSED -> resume()
            PlayState.LOADING -> Unit
            PlayState.IDLE -> {
                val s = _state.value
                if (s.queue.isNotEmpty()) playIndex(s.index.coerceAtLeast(0), s.positionMs)
            }
        }
    }

    /** 通知・イヤホンの「再生」：一時停止中なら再開、停止中ならキューの続きから。 */
    fun play() {
        when (_state.value.playState) {
            PlayState.PAUSED -> resume()
            PlayState.IDLE -> togglePlay()
            else -> Unit
        }
    }

    fun pause() {
        if (_state.value.playState != PlayState.PLAYING) return
        player.pause()
        _state.update { it.copy(playState = PlayState.PAUSED) }
    }

    fun resume() {
        if (_state.value.playState != PlayState.PAUSED) return
        requestFocus()
        player.resume()
        _state.update { it.copy(playState = PlayState.PLAYING) }
    }

    // ---------- オーディオフォーカス（他のアプリが鳴らし始めたら一時停止）----------

    private var pausedByFocus = false
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttributes)
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> { pausedByFocus = false; pause() }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        if (_state.value.playState == PlayState.PLAYING) { pausedByFocus = true; pause() }
                    AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) { pausedByFocus = false; resume() }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            .build()
    }

    private fun requestFocus() { audioManager.requestAudioFocus(focusRequest) }

    fun next() {
        val s = _state.value
        if (s.index < s.queue.lastIndex) playIndex(s.index + 1)
        else if (s.repeat == Repeat.ALL && s.queue.isNotEmpty()) playIndex(0)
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
        loadJob = scope.launch {
            launch { _artwork.value = withContext(Dispatchers.IO) { Library.artwork(ctx, track) } }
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
                enhancer = null
                normDb = null
                val st = _state.value
                val dur = p.source.durationMs
                _state.update { it.copy(loudInfo = null) }
                if (st.enhance || st.normalize) {
                    _state.update { it.copy(badge = "分析中", badgeLevel = BadgeLevel.FX) }
                    var fixed: Float? = null
                    if (st.wholeTrack) {
                        // 曲全体で評価して、1曲を通して一定の補正量にする
                        val r = Loudness.cached(ctx, track.uri, dur) ?: measureWhole(track, p.output, dur)
                        if (r != null) {
                            fixed = Loudness.gainDb(r, limiter = st.enhance)
                            _state.update { it.copy(loudInfo = loudLabel(r, fixed)) }
                        }
                    }
                    if (st.enhance) {
                        val (fx, _) = withContext(Dispatchers.Default) { prescan(track, p.output, dur) }
                        fixed?.let(fx::fixGain)
                        enhancer = fx
                    } else if (fixed != null) {
                        normDb = fixed
                    } else {
                        // 概算：3 か所の下見で推定（ピークが割れない範囲）
                        if (loudCache[track.uri] == null) {
                            val (fx, peak) = withContext(Dispatchers.Default) { prescan(track, p.output, dur) }
                            val headroom = if (peak > 0) (-20 * kotlin.math.log10(peak) - 0.5).toFloat() else 0f
                            loudCache[track.uri] = minOf(fx.gainDb, headroom)
                        }
                        normDb = loudCache[track.uri]
                    }
                }
                applyGain()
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
        val fx = if (_state.value.enhance) enhancer else null

        val supported = try { audioManager.getSupportedMixerAttributes(device) } catch (e: Exception) {
            addMessage("getSupportedMixerAttributes 失敗: ${e.message}")
            emptyList()
        }
        val bitPerfect = supported.filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
        val match = if (fx == null) {
            // 無加工：デコーダー出力と完全一致する BIT_PERFECT を探す（変換はしない）
            bitPerfect.firstOrNull { sameFormat(it.format, wanted) }
        } else {
            // 自動最適化：同じレート・チャンネルで、なるべく高精度（24bit > 32bit > float > 16bit）の経路を選ぶ
            val pref = listOf(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
            bitPerfect.filter { it.format.sampleRate == wanted.sampleRate && it.format.channelMask == wanted.channelMask && it.format.encoding in pref }
                .minByOrNull { pref.indexOf(it.format.encoding) }
        }
        val outFmt = when {
            fx == null -> fmt
            match != null -> PcmFormat(match.format.encoding, fmt.sampleRate, fmt.channels)
            else -> PcmFormat(AudioFormat.ENCODING_PCM_FLOAT, fmt.sampleRate, fmt.channels)
        }
        _state.update { it.copy(requestedFormat = outFmt.describe() + if (fx == null) "（ビットパーフェクト）" else "（自動最適化の出力）") }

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
            trackFormat = outFmt.toAudioFormat() ?: wanted
        }

        positionBaseMs = startMs
        fx?.resetState()
        if (!player.start({ PcmSources.open(ctx, track.uri, startMs) }, fmt, mediaAttributes, trackFormat, device, fx, outFmt)) {
            return stop(clearFor = device)
        }
        if (resumePaused) player.pause() else requestFocus()
        PlaybackService.start(app) // 通知・ロック画面の操作とバックグラウンド再生
        preAnalyzeNext()
        _state.update {
            it.copy(
                playState = if (resumePaused) PlayState.PAUSED else PlayState.PLAYING,
                positionMs = startMs,
                seekMark = SystemClock.elapsedRealtime(),
                trackFormat = player.trackFormat()?.let(::describeAudioFormat),
            )
        }
        positionJob?.cancel()
        positionJob = scope.launch {
            while (true) {
                _state.update { it.copy(positionMs = positionBaseMs + player.positionMs(), fxInfo = fx?.let(::fxLabel)) }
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

    fun stop() {
        stop(clearFor = usb)
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    private fun stop(clearFor: AudioDeviceInfo?) {
        positionJob?.cancel()
        player.stop()
        pausedByFocus = false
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

    fun setStrictMode(v: Boolean) {
        _state.update { it.copy(strictMode = v) }
        prefs.edit().putBoolean("strict", v).apply()
    }
    /** 無加工 ⇔ 自動最適化。再生中なら今の位置から切り替えて再開する。 */
    fun setEnhance(on: Boolean) {
        if (on == _state.value.enhance) return
        _state.update { it.copy(enhance = on, fxInfo = null) }
        prefs.edit().putBoolean("enhance", on).apply()
        val s = _state.value
        if (s.playState == PlayState.PLAYING || s.playState == PlayState.PAUSED) playIndex(s.index, s.positionMs)
    }

    /** 曲全体のラウドネスを測る（進み具合をバッジに表示）。結果は保存して次回から即時。 */
    private suspend fun measureWhole(track: Track, fmt: PcmFormat, dur: Long): LoudResult? = try {
        withContext(Dispatchers.Default) {
            var last = -1
            Loudness.measure(ctx, track, fmt, dur) { pr ->
                ensureActive() // 曲を飛ばしたら分析も止める
                val pct = (pr * 100).toInt()
                if (pct != last && pct % 5 == 0) { last = pct; _state.update { it.copy(badge = "音量分析 $pct%") } }
            }
        }.also { Loudness.save(ctx, track.uri, dur, it) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        addMessage("曲全体の音量分析に失敗（概算に切り替え）: ${e.message}")
        null
    }

    /** 再生中に、キューの次の曲を先に分析しておく（曲間で待たないように）。 */
    private var preJob: Job? = null
    private fun preAnalyzeNext() {
        val s = _state.value
        if (!s.wholeTrack || !(s.normalize || s.enhance)) return
        val next = s.queue.getOrNull(s.index + 1) ?: return
        if (next.isRemote) return // ネットワークの曲は通信量が増えるので先読みしない
        preJob?.cancel()
        preJob = scope.launch(Dispatchers.Default) {
            try {
                val probe = PcmSources.open(ctx, next.uri).use { Probe(it) }
                val dur = probe.source.durationMs
                if (Loudness.cached(ctx, next.uri, dur) == null) {
                    Loudness.save(ctx, next.uri, dur, Loudness.measure(ctx, next, probe.output, dur) { ensureActive() })
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun loudLabel(r: LoudResult, g: Float): String {
        val pk = if (r.peak > 0) "%.1f".format(20 * kotlin.math.log10(r.peak)) else "-∞"
        return "曲全体 ${"%.1f".format(r.lufs)} LUFS・ピーク $pk dBFS → 補正 ${"%+.1f".format(g)} dB（曲中は一定）"
    }

    fun setWholeTrack(on: Boolean) {
        if (on == _state.value.wholeTrack) return
        _state.update { it.copy(wholeTrack = on) }
        prefs.edit().putBoolean("wholeTrack", on).apply()
        val s = _state.value
        if ((s.normalize || s.enhance) && isActive()) playIndex(s.index, s.positionMs)
    }

    /** 曲の 20% / 50% / 80% 付近から各 4 秒を先に解析して、帯域・ラウドネス・ピークの概算を出す。 */
    private fun prescan(track: Track, fmt: PcmFormat, durationMs: Long): Pair<Enhancer, Double> {
        val fx = Enhancer(fmt.sampleRate, fmt.channels)
        var peak = 0.0
        val points = if (durationMs > 20_000) listOf(0.2, 0.5, 0.8) else listOf(0.0)
        for (pt in points) {
            try {
                PcmSources.open(ctx, track.uri, (durationMs * pt).toLong()).use { src ->
                    val frames = 4096
                    val buf = ByteArray(frames * fmt.frameBytes)
                    val f = FloatArray(frames * fmt.channels)
                    var left = fmt.sampleRate.toLong() * (if (points.size == 1) 12 else 4)
                    while (left > 0) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        val count = PcmCodec.toFloat(buf, n, fmt, f)
                        for (i in 0 until count) { val a = kotlin.math.abs(f[i]).toDouble(); if (a > peak) peak = a }
                        fx.prime(f, count / fmt.channels)
                        left -= count / fmt.channels
                    }
                }
            } catch (_: Exception) {
                // 下見に失敗しても再生は続ける（自動最適化は再生中の分析で追従）
            }
        }
        fx.finishPrime()
        return fx to peak
    }

    private fun fxLabel(fx: Enhancer): String {
        fun hz(v: Float) = if (v >= 1000) "${"%.1f".format(v / 1000)}kHz" else "${v.roundToInt()}Hz"
        val hi = if (fx.hiHz > 0) hz(fx.hiHz) else "上限なし"
        val g = fx.gainDb.let { (if (it >= 0) "+" else "") + "%.1f".format(it) }
        return "帯域 ${hz(fx.loHz)} – $hi · 音量補正 $g dB"
    }

    fun consumeToast() = _state.update { it.copy(toast = null) }
    fun notify(m: String) = _state.update { it.copy(toast = m) }
    private fun toast(m: String) = notify(m)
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
        val fxOn = _state.value.enhance && enhancer != null
        if (fxOn) { b = false; reasons += "自動最適化（帯域制限・音量調整）で PCM を加工中。無加工に切り替えるとビットパーフェクトになります。" }
        val st = _state.value
        val norm = st.normDb ?: 0f
        val totalDb = st.volumeDb + norm
        val attenuated = !fxOn && kotlin.math.abs(totalDb) >= 0.05f
        if (attenuated) {
            b = false
            reasons += "アプリ内音量 ${"%.0f".format(st.volumeDb)} dB" + (if (norm != 0f) "・音量そろえ ${"%+.1f".format(norm)} dB" else "") +
                " で PCM を加工中。合計 0 dB（音量そろえ OFF・音量 0 dB）でビットパーフェクトになります。"
        }
        if (b) reasons += "アプリ・API から確認できる範囲では一致。DAC に届いたデータの一致は外部測定が必要です（C は未到達）。"
        _state.update {
            it.copy(
                verification = if (b) Verification.B else Verification.A,
                verificationReasons = reasons,
                badge = when {
                    fxOn -> "自動最適化"
                    b -> "BIT-PERFECT"
                    attenuated && requested != null -> "音量調整 ${"%+.1f".format(totalDb)} dB"
                    requested == null -> "ミキサー経由"
                    else -> "未検証"
                },
                badgeLevel = when {
                    fxOn -> BadgeLevel.FX
                    b -> BadgeLevel.OK
                    attenuated && requested != null -> BadgeLevel.FX // 意図した加工（経路は BIT_PERFECT）
                    else -> BadgeLevel.WARN
                },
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

}

fun describeAudioFormat(f: AudioFormat): String {
    val ch = when (f.channelMask) {
        AudioFormat.CHANNEL_OUT_MONO -> "モノラル"
        AudioFormat.CHANNEL_OUT_STEREO -> "ステレオ"
        else -> "${f.channelCount}ch"
    }
    return "${encodingName(f.encoding)} / ${f.sampleRate} Hz / $ch"
}
