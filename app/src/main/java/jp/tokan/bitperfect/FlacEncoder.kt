package jp.tokan.bitperfect

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * FLAC エンコーダ（可逆圧縮、16bit PCM 専用、外部ライブラリなし）。
 * CD の音声（44.1kHz / 16bit / ステレオ）をビット単位で同一のまま約 50〜70% に縮める。
 *
 * 各ブロック（4096 サンプル）で
 *  - ステレオの組み合わせ（左右・左＋差・右＋差・和＋差）を 4 通り試し、
 *  - 固定予測（0〜4 次）と、LPC（線形予測、最大 12 次、量子化係数）を試し、
 *  - 残差のライス符号のパラメータを区間ごとに最適化して、最も小さいものを書く。
 * 書き終えたら STREAMINFO（総サンプル数・MD5）を書き戻す（そのため出力はファイル）。
 */
class FlacEncoder(
    private val file: File,
    private val sampleRate: Int = 44100,
    private val channels: Int = 2,
    tags: List<Pair<String, String>> = emptyList(),
    picture: Picture? = null,
    /** 圧縮の強さ：0 = 速い（固定予測のみ）、1 = 標準、2 = 最高（LPC の次数をすべて試す。遅い）。音は同じ。 */
    private val level: Int = 1,
) : AutoCloseable {
    class Picture(val mime: String, val data: ByteArray, val width: Int = 0, val height: Int = 0)

    private val bps = 16
    private val blockSize = 4096
    private val raf = RandomAccessFile(file, "rw")
    private val md5 = MessageDigest.getInstance("MD5")
    private val buf = Array(channels) { IntArray(blockSize) }
    private var fill = 0
    private var totalSamples = 0L
    private var frameNo = 0L
    private var minFrame = Int.MAX_VALUE
    private var maxFrame = 0
    private val streamInfoPos: Long
    private val out = BitWriter(1 shl 16)
    private var pendingByte = -1 // write() の途中で切れた 1 バイト

    init {
        raf.setLength(0)
        raf.write("fLaC".toByteArray())
        val blocks = mutableListOf<Pair<Int, ByteArray>>()
        blocks += 4 to vorbisComment(tags)
        if (picture != null) blocks += 6 to pictureBlock(picture)
        blocks += 1 to ByteArray(1024) // PADDING：後からタグを直すとき用
        // STREAMINFO（後で書き戻す）
        streamInfoPos = raf.filePointer
        raf.write(metaHeader(false, 0, 34)); raf.write(ByteArray(34))
        blocks.forEachIndexed { i, (type, data) ->
            raf.write(metaHeader(i == blocks.lastIndex, type, data.size)); raf.write(data)
        }
    }

    /** 16bit リトルエンディアン、チャンネル交互の PCM を書く。 */
    fun write(pcm: ByteArray, off: Int = 0, len: Int = pcm.size) {
        md5.update(pcm, off, len)
        var i = off
        val end = off + len
        // 前回の呼び出しで 1 バイトだけ残った場合（下位バイト）を引き継ぐ
        if (pendingByte >= 0 && i < end) {
            pushSample((((pcm[i++].toInt()) shl 8) or pendingByte).toShort().toInt()); pendingByte = -1
        }
        while (i + 1 < end) {
            pushSample(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt())
            i += 2
        }
        if (i < end) pendingByte = pcm[i].toInt() and 0xFF
    }

    private var chanIdx = 0
    private fun pushSample(v: Int) {
        buf[chanIdx][fill] = v
        if (++chanIdx == channels) {
            chanIdx = 0
            if (++fill == blockSize) flushBlock()
        }
    }

    override fun close() {
        if (fill > 0) flushBlock()
        // STREAMINFO を書き戻す
        val si = BitWriter(64)
        si.bits(blockSize, 16); si.bits(blockSize, 16)
        si.bits(if (minFrame == Int.MAX_VALUE) 0 else minFrame, 24); si.bits(maxFrame, 24)
        si.bits(sampleRate, 20); si.bits(channels - 1, 3); si.bits(bps - 1, 5)
        si.bits((totalSamples ushr 32).toInt(), 4); si.bits(totalSamples.toInt(), 32)
        raf.seek(streamInfoPos + 4)
        raf.write(si.bytes(), 0, si.size())
        raf.write(md5.digest())
        raf.close()
    }

    // ---- フレーム ----

    private fun flushBlock() {
        val n = fill
        out.reset()
        // フレームヘッダ
        out.bits(0xFFF8, 16)
        val bsCode = if (n == blockSize) 12 else 7
        val srCode = when (sampleRate) { 44100 -> 9; 48000 -> 10; 96000 -> 11; 88200 -> 0; else -> 0 }
        val l = buf[0]; val r = if (channels == 2) buf[1] else buf[0]
        // ステレオの組み合わせを選ぶ
        var assignment = channels - 1
        val subs: List<Sub>
        if (channels == 2) {
            val side = IntArray(n) { l[it] - r[it] }
            val mid = IntArray(n) { (l[it] + r[it]) shr 1 }
            val sl = bestSub(l, n, bps); val sr = bestSub(r, n, bps)
            val ss = bestSub(side, n, bps + 1); val sm = bestSub(mid, n, bps)
            val opts = listOf(
                1 to (sl.bits + sr.bits), 8 to (sl.bits + ss.bits), 9 to (ss.bits + sr.bits), 10 to (sm.bits + ss.bits),
            )
            assignment = opts.minBy { it.second }.first
            subs = when (assignment) { 1 -> listOf(sl, sr); 8 -> listOf(sl, ss); 9 -> listOf(ss, sr); else -> listOf(sm, ss) }
        } else {
            subs = (0 until channels).map { bestSub(buf[it], n, bps) }
        }
        out.bits(bsCode, 4); out.bits(srCode, 4)
        out.bits(assignment, 4); out.bits(4, 3); out.bits(0, 1) // 16bit
        utf8(frameNo)
        if (bsCode == 7) out.bits(n - 1, 16)
        out.bits(crc8(out.bytes(), out.size()), 8)
        for (s in subs) s.write(out)
        out.align()
        val crc = crc16(out.bytes(), out.size())
        out.bits(crc, 16)
        raf.write(out.bytes(), 0, out.size())
        minFrame = minOf(minFrame, out.size()); maxFrame = maxOf(maxFrame, out.size())
        totalSamples += n; frameNo++; fill = 0
    }

    private fun utf8(v: Long) {
        when {
            v < 0x80 -> out.bits(v.toInt(), 8)
            v < 0x800 -> { out.bits(0xC0 or (v shr 6).toInt(), 8); out.bits(0x80 or (v and 0x3F).toInt(), 8) }
            v < 0x10000 -> { out.bits(0xE0 or (v shr 12).toInt(), 8); out.bits(0x80 or ((v shr 6) and 0x3F).toInt(), 8); out.bits(0x80 or (v and 0x3F).toInt(), 8) }
            v < 0x200000 -> { out.bits(0xF0 or (v shr 18).toInt(), 8); for (s in intArrayOf(12, 6, 0)) out.bits(0x80 or ((v shr s) and 0x3F).toInt(), 8) }
            else -> { out.bits(0xF8 or (v shr 24).toInt(), 8); for (s in intArrayOf(18, 12, 6, 0)) out.bits(0x80 or ((v shr s) and 0x3F).toInt(), 8) }
        }
    }

    // ---- サブフレーム ----

    private abstract class Sub(val bits: Long) { abstract fun write(w: BitWriter) }

    private fun bestSub(x: IntArray, n: Int, bps: Int): Sub {
        // 無音・一定値
        val first = x[0]
        if ((1 until n).all { x[it] == first }) return object : Sub(8L + bps) {
            override fun write(w: BitWriter) { w.bits(0, 8); w.sbits(first, bps) }
        }
        var best: Sub = object : Sub(8L + n.toLong() * bps) {
            override fun write(w: BitWriter) { w.bits(2, 8); for (i in 0 until n) w.sbits(x[i], bps) }
        }
        // 固定予測 0〜4 次
        for (order in 0..minOf(4, n - 1)) {
            val res = fixedResidual(x, n, order)
            val rice = Rice.plan(res, n, order)
            val bits = 8L + order.toLong() * bps + rice.bits
            if (bits < best.bits) best = object : Sub(bits) {
                override fun write(w: BitWriter) {
                    w.bits(0x10 or (order shl 1), 8)
                    for (i in 0 until order) w.sbits(x[i], bps)
                    rice.write(w, res)
                }
            }
        }
        // LPC（自己相関 → レビンソン・ダービン → 係数の量子化）
        if (n > 32 && level > 0) {
            val lpc = Lpc.analyze(x, n, 12)
            for (order in if (level >= 2) (1..12).toList().toIntArray() else intArrayOf(4, 8, 12)) {
                if (order >= n) continue
                // 係数の精度は「32bit の計算で復号できる」範囲に抑える（libFLAC と同じ考え方）。
                // AV アンプなど機器内蔵のデコーダーは 32bit で計算するものが多く、超えると再生できない
                val orderBits = 32 - Integer.numberOfLeadingZeros(order - 1)
                val prec = minOf(15, 32 - bps - orderBits).coerceAtLeast(5)
                val q = Lpc.quantize(lpc, order, prec) ?: continue
                val res = Lpc.residual(x, n, q.coefs, q.shift) ?: continue
                val rice = Rice.plan(res, n, order)
                val bits = 8L + order.toLong() * bps + 4 + 5 + order.toLong() * q.precision + rice.bits
                if (bits < best.bits) best = object : Sub(bits) {
                    override fun write(w: BitWriter) {
                        w.bits(0x40 or ((order - 1) shl 1), 8)
                        for (i in 0 until order) w.sbits(x[i], bps)
                        w.bits(q.precision - 1, 4); w.sbits(q.shift, 5)
                        for (c in q.coefs) w.sbits(c, q.precision)
                        rice.write(w, res)
                    }
                }
            }
        }
        return best
    }

    private fun fixedResidual(x: IntArray, n: Int, order: Int): IntArray {
        val r = IntArray(n)
        for (i in order until n) r[i] = when (order) {
            0 -> x[i]
            1 -> x[i] - x[i - 1]
            2 -> x[i] - 2 * x[i - 1] + x[i - 2]
            3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
            else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
        }
        return r
    }

    // ---- メタデータ ----

    private fun metaHeader(last: Boolean, type: Int, len: Int) =
        byteArrayOf(((if (last) 0x80 else 0) or type).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())

    private fun vorbisComment(tags: List<Pair<String, String>>): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        fun le32(v: Int) { o.write(v); o.write(v shr 8); o.write(v shr 16); o.write(v shr 24) }
        // 版の印：32bit 安全な形式で作ったファイル（古い版の "Tokan Player" と区別する）
        val vendor = VENDOR.toByteArray()
        le32(vendor.size); o.write(vendor)
        val t = tags.filter { it.second.isNotBlank() }
        le32(t.size)
        for ((k, v) in t) { val b = "${k.uppercase()}=$v".toByteArray(); le32(b.size); o.write(b) }
        return o.toByteArray()
    }

    private fun pictureBlock(p: Picture): ByteArray {
        val bo = java.io.ByteArrayOutputStream()
        val o = java.io.DataOutputStream(bo)
        val mime = p.mime.toByteArray()
        o.writeInt(3) // 表ジャケット
        o.writeInt(mime.size); o.write(mime)
        o.writeInt(0) // 説明なし
        o.writeInt(p.width); o.writeInt(p.height); o.writeInt(24); o.writeInt(0)
        o.writeInt(p.data.size); o.write(p.data)
        o.flush()
        return bo.toByteArray()
    }

    companion object {
        const val VENDOR = "Tokan Player FLAC 2"
        private val CRC8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
            c
        }
        private val CRC16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
            c
        }
        fun crc8(b: ByteArray, n: Int): Int { var c = 0; for (i in 0 until n) c = CRC8[c xor (b[i].toInt() and 0xFF)]; return c }
        fun crc16(b: ByteArray, n: Int): Int {
            var c = 0
            for (i in 0 until n) c = ((c shl 8) and 0xFFFF) xor CRC16[(c shr 8) xor (b[i].toInt() and 0xFF)]
            return c
        }
    }
}

