package jp.tokan.bitperfect

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/**
 * PcmSource の出力を AudioTrack に書き込む。リサンプル・ch 変換はせず、setVolume() も呼ばない。
 * 加工なし（Enhancer.isIdentity）で出力形式がデコーダーと同じ間は、デコーダーのバイトをそのまま書く。
 * 加工があるとき・形式を広げるときだけ float を経由する（ディザは値を変えたときの 16bit 出力だけ）。
 */
class PcmPlayer(private val listener: Listener) {
    interface Listener {
        fun onRouted(device: AudioDeviceInfo?)
        fun onFinished(inexactSamples: Long)
        fun onError(message: String)
        /** 動作記録（音切れ・遅い処理など）。 */
        fun onDiag(message: String) {}
    }

    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var paused = false
    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())

    val isActive: Boolean get() = running

    /** アプリ内音量（線形）。1 = 0 dB = 無加工。 */
    @Volatile var gain: Float = 1f

    /**
     * 曲間の無音をなくす（版194）：次の曲を先に開いて渡しておくと、今の曲を書き終えたところで、同じ AudioTrack に続けて書く。
     * 出力の形式が同じ曲だけ（違えば従来どおり、鳴り終わってから開き直す）。値は変えない。
     */
    class Next(val source: PcmSource, val enhancer: Enhancer)
    private val next = java.util.concurrent.atomic.AtomicReference<Next?>(null)
    /** 次の曲を渡す（null＝取り消し）。前に渡した分がまだ使われていなければ閉じる。 */
    fun setNext(n: Next?) { next.getAndSet(n)?.let { runCatching { it.source.close() } } }

    @Volatile private var baseFrames = 0L          // いま聞こえている曲の先頭（AudioTrack の通し番号）
    @Volatile private var crossAt = -1L            // 次の曲を書き始めた所。ここまで鳴ったら表示を次の曲へ
    @Volatile private var crossTo: Next? = null
    /** 次の曲が聞こえ始めたら、その曲を一度だけ返す（位置はその曲の頭からになる）。 */
    fun crossed(): Next? {
        val c = crossAt
        if (c < 0 || head() < c) return null
        baseFrames = c
        return crossTo.also { crossTo = null; crossAt = -1 }
    }

    private var wraps = 0L; private var lastRaw = 0L
    /** 再生したフレームの通し番号（playbackHeadPosition は 32bit で一周するので、続きを数える）。 */
    private fun head(t: AudioTrack? = track): Long = synchronized(next) {
        val raw = (t ?: return 0).playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (raw < lastRaw - 0x80000000L) wraps += 0x100000000L
        lastRaw = raw
        wraps + raw
    }

    /** 再生の速さ（ポッドキャスト用。声の高さは変えない）。 */
    fun setSpeed(v: Float) {
        val t = track ?: return
        runCatching { t.playbackParams = android.media.PlaybackParams().allowDefaults().setPitch(1f).setSpeed(v) }
            .onFailure { listener.onDiag("playback speed $v was refused: ${it.message}") }
    }

    /** AudioTrack を作れなかった場合は false（理由は listener.onError へ）。 */
    fun start(
        openSource: () -> PcmSource,
        expected: PcmFormat,
        attributes: AudioAttributes,
        format: AudioFormat,
        device: AudioDeviceInfo,
        enhancer: Enhancer? = null,
        outFormat: PcmFormat = expected,
        bufferMs: Int = 0,
        prefer: Boolean = true, // false＝出力先を指定しない（Android Auto。指定すると車へ流れない）
    ): Boolean {
        stop()
        val frame = outFormat.frameBytes
        val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
        if (minBuf <= 0) {
            listener.onError("AudioTrack does not accept this output format (getMinBufferSize=$minBuf)")
            return false
        }
        // Bluetooth（OS 経由）は電波の混雑や他の処理で書き込みが遅れやすいので、余裕を持たせる（bufferMs）
        val wantBytes = maxOf(minBuf * 4, (format.sampleRate.toLong() * frame * bufferMs / 1000).toInt())
        val bufBytes = (wantBytes / frame) * frame
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufBytes)
                .build()
        } catch (e: Exception) {
            listener.onError("Failed to create AudioTrack: ${e.message}")
            return false
        }
        if (prefer) t.setPreferredDevice(device)
        // 曲を素早く送ると、止めた前の AudioTrack の「行き先なし」の知らせが後から届く（ログの routed to unknown）。今の出力のものだけ伝える（版182）
        t.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { r -> if (track === r) listener.onRouted(r.routedDevice) }, main)
        listener.onDiag("AudioTrack ${describeAudioFormat(format)} · min buffer ${minBuf / frame} frames · buffer ${bufBytes / frame} frames (${bufBytes.toLong() / frame * 1000 / format.sampleRate} ms, got ${t.bufferSizeInFrames}) · preferred device id=${device.id} ${device.productName}")
        synchronized(next) { wraps = 0; lastRaw = 0 }
        baseFrames = 0; crossAt = -1
        track = t
        running = true
        paused = false
        val frames = bufBytes / frame
        thread = Thread({ feed(openSource, expected, t, frames, enhancer, outFormat) }, "pcm-feeder").also { it.start() }
        return true
    }

    private fun feed(openSource: () -> PcmSource, expected: PcmFormat, t: AudioTrack, frames: Int, enhancer: Enhancer?, outFormat: PcmFormat) {
        var src: PcmSource? = null
        var fx = enhancer
        // 音を途切れさせないよう、裏の処理（Wikipedia の確認など）より優先して動かす
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        try {
            src = openSource()
            if (src.output != expected) {
                throw IllegalStateException("Output format changed after selection (${src.output.describe()})")
            }
            val buf = ByteArray(frames * expected.frameBytes)
            // 自動最適化モードだけ float で処理して出力形式へ詰め直す
            val fbuf = if (fx != null) FloatArray(frames * expected.channels) else null
            val obuf = if (fx != null) ByteArray(frames * outFormat.frameBytes) else buf
            var applied = gain
            val quant = Quantizer16(outFormat.channels, outFormat.sampleRate)
            val quantIn = Quantizer16(expected.channels, expected.sampleRate)
            var written = 0L // 書き込んだフレーム数（最後まで鳴り終えたかの確認用）
            // 音切れ（アンダーラン）の見張り：数秒ごとに OS の数を見て、増えていたら記録する
            var underruns = runCatching { t.underrunCount }.getOrDefault(0)
            var checkAt = android.os.SystemClock.elapsedRealtime() + 2_000
            var slowest = 0L      // この間で一番遅かった「デコード＋処理」（ミリ秒）
            val chunkMs = frames * 1000L / outFormat.sampleRate
            // 一時停止の状態で開いた（一時停止中のシーク・設定や機器の切替）ときは鳴らさない。再開は resume() が play() する
            synchronized(lock) { if (!paused) t.play() }
            while (running) {
                val t0 = android.os.SystemClock.elapsedRealtime()
                var n = src!!.read(buf)
                if (n < 0) {
                    // 今の曲を書き終えた：次の曲が用意できていれば、途切れさせずに続ける（前の切り替わりがまだ聞こえていない間は待たない）
                    val nx = if (fx != null && crossAt < 0) next.getAndSet(null) else null
                    if (nx == null) break
                    if (nx.source.output != expected) { nx.source.close(); break }
                    runCatching { src?.close() }
                    src = nx.source; fx = nx.enhancer
                    crossTo = nx; crossAt = written
                    continue
                }
                val target = gain
                var out = obuf
                if (fx != null && fbuf != null) {
                    val identity = fx.isIdentity(target)
                    if (identity && outFormat == expected) {
                        out = buf // 加工なし：デコーダーの出力をそのまま（ビットパーフェクト）
                    } else {
                        val count = PcmCodec.toFloat(buf, n, expected, fbuf)
                        if (!identity) fx.process(fbuf, count / expected.channels, target)
                        // 値を変えずに形式だけ広げる（16bit → 24bit など）ときはディザを入れない
                        n = PcmCodec.fromFloat(fbuf, count, outFormat, obuf, dither = !(identity && PcmCodec.lossless(expected, outFormat)), q = quant)
                    }
                } else if (target != 1f || applied != 1f) {
                    // 0 dB を保っている間は一切加工しない（ビットパーフェクト）
                    Gain.apply(buf, n, expected, applied, target, quantIn)
                }
                applied = target
                val took = android.os.SystemClock.elapsedRealtime() - t0
                if (took > slowest) slowest = took
                if (t0 >= checkAt) {
                    checkAt = t0 + 2_000
                    val u = runCatching { t.underrunCount }.getOrDefault(underruns)
                    if (u > underruns) {
                        val pos = (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) / outFormat.sampleRate
                        listener.onDiag("Sound dropout: underrun +${u - underruns} (total $u) at ${pos}s · slowest decode+process ${slowest} ms (buffer chunk ${chunkMs} ms) · routed to ${t.routedDevice?.let { "${it.productName} type=${it.type}" } ?: "?"}")
                        underruns = u
                    } else if (slowest > chunkMs) {
                        listener.onDiag("Slow decode+process: ${slowest} ms for a ${chunkMs} ms chunk (no dropout yet)")
                    }
                    slowest = 0
                }
                var off = 0
                while (off < n && running) {
                    // byte[] 版の write は PCM float の AudioTrack では必ず ERROR_INVALID_OPERATION(-3) になるため、
                    // どの形式でも使える ByteBuffer 版で書く（OS ミキサー経由・Bluetooth は float 出力）
                    val bb = java.nio.ByteBuffer.wrap(out, off, n - off).order(java.nio.ByteOrder.nativeOrder())
                    val w = t.write(bb, n - off, AudioTrack.WRITE_BLOCKING)
                    // ERROR_DEAD_OBJECT などは USB DAC 切断時に起こりうる
                    if (w < 0) throw IllegalStateException("AudioTrack.write error $w (output device may have been lost)")
                    if (w == 0 && !paused) Thread.sleep(5) // 出力側が受け取らない（切断の途中など）：空回りしない
                    off += w
                    written += w / outFormat.frameBytes
                    // 一時停止で write が途中で返った場合、残りは捨てずに再開を待つ
                    synchronized(lock) { while (paused && running) lock.wait() }
                }
            }
            if (running) {
                t.stop() // stop() は書き込み済みデータを最後まで再生してから止まる
                // 書き込んだ分が鳴り終わるのを待ってから次の曲へ（すぐ次へ進むと最後の一瞬が切れる）。
                // 再生位置が 1.5 秒進まなければ（出力機器が止まった等）待つのをやめる
                var last = -1L; var stuckSince = android.os.SystemClock.elapsedRealtime()
                while (running) {
                    val head = head(t)
                    if (head >= written) break
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (head != last || paused) { // 一時停止中は進まなくて当然（次の曲へ進まない）
                        last = head; stuckSince = now } else if (now - stuckSince > 1_500) break
                    Thread.sleep(20)
                }
                val inexact = src!!.inexactSamples
                main.post { listener.onFinished(inexact) }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            // stop() 後に解放済み AudioTrack へ触れた例外は利用者に見せない
            if (running) main.post { listener.onError(e.message ?: e.toString()) }
        } finally {
            try { src?.close() } catch (_: Exception) {}
        }
    }

    fun pause() {
        val t = track ?: return
        synchronized(lock) { paused = true }
        try { t.pause() } catch (_: IllegalStateException) {}
    }

    fun resume() {
        val t = track ?: return
        try { t.play() } catch (_: IllegalStateException) {}
        synchronized(lock) { paused = false; lock.notifyAll() }
    }

    /** 再生位置（ミリ秒）。AudioTrack が実際に再生したフレーム数から計算。 */
    fun positionMs(): Long {
        val t = track ?: return 0
        return (head(t) - baseFrames).coerceAtLeast(0) * 1000 / t.sampleRate
    }

    private val stamp = android.media.AudioTimestamp()
    private var latSmooth = -1.0

    /**
     * 出力の遅れ（ミリ秒）：AudioTrack が「渡した」位置（playbackHeadPosition）と、実際に耳に届いている位置
     * （AudioTimestamp：その瞬間に出ているフレーム。Bluetooth などの機器側の遅れを含む端末もある）の差。
     * 歌詞の表示を音に合わせる用。取れなければ 0。急な揺れはならす。
     */
    fun outputLatencyMs(): Long {
        val t = track ?: return 0
        return try {
            if (!t.getTimestamp(stamp)) return latSmooth.coerceAtLeast(0.0).toLong()
            val sr = t.sampleRate.toDouble()
            val presented = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * sr / 1e9
            val head = head(t).toDouble()
            val lat = ((head - presented) * 1000 / sr).coerceIn(0.0, 800.0)
            latSmooth = if (latSmooth < 0) lat else latSmooth * 0.9 + lat * 0.1
            latSmooth.toLong()
        } catch (_: Exception) { 0 }
    }

    fun routedDevice(): AudioDeviceInfo? = track?.routedDevice
    fun trackFormat(): AudioFormat? = track?.format

    fun stop() {
        running = false
        synchronized(lock) { paused = false; lock.notifyAll() }
        val t = track
        track = null
        if (t != null) try { t.pause(); t.flush() } catch (_: Exception) {}
        thread?.let { it.interrupt(); try { it.join(1000) } catch (_: InterruptedException) {} }
        thread = null
        setNext(null)
        t?.release()
    }
}
