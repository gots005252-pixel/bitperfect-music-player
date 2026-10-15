package jp.tokan.bitperfect

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

/** 取り込んだ曲のタグ（各形式に合わせて書き込む）。 */
data class RipTags(
    val title: String, val artist: String, val album: String, val albumArtist: String,
    val track: Int, val trackTotal: Int, val disc: Int = 0, val discTotal: Int = 0, val year: String = "",
    val cover: ByteArray? = null, // JPEG
    val extra: List<Pair<String, String>> = emptyList(), // FLAC 用の追加（MusicBrainz の ID など）
)

/**
 * AAC の .m4a（MP4）を書く。MediaCodec の AAC エンコーダーが出すフレームを受け取り、
 * iTunes 形式のタグ（曲名・アーティスト・アルバム・トラック番号・ジャケット）を付ける。
 * Android の MediaMuxer はタグを書けないため自前で組み立てる。
 */
class M4aWriter(private val file: File, private val sampleRate: Int, private val channels: Int, private val bitrate: Int) : AutoCloseable {
    // 音声はいったん一時ファイルへ。閉じるときに「ftyp → moov（目次）→ mdat（音声）」の順で本ファイルを作る。
    // 目次を先頭に置く（fast start）と、AV アンプなどネットワーク再生機器が最初から順に読むだけで再生できる
    private val tmp = File(file.path + ".part")
    private val data = tmp.outputStream().buffered(1 shl 16)
    private var dataLen = 0L
    private val sizes = ArrayList<Int>()
    private val offsets = ArrayList<Long>() // 音声データ内での位置（後で本ファイル上の位置へずらす）
    private var asc: ByteArray? = null
    var tags: RipTags? = null

    /** AudioSpecificConfig（エンコーダーの最初の出力）。 */
    fun setConfig(cfg: ByteArray) { asc = cfg }

    fun writeFrame(b: ByteArray, off: Int, len: Int) {
        offsets += dataLen
        data.write(b, off, len)
        dataLen += len
        sizes += len
    }