/** ビット単位で書き込むバッファ（上位ビットから）。 */
internal class BitWriter(cap: Int) {
    private var b = ByteArray(cap)
    private var n = 0
    private var acc = 0L
    private var accBits = 0

    fun reset() { n = 0; acc = 0; accBits = 0 }
    fun size() = n
    fun bytes() = b

    fun bits(v: Int, count: Int) {
        if (count == 0) return
        acc = (acc shl count) or (v.toLong() and ((1L shl count) - 1))
        accBits += count
        while (accBits >= 8) {
            accBits -= 8
            put(((acc ushr accBits) and 0xFF).toInt())
        }
        acc = acc and ((1L shl accBits) - 1)
    }

    fun sbits(v: Int, count: Int) = bits(v, count) // 2 の補数の下位 count ビット

    /** ライス符号の 1 値：商を 0 の並び＋1、余りを k ビット。 */
    fun rice(u: Int, k: Int) {
        var q = u ushr k
        while (q >= 24) { bits(0, 24); q -= 24 }
        bits(1, q + 1)
        if (k > 0) bits(u, k)
    }

    fun align() { if (accBits > 0) bits(0, 8 - accBits) }

    private fun put(x: Int) {
        if (n == b.size) b = b.copyOf(b.size * 2)
        b[n++] = x.toByte()
    }
}

