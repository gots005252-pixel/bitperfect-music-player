package jp.tokan.bitperfect

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * WAV の data チャンクをそのまま（無加工で）AudioTrack に書き込むプレーヤー。
 * アプリ側では音量変更・リサンプル・ch変換・ディザを一切行わない。
 * setVolume() も呼ばない（呼ぶとフレームワーク側でスケーリングが入りうるため）。
 */
class PcmPlayer(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onRouted(device: AudioDeviceInfo?)
        fun onFinished()
        fun onError(message: String)
    }

    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var paused = false
    private val pauseLock = Object()
    private val main = Handler(Looper.getMainLooper())

    val isActive: Boolean get() = running

    fun start(
        uri: Uri,
        info: WavInfo,
        attributes: AudioAttributes,
        format: AudioFormat,
        preferredDevice: AudioDeviceInfo,
    ) {
        stop()
        val frameBytes = info.blockAlign
        val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
        if (minBuf <= 0) {
            listener.onError("この出力形式は AudioTrack が受け付けません（getMinBufferSize=$minBuf）")
            return
        }
        val bufBytes = (minBuf * 4 / frameBytes) * frameBytes

        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufBytes)
                .build()
        } catch (e: Exception) {
            listener.onError("AudioTrack の作成に失敗: ${e.message}")
            return
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            listener.onError("AudioTrack を初期化できませんでした")
            return
        }
        t.setPreferredDevice(preferredDevice)
        t.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { router ->
            listener.onRouted(router.routedDevice)
        }, main)
        track = t
        running = true
        paused = false

        thread = Thread({ feedLoop(uri, info, t, bufBytes) }, "pcm-feeder").also { it.start() }
    }

    private fun feedLoop(uri: Uri, info: WavInfo, t: AudioTrack, chunkBytes: Int) {
        var input: InputStream? = null
        try {
            input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("ファイルを開けません")
            skipFully(input, info.dataOffset)

            val raw = ByteArray(chunkBytes)
            // WAV も Android(ARM) もリトルエンディアンなので、バイト列をそのまま渡す
            val direct = ByteBuffer.allocateDirect(chunkBytes)
            var remaining = info.dataSize - (info.dataSize % info.blockAlign)
            t.play()

            while (running && remaining > 0) {
                synchronized(pauseLock) {
                    while (paused && running) pauseLock.wait()
                }
                if (!running) break
                val want = minOf(chunkBytes.toLong(), remaining).toInt()
                val n = readFrames(input, raw, want, info.blockAlign)
                if (n <= 0) break
                remaining -= n

                direct.clear()
                direct.put(raw, 0, n)
                direct.flip()
                while (direct.hasRemaining() && running) {
                    val w = t.write(direct, direct.remaining(), AudioTrack.WRITE_BLOCKING)
                    if (w < 0) {
                        // ERROR_DEAD_OBJECT などは USB DAC 切断時に起こりうる
                        throw IllegalStateException("AudioTrack.write エラー $w（出力デバイスが失われた可能性）")
                    }
                    // 一時停止で書き込みが途中で返った場合、残りデータは捨てずに再開を待つ
                    synchronized(pauseLock) {
                        while (paused && running) pauseLock.wait()
                    }
                }
            }
            if (running) {
                // 残りのバッファを再生し切るのを待つ
                val endFrames = (info.dataSize / info.blockAlign).toInt()
                t.stop() // stop() は書き込み済みデータを最後まで再生してから止まる
                var waited = 0
                while (running && t.playbackHeadPosition < endFrames && waited < 5000) {
                    Thread.sleep(50)
                    waited += 50
                }
                main.post { listener.onFinished() }
            }
        } catch (e: InterruptedException) {
            // stop() による中断
        } catch (e: Exception) {
            // stop() 後に解放済み AudioTrack へ触れた例外は利用者に見せない
            if (running) main.post { listener.onError(e.message ?: e.toString()) }
        } finally {
            try { input?.close() } catch (_: Exception) {}
        }
    }

    private fun readFrames(input: InputStream, buf: ByteArray, want: Int, frame: Int): Int {
        var off = 0
        while (off < want) {
            val r = input.read(buf, off, want - off)
            if (r < 0) break
            off += r
        }
        return off - (off % frame) // フレーム境界に揃える
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) {
                if (input.read() < 0) throw IllegalStateException("data 位置まで読み進められません")
                left -= 1
            } else left -= s
        }
    }

    fun pause() {
        val t = track ?: return
        paused = true
        try { t.pause() } catch (_: IllegalStateException) {}
    }

    fun resume() {
        val t = track ?: return
        try { t.play() } catch (_: IllegalStateException) {}
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
    }

    /** 再生位置（ミリ秒）。AudioTrack が実際に再生したフレーム数から計算。 */
    fun positionMs(): Long {
        val t = track ?: return 0
        val rate = t.sampleRate.takeIf { it > 0 } ?: return 0
        return (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) * 1000 / rate
    }

    fun routedDevice(): AudioDeviceInfo? = track?.routedDevice

    fun actualTrackFormat(): AudioFormat? = track?.format

    fun stop() {
        running = false
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
        val t = track
        track = null
        if (t != null) {
            try { t.pause(); t.flush() } catch (_: Exception) {}
        }
        thread?.let {
            it.interrupt()
            try { it.join(1000) } catch (_: InterruptedException) {}
        }
        thread = null
        t?.release()
    }
}
