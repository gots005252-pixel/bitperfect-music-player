package jp.tokan.bitperfect

import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.GetAudio
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Parse
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.VbrMode
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.File
import java.io.FileOutputStream

/**
 * MP3 エンコーダー（LAME の Java 移植版 jump3r を直接使う。Android に無い javax.sound を避けるため低レベル API で）。
 * 16bit ステレオ PCM（リトルエンディアン）を受け取り、ID3v2 タグ付きの .mp3 を書く。
 * [kbps] > 0 なら固定ビットレート、[vbrQuality] 0〜9 なら可変ビットレート（0 が最高音質）。
 */
class Mp3Encoder(file: File, sampleRate: Int, private val channels: Int, kbps: Int, vbrQuality: Int, tags: RipTags?) : AutoCloseable {
    private val out = FileOutputStream(file).buffered(1 shl 16)
    private val lame = Lame()
    private val gfp: LameGlobalFlags
    private var left = IntArray(1152 * 8)
    private var right = IntArray(1152 * 8)
    private var mp3 = ByteArray(1152 * 8 * 5 / 4 + 7200)
    private var carry = -1 // 前回の呼び出しで余った 1 バイト

    init {
        val ga = GainAnalysis(); val bs = BitStream(); val p = Presets(); val qupvt = QuantizePVT(); val qu = Quantize()
        val vbr = VBRTag(); val ver = Version(); val id3 = ID3Tag(); val rv = Reservoir(); val tak = Takehiro(); val parse = Parse()
        val mpg = MPGLib(); val intf = Interface(); val common = Common(); val gaud = GetAudio()
        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        gaud.setModules(parse, mpg)
        parse.setModules(ver, id3, p)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)
        gfp = lame.lame_init()
        gfp.num_channels = channels
        gfp.in_samplerate = sampleRate
        gfp.out_samplerate = sampleRate
        gfp.mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        if (kbps > 0) { gfp.VBR = VbrMode.vbr_off; gfp.brate = kbps } else { gfp.VBR = VbrMode.vbr_default; gfp.VBR_q = vbrQuality.coerceIn(0, 9) }
        gfp.quality = 2 // 高音質（0〜9、小さいほど高音質で遅い）
        gfp.write_id3tag_automatic = false
        gfp.bWriteVbrTag = false
        if (lame.lame_init_params(gfp) < 0) throw java.io.IOException("MP3 encoder could not start")
        tags?.let { out.write(Id3.tag(it)) }
    }

    /** 16bit リトルエンディアン、チャンネル交互の PCM。 */
    fun write(pcm: ByteArray, off: Int, len: Int) {
        var p = off
        val end = off + len
        val frameBytes = 2 * channels
        // 端数を考えず、まとまった分だけ処理（呼び出し側はフレーム単位で渡す）
        val frames = (end - p) / frameBytes
        if (left.size < frames) { left = IntArray(frames); right = IntArray(frames); mp3 = ByteArray(frames * 5 / 4 + 7200) }
        for (i in 0 until frames) {
            left[i] = ((pcm[p + 1].toInt() shl 8) or (pcm[p].toInt() and 0xFF)) shl 16
            right[i] = if (channels == 2) ((pcm[p + 3].toInt() shl 8) or (pcm[p + 2].toInt() and 0xFF)) shl 16 else left[i]
            p += frameBytes
        }
        val n = lame.lame_encode_buffer_int(gfp, left, right, frames, mp3, 0, mp3.size)
        if (n < 0) throw java.io.IOException("MP3 encoding failed ($n)")
        out.write(mp3, 0, n)
        check(carry == -1)
    }

    override fun close() {
        val n = lame.lame_encode_flush(gfp, mp3, 0, mp3.size)
        if (n > 0) out.write(mp3, 0, n)
        lame.lame_close(gfp)
        out.close()
    }
}