/** 残差のライス符号化：区間の分け方（0〜8）と区間ごとのパラメータを選ぶ。 */
internal class Rice private constructor(val partitionOrder: Int, val params: IntArray, val bits: Long, private val n: Int, private val order: Int) {
    fun write(w: BitWriter, res: IntArray) {
        val escape = params.any { it > 14 }
        w.bits(if (escape) 1 else 0, 2)
        w.bits(partitionOrder, 4)
        val parts = 1 shl partitionOrder
        val len = n shr partitionOrder
        var i = order
        for (p in 0 until parts) {
            val k = params[p]
            w.bits(k, if (escape) 5 else 4)
            val end = (p + 1) * len
            while (i < end) { val r = res[i]; w.rice((r shl 1) xor (r shr 31), k); i++ }
        }
    }

    companion object {
        fun plan(res: IntArray, n: Int, order: Int): Rice {
            // 区間ごとのジグザグ値の合計を、細かい区間から順にまとめて計算
            var maxPo = 0
            while (maxPo < 8 && (n % (2 shl maxPo)) == 0 && (n shr (maxPo + 1)) > order) maxPo++
            val parts0 = 1 shl maxPo
            val len0 = n shr maxPo
            val sums = LongArray(parts0)
            val counts = IntArray(parts0)
            for (p in 0 until parts0) {
                var s = 0L
                val st = if (p == 0) order else p * len0
                for (i in st until (p + 1) * len0) { val r = res[i]; s += ((r shl 1) xor (r shr 31)).toLong() and 0xFFFFFFFFL }
                sums[p] = s; counts[p] = (p + 1) * len0 - st
            }
            var best: Rice? = null
            var curSums = sums; var curCounts = counts
            for (po in maxPo downTo 0) {
                val parts = 1 shl po
                val params = IntArray(parts)
                var total = 0L
                var escape = false
                for (p in 0 until parts) {
                    val k = bestK(curSums[p], curCounts[p])
                    params[p] = k
                    if (k > 14) escape = true
                    total += estimate(res, p, parts, n, order, k)
                }
                total += 6 + parts.toLong() * (if (escape) 5 else 4)
                if (best == null || total < best.bits) best = Rice(po, params, total, n, order)
                if (po > 0) {
                    curSums = LongArray(parts / 2) { curSums[2 * it] + curSums[2 * it + 1] }
                    curCounts = IntArray(parts / 2) { curCounts[2 * it] + curCounts[2 * it + 1] }
                }
            }
            return best!!
        }

        private fun bestK(sum: Long, count: Int): Int {
            if (count == 0 || sum == 0L) return 0
            var k = 0
            val mean = sum / count
            // ライス符号のパラメータは 14 まで（4bit 形式のみ使う。拡張の 5bit 形式に対応しない機器がある）
            while (k < 14 && (1L shl (k + 1)) <= mean + 1) k++
            return k
        }

        /** その区間をパラメータ k で書いたときの正確なビット数。 */
        private fun estimate(res: IntArray, p: Int, parts: Int, n: Int, order: Int, k: Int): Long {
            val len = n / parts
            val st = if (p == 0) order else p * len
            var bits = 0L
            for (i in st until (p + 1) * len) {
                val r = res[i]
                val u = ((r shl 1) xor (r shr 31)).toLong() and 0xFFFFFFFFL
                bits += (u ushr k) + 1 + k
            }
            return bits
        }
    }
}