    override fun close() {
        data.close()
        try {
            val ftyp = box("ftyp") { it.writeBytes("M4A "); it.writeInt(0); it.writeBytes("M4A "); it.writeBytes("mp42"); it.writeBytes("isom") }
            val big = dataLen + 8 > 0xFFFFFFFFL
            val mdatHead = if (big) 16 else 8
            // 目次の大きさは中の数値に依らないので、一度作って長さを測り、位置をずらして作り直す
            val moovLen = moov(0).size
            val base = ftyp.size.toLong() + moovLen + mdatHead
            val moov = moov(base)
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ftyp); raf.write(moov)
                if (big) { raf.writeInt(1); raf.writeBytes("mdat"); raf.writeLong(dataLen + 16) } else { raf.writeInt((dataLen + 8).toInt()); raf.writeBytes("mdat") }
                tmp.inputStream().use { inp ->
                    val b = ByteArray(1 shl 16)
                    while (true) { val n = inp.read(b); if (n <= 0) break; raf.write(b, 0, n) }
                }
            }
        } finally { tmp.delete() }
    }

    private fun moov(base: Long): ByteArray {
        val offsets = this.offsets.map { it + base }
        val frames = sizes.size.toLong()
        val dur = frames * 1024
        val cfg = asc ?: byteArrayOf(0x12, 0x10)
        val matrix = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)
        return box("moov") { m ->
            m.write(fullBox("mvhd", 0, 0) {
                it.writeInt(0); it.writeInt(0); it.writeInt(sampleRate); it.writeInt(dur.toInt())
                it.writeInt(0x10000); it.writeShort(0x100); it.write(ByteArray(10)); matrix.forEach(it::writeInt); it.write(ByteArray(24)); it.writeInt(2)
            })
            m.write(box("trak") { t ->
                t.write(fullBox("tkhd", 0, 7) {
                    it.writeInt(0); it.writeInt(0); it.writeInt(1); it.writeInt(0); it.writeInt(dur.toInt())
                    it.write(ByteArray(8)); it.writeShort(0); it.writeShort(0); it.writeShort(0x100); it.writeShort(0)
                    matrix.forEach(it::writeInt); it.writeInt(0); it.writeInt(0)
                })
                t.write(box("mdia") { md ->
                    md.write(fullBox("mdhd", 0, 0) { it.writeInt(0); it.writeInt(0); it.writeInt(sampleRate); it.writeInt(dur.toInt()); it.writeShort(0x55C4); it.writeShort(0) })
                    md.write(fullBox("hdlr", 0, 0) { it.writeInt(0); it.writeBytes("soun"); it.write(ByteArray(12)); it.writeBytes("SoundHandler"); it.write(0) })
                    md.write(box("minf") { mi ->
                        mi.write(fullBox("smhd", 0, 0) { it.writeInt(0) })
                        mi.write(box("dinf") { it.write(fullBox("dref", 0, 0) { d -> d.writeInt(1); d.write(fullBox("url ", 0, 1) {}) }) })
                        mi.write(box("stbl") { st ->
                            st.write(fullBox("stsd", 0, 0) { s ->
                                s.writeInt(1)
                                s.write(box("mp4a") { a ->
                                    a.write(ByteArray(6)); a.writeShort(1); a.write(ByteArray(8))
                                    a.writeShort(channels); a.writeShort(16); a.writeShort(0); a.writeShort(0); a.writeInt(sampleRate shl 16)
                                    a.write(fullBox("esds", 0, 0) { it.write(esDescriptor(cfg)) })
                                })
                            })
                            st.write(fullBox("stts", 0, 0) { it.writeInt(1); it.writeInt(frames.toInt()); it.writeInt(1024) })
                            st.write(fullBox("stsc", 0, 0) { it.writeInt(1); it.writeInt(1); it.writeInt(1); it.writeInt(1) })
                            st.write(fullBox("stsz", 0, 0) { it.writeInt(0); it.writeInt(sizes.size); sizes.forEach(it::writeInt) })
                            if ((offsets.lastOrNull() ?: 0) < 0xFFFF0000L) st.write(fullBox("stco", 0, 0) { it.writeInt(offsets.size); offsets.forEach { o -> it.writeInt(o.toInt()) } })
                            else st.write(fullBox("co64", 0, 0) { it.writeInt(offsets.size); offsets.forEach(it::writeLong) })
                        })
                    })
                })
            })
            tags?.let { m.write(udta(it)) }
        }
    }

    private fun esDescriptor(cfg: ByteArray): ByteArray {
        fun desc(tag: Int, body: ByteArray): ByteArray {
            val o = ByteArrayOutputStream(); o.write(tag)
            val n = body.size
            o.write(0x80 or (n shr 21 and 0x7F)); o.write(0x80 or (n shr 14 and 0x7F)); o.write(0x80 or (n shr 7 and 0x7F)); o.write(n and 0x7F)
            o.write(body); return o.toByteArray()
        }
        val dsi = desc(5, cfg)
        val dcd = ByteArrayOutputStream().also { o ->
            val d = DataOutputStream(o)
            d.write(0x40); d.write(0x15); d.write(0); d.writeShort(0x1800) // 種別 AAC・音声、バッファ 6KB
            d.writeInt(bitrate); d.writeInt(bitrate); d.write(dsi)
        }.toByteArray()
        val es = ByteArrayOutputStream().also { o ->
            val d = DataOutputStream(o); d.writeShort(1); d.write(0); d.write(desc(4, dcd)); d.write(desc(6, byteArrayOf(2)))
        }.toByteArray()
        return desc(3, es)
    }

    /** iTunes 形式のタグ（udta › meta › ilst）。 */
    private fun udta(t: RipTags): ByteArray = box("udta") { u ->
        u.write(fullBox("meta", 0, 0) { m ->
            m.write(fullBox("hdlr", 0, 0) { it.writeInt(0); it.writeBytes("mdir"); it.writeBytes("appl"); it.write(ByteArray(9)) })
            m.write(box("ilst") { l ->
                fun text(name: String, v: String) { if (v.isNotBlank()) l.write(item(name, 1, v.toByteArray(Charsets.UTF_8))) }
                text("©nam", t.title); text("©ART", t.artist); text("©alb", t.album); text("aART", t.albumArtist)
                text("©day", t.year); text("©too", "Tokan Player")
                l.write(item("trkn", 0, ByteArray(8).also { b -> b[3] = (t.track).toByte(); b[2] = (t.track shr 8).toByte(); b[5] = t.trackTotal.toByte(); b[4] = (t.trackTotal shr 8).toByte() }))
                if (t.disc > 0) l.write(item("disk", 0, ByteArray(6).also { b -> b[3] = t.disc.toByte(); b[5] = t.discTotal.toByte() }))
                t.cover?.let { l.write(item("covr", 13, it)) }
            })
        })
    }

    private fun item(name: String, type: Int, value: ByteArray): ByteArray {
        val nameBytes = name.toByteArray(Charsets.ISO_8859_1)
        return box(nameBytes) { it.write(box("data") { d -> d.writeInt(type); d.writeInt(0); d.write(value) }) }
    }

    companion object {
        fun box(type: String, body: (DataOutputStream) -> Unit) = box(type.toByteArray(Charsets.ISO_8859_1), body)
        fun box(type: ByteArray, body: (DataOutputStream) -> Unit): ByteArray {
            val o = ByteArrayOutputStream(); val d = DataOutputStream(o); body(d); d.flush()
            val b = o.toByteArray()
            return ByteArrayOutputStream().also { r -> DataOutputStream(r).apply { writeInt(b.size + 8); write(type); write(b) } }.toByteArray()
        }
        fun fullBox(type: String, version: Int, flags: Int, body: (DataOutputStream) -> Unit) = box(type) { d -> d.writeInt((version shl 24) or flags); body(d) }
    }
}

