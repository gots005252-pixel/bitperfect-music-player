package jp.tokan.bitperfect

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PlayState { IDLE, LOADING, PLAYING, PAUSED }
enum class Repeat { OFF, ALL, ONE }

/** 送り先のアンプの音量。volume は 0〜max（アンプの値）、db はアンプが dB で返したときだけ。 */
data class AmpState(val volume: Int, val max: Int, val db: Float?, val mute: Boolean, val canMute: Boolean, val canSet: Boolean)

data class UiState(
    val deviceInfo: String = "",
    // キュー・再生
    val queue: List<Track> = emptyList(),
    val index: Int = -1,
    val canRestore: Boolean = false,     // 消したキューを元に戻せる
    val playState: PlayState = PlayState.IDLE,
    val positionMs: Long = 0,
    val outputLatencyMs: Long = 0, // 出力の遅れ（歌詞の表示を耳に届く音に合わせる用）
    val durationMs: Long = 0,
    val seekMark: Long = 0,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.OFF,
    // 設定
    val volumeDb: Float = 0f,
    val bandOpt: Boolean = false,        // 帯域最適化（音の入っていない帯域を除去）
    val normalize: Boolean = true,       // 曲間の音量をそろえる
    val wholeTrack: Boolean = true,      // 曲全体の解析が終わったら、その値で一定に（それまでは連続可変）
    val crossfeed: Boolean = false,      // ヘッドホン用クロスフィード
    val loudComp: Boolean = false,       // ラウドネス補償（アプリ内音量を下げたとき低域・高域を持ち上げる）
    val podSpeed: Float = 1f,            // ポッドキャストの再生速度
    val tone: ToneSettings = ToneSettings(), // 音色（カセット・レコード・真空管）と声の明瞭化
    // 表示
    val route: String = "",              // 例「DAC 直結 24bit / 96kHz」「OS ミキサー経由」
    val routeOk: Boolean? = null,        // true = OS が変換しない経路、false = OS 経由、null = 未再生
    val bitExact: Boolean? = null,       // true = アプリが値を変えていない（加工なし）、null = 未再生
    // 詳細
    val usbName: String? = null,
    val usbDevice: String? = null,
    val dacFormats: List<String> = emptyList(),
    val banner: String? = null,
    val toast: String? = null,
    val sleepAt: Long = 0,               // スリープタイマー：この時刻（elapsedRealtime）を過ぎたら曲の終わりで止める。0＝オフ
    val askSpeaker: Boolean = false,     // 外部機器がないとき「スピーカーで再生するか」を確認する
    // ネットワーク再生機器（AV アンプ等）
    val castName: String? = null,        // 送り先のアンプ名（null = このスマホから出力）
    val amp: AmpState? = null,           // 送り先のアンプの音量（操作できないアンプなら null）
    val renderers: List<DlnaRenderer> = emptyList(),
    val btOutputs: List<String> = emptyList(),   // つながっている Bluetooth の音楽用出力
    val btChosen: String? = null,                // 画面で選んだ Bluetooth 機器（null＝自動）
    val castSearching: Boolean = false,
    val castSearched: Boolean = false,
    val askLocalNetwork: Boolean = false, // Android 17+：同じ Wi-Fi の機器と通信する許可を求める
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

        /** Bluetooth で鳴らしている最中か（裏の通信を控えめにする目安。Wi-Fi と Bluetooth は同じ電波帯を分け合うため）。 */
        val btPlaying: Boolean get() = instance?.let { it.btOut && it._state.value.playState == PlayState.PLAYING } == true
    }

    @Volatile private var btOut = false

    private val ctx: Context get() = app
    // 裏の処理で思わぬ例外が出ても、アプリを落とさず記録して止める（版179。アンプへの送信中に落ちたことがあった）
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        runCatching { DiagLog.add("error", "background task failed: " + android.util.Log.getStackTraceString(e).take(3000)) }
        runCatching { _state.update { it.copy(playState = if (it.playState == PlayState.LOADING) PlayState.IDLE else it.playState) } }
    })
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _state = MutableStateFlow(UiState(deviceInfo = deviceInfoText()))
    val state: StateFlow<UiState> = _state
    private val _artwork = MutableStateFlow<Bitmap?>(null)
    val artwork: StateFlow<Bitmap?> = _artwork
    /** ジャケットを読み終えた曲（画像が無かった曲も）。車へ曲の情報を1回で渡すため、読み終わりを知らせる（版192）。 */
    val artDone = MutableStateFlow<Track?>(null)
    private suspend fun loadArt(track: Track) {
        val b = withContext(Dispatchers.IO) { runCatching { Library.artwork(ctx, track) }.getOrNull() }
        if (_state.value.current != track) return // 読んでいる間に次の曲へ移った
        _artwork.value = b
        artDone.value = track
    }
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private var pcm: PcmFormat? = null           // 今の曲のデコーダー出力形式
    private var usb: AudioDeviceInfo? = null      // 外部出力機器（USB / 有線 / Bluetooth）
    private var speakerOk = false                 // スピーカー再生を了承済み（外部機器をつなぐと取り消し）
    private var onSpeaker = false                 // いまスマホのスピーカーで鳴らしている
    // AudioMixerAttributes は Android 14 から。古い OS でクラスを参照しないよう Any で持つ
    private var requestedMixer: Any? = null
    private var enhancer: Enhancer? = null        // 処理（帯域・音量）を使うとき、曲ごとに作る
    private var positionBaseMs = 0L
    private var positionJob: Job? = null
    private var loadJob: Job? = null
    private var measureJob: Job? = null
    private var preJob: Job? = null
    private var originalQueue: List<Track>? = null
    private var finishedUri: Uri? = null
    private var renderer: DlnaRenderer? = null      // 送り先のアンプ（null = このスマホ）
    private val castIo = Dispatchers.IO.limitedParallelism(1) // アンプへの命令は順番どおりに
    private var castRetryPcm: android.net.Uri? = null    // 元のファイルで始まらなかった曲：WAV で送り直す
    private var castPcm = false                    // アンプ非対応の形式をデコードして WAV で送っている（シークは送り直し）
    private var castToneOn = false                 // アンプへ送る WAV に音色をかけている
    private var castBaseMs = 0L                    // WAV で途中から送ったときの開始位置
    private var castSetAt = 0L                      // アンプに曲を指示した時刻
    private var castResent: android.net.Uri? = null    // アンプが取りに来たのに始めなかった曲：1 回だけ送り直した（版179）
    private class CastNext(val uri: android.net.Uri, val url: String)
    @Volatile private var castNext: CastNext? = null       // アンプへ先に知らせた次の曲（SetNextAVTransportURI、版181）
    private val castNoNext = java.util.Collections.synchronizedSet(HashSet<String>()) // 次の曲の先送りに対応しないアンプ（avTransport）
    private var castRecovered: android.net.Uri? = null // 途中で止まって再開を 1 回試した曲
    private var castNoSeek: DlnaRenderer? = null    // シークを受け付けないアンプ（途中からの再生は WAV で送る）          // 最後まで再生し終えた曲（停止時に再生位置で上書きしない）

    // 公式ガイド: 現状 USB デバイス上の USAGE_MEDIA のみ BIT_PERFECT 経路を設定できる
    private val mediaAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // Bluetooth 用：OS の空間オーディオ（頭の向きに追従する立体化処理）をかけさせない
    private val btAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .apply { if (Build.VERSION.SDK_INT >= 32) setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER) } // 空間オーディオは Android 12L から
        .build()

    private val player = PcmPlayer(object : PcmPlayer.Listener {
        override fun onRouted(device: AudioDeviceInfo?) {
            DiagLog.add("audio", "routed to " + (device?.let(UsbAudioMonitor::short) ?: "unknown"))
        }
        override fun onFinished() { if (!adoptIfCrossed()) advanceAfterEnd() }
        override fun onDiag(message: String) = DiagLog.add("audio", message)
        override fun onError(message: String) {
            if (adoptIfCrossed()) return
            addMessage("Error: $message", banner = true)
            // 曲の途中で読めなくなった（ファイルの傷・デコーダーやネットの停止）→ 止めずに次の曲へ。
            // 出力機器が無くなったときは止める（次々に飛ばさないように）
            val s = _state.value
            if (s.positionMs > 0 && !message.contains("output device", true) && !message.contains("AudioTrack", true)) advanceAfterEnd() else stop()
        }
    })

    private var stallRetried: Uri? = null
    private var decoderName = ""                  // 今の曲のデコーダー（記録用）

    /**
     * 再生が止まった（音が出ず位置も進まない）とき：曲の終わり近くなら次の曲へ。
     * そうでなければ同じ位置から 1 回だけ再開し、また止まったら次の曲へ。
     */
    private fun onStall(track: Track, posMs: Long, durMs: Long) {
        val s = _state.value
        if (s.current?.uri != track.uri) return
        when {
            durMs > 0 && posMs >= durMs - 5_000 -> { addMessage("Playback stopped near the end — moving on"); advanceAfterEnd() }
            stallRetried != track.uri && !track.live -> { stallRetried = track.uri; addMessage("Playback stalled — restarting from ${posMs / 1000}s"); playIndex(s.index, posMs) }
            track.live -> { addMessage("Stream stalled — reconnecting"); playIndex(s.index, 0) }
            else -> { addMessage("Playback stalled again — skipping to the next song"); advanceAfterEnd() }
        }
    }

    /** 曲が最後まで終わったとき：次の曲へ（リピート設定に従う）。 */
    private fun advanceAfterEnd() {
            val s = _state.value
            s.current?.takeIf { it.podcast }?.let { finishedUri = it.uri; Podcasts.markDone(it.uri.toString()) }
            if (sleepDue()) {
                DiagLog.add("control", "sleep timer: stopped at the end of the song")
                setSleep(null); stop()
                _state.update { it.copy(index = minOf(s.index + 1, s.queue.lastIndex), positionMs = 0) } // 次に再生したら次の曲から
                _state.value.let { x -> runCatching { PlayHistory.saveLast(ctx, x.queue, x.index, 0, x.shuffle) } }
                return
            }
            when {
                s.repeat == Repeat.ONE -> playIndex(s.index)
                s.index < s.queue.lastIndex -> playIndex(s.index + 1, startFor(s.index + 1))
                s.repeat == Repeat.ALL && s.queue.isNotEmpty() -> { reshuffleForRepeat(); playIndex(0, startFor(0)) }
                else -> { stop(); _state.update { it.copy(positionMs = 0) } }
            }
    }

    private val monitor = UsbAudioMonitor(audioManager, ::onUsbChanged) { usb }

    init {
        DiagLog.init(ctx)
        // イヤホン・Bluetooth が外れる瞬間（OS が「音がスピーカーへ移る」と知らせる）：まず音を止めて、外れたかどうかは機器の一覧で判断する
        runCatching {
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { onBecomingNoisy() }
            }
            val f = android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else ctx.registerReceiver(r, f)
        }
        // Android Auto の接続・切断の知らせ
        runCatching {
            val r = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { refreshCar() } }
            val f = android.content.IntentFilter("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED")
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED) else ctx.registerReceiver(r, f)
        }
        refreshCar()
        _state.update {
            it.copy(
                // 初回は耳を守るため少し下げて始める（目標 −14 LUFS に合わせて −12 dB）
                volumeDb = prefs.getFloat("volumeDb", -12f),
                podSpeed = prefs.getFloat("podSpeed", 1f),
                repeat = Repeat.entries.getOrElse(prefs.getInt("repeat", 0)) { Repeat.OFF },
                bandOpt = prefs.getBoolean("enhance", false),
                normalize = prefs.getBoolean("normalize", true),
                wholeTrack = prefs.getBoolean("wholeTrack", true),
                crossfeed = prefs.getBoolean("crossfeed", false),
                loudComp = prefs.getBoolean("loudComp", false),
                tone = run {
                    // 以前の版の「音色」（cassette / vinyl / tube）は、音源・アンプの欄に移す
                    val old = prefs.getString("toneCharacter", null)
                    ToneSettings(
                        source = prefs.getString("toneSource", null)?.takeIf { it in ToneSettings.sources }
                            ?: old?.takeIf { it == ToneSettings.CASSETTE || it == ToneSettings.VINYL } ?: ToneSettings.ORIGINAL,
                        amp = prefs.getString("toneAmp", null)?.takeIf { it in ToneSettings.amps }
                            ?: if (old == ToneSettings.TUBE) ToneSettings.TUBE else ToneSettings.ORIGINAL,
                        speaker = prefs.getString("toneSpeaker", null)?.takeIf { it in ToneSettings.speakers }
                            ?: if (prefs.getBoolean("toneMono", false)) ToneSettings.MONO else ToneSettings.STEREO,
                        karaoke = prefs.getBoolean("toneKaraoke", false),
                        karaokeGuide = prefs.getBoolean("toneKaraokeGuide", false),
                    )
                },
            )
        }
        applyVolume()
        Loudness.deleteOldStore(ctx)
        // 再生の記録：5 秒ごとに前回の再生（キュー・曲・位置）を覚え、同じ曲を 30 秒以上聴いたら再生回数を 1 増やす
        scope.launch {
            var lastUri: Uri? = null; var heard = 0; var counted = false
            while (true) {
                delay(5000)
                val st = _state.value
                val cur = st.current ?: continue
                if (st.playState == PlayState.PLAYING || st.playState == PlayState.PAUSED) runCatching { PlayHistory.saveLast(ctx, st.queue, st.index, st.positionMs, st.shuffle) }
                if (cur.uri != lastUri) {
                    // スキップの記録は曲を送った瞬間に行う（noteLeave。版182）。5 秒ごとの見回りでは、素早く送った曲が抜け落ちていた
                    lastUri = cur.uri; heard = 0; counted = false
                }
                if (st.playState == PlayState.PLAYING && !cur.podcast && !cur.live) {
                    heard += 5
                    if (!counted && heard >= 30) { counted = true; runCatching { PlayHistory.count(ctx, cur.uri) } }
                }
            }
        }
        I18n.init(ctx)
        Podcasts.init(ctx)
        Radio.init(ctx)
        if (LocalNet.granted(ctx) && Lan.findHomeNetwork(ctx) != null) discoverRenderers() // 再生機器（AV アンプ等）を起動時に裏で探しておく（許可済みで、Wi-Fi か有線 LAN のときだけ）
        monitor.start()
    }

    private fun isActive() = _state.value.playState.let { it == PlayState.PLAYING || it == PlayState.PAUSED }

    // ---------- スリープタイマー ----------

    private var sleepJob: Job? = null
    private fun sleepDue(aheadMs: Long = 0) = _state.value.sleepAt.let { it > 0 && it <= SystemClock.elapsedRealtime() + aheadMs }

    /** minutes 分たったら、その時の曲の終わりで止める（0＝今の曲の終わり、null＝取り消し）。ラジオ・ポッドキャストは時間ちょうどで止める。 */
    fun setSleep(minutes: Int?) {
        sleepJob?.cancel()
        _state.update { it.copy(sleepAt = if (minutes == null) 0 else SystemClock.elapsedRealtime() + minutes * 60_000L) }
        if (minutes == null) return
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            val c = _state.value.current
            if (_state.value.playState == PlayState.IDLE || c == null) _state.update { it.copy(sleepAt = 0) }
            else if (c.live || c.podcast && minutes > 0) { DiagLog.add("control", "sleep timer: stopped"); _state.update { it.copy(sleepAt = 0) }; if (c.live) stop() else pause() }
        }
    }

    // ---------- Android Auto・車の Bluetooth ----------

    /** Android Auto で車につながっている（音は OS が車へ流すので、出力先を指定しない）。 */
    @Volatile private var carAuto = false

    /** Android Auto の接続を調べ直す。つながったら続きを車へ、外れたら（スマホから鳴らないように）一時停止。 */
    fun refreshCar() {
        scope.launch {
            val on = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.query(Uri.parse("content://androidx.car.app.connection"), arrayOf("CarConnectionState"), null, null, null)
                    ?.use { c -> c.moveToFirst() && c.getInt(0) == 2 } }.getOrNull() ?: false
            }
            if (on == carAuto) return@launch
            carAuto = on
            DiagLog.add("device", "Android Auto " + if (on) "connected" else "disconnected")
            if (!isActive() || renderer != null) return@launch
            if (on) { lost = null; lostJob?.cancel(); reopen() } else { pause(); stop() } // 位置は残る。一時停止のままだと、再開したときスマホから鳴るため
        }
    }

    /** 選んだ Bluetooth 機器が音の出力先になるのを待って（最大 20 秒）、前回の続きを流す。流したら true。 */
    suspend fun resumeOn(names: List<String>): Boolean {
        DiagLog.add("device", "auto-resume: waiting for ${names.joinToString("/")}")
        fun ready() = monitor.currentOutput()?.let { UsbAudioMonitor.isBluetooth(it) && it.productName.toString() in names } == true
        repeat(40) {
            delay(500)
            if (_state.value.playState != PlayState.IDLE) return true
            if (renderer != null) return false // アンプで聴く設定のまま
            if (!ready()) return@repeat
            delay(1500) // つながった直後の切断・切り替えを避ける
            if (!ready() || _state.value.playState != PlayState.IDLE) return@repeat
            DiagLog.add("device", "auto-resume: playing on ${monitor.currentOutput()?.productName}")
            stoppedLost = null; backJob?.cancel()
            if (!resumeLast()) togglePlay()
            return _state.value.playState != PlayState.IDLE
        }
        DiagLog.add("device", "auto-resume: gave up")
        return false
    }

    // ---------- USB ----------

    /** 再生中に外れた出力機器（Bluetooth は一瞬切れて戻ることがあるので、少し待つ）。 */
    private class Lost(val device: AudioDeviceInfo, val index: Int, val posMs: Long)
    private var lost: Lost? = null
    private var lostJob: Job? = null
    /** 外れて止めた機器（30 秒以内に戻れば、止めた位置から自動で続ける。版180） */
    private class Stopped(val device: AudioDeviceInfo, val index: Int, val posMs: Long, val at: Long)
    private var stoppedLost: Stopped? = null
    private var backJob: Job? = null
    private var askedAt = 0L                       // 「スピーカーで再生しますか」を出した時刻
    private var noisyJob: Job? = null

    private fun onBecomingNoisy() {
        val s = _state.value
        DiagLog.add("device", "becoming noisy (audio about to move to the speaker) · state=${s.playState} · outputs: ${monitor.outputsText()}")
        if (renderer != null || s.playState != PlayState.PLAYING) return
        if (carAuto) return pause() // Android Auto が外れた
        if (onSpeaker) return
        player.pause()
        // 機器が外れなかった（一覧に残っている）なら、そのまま続ける
        noisyJob?.cancel()
        noisyJob = scope.launch {
            delay(2500)
            val d = usb
            if (lost == null && d != null && _state.value.playState == PlayState.PLAYING && monitor.currentOutput()?.id == d.id) {
                DiagLog.add("device", "device still connected after 'noisy' — resuming")
                player.resume()
            }
        }
    }

    /** 戻ってきた機器で、外れた位置から（一時停止中なら一時停止のまま）続ける。 */
    private fun restartOn(l: Lost) {
        lost = null; lostJob?.cancel()
        val s = _state.value
        if (s.index != l.index) return
        if (s.playState == PlayState.PAUSED) { player.stop(); startOutput(l.posMs, resumePaused = true) } else playIndex(l.index, l.posMs)
    }

    @android.annotation.SuppressLint("NewApi") // Android 14 未満では BIT_PERFECT の問い合わせをしない（中で分岐済み）
    private fun onUsbChanged(device: AudioDeviceInfo?) {
        val previous = usb
        usb = device
        if (device != null) speakerOk = false
        DiagLog.add("device", "output = ${device?.let(UsbAudioMonitor::short) ?: "none"} (was ${previous?.let(UsbAudioMonitor::short) ?: "none"}) · state=${_state.value.playState}")
        if (device != null && _state.value.askSpeaker) {
            // 「スピーカーで再生しますか」を出している間に機器がつながった：確認を閉じ、出してから 30 秒以内なら、その機器で流す（版193）
            _state.update { it.copy(askSpeaker = false) }
            if (SystemClock.elapsedRealtime() - askedAt < 30_000 && renderer == null) {
                val i = _state.value.index
                backJob?.cancel()
                backJob = scope.launch {
                    delay(1500)
                    if (usb?.id == device.id && _state.value.playState == PlayState.IDLE && _state.value.index == i && i >= 0) {
                        DiagLog.add("device", "${device.productName} connected while asking about the speaker — playing on it")
                        playIndex(i, _state.value.positionMs)
                    }
                }
            }
        }
        val l = lost
        val back = l?.let { x -> audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { UsbAudioMonitor.same(it, x.device) } }
        if (l != null && back != null) {
            // 一瞬切れた機器が戻ってきた → 同じ位置から続ける
            usb = back
            DiagLog.add("device", "${back.productName} came back — continuing at ${l.posMs / 1000}s")
            if (isActive()) restartOn(l) else { lost = null; lostJob?.cancel() }
        } else if (carAuto) {
            // Android Auto の間は、Bluetooth などの付け外しで音を止めたり移したりしない
        } else if (device != null && renderer == null && _state.value.playState == PlayState.IDLE &&
            stoppedLost?.let { x -> UsbAudioMonitor.same(device, x.device) && SystemClock.elapsedRealtime() - x.at < 30_000 && _state.value.index == x.index } == true) {
            // 外れて止めた機器が 30 秒以内に戻った（車・イヤホンの一時的な切断）：止めた位置から続ける
            // つながった直後にまた切れることがある（車の電源を切るとき）：1.5 秒つながったままなら続ける（版190）
            val x = stoppedLost!!
            backJob?.cancel()
            backJob = scope.launch {
                delay(1500)
                if (usb?.id != device.id || stoppedLost !== x || _state.value.playState != PlayState.IDLE || _state.value.index != x.index) return@launch
                stoppedLost = null
                DiagLog.add("device", "${device.productName} came back after ${(SystemClock.elapsedRealtime() - x.at) / 1000}s — resuming at ${x.posMs / 1000}s")
                playIndex(x.index, x.posMs)
            }
        } else if (previous == null && device != null && onSpeaker && isActive() && renderer == null) {
            // スピーカーで再生中にイヤホン等をつないだら、そちらへ切り替えて続きから（一時停止中なら一時停止のまま）
            reopen()
        } else if (previous != null && previous.id != device?.id && isActive() && renderer == null && lost == null) {
            val s = _state.value
            val stillThere = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.id == previous.id }
            if (stillThere && device != null) {
                // より上の種類の機器（USB DAC・有線）がつながった：そちらで続きから
                DiagLog.add("device", "switching to ${device.productName} (higher priority output)")
                reopen()
            } else {
                // 外れた：まず音を止め（スピーカーから鳴らないように）、同じ機器が戻るか少し待つ
                player.pause()
                val lo = Lost(previous, s.index, s.positionMs)
                lost = lo
                DiagLog.add("device", "lost ${UsbAudioMonitor.short(previous)} at ${s.positionMs / 1000}s — waiting 4 s for it to come back")
                lostJob?.cancel()
                lostJob = scope.launch {
                    delay(4000)
                    if (lost !== lo) return@launch
                    val now = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { UsbAudioMonitor.same(it, previous) }
                    if (now != null) { usb = now; restartOn(lo); return@launch }
                    DiagLog.add("device", "${previous.productName} did not come back — stopping")
                    lost = null
                    // 戻らない：止める（別の機器やスピーカーから急に音が出ないように）
                    // 一時停止中に外したのは普通の操作：知らせずに止め、位置は残す（つなぎ直して再生すれば続きから）
                    val wasPaused = _state.value.playState == PlayState.PAUSED
                    if (!wasPaused) {
                        val what = when { UsbAudioMonitor.isBluetooth(previous) -> "Bluetooth device"; UsbAudioMonitor.isWired(previous) -> "Headphones"; else -> "USB DAC" }
                        addMessage(I18n.f("{0} disconnected, so playback stopped. Reconnect and press play.", tr(what)), banner = true)
                    }
                    stop(clearFor = previous)
                    audioManager.abandonAudioFocusRequest(focusRequest) // 止めたあとも他のアプリの音の通知を受け続けていた（版190）
                    _state.update { it.copy(positionMs = lo.posMs) }
                    if (!wasPaused) stoppedLost = Stopped(previous, lo.index, lo.posMs, SystemClock.elapsedRealtime())
                }
            }
        }
        // OS を通さずに出せる形式（BIT_PERFECT 経路）の一覧
        val formats = device?.takeIf { Build.VERSION.SDK_INT >= 34 }?.let { d ->
            try {
                audioManager.getSupportedMixerAttributes(d)
                    .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                    .map { describeAudioFormat(it.format) }.distinct()
            } catch (_: Exception) { emptyList() }
        } ?: emptyList()
        val name = device?.let { d -> (if (UsbAudioMonitor.isBluetooth(d)) "BT: " else "") + d.productName }
        val bts = runCatching { monitor.bluetoothOutputs() }.getOrDefault(emptyList())
        if (monitor.chosenBluetooth != null && monitor.chosenBluetooth !in bts) monitor.chosenBluetooth = null // 切れたら自動に戻す
        _state.update { it.copy(usbName = name,usbDevice = device?.let(UsbAudioMonitor::describe), dacFormats = formats, btOutputs = bts, btChosen = monitor.chosenBluetooth) }
    }

    // ---------- キュー ----------

    /** 一覧（アルバム・プレイリスト等）をキューにして start 番目から再生。shuffle=true なら順番を混ぜる。 */
    fun playList(tracks: List<Track>, start: Int = 0, shuffle: Boolean = false, startMs: Long = 0) {
        if (tracks.isEmpty()) return
        // ランダムは一巡するまで同じ曲をかけない並べ方（ShuffleOrder）
        val q = if (shuffle) ShuffleOrder.order(ctx, tracks) else tracks
        originalQueue = if (shuffle) tracks else null
        _state.update { it.copy(queue = q, index = -1, shuffle = shuffle) }
        playIndex(if (shuffle) 0 else start.coerceIn(0, tracks.lastIndex), startMs)
    }

    /** ポッドキャストのエピソードを、前回の続きから再生する。 */
    /** ポッドキャスト：list の i 番目から続けて再生（各回とも前回の続きから）。 */
    fun playEpisodes(list: List<Track>, i: Int) = playList(list, i, startMs = Podcasts.resumeAt(list[i]))

    /** キューの i 番目を再生（ポッドキャストは続きから）。 */
    fun playAt(i: Int) { if (i != _state.value.index) noteLeave("picked another song"); playIndex(i, startFor(i)) }

    /** キューの i 番目を始める位置（ポッドキャストは続きから、曲は頭から）。 */
    private fun startFor(i: Int): Long = _state.value.queue.getOrNull(i)?.takeIf { it.podcast }?.let(Podcasts::resumeAt) ?: 0

    /** キューの最後に追加。何も再生していなければ再生を始める。 */
    fun enqueue(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val start = _state.value.queue.size
        _state.update { it.copy(queue = it.queue + tracks) }
        originalQueue = originalQueue?.plus(tracks) // ランダムを解除したときの並びにも反映する（版193）
        if (_state.value.current == null) playIndex(start) else notify(I18n.f("Added {0} to queue", countLabel(tracks.size, "song")))
        preAnalyzeNext()
    }

    /** 今の曲の次に割り込ませる。 */
    fun playNext(tracks: List<Track>) {
        val s = _state.value
        if (s.current == null) return enqueue(tracks)
        _state.update { it.copy(queue = it.queue.toMutableList().apply { addAll(s.index + 1, tracks) }) }
        originalQueue = originalQueue?.plus(tracks)
        notify(tr("Will play next"))
        preAnalyzeNext()
    }

    fun removeFromQueue(i: Int) {
        val s = _state.value
        if (i !in s.queue.indices) return
        originalQueue = originalQueue?.minus(s.queue[i]) // 消した曲が、ランダムの解除で戻らないように（版193）
        if (i == s.index) {
            val playing = s.playState == PlayState.PLAYING || s.playState == PlayState.LOADING
            stop()
            val q = s.queue.toMutableList().apply { removeAt(i) }
            if (q.isEmpty()) return clearQueue()
            _state.update { it.copy(queue = q, index = -1) }
            // 流していたときだけ次の曲を流す（一時停止中に消しただけで鳴り出さない。版195）
            if (playing && i <= q.lastIndex) playIndex(i, startFor(i)) else cueAt(i.coerceAtMost(q.lastIndex))
            return
        }
        _state.update { it.copy(queue = it.queue.toMutableList().apply { removeAt(i) }, index = if (i < s.index) s.index - 1 else s.index) }
        preAnalyzeNext()
    }

    /** i 番目を、鳴らさずに頭出しだけしておく（再生を押すとそこから）。 */
    private fun cueAt(i: Int, positionMs: Long = startFor(i)) {
        val t = _state.value.queue.getOrNull(i) ?: return
        _artwork.value = null
        _state.update { it.copy(index = i, playState = PlayState.IDLE, positionMs = positionMs, durationMs = maxOf(0, t.durationMs), route = "", routeOk = null, banner = null) }
        scope.launch { loadArt(t) }
    }

    /** 端末から消した曲をキューからも外す。 */
    fun dropDeleted(uris: Set<Uri>) {
        for (i in _state.value.queue.indices.reversed()) if (_state.value.queue[i].uri in uris) removeFromQueue(i)
    }

    /** キューの from 番目を to 番目へ動かす（今の曲はそのまま流し続ける）。 */
    fun moveInQueue(from: Int, to: Int) {
        val s = _state.value
        if (from == to || from !in s.queue.indices || to !in s.queue.indices) return
        val i = s.index
        val ni = if (from == i) to else if (from < i && to >= i) i - 1 else if (from > i && to <= i) i + 1 else i
        _state.update { it.copy(queue = it.queue.toMutableList().apply { add(to, removeAt(from)) }, index = ni) }
        preAnalyzeNext()
    }

    /** 直前に消したキュー（「元に戻す」用）。 */
    private var cleared: Triple<List<Track>, Int, Long>? = null

    fun restoreQueue() {
        val (q, i, pos) = cleared ?: return
        cleared = null
        _state.update { it.copy(queue = q, index = -1, canRestore = false) }
        cueAt(i.coerceIn(0, q.lastIndex), pos)
    }

    fun clearQueue() {
        _state.value.let { s -> if (s.queue.isNotEmpty()) cleared = Triple(s.queue, s.index, s.positionMs) }
        originalQueue = null
        stop()
        _artwork.value = null
        _state.update { it.copy(queue = emptyList(), index = -1, durationMs = 0, positionMs = 0, routeOk = null, route = "", canRestore = cleared != null) }
    }

    /** ライブラリ外のファイルを直接開く（ファイル選択）。 */
    fun openDocuments(uris: List<Uri>, onLoaded: (List<Track>) -> Unit = {}) {
        if (uris.isEmpty()) return
        uris.forEach {
            try { ctx.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        scope.launch {
            val tracks = withContext(Dispatchers.IO) { uris.mapNotNull { runCatching { Library.fromDocument(ctx, it) }.getOrNull() } }
            onLoaded(tracks)
            playList(tracks)
        }
    }

    // ---------- シャッフル・リピート ----------

    fun toggleShuffle() {
        val s = _state.value
        val cur = s.current
        if (cur == null || s.queue.size < 2) return _state.update { it.copy(shuffle = !it.shuffle) }
        if (!s.shuffle) {
            // 今の曲を先頭に残し、残りを混ぜる（元の順番は保存して解除時に戻す）
            originalQueue = s.queue
            val rest = ShuffleOrder.order(ctx, s.queue.toMutableList().apply { removeAt(s.index) }).filter { it.uri != cur.uri }
            _state.update { it.copy(queue = listOf(cur) + rest, index = 0, shuffle = true) }
        } else {
            val orig = originalQueue?.takeIf { o -> o.toHashSet().containsAll(s.queue) } ?: s.queue
            _state.update { it.copy(queue = orig, index = orig.indexOf(cur).coerceAtLeast(0), shuffle = false) }
            originalQueue = null
        }
        preAnalyzeNext()
    }

    fun cycleRepeat() {
        _state.update { it.copy(repeat = Repeat.entries[(it.repeat.ordinal + 1) % Repeat.entries.size]) }
        prefs.edit().putInt("repeat", _state.value.repeat.ordinal).apply()
    }

    // ---------- 設定（音量・処理）----------

    fun setVolumeDb(db: Float) {
        val v = db.coerceIn(Gain.MIN_DB, 0f)
        _state.update { it.copy(volumeDb = v) }
        prefs.edit().putFloat("volumeDb", v).apply()
        applyVolume()
    }

    private fun applyVolume() {
        val v = _state.value.volumeDb
        player.gain = if (v <= Gain.MIN_DB) 0f else Gain.dbToLinear(v)
    }

    /** クロスフィードの ON/OFF（再生中もそのまま切り替わる）。 */
    fun setCrossfeed(on: Boolean) {
        _state.update { it.copy(crossfeed = on) }
        prefs.edit().putBoolean("crossfeed", on).apply()
        enhancer?.crossfeed = on; nextUp?.fx?.crossfeed = on
    }

    /** ラウドネス補償の ON/OFF（再生中もそのまま切り替わる）。初期値はオフ（音量を下げても音色を変えない）。 */
    fun setLoudComp(on: Boolean) {
        _state.update { it.copy(loudComp = on) }
        prefs.edit().putBoolean("loudComp", on).apply()
        enhancer?.loudComp = on; nextUp?.fx?.loudComp = on
    }

    /** 音色（音源・アンプ・ステレオ／モノラル・カラオケ。再生画面のボタン。再生中もそのまま切り替わる。保存して次回も使う）。 */
    fun setTone(v: ToneSettings) {
        val old = _state.value.tone
        if (v == old) return
        LocalServer.castTone = v
        _state.update { it.copy(tone = v) }
        prefs.edit().putString("toneSource", v.source).putString("toneAmp", v.amp).putString("toneSpeaker", v.speaker).putBoolean("toneKaraoke", v.karaoke).putBoolean("toneKaraokeGuide", v.karaokeGuide)
            .remove("toneMono").remove("toneCharacter").remove("toneVocal").remove("toneNoise").remove("toneBass").remove("toneTreble").apply()
        enhancer?.tone = v; nextUp?.fx?.tone = v
        // アンプへ送っている間：音色を付ける／外すときは送り方（元のファイル ⇔ 音色をかけた WAV）が変わるので、今の位置から送り直す。
        // 音色どうしの切り替えは、送っている WAV にそのまま効く（アンプが先読みした数秒分のあとから）
        val s = _state.value
        if (renderer != null && old.isFlat != v.isFlat && s.playState == PlayState.PLAYING && s.current?.live != true) playIndex(s.index, s.positionMs)
    }

    /** ポッドキャストの再生速度（音楽・ラジオには使わない）。 */
    fun setPodSpeed(v: Float) {
        _state.update { it.copy(podSpeed = v, seekMark = SystemClock.elapsedRealtime()) }
        prefs.edit().putFloat("podSpeed", v).apply()
        val s = _state.value
        if (s.current?.podcast != true || renderer != null || !isActive()) return
        if (s.routeOk == true) reopen() else player.setSpeed(v)
    }

    /** 帯域最適化の ON/OFF。再生中なら今の位置から切り替える。 */
    fun setBandOpt(on: Boolean) = changeSetting("enhance", on) { it.copy(bandOpt = on) }

    /** 曲間の音量をそろえる ON/OFF。 */
    fun setNormalize(on: Boolean) = changeSetting("normalize", on) { it.copy(normalize = on) }

    /** 音量補正の方式：false = ずっと連続可変、true = 曲全体の解析後は一定（それまでは連続可変で、解析完了時に滑らかに移行）。 */
    fun setWholeTrack(on: Boolean) = changeSetting("wholeTrack", on) { it.copy(wholeTrack = on) }

    private fun changeSetting(key: String, value: Boolean, f: (UiState) -> UiState) {
        val before = _state.value
        _state.update(f)
        prefs.edit().putBoolean(key, value).apply()
        if (before != _state.value && isActive() && renderer == null) reopen(before) // アンプへ送る音にはこの処理を使わない
    }

    /**
     * 今の曲を、位置と「一時停止中かどうか」を保ったまま開き直す（設定の切替・出力機器の切替）。
     * 一時停止中に開き直しても勝手に鳴り出さない。
     */
    private fun reopen(s: UiState = _state.value) {
        if (s.current == null) return
        playIndex(s.index, s.positionMs, paused = s.playState == PlayState.PAUSED)
    }

    // ---------- 再生制御 ----------

    fun togglePlay() {
        when (_state.value.playState) {
            PlayState.PLAYING -> pause()
            PlayState.PAUSED -> resume()
            PlayState.LOADING -> Unit
            PlayState.IDLE -> _state.value.let { s -> if (s.queue.isNotEmpty()) playIndex(s.index.coerceAtLeast(0), s.positionMs) }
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

    /** 前回の続きを再生する（起動時）。すでに再生中・キューがあるときは何もしない。 */
    fun resumeLast(play: Boolean = true): Boolean {
        if (_state.value.queue.isNotEmpty() || _state.value.playState != PlayState.IDLE) return false
        val (q, i, pos) = PlayHistory.loadLast(ctx) ?: return false
        if (play) playList(q, i, false, pos) else { _state.update { it.copy(queue = q, index = -1) }; cueAt(i, pos) }
        if (PlayHistory.lastShuffle(ctx)) _state.update { it.copy(shuffle = true) } // ランダムの状態も戻す（並びは保存したキューのまま）
        return true
    }

    fun pause(byFocus: Boolean = false) {
        if (!byFocus) pausedByFocus = false // 自分で止めたら、通知音などが終わっても勝手に鳴り出さない（版195）
        if (_state.value.playState != PlayState.PLAYING) return
        if (!pausedByFocus && sleepDue()) setSleep(null) // 自分で止めたので、次に聴くときまでタイマーを残さない
        _state.value.let { s -> runCatching { PlayHistory.saveLast(ctx, s.queue, s.index, s.positionMs, s.shuffle) } }
        renderer?.let { r -> scope.launch(castIo) { runCatching { Renderers.pause(r) } } } ?: player.pause()
        _state.value.let { s -> s.current?.takeIf { it.podcast }?.let { Podcasts.savePosition(it.uri.toString(), s.positionMs) } }
        _state.update { it.copy(playState = PlayState.PAUSED) }
    }

    fun resume() {
        pausedByFocus = false
        if (_state.value.playState != PlayState.PAUSED) return
        val r = renderer
        if (r != null) scope.launch(castIo) { runCatching { Renderers.play(r) } }
        else { if (!requestFocus()) return; if (lost == null) player.resume() } // 機器が外れて待っている間は鳴らさない（戻ったら続ける）
        _state.update { it.copy(playState = PlayState.PLAYING) }
    }

    /** 再生中の曲を何秒聴いたかの起点（playIndex の開始位置）。 */
    private var leaveBase = 0L

    /** 曲が変わったときの共通の処理（開き直し・曲間なし・アンプ側での切り替えのどれでも）。 */
    private fun beginSong(track: Track, startMs: Long) {
        leaveBase = startMs
        artDone.value = null
        _artwork.value = null
        if (!track.live && !track.podcast) scope.launch(Dispatchers.IO) { runCatching { ShuffleOrder.mark(ctx, track) } } // 一巡するまで同じ曲をかけないための記録
    }

    /**
     * 利用者が曲を送った・選び直した（next・previous・一覧から選ぶ）ときに呼ぶ。30 秒未満ならスキップとして記録
     * （5 秒未満は「素早いスキップ」として別に数える）。曲の終わりで次へ進んだときは呼ばない。
     */
    private fun noteLeave(how: String) {
        val s = _state.value; val t = s.current ?: return
        if (s.playState != PlayState.PLAYING && s.playState != PlayState.PAUSED && s.playState != PlayState.LOADING) return
        val heard = (s.positionMs - leaveBase).coerceAtLeast(0)
        DiagLog.add("control", "$how after ${heard / 1000}s")
        if (heard < 30_000 && !t.podcast && !t.live && !t.isRemote && t.durationMs > 45_000)
            runCatching { PlayHistory.skip(ctx, t.uri, quick = heard < 5_000) }
    }

    fun next() {
        val s = _state.value
        val wrap = s.repeat == Repeat.ALL && s.queue.isNotEmpty()
        if (s.index >= s.queue.lastIndex && !wrap) return // 最後の曲：移らないので、スキップとして記録しない（版193）
        noteLeave("next")
        if (s.index < s.queue.lastIndex) playIndex(s.index + 1, startFor(s.index + 1))
        else { reshuffleForRepeat(); playIndex(0, startFor(0)) }
    }

    /** ランダム＋全曲リピートで一巡したら、次の巡は並べ直す（同じ順番を繰り返さない。今の曲を最初にしない）。 */
    private fun reshuffleForRepeat() {
        val s = _state.value
        if (!s.shuffle || s.queue.size < 2) return
        val cur = s.current
        val q = ShuffleOrder.order(ctx, s.queue).let { l -> if (cur != null && l.firstOrNull()?.uri == cur.uri) l.drop(1) + l.first() else l }
        _state.update { it.copy(queue = q, index = -1) }
    }

    /** 3 秒以上再生していれば曲の頭へ、そうでなければ前の曲へ。 */
    fun previous() {
        val s = _state.value
        if (s.positionMs > 3000 || s.index <= 0) seekTo(0) else { noteLeave("previous"); playIndex(s.index - 1, startFor(s.index - 1)) }
    }

    /** 今の位置から前後へ（ポッドキャストの 15 秒戻し・30 秒送り）。 */
    fun seekBy(ms: Long) = seekTo(_state.value.positionMs + ms)

    /** 試聴の曲は、鳴らすために URL を差し替えている。保存（プレイリスト・印）には元の曲を使う。 */
    fun original(t: Track): Track = previewOf[t.uri.toString()] ?: t

    fun seekTo(ms: Long) {
        val s = _state.value
        if (s.current?.live == true) return // 生放送はシークできない
        val target = ms.coerceIn(0, maxOf(0, s.durationMs - 500))
        renderer?.let { r ->
            if (castPcm) { playIndex(s.index, target, paused = s.playState == PlayState.PAUSED); return } // WAV 送出中は、その位置から送り直す
            if (s.playState == PlayState.PLAYING || s.playState == PlayState.PAUSED) {
                _state.update { it.copy(positionMs = target, seekMark = SystemClock.elapsedRealtime()) }
                scope.launch {
                    val err = withContext(castIo) { runCatching { Renderers.seek(r, target) }.exceptionOrNull() }
                    if (err != null && _state.value.current == s.current) {
                        // アンプがシークを受け付けない：その位置からスマホでデコードして送り直す
                        addMessage("${r.name} refused to seek (${err.message}). Resending from ${fmtTime(target)} as decoded WAV.")
                        castNoSeek = r
                        playIndex(s.index, target)
                    }
                }
            }
            return
        }
        when (s.playState) {
            PlayState.PLAYING, PlayState.PAUSED -> {
                player.stop() // 出力経路の設定は維持したまま、新しい位置から開き直す
                startOutput(target, resumePaused = s.playState == PlayState.PAUSED)
            }
            else -> _state.update { it.copy(positionMs = target) }
        }
    }

    /** キューの i 番目を startMs から開く。paused = true なら、準備だけして一時停止の状態で止めておく。 */
    fun playIndex(i: Int, startMs: Long = 0, paused: Boolean = false) = playIndex(i, startMs, paused, false)

    private var failedInRow = 0 // 続けて開けなかった曲の数

    /** 試聴の URL（鳴らせる形）→ キューに入れたときの試聴の曲。もう一度かけるときは URL を取り直す。 */
    private val previewOf = java.util.concurrent.ConcurrentHashMap<String, Track>()

    private fun playIndex(i: Int, startMs: Long, paused: Boolean, resolved: Boolean) {
        val track = _state.value.queue.getOrNull(i)?.let { if (resolved) it else previewOf[it.uri.toString()] ?: it } ?: return
        // 持っていない曲の試聴：鳴らす直前に試聴の URL を取り直す（時間で切れるため。版182）
        if (!resolved && MusicWeb.isPreview(track)) {
            stop(); loadJob?.cancel()
            _state.update { it.copy(index = i, playState = PlayState.LOADING, positionMs = 0, durationMs = 30_000, route = "Loading", routeOk = null) }
            loadJob = scope.launch {
                val u = withContext(Dispatchers.IO) { MusicWeb.resolvePreview(track) }
                if (_state.value.index != i) return@launch
                if (u == null) {
                    addMessage("No preview for “${track.displayTitle}”. Skipping to the next song.")
                    if (i < _state.value.queue.lastIndex) playIndex(i + 1) else _state.update { it.copy(playState = PlayState.IDLE, route = "Cannot play", routeOk = false) }
                    return@launch
                }
                previewOf[u.toString()] = track
                _state.update { st -> st.copy(queue = st.queue.toMutableList().also { q -> q[i] = track.copy(uri = u) }) }
                playIndex(i, 0, paused, true)
            }
            return
        }
        stop()
        loadJob?.cancel()
        measureJob?.cancel()
        pcm = null
        enhancer = null
        beginSong(track, startMs)
        _state.update {
            it.copy(index = i, playState = PlayState.LOADING, positionMs = startMs, durationMs = maxOf(0, track.durationMs),
                banner = null, bitExact = null, route = "Loading", routeOk = null)
        }
        if (track.live) Radio.nowTitle.value = null
        renderer?.let { r ->
            if (paused) { _state.update { it.copy(playState = PlayState.IDLE, route = "") }; scope.launch { loadArt(track) } } // 一時停止中の操作で鳴り出さない（再生を押したらこの位置から送る）
            else loadJob = scope.launch { castStart(r, track, startMs) }
            return
        }
        loadJob = scope.launch {
            launch { loadArt(track) }
            // ヘッダー解析とデコーダー起動は UI スレッド外で。開いたデコーダー（ネットの曲なら接続も）は閉じずに再生に使い回す
            val t0 = SystemClock.elapsedRealtime()
            val probe = withContext(Dispatchers.IO) {
                runCatching { PcmSources.open(ctx, track.uri, startMs).let { src -> hold(track.uri, startMs, src); Probe(src) } }
            }
            val tProbe = SystemClock.elapsedRealtime() - t0
            val p = probe.getOrElse { e ->
                // 開けない曲が 1 曲あるだけで止めず、次の曲へ（続けて 5 曲だめなら止める。途中で読めなくなったときと同じ扱い。版195）
                if (e !is kotlinx.coroutines.CancellationException && !paused && !track.live && i < _state.value.queue.lastIndex && ++failedInRow < 5) {
                    addMessage("Cannot open “${track.displayTitle}”: ${e.message} — skipping to the next song")
                    notify(I18n.f("Couldn’t play “{0}”, so it was skipped", track.displayTitle))
                    playIndex(i + 1, startFor(i + 1))
                    return@launch
                }
                failedInRow = 0
                _state.update { it.copy(playState = PlayState.IDLE, route = "Cannot play", routeOk = false) }
                addMessage("Cannot open: ${e.message} (the format may not be supported by this device's decoder)", banner = true)
                return@launch
            }
            failedInRow = 0
            pcm = p.output
            val dur = if (p.source.durationMs > 0) p.source.durationMs else track.durationMs
            decoderName = p.decoder
            _state.update { it.copy(durationMs = dur) }

            val (fx, needWhole) = makeFx(track, p.output, dur)
            enhancer = fx
            val tPrime = SystemClock.elapsedRealtime() - t0 - tProbe
            startOutput(startMs, resumePaused = paused)
            // 実際に鳴らし始めたときだけ記録（出力機器がなく確認待ちのときは書かない）
            if (_state.value.playState == PlayState.PLAYING)
                DiagLog.add("play", "start-up: decoder ${tProbe} ms, pre-analysis ${tPrime} ms" + if (usb?.let(UsbAudioMonitor::isBluetooth) == true) " (Bluetooth adds its own link and codec delay)" else "")
            if (needWhole) measureInBackground(track, p.output, dur)
        }
    }

    /** 曲ごとの処理系を用意する。second = 曲全体の音量の解析がまだ（再生しながら測る）。 */
    private suspend fun makeFx(track: Track, fmt: PcmFormat, dur: Long): Pair<Enhancer, Boolean> {
        // 処理系は常に通す（音量に連動するラウドネス補償・クロスフィードを再生中に切り替えられるように）。
        // 何も有効でなく音量 0 dB なら、値はほぼそのまま（64bit 浮動小数点で計算し 24bit 以上で出力）。
        val st = _state.value
        val fx = Enhancer(fmt.sampleRate, fmt.channels, bandLimit = st.bandOpt, autoGain = st.normalize)
        fx.crossfeed = st.crossfeed
        fx.loudComp = st.loudComp
        fx.tone = st.tone
        fx.toneVary(toneKey(track.uri))
        // ポッドキャストは曲全体の解析をしない（もう一度まるごと通信することになるため）。連続可変で整える
        val whole = st.normalize && st.wholeTrack && !track.podcast && !track.live
        val cached = if (whole) Loudness.cached(ctx, track.uri, dur) else null
        // 待ち時間を作らないよう、下見は 1 か所 4 秒だけ（ローカルの曲のみ）。
        // 音量の解析結果が手元にあり帯域最適化も使わないなら、下見は不要なので省く（再生開始を早める）
        if ((st.bandOpt || (st.normalize && cached == null)) && !track.isRemote) withContext(Dispatchers.Default) { quickPrime(fx, track, fmt, dur) }
        fx.finishPrime()
        if (cached != null) applyWhole(fx, cached, smooth = false)
        return fx to (whole && cached == null)
    }

    // ---------- 曲間の無音をなくす（次の曲を先に開いて、同じ出力へ続けて流す。版194）----------

    private class NextUp(val track: Track, val dur: Long, val fx: Enhancer, val needWhole: Boolean, val decoder: String)
    private var nextUp: NextUp? = null
    private var nextTried: Uri? = null      // 用意した（または用意できなかった）次の曲
    private var nextJob: Job? = null
    private fun dropNext() { nextJob?.cancel(); nextJob = null; nextUp = null; nextTried = null; player.setNext(null) }

    /** 続けて流せる次の曲。リピート（1曲・一巡の折り返し）・スリープタイマー・ラジオなどは従来どおりの切り替え。 */
    private fun gaplessNext(s: UiState, leftMs: Long): Track? {
        val c = s.current ?: return null
        if (renderer != null || s.repeat == Repeat.ONE || c.live || c.podcast || c.isRemote || sleepDue(leftMs + 1_000)) return null
        return s.queue.getOrNull(s.index + 1)?.takeIf { !it.live && !it.podcast && !it.isRemote }
    }

    /** 0.25 秒ごとに呼ぶ：終わりの 15 秒前から次の曲を用意する。キューや設定が変わって次の曲が違ってきたら用意し直す。 */
    private fun prepareNext(s: UiState) {
        val left = s.durationMs - s.positionMs
        if (s.durationMs <= 0 || left > 15_000) { if (nextTried != null) dropNext(); return }
        val want = gaplessNext(s, left)
        if (want?.uri == nextTried) return
        dropNext()
        val t = want ?: return
        val fmt = pcm ?: return
        nextTried = t.uri
        nextJob = scope.launch {
            var opened: PcmSource? = null // 開いている途中で取り消されても閉じられるように、外で持つ
            var given = false
            try {
                withContext(Dispatchers.IO) { opened = runCatching { PcmSources.open(ctx, t.uri) }.getOrNull() }
                val src = opened ?: return@launch
                if (src.output != fmt) { DiagLog.add("play", "next song has another format (${src.output.describe()}) — changing the usual way"); return@launch }
                val dur = if (src.source.durationMs > 0) src.source.durationMs else t.durationMs
                val (fx, need) = makeFx(t, fmt, dur)
                ensureActive()
                nextUp = NextUp(t, dur, fx, need, src.decoderName)
                player.setNext(PcmPlayer.Next(src, fx)); given = true
            } finally { if (!given) runCatching { opened?.close() } }
        }
    }

    /** 次の曲が聞こえ始めた：音はそのまま、表示と記録を次の曲へ移す。予定が変わっていて別に開き直したときだけ true。 */
    private fun adoptIfCrossed(): Boolean {
        val now = player.crossed() ?: return false
        val s = _state.value; val n = nextUp
        nextUp = null; nextTried = null; nextJob = null
        // 切り替わる直前にキュー・リピート・タイマーが変わっていたら（流れ始めた曲と違えば）、そちらに従って開き直す
        if (n == null || n.fx !== now.enhancer || s.repeat == Repeat.ONE || sleepDue() || s.queue.getOrNull(s.index + 1)?.uri != n.track.uri) { advanceAfterEnd(); return true }
        measureJob?.cancel()
        enhancer = n.fx; decoderName = n.decoder
        positionBaseMs = 0
        beginSong(n.track, 0)
        _state.update { it.copy(index = s.index + 1, positionMs = player.positionMs(), durationMs = n.dur, seekMark = SystemClock.elapsedRealtime(), banner = null) }
        DiagLog.add("play", "next song without a gap (${n.decoder})")
        scope.launch { loadArt(n.track) }
        pcm?.let { if (n.needWhole) measureInBackground(n.track, it, n.dur) }
        preAnalyzeNext()
        return false
    }

    /** 曲全体を裏で解析し、終わったら補正量を「一定」へ滑らかに移す（それまでは連続可変）。 */
    private fun measureInBackground(track: Track, fmt: PcmFormat, dur: Long) {
        measureJob?.cancel()
        measureJob = scope.launch {
            val r = try {
                withContext(Dispatchers.Default) { Loudness.measure(ctx, track, fmt, dur) { ensureActive() } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                addMessage("Whole-track loudness analysis failed (staying adaptive): ${e.message}")
                return@launch
            }
            Loudness.save(ctx, track.uri, dur, r)
            val fx = enhancer
            if (_state.value.current?.uri == track.uri && fx != null) applyWhole(fx, r, smooth = true)
        }
    }

    private fun applyWhole(fx: Enhancer, r: LoudResult, smooth: Boolean) {
        val g = Loudness.gainDb(r, limiter = true)
        fx.fixGain(g, smooth)
    }

    /** 再生中に、キューの次の曲を先に解析しておく（曲の頭から一定値で始められる）。 */
    private fun preAnalyzeNext() {
        val s = _state.value
        if (!(s.normalize && s.wholeTrack)) return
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

    /** 曲の 35% 付近から 4 秒だけ先に聴いて、帯域と音量の初期値を決める。 */
    private fun quickPrime(fx: Enhancer, track: Track, fmt: PcmFormat, durationMs: Long) {
        try {
            PcmSources.open(ctx, track.uri, if (durationMs > 20_000) (durationMs * 0.35).toLong() else 0).use { src ->
                val frames = 4096
                val buf = ByteArray(frames * fmt.frameBytes)
                val f = FloatArray(frames * fmt.channels)
                var left = fmt.sampleRate.toLong() * 4
                while (left > 0) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    val count = PcmCodec.toFloat(buf, n, fmt, f)
                    fx.prime(f, count / fmt.channels)
                    left -= count / fmt.channels
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 出力経路を決めて startMs から再生する。
     * OS のミキサー（リサンプル・音量処理・他アプリとの混合）を通さない BIT_PERFECT 経路を優先し、
     * 使えない場合だけ OS 経由にする。
     */
    @android.annotation.SuppressLint("NewApi") // DAC 直結（Android 14+）の部分は SDK_INT で分岐済み
    private fun startOutput(startMs: Long, resumePaused: Boolean) {
        val track = _state.value.current ?: return
        val fmt = pcm ?: return
        val idle = { why: String -> _state.update { it.copy(playState = PlayState.IDLE, positionMs = startMs, route = why, routeOk = false) } }

        val external = if (carAuto) null else usb ?: monitor.currentOutput()
        val device = external ?: if (speakerOk || carAuto) speakerDevice() else null
        if (device == null) {
            // 外部機器がない：スピーカーから急に音が出ないよう、まず確認する
            _state.update { it.copy(askSpeaker = true) }
            askedAt = SystemClock.elapsedRealtime()
            DiagLog.add("play", "no external output (USB DAC / headphones / Bluetooth) — asking whether to use the phone speaker")
            return idle("No output device")
        }
        usb = external
        onSpeaker = external == null
        val bt = UsbAudioMonitor.isBluetooth(device)
        // OS が表せない形式（Android 12 未満の 24bit など）なら null。その場合は 32bit float で OS に渡す
        val wanted = fmt.toAudioFormat()
        val fx = enhancer

        // DAC 直結（BIT_PERFECT）は Android 14 から
        val fast = track.podcast && _state.value.podSpeed != 1f // 速さを変えるのは OS のミキサーなので、直結にはしない
        val bitPerfect = if (Build.VERSION.SDK_INT >= 34 && wanted != null && !fast) try {
            audioManager.getSupportedMixerAttributes(device).filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
        } catch (_: Exception) { emptyList() } else emptyList()
        // 加工なし（音量 0 dB・処理すべてオフ）：デコーダー出力と同じ形式を最優先。無ければ値が変わらない広い形式。
        // 加工あり：同じレート・ch で一番精度の高い形式（24bit > 32bit > float > 16bit）
        val plain = fx == null || fx.isIdentity(player.gain)
        val pref = listOf(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        val sameRate = if (wanted == null) emptyList() else bitPerfect
            .filter { it.format.sampleRate == wanted.sampleRate && it.format.channelMask == wanted.channelMask && it.format.encoding in pref }
            .sortedBy { pref.indexOf(it.format.encoding) }
        val match = if (wanted == null || bitPerfect.isEmpty()) null
        else if (plain) bitPerfect.firstOrNull { sameFormat(it.format, wanted) }
            ?: sameRate.firstOrNull { PcmCodec.lossless(fmt, PcmFormat(it.format.encoding, fmt.sampleRate, fmt.channels)) }
            ?: sameRate.firstOrNull()
        else sameRate.firstOrNull()

        var direct = false
        if (match != null) {
            direct = requestedMixer == match || Build.VERSION.SDK_INT >= 34 && try {
                audioManager.setPreferredMixerAttributes(mediaAttributes, device, match)
            } catch (e: Exception) {
                addMessage("Failed to set DAC direct: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
            requestedMixer = if (direct) match else null
        }
        val floatFmt = PcmFormat(AudioFormat.ENCODING_PCM_FLOAT, fmt.sampleRate, fmt.channels)
        val outFmt = when {
            direct -> PcmFormat(match!!.format.encoding, fmt.sampleRate, fmt.channels)
            // OS 経由は float で渡す（16/24bit の値はそのまま表せ、再生中に音量を下げても余裕がある）。
            // float で表しきれない 32bit 整数の曲を加工なしで流すときだけ、元の形式のまま
            plain && wanted != null && !PcmCodec.lossless(fmt, floatFmt) -> fmt
            fx == null && wanted != null -> fmt
            else -> floatFmt
        }
        val trackFormat = if (direct) match!!.format else outFmt.toAudioFormat()
            ?: return idle("Unsupported format").also { addMessage("This format (${fmt.describe()}) cannot be played.", banner = true) }
        if (carAuto) noteRoute("Playing through Android Auto.") else if (onSpeaker) {
            noteRoute("No external output connected, playing on the phone speaker.")
        } else if (!direct && bt) {
            noteRoute("Bluetooth always goes through the system mixer and a wireless codec (SBC / AAC / LDAC, etc.). " +
                "The app disables system spatial audio and hands over 32-bit float without loss.")
        } else if (!direct) {
            noteRoute(
                if (bitPerfect.isEmpty()) "This DAC does not support bit-perfect output, so playback goes through the system mixer (may be resampled, e.g. to 48 kHz)."
                else "No direct path matches this format (${fmt.describe()}), so playback goes through the system mixer."
            )
        }

        dropNext()
        positionBaseMs = startMs
        fx?.resetState()
        val attrs = if (bt && !direct) btAttributes else mediaAttributes
        btOut = bt
        DiagLog.add("play", "start at ${startMs / 1000}s · ${track.ext.ifEmpty { "?" }} ($decoderName) ${fmt.describe()} → ${describeAudioFormat(trackFormat)} · device ${UsbAudioMonitor.short(device)} · " +
            "${if (direct) "direct" else "system mixer"} · bit-exact=${plain && PcmCodec.lossless(fmt, outFmt)} · app volume ${"%.1f".format(_state.value.volumeDb)} dB (loudness comp. ${if (_state.value.loudComp) "bass +" + "%.1f".format(minOf(-_state.value.volumeDb * 0.3f, 12f).coerceAtLeast(0f) + 0f) + " dB" else "off"}) · band=${_state.value.bandOpt} level=${_state.value.normalize} crossfeed=${_state.value.crossfeed} tone=${_state.value.tone.parts().ifEmpty { listOf("off") }.joinToString("/")} · remote=${track.isRemote} · background: themeCheck=${ThemeSongs.busy} cover=${CoverJob.busy} cd=${RipService.driveBusy}")
        val hold = resumePaused || !requestFocus()
        // Bluetooth は 0.5 秒分ためてから送る（電波の混雑・他の処理で書き込みが遅れても途切れにくく）
        if (!player.start({ takeHeld(track.uri, startMs) ?: PcmSources.open(ctx, track.uri, startMs) }, fmt, attrs, trackFormat, device, fx, outFmt, bufferMs = if (bt && !direct || carAuto) 500 else 0, prefer = !carAuto)) {
            stop(clearFor = device)
            audioManager.abandonAudioFocusRequest(focusRequest)
            return
        }
        if (fast) player.setSpeed(_state.value.podSpeed)
        if (hold) player.pause()
        PlaybackService.start(app) // 通知・ロック画面の操作とバックグラウンド再生
        preAnalyzeNext()
        _state.update {
            it.copy(
                playState = if (hold) PlayState.PAUSED else PlayState.PLAYING,
                positionMs = startMs,
                seekMark = SystemClock.elapsedRealtime(),
                route = if (direct) "${if (bt) "BT" else "DAC"} direct ${bitsLabel(trackFormat.encoding)} / ${khz(trackFormat.sampleRate)}"
                    else if (bt) "Bluetooth (via system)" else if (carAuto) "Android Auto" else if (onSpeaker) "Phone speaker" else "Via system mixer",
                routeOk = direct,
            )
        }
        positionJob?.cancel()
        positionJob = scope.launch {
            var tick = 0; var latLogged = 0
            // 止まりの見張り：再生中なのに位置が 10 秒進まなければ、音が止まったとみなして立て直す
            var lastPos = -1L; var still = 0
            while (true) {
                if (adoptIfCrossed()) return@launch
                val exact = (enhancer?.isIdentity(player.gain) ?: (player.gain == 1f)) && PcmCodec.lossless(fmt, outFmt)
                _state.update { it.copy(positionMs = positionBaseMs + player.positionMs(), outputLatencyMs = player.outputLatencyMs(), bitExact = exact) }
                // 出力の遅れは曲の始めに 1 回だけ記録（約 5 秒後）
                if (latLogged == 20 && _state.value.playState == PlayState.PLAYING) DiagLog.add("lyrics", "output latency ${_state.value.outputLatencyMs} ms")
                latLogged++
                val st = _state.value
                if (st.playState == PlayState.PLAYING) {
                    if (st.positionMs == lastPos) still++ else { still = 0; lastPos = st.positionMs }
                    if (still >= 40) { still = 0; onStall(st.current ?: track, st.positionMs, st.durationMs); return@launch }
                    prepareNext(st)
                } else { still = 0; lastPos = st.positionMs }
                // ポッドキャストは 5 秒ごとに再生位置を記録（途中でやめても続きから聴ける）
                if (track.podcast && ++tick % 20 == 0 && _state.value.playState == PlayState.PLAYING) {
                    Podcasts.savePosition(track.uri.toString(), _state.value.positionMs)
                }
                delay(250)
            }
        }
    }

    /** close 前に必要な情報だけ写しておく。 */
    // 下見で開いたデコーダーを再生に使い回す（開き直しの時間・ネットの再接続を省く）
    private var heldSource: PcmSource? = null
    private var heldKey: Pair<android.net.Uri, Long>? = null
    private fun hold(uri: android.net.Uri, startMs: Long, src: PcmSource) = synchronized(this) { heldSource?.let { runCatching { it.close() } }; heldSource = src; heldKey = uri to startMs }
    private fun takeHeld(uri: android.net.Uri, startMs: Long): PcmSource? = synchronized(this) {
        val s = heldSource?.takeIf { heldKey == (uri to startMs) }
        if (s != null) { heldSource = null; heldKey = null }
        s
    }
    private fun dropHeld() = synchronized(this) { heldSource?.let { runCatching { it.close() } }; heldSource = null; heldKey = null }

    private class Probe(s: PcmSource) {
        val source = s.source
        val output = s.output
        val decoder = s.decoderName
    }

    fun stop() {
        stop(clearFor = usb)
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    private fun stop(clearFor: AudioDeviceInfo?) {
        // ポッドキャストを途中でやめたら位置を記録（曲送り・停止・別の曲の再生）
        _state.value.let { s ->
            val t = s.current
            if (t != null && t.podcast && t.uri != finishedUri && (s.playState == PlayState.PLAYING || s.playState == PlayState.PAUSED)) {
                Podcasts.savePosition(t.uri.toString(), s.positionMs)
            }
        }
        finishedUri = null
        loadJob?.cancel() // 読み込み中に止めたら、あとから鳴り出さないように（版195）
        dropHeld(); dropNext()
        renderer?.let { r -> if (isActive() || _state.value.playState == PlayState.LOADING) scope.launch(castIo) { runCatching { Renderers.stop(r) } } }
        onSpeaker = false
        btOut = false
        lost = null; lostJob?.cancel(); noisyJob?.cancel()
        positionJob?.cancel()
        player.stop()
        pausedByFocus = false
        if (clearFor != null && requestedMixer != null) {
            if (Build.VERSION.SDK_INT >= 34) try { audioManager.clearPreferredMixerAttributes(mediaAttributes, clearFor) } catch (_: Exception) {}
        }
        requestedMixer = null
        _state.update { it.copy(playState = PlayState.IDLE, bitExact = null) }
    }

    // ---------- AV アンプ等（DLNA レンダラー）への送出 ----------

    /** 再生機器を探す。見つかったものから順に一覧へ足す（前回のアンプはすぐ出る）。 */
    /** 同じ Wi-Fi の機器と通信する許可（Android 17+）。無ければ画面に許可の確認を出させて false。 */
    fun ensureLocalNetwork(): Boolean {
        if (LocalNet.granted(ctx)) return true
        _state.update { it.copy(askLocalNetwork = true) }
        return false
    }

    fun localNetworkAsked() = _state.update { it.copy(askLocalNetwork = false) }

    fun discoverRenderers() {
        if (_state.value.castSearching) return
        if (!ensureLocalNetwork()) return
        _state.update { it.copy(castSearching = true) }
        val add = { r: DlnaRenderer ->
            scope.launch { _state.update { s -> if (s.renderers.any { it.avTransport == r.avTransport }) s else s.copy(renderers = s.renderers + r) } }
            Unit
        }
        scope.launch(Dispatchers.IO) {
            Lan.findHomeNetwork(ctx)
            prefs.getString("castLocation", null)?.let { loc -> runCatching { Renderers.describe(loc) }.onFailure { DiagLog.add("cast", "last player not reachable ($loc): $it") }.getOrNull()?.let(add) }
        }
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { Renderers.discover(ctx, onFound = add) } }
            _state.update { it.copy(castSearching = false, castSearched = true) }
        }
    }

    /** 出力先を切り替える（null = このスマホ）。再生中なら今の位置から新しい出力先で続ける。 */
    // ---- アンプの音量（UPnP RenderingControl）----
    private var ampCaps: AmpCaps? = null
    private var ampCapsFor: String? = null
    private var ampSetJob: Job? = null

    /** アンプの音量・消音の状態を読み直す（初回はアンプの説明 XML から音量の範囲と使える命令も読む）。 */
    private suspend fun ampRefresh(r: DlnaRenderer) {
        val a = withContext(castIo) {
            runCatching {
                if (ampCapsFor != r.avTransport) {
                    ampCaps = Renderers.ampCaps(r); ampCapsFor = r.avTransport
                    DiagLog.add("cast", "amp volume control (${r.model.ifBlank { r.name }}): " + (ampCaps?.let { "0–${it.max}${if (it.hasDb) ", dB readout" else ""}${if (it.canMute) ", mute" else ""}${if (!it.canSet) ", read-only" else ""}" } ?: "not offered by this device"))
                }
                val c = ampCaps ?: return@runCatching null
                AmpState(Renderers.getVolume(r), c.max, if (c.hasDb) Renderers.getVolumeDb(r) else null,
                    if (c.canMute) runCatching { Renderers.getMute(r) }.getOrDefault(false) else false, c.canMute, c.canSet)
            }.getOrNull()
        }
        if (renderer?.avTransport == r.avTransport && ampSetJob?.isActive != true) _state.update { it.copy(amp = a) }
    }

    /**
     * アンプの音量を変える。急な大音量を防ぐため、1 回の操作で上げられるのは範囲の 15% まで（下げるのは制限なし）。
     * 続けて操作したときは最後の値だけを送る。
     */
    fun ampSetVolume(target: Int) {
        val r = renderer ?: return
        val a = _state.value.amp ?: return
        if (!a.canSet) return
        val jump = maxOf(2, a.max * 15 / 100)
        val v = target.coerceIn(0, a.max).let { if (it > a.volume + jump) a.volume + jump else it }
        if (v == a.volume && !a.mute) return
        _state.update { it.copy(amp = a.copy(volume = v)) }
        ampSetJob?.cancel()
        ampSetJob = scope.launch(castIo) {
            val err = runCatching { Renderers.setVolume(r, v); if (a.mute && a.canMute) Renderers.setMute(r, false) }.exceptionOrNull()
            if (err != null) addMessage("${r.name}: could not change the volume (${err.message})", banner = true)
            val db = if (ampCaps?.hasDb == true) Renderers.getVolumeDb(r) else null
            DiagLog.add("cast", "amp volume → $v/${a.max}" + (db?.let { " (%.1f dB)".format(it) } ?: ""))
            _state.update { s -> s.copy(amp = s.amp?.let { m -> m.copy(volume = v, db = db ?: m.db, mute = if (a.canMute) false else m.mute) }) }
        }
    }

    /** 音量ボタン用：1 段（範囲の 2%、最低 1）上げ下げ。 */
    fun ampStep(dir: Int) { val a = _state.value.amp ?: return; ampSetVolume(a.volume + dir * maxOf(1, a.max / 50)) }

    fun ampToggleMute() {
        val r = renderer ?: return
        val a = _state.value.amp ?: return
        if (!a.canMute) return
        _state.update { it.copy(amp = a.copy(mute = !a.mute)) }
        scope.launch(castIo) {
            runCatching { Renderers.setMute(r, !a.mute) }.onFailure { addMessage("${r.name}: could not change mute (${it.message})", banner = true) }
            DiagLog.add("cast", "amp mute → ${!a.mute}")
        }
    }

    /** 出力先を Bluetooth 機器にする（null＝このスマホの自動選択：USB DAC > 有線 > Bluetooth）。 */
    fun selectBluetooth(name: String?) {
        if (_state.value.castName != null) selectRenderer(null)
        monitor.chosenBluetooth = name
        _state.update { it.copy(btChosen = name) }
        monitor.refresh()
    }

    fun selectRenderer(r: DlnaRenderer?) {
        if (r?.avTransport == renderer?.avTransport) return
        val s = _state.value
        val wasActive = isActive() || s.playState == PlayState.LOADING
        stop()
        renderer = r
        r?.let { prefs.edit().putString("castLocation", it.location).apply() }
        _state.update { it.copy(castName = r?.name, amp = null) }
        if (r != null) scope.launch { ampRefresh(r) }
        // 再生中なら新しい出力先で続きから。一時停止中は鳴らさず、位置だけ残す（再生ボタンで新しい出力先から続く）
        if (wasActive && s.current != null) {
            if (s.playState == PlayState.PAUSED) _state.update { it.copy(positionMs = s.positionMs) } else playIndex(s.index, s.positionMs)
        }
    }

    private suspend fun castStart(r: DlnaRenderer, track: Track, startMs: Long, attempt: Int = 0) {
        // 「次へ」を続けて押したとき、途中の曲をアンプへ次々に送らない（アンプが読み込み直しを繰り返して途切れる）。最後に選んだ曲だけ送る
        if (attempt == 0) delay(300)
        if (attempt == 0) scope.launch { loadArt(track) }
        LocalServer.log = { m -> scope.launch { addMessage(m) } }
        val mime = withContext(castIo) {
            runCatching {
                // 形式はファイルの中身で判定（Android の登録情報や拡張子は誤っていることがある）
                val head = castHead(track)
                val m = head?.let(Renderers::sniffMime) ?: Renderers.mimeOf(track, if (track.isRemote) null else ctx.contentResolver.getType(track.uri))
                // アンプが受け付ける形式の表記に合わせる（古い機器は表記違いを拒否する）
                val sinks = runCatching { Renderers.sinkProtocols(r) }.getOrDefault(emptyList())
                // シーク非対応のアンプで途中から始めるときは、その位置からデコードした WAV で送る
                // 古い版のこのアプリで取り込んだ FLAC（32bit で復号できない係数を含むことがある）は、最初から WAV で送る（待ち時間なし）
                val oldOwnFlac = isOldOwnFlac(head)
                // 音色（カセット等）を使うときは、スマホで音色をかけた WAV で送る
                // （終わりのない生放送は長さが決まらず WAV にできないので、元のまま送る）
                val toneOn = !_state.value.tone.isFlat && !track.live
                LocalServer.castTone = _state.value.tone
                val forcePcm = (startMs > 0 && castNoSeek?.avTransport == r.avTransport) || castRetryPcm == track.uri || oldOwnFlac || toneOn
                var f = if (forcePcm) null else Renderers.chooseFormat(sinks, m)
                var pcm = false
                if (f == null) {
                    // アンプが非対応の形式：スマホでデコードして WAV で送る
                    val w = Renderers.chooseFormat(sinks, "audio/wav")
                        ?: throw java.io.IOException("this amp accepts neither $m nor WAV (supported: " +
                            sinks.mapNotNull { it.split(':').getOrNull(2) }.distinct().joinToString(", ") + ")")
                    f = w.copy(protocolInfo = w.protocolInfo.replace("DLNA.ORG_OP=01", "DLNA.ORG_OP=00"), dlnaFeatures = w.dlnaFeatures.replace("DLNA.ORG_OP=01", "DLNA.ORG_OP=00"))
                    pcm = true
                }
                val ff: CastFormat = f!!
                scope.launch { addMessage("File is $m. Sending to ${r.name} as ${ff.protocolInfo}" + (if (toneOn) " (decoded on the phone with the character applied)" else if (forcePcm) " (decoded on the phone to start mid-track)" else if (pcm) " (decoded on the phone, amp doesn’t support $m)" else "") + if (sinks.isEmpty()) " (amp did not report formats)" else "") }
                castPcm = pcm; castToneOn = toneOn && pcm; castBaseMs = if (pcm) startMs else 0
                // 端末内の曲はこのアプリが LAN 内で配信し、アンプに取りに来てもらう。ネットワーク上の曲は元の URL をそのまま渡す
                val url = when {
                    pcm -> {
                        val dur = track.durationMs.takeIf { it > 0 } ?: PcmSources.open(ctx, track.uri).use { it.source.durationMs }
                        LocalServer.urlForPcm(ctx, track.uri, ff, startMs, dur, tone = toneOn)
                    }
                    // ポッドキャスト等（https・配信元の多段リダイレクト）はアプリが中継して LAN 内の http で渡す。
                    // 家庭内の DLNA サーバーの曲はアンプに直接取りに行ってもらう
                    track.isRemote && (track.podcast || track.uri.scheme == "https") ->
                        LocalServer.urlForRemote(ctx, track.uri.toString(), ff, track.uri.lastPathSegment?.substringAfterLast('.', "")?.take(4) ?: "")
                    track.isRemote -> track.uri.toString()
                    else -> LocalServer.urlFor(ctx, track.uri, ff, track.ext)
                }
                kotlin.coroutines.coroutineContext.ensureActive() // 別の曲が選ばれていたら送らない
                if (runCatching { Renderers.state(r) }.getOrNull().let { it == "PLAYING" || it == "PAUSED_PLAYBACK" }) runCatching { Renderers.stop(r) }
                kotlin.coroutines.coroutineContext.ensureActive()
                // 先に知らせてあった次の曲は取り消す（曲を選び直したとき、古い次の曲が続けて鳴らないように）
                if (castNext != null) { castNext = null; runCatching { Renderers.setNextUri(r, "", null, null) } }
                castSetAt = SystemClock.elapsedRealtime()
                Renderers.setUri(r, url, track, ff)
                // すぐ再生を指示（多くの機器はこのまま読み込みを始める）。準備中で断られたときだけ待って再指示
                if (runCatching { Renderers.play(r) }.isFailure) {
                    for (i in 0 until 16) { if (runCatching { Renderers.state(r) }.getOrNull() != "TRANSITIONING") break; Thread.sleep(250) }
                    Renderers.play(r)
                }
                ff.mime
            }
        }.getOrElse { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
            // アンプがネットワーク待機から起きる途中はつながらないことがある：少し待って 3 回まで送り直す
            val net = generateSequence(e) { it.cause }.any { it is java.net.ConnectException || it is java.net.SocketTimeoutException || it is java.net.NoRouteToHostException }
            if (net && attempt < 3) {
                addMessage("${r.name}: ${e.message} — retrying (${attempt + 1}/3)")
                delay(2500L * (attempt + 1))
                return castStart(r, track, startMs, attempt + 1)
            }
            _state.update { it.copy(playState = PlayState.IDLE, route = "Cannot play on ${r.name}", routeOk = false) }
            addMessage("${r.name}: ${e.message}. The amp may not support this format or may be in standby.", banner = true)
            return
        }
        PlaybackService.start(app)
        _state.update {
            it.copy(
                playState = PlayState.PLAYING, positionMs = startMs, seekMark = SystemClock.elapsedRealtime(),
                route = if (castPcm) "${r.name} · decoded WAV" else "${r.name} · original file", routeOk = !castPcm,
                bitExact = !castToneOn,
            )
        }
        if (startMs > 0 && !castPcm) withContext(castIo) {
            // 再生が始まってからシークする（始まる前のシークを受け付けない機器が多い）
            for (i in 0 until 20) { if (runCatching { Renderers.state(r) }.getOrNull() == "PLAYING") break; delay(250) }
            runCatching { Renderers.seek(r, startMs) }
        }
        castWatch(r, track, startMs)
    }

    /** アンプの状態を 1 秒ごとに見る：位置の表示・曲の終わり・止まったときの立て直し・次の曲の先送り。 */
    private fun castWatch(r: DlnaRenderer, track: Track, startMs: Long, alreadyPlaying: Boolean = false) {
        positionJob?.cancel()
        positionJob = scope.launch {
            var sawPlaying = alreadyPlaying; var nextTried = false; var endWait = 0; var lastPos = 0L; var lastDur = 0L; var tick = 0; var waited = 0; var lastTs = ""
            var playedSec = 0          // アンプが「再生中」だった秒数（アンプが位置を返さない機種でも曲の終わりを判断できるように）
            var still = 0; var prevAmpPos = -1L
            // 曲の長さ：端末が知っている長さを優先（WAV で送るとアンプが長さを返さない機種がある）
            fun dur(): Long = track.durationMs.takeIf { it > 0 } ?: (if (lastDur > 0) castBaseMs + lastDur else 0L)
            fun pos(): Long = maxOf(castBaseMs + lastPos, startMs + playedSec * 1000L)
            fun nearEnd(): Boolean { val d = dur(); return d > 0 && pos() >= d - 8_000 }
            /** 途中で止まった：1 回だけその位置から再開、2 回目は（終わり近くなら次へ、そうでなければ一時停止） */
            fun recover(why: String): Boolean {
                if (nearEnd()) { addMessage("${r.name}: $why near the end — next song"); advanceAfterEnd(); return true }
                if (castRecovered != track.uri) {
                    castRecovered = track.uri
                    addMessage("${r.name}: $why at ${pos() / 1000}s — resuming from there")
                    playIndex(_state.value.index, pos()); return true
                }
                return false
            }
            var ampTick = 0
            val began = SystemClock.elapsedRealtime(); val mark = _state.value.seekMark
            while (true) {
                delay(1000)
                // アンプ側（リモコン・本体のつまみ）で音量を変えたときも画面に合わせる
                if (++ampTick % 3 == 0) ampRefresh(r)
                val st = withContext(castIo) { runCatching { Renderers.state(r) to Renderers.positionInfo(r) }.getOrNull() } ?: continue
                val (ts, pd0) = st
                // 曲を替えた直後、アンプが前の曲の位置を返すことがある（「113 秒聴いた」と誤って記録されていた）：始めてからの時間より先の位置は使わない（版190）
                val since = SystemClock.elapsedRealtime() - began
                val old = !alreadyPlaying && (castPcm || startMs == 0L) && since < 10_000 && _state.value.seekMark == mark && pd0.first > since + 3_000
                val pd = if (old) pd0.copy(first = 0L) else pd0
                if (ts != lastTs) { addMessage("${r.name}: $ts"); lastTs = ts }
                // 先に知らせたあとでキューが変わった：取り消して知らせ直す（版194）
                castNext?.let { n ->
                    if (pd.third != n.url && !pd.third.endsWith(n.url.substringAfterLast('/')) && _state.value.let { it.queue.getOrNull(it.index + 1)?.uri != n.uri || it.repeat == Repeat.ONE }) {
                        castNext = null; nextTried = false
                        withContext(castIo) { runCatching { Renderers.setNextUri(r, "", null, null) } }
                    }
                }
                // アンプが先に知らせた次の曲へ自分で進んだ：送り直さず、表示だけ次の曲にする
                castNext?.let { n ->
                    if (pd.third.isNotEmpty() && (pd.third == n.url || pd.third.endsWith(n.url.substringAfterLast('/')))) {
                        castNext = null
                        val q = _state.value.queue // 同じ曲が2回入っているとき、前の方へ戻らないように今の曲より後ろを先に探す
                        val i = (_state.value.index + 1..q.lastIndex).firstOrNull { q[it].uri == n.uri } ?: q.indexOfFirst { it.uri == n.uri }
                        if (i >= 0) castAdopt(r, i) else advanceAfterEnd()
                        return@launch
                    }
                }
                // 再生が始まらない
                if (!sawPlaying && ts != "PLAYING") {
                    waited++
                    if (waited == 3 && ts == "STOPPED") withContext(castIo) { runCatching { Renderers.play(r) } }
                    // アンプがファイルを取りに来たか（来ていれば読み込み中なので、もう少し待つ）
                    val fetched = LocalServer.lastRequestAt > castSetAt || track.isRemote && !track.podcast && track.uri.scheme != "https"
                    // 元のファイルで始まらない：一度だけ WAV で送り直す。取りに来ていないなら 6 秒、来ているなら 15 秒待ってから
                    if (((waited == 6 && !fetched) || waited == 15) && !castPcm && castRetryPcm != track.uri) {
                        addMessage("${r.name} did not start with the original file (state: $ts${if (fetched) ", file was requested" else ", file never requested"}). Resending as decoded WAV.")
                        castRetryPcm = track.uri
                        playIndex(_state.value.index, startMs)
                        return@launch
                    }
                    // 取りに来たのに「メディアなし」「停止」のまま：アンプが読み込みに失敗した。1 回だけ送り直す
                    if (waited == 5 && fetched && (ts == "NO_MEDIA_PRESENT" || ts == "STOPPED") && castResent != track.uri) {
                        castResent = track.uri
                        addMessage("${r.name} fetched the file but did not start (state: $ts). Sending it again.")
                        playIndex(_state.value.index, startMs)
                        return@launch
                    }
                    if (waited == 20) {
                        addMessage("${r.name} did not start playing (state: $ts). If the log has no “Amp requested” line, the amp never fetched the file.", banner = true)
                        _state.update { it.copy(playState = PlayState.PAUSED) }
                    }
                }
                if (ts == "PLAYING") {
                    sawPlaying = true; playedSec++
                    // 終わりの 20 秒前に、次の曲をアンプへ先に知らせる（曲間の 1〜2 秒の無音をなくす）
                    if (!nextTried && dur() > 30_000 && pos() >= dur() - 20_000) { nextTried = true; castQueueNext(r, track) }
                    if (pd.first > 0) lastPos = pd.first
                    if (pd.second > 0) lastDur = pd.second
                    // 位置が進まない（音が止まった）・曲の長さを過ぎても終わらない → 立て直す
                    if (pd.first == prevAmpPos && pd.first > 0) still++ else still = 0
                    prevAmpPos = pd.first
                    val d = dur()
                    if (still >= 12 || (d > 0 && startMs + playedSec * 1000L > d + 10_000)) {
                        if (recover(if (still >= 12) "playback stalled" else "did not finish")) return@launch
                        advanceAfterEnd(); return@launch
                    }
                }
                if (sawPlaying && (ts == "STOPPED" || ts == "NO_MEDIA_PRESENT") && _state.value.playState == PlayState.PLAYING) {
                    // アンプが止まった：曲の終わりなら次へ。途中なら 1 回だけ再開（2 回目はアンプ側で止めたとみなす）
                    if (nearEnd()) {
                        // 次の曲を知らせてあるなら、アンプが切り替える間の「停止」を数秒待つ
                        if (castNext != null && ++endWait < 4) continue
                        advanceAfterEnd(); return@launch
                    }
                    if (recover("stopped")) return@launch
                    _state.update { it.copy(playState = PlayState.PAUSED) } // アンプ側で止められた
                    continue
                }
                _state.update {
                    it.copy(
                        positionMs = if (ts == "PLAYING" || ts == "PAUSED_PLAYBACK") (if (pd.first > 0) castBaseMs + pd.first else pos()) else it.positionMs,
                        durationMs = if (pd.second > 0 && !castPcm) pd.second else it.durationMs,
                        playState = when (ts) { "PLAYING" -> PlayState.PLAYING; "PAUSED_PLAYBACK" -> PlayState.PAUSED; else -> it.playState },
                    )
                }
                if (track.podcast && ++tick % 5 == 0 && ts == "PLAYING") Podcasts.savePosition(track.uri.toString(), pos())
            }
        }
    }

    private fun castHead(track: Track): ByteArray? = runCatching {
        if (track.isRemote) LocalServer.openRemote(track.uri.toString(), "bytes=0-63").let { c ->
            try { c.inputStream.use { inp -> ByteArray(64).let { b -> b.copyOf(inp.read(b).coerceAtLeast(0)) } } } finally { c.disconnect() }
        } else ctx.contentResolver.openInputStream(track.uri)?.use { inp -> ByteArray(256).let { b -> b.copyOf(inp.read(b).coerceAtLeast(0)) } }
    }.getOrNull()

    private fun isOldOwnFlac(head: ByteArray?) =
        head?.let { h -> val t = String(h, Charsets.ISO_8859_1); t.startsWith("fLaC") && t.contains("Tokan Player") && !t.contains(FlacEncoder.VENDOR) } == true

    /**
     * 次の曲を SetNextAVTransportURI で先に知らせる。元のファイルのまま送れる曲だけ（WAV に変換して送る曲・音色あり・
     * 生放送・ポッドキャスト・一曲リピート・最後の曲は、これまでどおり曲が終わってから送る）。非対応のアンプは覚えて以後試さない。
     */
    private fun castQueueNext(r: DlnaRenderer, track: Track) {
        val s = _state.value
        if (r.avTransport in castNoNext || s.repeat == Repeat.ONE || sleepDue(30_000) || s.index >= s.queue.lastIndex || s.current?.uri != track.uri) return
        val nt = s.queue[s.index + 1]
        if (nt.live || nt.podcast || !s.tone.isFlat || castRetryPcm == nt.uri || castNoSeek?.avTransport == r.avTransport && startFor(s.index + 1) > 0) return
        if (nt.isRemote && nt.uri.scheme == "https") return
        scope.launch(castIo) {
            runCatching {
                val head = castHead(nt)
                if (isOldOwnFlac(head)) return@runCatching
                val m = head?.let(Renderers::sniffMime) ?: Renderers.mimeOf(nt, if (nt.isRemote) null else ctx.contentResolver.getType(nt.uri))
                val f = Renderers.chooseFormat(runCatching { Renderers.sinkProtocols(r) }.getOrDefault(emptyList()), m) ?: return@runCatching
                val url = if (nt.isRemote) nt.uri.toString() else LocalServer.urlFor(ctx, nt.uri, f, nt.ext)
                if (_state.value.current?.uri != track.uri) return@runCatching // その間に曲が変わった
                Renderers.setNextUri(r, url, nt, f)
                castNext = CastNext(nt.uri, url)
                DiagLog.add("cast", "next song sent ahead: ${nt.displayTitle}")
            }.onFailure { e ->
                castNoNext += r.avTransport
                addMessage("${r.name} does not accept the next song in advance (${e.message}). Songs will change the usual way.")
            }
        }
    }

    /** アンプが自分で次の曲へ進んだ：表示と記録だけ次の曲にして、見張りを続ける。 */
    private fun castAdopt(r: DlnaRenderer, i: Int) {
        if (sleepDue()) return advanceAfterEnd()
        val track = _state.value.queue[i]
        addMessage("${r.name}: moved on to the next song without a gap")
        castPcm = false; castToneOn = false; castBaseMs = 0; castSetAt = SystemClock.elapsedRealtime(); castRecovered = null
        beginSong(track, 0)
        _state.update {
            it.copy(index = i, playState = PlayState.PLAYING, positionMs = 0, durationMs = maxOf(0, track.durationMs), seekMark = SystemClock.elapsedRealtime(),
                banner = null)
        }
        scope.launch { loadArt(track) }
        castWatch(r, track, 0, alreadyPlaying = true)
    }

    // ---------- スピーカー再生の確認 ----------

    private fun speakerDevice(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    /** 「スピーカーで再生」を了承：今の曲をそのまま鳴らす。 */
    fun allowSpeaker() {
        speakerOk = true
        val s = _state.value
        _state.update { it.copy(askSpeaker = false) }
        if (s.current != null) playIndex(s.index, s.positionMs)
    }

    fun declineSpeaker() = _state.update { it.copy(askSpeaker = false) }

    // ---------- オーディオフォーカス（他のアプリが鳴らし始めたら一時停止）----------

    private var pausedByFocus = false
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttributes)
            .setOnAudioFocusChangeListener({ change ->
                DiagLog.add("focus", when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> "lost (another app took audio) → pause"
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "lost for a moment (call / notification) → pause"
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "lost briefly (can duck) → pause"
                    AudioManager.AUDIOFOCUS_GAIN -> "regained" + if (pausedByFocus) " → resume" else ""
                    else -> "change $change"
                } + " · state=${_state.value.playState}")
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> { pausedByFocus = false; pause() }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        if (_state.value.playState == PlayState.PLAYING) { pausedByFocus = true; pause(byFocus = true) }
                    AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) { pausedByFocus = false; resume() }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            .build()
    }

    /** 音を出す権利を OS に求める。通話中・着信中で断られたら false（電話の声に音楽を重ねない。版193）。 */
    private fun requestFocus(): Boolean {
        val ok = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        val calling = !ok && audioManager.mode != AudioManager.MODE_NORMAL
        if (!ok) DiagLog.add("focus", "request refused · audio mode ${audioManager.mode}" + if (calling) " (call) → stay paused" else "")
        return !calling
    }

    // ---------- 補助 ----------

    fun consumeToast() = _state.update { it.copy(toast = null) }
    fun notify(m: String) = _state.update { it.copy(toast = m) }
    fun dismissBanner() = _state.update { it.copy(banner = null) }

    /** 出力経路の説明。曲ごとに同じ文を記録しない（版193）。 */
    private var lastRouteNote = ""
    private fun noteRoute(m: String) { if (m != lastRouteNote) { lastRouteNote = m; addMessage(m) } }

    private fun addMessage(m: String, banner: Boolean = false) {
        DiagLog.add(if (banner) "error" else "play", m)
        if (banner) _state.update { it.copy(banner = m) }
    }

    private fun khz(rate: Int): String {
        val k = rate / 1000.0
        return if (k % 1.0 == 0.0) "${k.toInt()}kHz" else "${"%.1f".format(k)}kHz"
    }

    private fun bitsLabel(enc: Int) = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "16bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24bit"
        AudioFormat.ENCODING_PCM_32BIT -> "32bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "32bit float"
        else -> encodingName(enc)
    }

    private fun sameFormat(a: AudioFormat, b: AudioFormat) =
        a.encoding == b.encoding && a.sampleRate == b.sampleRate && a.channelMask == b.channelMask

    private fun deviceInfoText() =
        "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
}

fun describeAudioFormat(f: AudioFormat): String {
    val ch = when (f.channelMask) {
        AudioFormat.CHANNEL_OUT_MONO -> "Mono"
        AudioFormat.CHANNEL_OUT_STEREO -> "Stereo"
        else -> "${f.channelCount}ch"
    }
    return "${encodingName(f.encoding)} / ${f.sampleRate} Hz / $ch"
}