/** 線形予測（LPC）。 */
internal object Lpc {
    class Quant(val coefs: IntArray, val shift: Int, val precision: Int)

    /** 窓をかけた自己相関からレビンソン・ダービンで各次数の係数を求める（lpc[order-1] がその次数の係数）。 */
    fun analyze(x: IntArray, n: Int, maxOrder: Int): Array<DoubleArray> {
        val w = DoubleArray(n)
        // テューキー窓（両端 5% だけ滑らかに 0 へ）
        for (i in 0 until n) {
            val edge = (n * 0.05).toInt().coerceAtLeast(1)
            val g = when {
                i < edge -> 0.5 - 0.5 * Math.cos(Math.PI * i / edge)
                i >= n - edge -> 0.5 - 0.5 * Math.cos(Math.PI * (n - 1 - i) / edge)
                else -> 1.0
            }
            w[i] = x[i] * g
        }
        val ac = DoubleArray(maxOrder + 1)
        for (lag in 0..maxOrder) { var s = 0.0; for (i in lag until n) s += w[i] * w[i - lag]; ac[lag] = s }
        val result = Array(maxOrder) { DoubleArray(it + 1) }
        if (ac[0] == 0.0) return result
        ac[0] *= 1.0 + 1e-9
        val a = DoubleArray(maxOrder + 1)
        var err = ac[0]
        for (i in 1..maxOrder) {
            var acc = ac[i]
            for (j in 1 until i) acc -= a[j] * ac[i - j]
            val k = acc / err
            val tmp = a.copyOf()
            a[i] = k
            for (j in 1 until i) a[j] = tmp[j] - k * tmp[i - j]
            err *= (1 - k * k)
            for (j in 0 until i) result[i - 1][j] = a[j + 1]
            if (err <= 0) break
        }
        return result
    }