/** ID3v2.3 タグ（MP3 の先頭・WAV の id3 チャンク用）。 */
object Id3 {
    fun tag(t: RipTags): ByteArray {
        val frames = ByteArrayOutputStream()
        fun frame(id: String, body: ByteArray) {
            val d = DataOutputStream(frames); d.writeBytes(id); d.writeInt(body.size); d.writeShort(0); d.write(body)
        }
        fun text(id: String, v: String) {
            if (v.isBlank()) return
            // UTF-16（BOM 付き）＝ 文字コード 1。日本語を含めて多くの機器が読める
            frame(id, byteArrayOf(1) + v.toByteArray(Charsets.UTF_16))
        }
        text("TIT2", t.title); text("TPE1", t.artist); text("TALB", t.album); text("TPE2", t.albumArtist)
        text("TRCK", if (t.trackTotal > 0) "${t.track}/${t.trackTotal}" else "${t.track}")
        if (t.disc > 0) text("TPOS", if (t.discTotal > 0) "${t.disc}/${t.discTotal}" else "${t.disc}")
        text("TYER", t.year); text("TSSE", "Tokan Player")
        t.cover?.let { frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + it) }
        val body = frames.toByteArray()
        val n = body.size
        val head = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            (n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte())
        return head + body
    }
}

/**
 * WAV（無圧縮 PCM）。CD のデータをそのまま入れる。タグは RIFF の INFO（多くの PC ソフト）と
 * id3 チャンク（多くの音楽ソフト）の両方に書く。
 */
class WavWriter(private val file: File, private val sampleRate: Int = 44100, private val channels: Int = 2) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    var tags: RipTags? = null

    init {
        raf.setLength(0)
        raf.writeBytes("RIFF"); le32(0); raf.writeBytes("WAVE")
        raf.writeBytes("fmt "); le32(16); le16(1); le16(channels); le32(sampleRate); le32(sampleRate * channels * 2); le16(channels * 2); le16(16)
        raf.writeBytes("data"); le32(0)
    }

    fun write(b: ByteArray, off: Int, len: Int) { raf.write(b, off, len); dataBytes += len }

    override fun close() {
        if (dataBytes % 2 == 1L) raf.write(0)
        tags?.let { t ->
            // LIST INFO
            val info = ByteArrayOutputStream()
            fun sub(id: String, v: String) {
                if (v.isBlank()) return
                val b = v.toByteArray(Charsets.UTF_8) + 0.toByte()
                info.write(id.toByteArray()); info.write(le(b.size)); info.write(b); if (b.size % 2 == 1) info.write(0)
            }
            sub("INAM", t.title); sub("IART", t.artist); sub("IPRD", t.album); sub("ICRD", t.year); sub("ITRK", t.track.toString()); sub("ISFT", "Tokan Player")
            val list = "INFO".toByteArray() + info.toByteArray()
            raf.writeBytes("LIST"); le32(list.size); raf.write(list)
            val id3 = Id3.tag(t)
            raf.writeBytes("id3 "); le32(id3.size); raf.write(id3); if (id3.size % 2 == 1) raf.write(0)
        }
        val total = raf.filePointer
        raf.seek(4); le32((total - 8).toInt())
        raf.seek(40); le32(dataBytes.toInt())
        raf.close()
    }

    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun le32(v: Int) = raf.write(le(v))
    private fun le16(v: Int) { raf.write(v); raf.write(v shr 8) }
}