    fun quantize(lpc: Array<DoubleArray>, order: Int, precision: Int): Quant? {
        val c = lpc[order - 1]
        val cmax = c.maxOf { Math.abs(it) }
        if (cmax <= 0.0 || cmax.isNaN()) return null
        val log2 = Math.floor(Math.log(cmax) / Math.log(2.0)).toInt() + 1
        var shift = (precision - 1) - log2
        shift = shift.coerceIn(0, 15)
        val lim = (1 shl (precision - 1)) - 1
        var error = 0.0
        val q = IntArray(order)
        for (i in 0 until order) {
            error += c[i] * (1 shl shift)
            val v = Math.round(error).toInt().coerceIn(-lim - 1, lim)
            error -= v
            q[i] = v
        }
        return Quant(q, shift, precision)
    }

    /** 予測残差。オーバーフローしそうなら null（その次数は使わない）。 */
    fun residual(x: IntArray, n: Int, q: IntArray, shift: Int): IntArray? {
        val order = q.size
        val r = IntArray(n)
        for (i in order until n) {
            var s = 0L
            for (j in 0 until order) s += q[j].toLong() * x[i - 1 - j]
            val v = x[i] - (s shr shift)
            if (v > Int.MAX_VALUE / 4 || v < Int.MIN_VALUE / 4) return null
            r[i] = v.toInt()
        }
        return r
    }
}