/**
 * 目次（moov）が音声（mdat）の後ろにある MP4 / M4A を、目次が先頭に来る形に見せかける（ファイルは書き換えない）。
 * AV アンプなどは最初から順に読むことが多く、目次が後ろにあると再生を始められない。
 * 戻り値：送る順の部品（バイト列、または元ファイルの範囲）。直す必要がなければ null。
 */
object Mp4Faststart {
    sealed class Part { class Bytes(val b: ByteArray) : Part(); class Range(val from: Long, val len: Long) : Part() }

    fun plan(size: Long, read: (Long, Int) -> ByteArray): List<Part>? {
        // 一番上の箱を並べる
        data class Box(val type: String, val start: Long, val len: Long)
        val boxes = ArrayList<Box>()
        var p = 0L
        while (p + 8 <= size) {
            val h = read(p, 16)
            var len = ((h[0].toLong() and 0xFF) shl 24) or ((h[1].toLong() and 0xFF) shl 16) or ((h[2].toLong() and 0xFF) shl 8) or (h[3].toLong() and 0xFF)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            if (len == 1L) len = java.nio.ByteBuffer.wrap(h, 8, 8).long
            if (len == 0L) len = size - p
            if (len < 8) return null
            boxes += Box(type, p, len)
            p += len
        }
        val moov = boxes.firstOrNull { it.type == "moov" } ?: return null
        val mdat = boxes.firstOrNull { it.type == "mdat" } ?: return null
        if (moov.start < mdat.start) return null // すでに先頭
        if (moov.len > 64L * 1024 * 1024) return null
        val m = read(moov.start, moov.len.toInt())
        if (!shiftChunkOffsets(m, 8, m.size, moov.len)) return null
        val parts = ArrayList<Part>()
        parts += Part.Range(0, mdat.start)              // ftyp など
        parts += Part.Bytes(m)                          // 目次（位置をずらしたもの）
        val mh = read(mdat.start, 16)
        if (mh[0].toInt() == 0 && mh[1].toInt() == 0 && mh[2].toInt() == 0 && mh[3].toInt() == 1 && mdat.len - 8 <= 0xFFFFFFFFL) {
            // 64bit 表記の mdat（以前の自作 M4A）は読めない機器があるので、同じ 16 バイトを「free(8) + 32bit 表記の mdat 頭(8)」に置き換える
            val n = mdat.len - 8
            parts += Part.Bytes(byteArrayOf(0, 0, 0, 8, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte(),
                (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(), 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()))
            parts += Part.Range(mdat.start + 16, moov.start - mdat.start - 16)
        } else parts += Part.Range(mdat.start, moov.start - mdat.start) // 音声（と間の箱）
        val after = moov.start + moov.len
        if (after < size) parts += Part.Range(after, size - after)
        return parts
    }

    /** moov の中の stco / co64（音声の位置表）を delta だけずらす。32bit を超えるなら false。 */
    internal fun shiftChunkOffsets(b: ByteArray, from: Int, to: Int, delta: Long): Boolean {
        var p = from
        val bb = java.nio.ByteBuffer.wrap(b)
        while (p + 8 <= to) {
            val len = bb.getInt(p).toLong() and 0xFFFFFFFFL
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            if (len < 8 || p + len > to) return true
            when (type) {
                "trak", "mdia", "minf", "stbl", "edts", "dinf" -> if (!shiftChunkOffsets(b, p + 8, (p + len).toInt(), delta)) return false
                "stco" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) {
                        val q = p + 16 + i * 4
                        val v = (bb.getInt(q).toLong() and 0xFFFFFFFFL) + delta
                        if (v > 0xFFFFFFFFL) return false
                        bb.putInt(q, v.toInt())
                    }
                }
                "co64" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) { val q = p + 16 + i * 8; bb.putLong(q, bb.getLong(q) + delta) }
                }
            }
            p += len.toInt()
        }
        return true
    }
}
