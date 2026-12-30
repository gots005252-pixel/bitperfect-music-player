package jp.tokan.bitperfect

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * タグの変更。null の項目は変えない。文字は空文字なら消す。番号は 0 なら消す。
 */
data class TagChange(
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val year: String? = null,
    val track: Int? = null,
    val disc: Int? = null,
    val cover: ByteArray? = null, // ジャケット画像（JPEG または PNG）。入れると既存の画像と置き換える
    val lyrics: String? = null,   // 歌詞（時刻付きなら LRC の文）。FLAC：LYRICS、MP3・WAV：USLT、M4A：©lyr
) {
    val isEmpty: Boolean get() = listOf(title, artist, albumArtist, album, year, track, disc, cover, lyrics).all { it == null }
    val coverMime: String get() = if (cover != null && cover.size > 4 && cover[0] == 0x89.toByte() && cover[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
}

/**
 * 音楽ファイルのタグだけを書き換える（音のデータには触れない）。
 * FLAC（VORBIS_COMMENT）・MP3（ID3v2）・M4A（iTunes の ilst）・WAV（LIST INFO と id3 チャンク）に対応。
 * 元ファイル src を読み、書き換えた全体を dst に書く。対応していない形式・壊れたファイルは IOException。
 * ジャケット画像など、変えない項目はそのまま残す。
 */
object TagRewrite {
    fun rewrite(src: File, dst: File, ch: TagChange) {
        val head = ByteArray(12)
        val n = src.inputStream().use { readUpTo(it, head) }
        val s4 = String(head, 0, minOf(4, n), Charsets.ISO_8859_1)
        when {
            s4 == "fLaC" -> flac(src, dst, ch)
            s4.startsWith("ID3") -> if (flacAfterId3(src)) flac(src, dst, ch) else mp3(src, dst, ch)
            n >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4(src, dst, ch)
            s4 == "RIFF" && n >= 12 && String(head, 8, 4, Charsets.ISO_8859_1) == "WAVE" -> wav(src, dst, ch)
            n >= 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xE0) == 0xE0 -> mp3(src, dst, ch) // タグの無い MP3
            else -> throw IOException("This file type can’t be edited")
        }
    }

    // ------------------------------------------------------------ FLAC

    private val vorbisKeys = mapOf(
        "TITLE" to listOf("TITLE"), "ARTIST" to listOf("ARTIST"), "ALBUMARTIST" to listOf("ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST"),
        "ALBUM" to listOf("ALBUM"), "DATE" to listOf("DATE", "YEAR"), "TRACKNUMBER" to listOf("TRACKNUMBER"), "DISCNUMBER" to listOf("DISCNUMBER"),
        "LYRICS" to listOf("LYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS", "SYNCEDLYRICS"),
    )

    private fun flac(src: File, dst: File, ch: TagChange) {
        RandomAccessFile(src, "r").use { f ->
            val magic = ByteArray(4); f.readFully(magic)
            if (String(magic, 0, 3, Charsets.ISO_8859_1) == "ID3") { // 先頭の ID3 は飛ばす（書き出しでは外す）
                val h = ByteArray(10); f.seek(0); f.readFully(h)
                f.seek(syncsafe(h, 6) + 10L + (if (h[5].toInt() and 0x10 != 0) 10 else 0)); f.readFully(magic)
            }
            val blocks = ArrayList<Pair<Int, ByteArray>>()
            while (true) {
                val h = f.readInt()
                val type = (h ushr 24) and 0x7F
                val len = h and 0xFFFFFF
                if (type == 127) throw IOException("bad FLAC")
                val b = ByteArray(len); f.readFully(b)
                if (type != 1 && !(type == 6 && ch.cover != null)) blocks += type to b // 余白（PADDING）は作り直す。画像を差し替えるなら古い画像は捨てる
                if (h ushr 31 == 1) break
                if (f.filePointer > 64L * 1024 * 1024) throw IOException("bad FLAC")
            }
            val audioAt = f.filePointer
            if (blocks.none { it.first == 0 }) throw IOException("bad FLAC")
            val vi = blocks.indexOfFirst { it.first == 4 }
            var vendor = "Tokan Player"
            val comments = ArrayList<String>()
            if (vi >= 0) {
                val bb = ByteBuffer.wrap(blocks[vi].second).order(ByteOrder.LITTLE_ENDIAN)
                val vl = bb.int; vendor = String(blocks[vi].second, 4, vl, Charsets.UTF_8); bb.position(4 + vl)
                repeat(bb.int) { val l = bb.int; comments += String(blocks[vi].second, bb.position(), l, Charsets.UTF_8); bb.position(bb.position() + l) }
            }
            fun set(key: String, v: String?) {
                if (v == null) return
                val names = vorbisKeys.getValue(key)
                val at = comments.indexOfFirst { c -> names.any { c.substringBefore('=').equals(it, true) } }
                comments.removeAll { c -> names.any { c.substringBefore('=').equals(it, true) } }
                if (v.isNotEmpty()) comments.add(if (at >= 0) minOf(at, comments.size) else comments.size, "$key=$v")
            }
            set("TITLE", ch.title); set("ARTIST", ch.artist); set("ALBUMARTIST", ch.albumArtist); set("ALBUM", ch.album)
            set("DATE", ch.year); set("TRACKNUMBER", ch.track?.let { if (it > 0) "$it" else "" }); set("DISCNUMBER", ch.disc?.let { if (it > 0) "$it" else "" })
            set("LYRICS", ch.lyrics)
            val vc = ByteArrayOutputStream().also { o ->
                fun le(v: Int) { o.write(v); o.write(v shr 8); o.write(v shr 16); o.write(v ushr 24) }
                val vb = vendor.toByteArray(Charsets.UTF_8); le(vb.size); o.write(vb)
                le(comments.size); comments.forEach { val c = it.toByteArray(Charsets.UTF_8); le(c.size); o.write(c) }
            }.toByteArray()
            if (vi >= 0) blocks[vi] = 4 to vc else blocks.add(1, 4 to vc)
            ch.cover?.let { img ->
                // PICTURE：種類 3（表ジャケット）・MIME・説明なし・幅高さ等は 0（読み手が画像から判断）
                val mime = ch.coverMime.toByteArray(Charsets.US_ASCII)
                val pic = ByteArrayOutputStream().also { o ->
                    val d = DataOutputStream(o)
                    d.writeInt(3); d.writeInt(mime.size); d.write(mime); d.writeInt(0); d.writeInt(0); d.writeInt(0); d.writeInt(0); d.writeInt(0)
                    d.writeInt(img.size); d.write(img)
                }.toByteArray()
                blocks += 6 to pic
            }
            blocks += 1 to ByteArray(4096) // 次の編集のための余白
            dst.outputStream().buffered(1 shl 16).use { o ->
                o.write(magic)
                blocks.forEachIndexed { i, (type, b) ->
                    if (b.size > 0xFFFFFF) throw IOException("tag too large")
                    o.write((if (i == blocks.lastIndex) 0x80 else 0) or type); o.write(b.size shr 16); o.write(b.size shr 8); o.write(b.size); o.write(b)
                }
                copyRest(f, audioAt, o)
            }
        }
    }

    // ------------------------------------------------------------ ID3v2（MP3 の先頭・WAV の id3 チャンク）

    /** 先頭に ID3 タグの付いた FLAC か（一部のソフトが付ける。FLAC として扱い、ID3 は外す）。 */
    private fun flacAfterId3(src: File): Boolean = RandomAccessFile(src, "r").use { f ->
        val h = ByteArray(10); f.readFully(h)
        val at = syncsafe(h, 6) + 10L + (if (h[5].toInt() and 0x10 != 0) 10 else 0)
        if (at + 4 > f.length()) return false
        f.seek(at); val m = ByteArray(4); f.readFully(m)
        String(m, Charsets.ISO_8859_1) == "fLaC"
    }

    private fun mp3(src: File, dst: File, ch: TagChange) {
        RandomAccessFile(src, "r").use { f ->
            val h = ByteArray(10); f.readFully(h); f.seek(0)
            val (tag, audioAt) = if (String(h, 0, 3, Charsets.ISO_8859_1) == "ID3") {
                val size = syncsafe(h, 6) + 10 + (if (h[5].toInt() and 0x10 != 0) 10 else 0)
                val t = ByteArray(size); f.readFully(t); t to size.toLong()
            } else null to 0L
            val out = id3(tag, ch)
            dst.outputStream().buffered(1 shl 16).use { o -> o.write(out); copyRest(f, audioAt, o) }
        }
    }

    /** p から end までのフレーム（ID, フラグ 2 バイト＋本体）。途中で形が崩れていれば null。strict なら、余白とみなした所から後ろが全部 0 であることも確かめる。 */
    private fun readFrames(tag: ByteArray, from: Int, end: Int, strict: Boolean, size: (ByteArray, Int) -> Int): List<Pair<String, ByteArray>>? {
        val out = ArrayList<Pair<String, ByteArray>>()
        var p = from
        while (p + 10 <= end) {
            if (tag[p].toInt() == 0) { if (strict && (p until minOf(end, tag.size)).any { tag[it].toInt() != 0 }) return null; break } // 余白
            val id = String(tag, p, 4, Charsets.ISO_8859_1)
            val len = size(tag, p + 4)
            if (id.any { it !in 'A'..'Z' && it !in '0'..'9' && it != ' ' && it != '\u0000' } || len < 0 || p + 10 + len > end) return null
            out += id to tag.copyOfRange(p + 8, p + 10 + len)
            p += 10 + len
        }
        return out
    }

    /** ID3v2 タグ（無ければ null）を書き換えた新しいタグ。v2.3 / v2.4 はその版のまま、無ければ v2.3 で作る。後ろに 1KB の余白。 */
    fun id3(tag0: ByteArray?, ch: TagChange): ByteArray {
        var major = 3
        val frames = ArrayList<Pair<String, ByteArray>>() // (ID, フラグ＋本体)
        var tag = tag0
        if (tag != null && (tag[3].toInt() == 2 || (tag[3].toInt() == 3 && tag[5].toInt() and 0x80 != 0))) {
            // 古い形式：v2.2（3 文字の ID。古い iTunes など）や、v2.3 の「非同期化」したタグは v2.3 に直してから扱う
            tag = upgrade(tag)
        }
        if (tag != null) {
            major = tag[3].toInt()
            val flags = tag[5].toInt() and 0xFF
            if (major !in 3..4) throw IOException("ID3v2.$major tags can’t be edited")
            val end = 10 + syncsafe(tag, 6)
            var p = 10
            if (flags and 0x40 != 0) p += if (major == 3) 4 + be32(tag, 10) else syncsafe(tag, 10)
            // v2.4 でも、フレームの大きさを v2.3 と同じ数え方で書くソフトがある。正しい数え方で読めなければ、そちらで読む。
            // どちらでも最後まで読めなければ書き換えない（読めなかったジャケットや歌詞を黙って消さないように。版195）
            val found = (if (major == 3) readFrames(tag, p, end, false, ::be32) else
                readFrames(tag, p, end, true) { b, i -> if ((i until i + 4).any { b[it] < 0 }) -1 else syncsafe(b, i) } ?: readFrames(tag, p, end, true, ::be32) ?: readFrames(tag, p, end, false, ::syncsafe))
            frames += found
                ?: throw IOException("The tag is damaged, so it was left as it is")
        }
        fun text(id: String): String? = frames.firstOrNull { it.first == id }?.second?.let { decodeText(it.copyOfRange(2, it.size)) }
        fun put(id: String, v: String?, also: List<String> = emptyList()) {
            if (v == null) return
            val at = frames.indexOfFirst { it.first == id || it.first in also }
            frames.removeAll { it.first == id || it.first in also }
            if (v.isEmpty()) return
            val body = if (major == 4) byteArrayOf(3) + v.toByteArray(Charsets.UTF_8) else byteArrayOf(1) + v.toByteArray(Charsets.UTF_16)
            frames.add(if (at >= 0) minOf(at, frames.size) else frames.size, id to (byteArrayOf(0, 0) + body))
        }
        // 「3/12」の総数は残す
        fun numbered(id: String, n: Int?) = n?.let { if (it <= 0) "" else text(id)?.substringAfter('/', "")?.takeIf { t -> t.isNotBlank() }?.let { t -> "$it/$t" } ?: "$it" }
        put("TIT2", ch.title); put("TPE1", ch.artist); put("TPE2", ch.albumArtist); put("TALB", ch.album)
        put("TRCK", numbered("TRCK", ch.track)); put("TPOS", numbered("TPOS", ch.disc))
        if (major == 4) put("TDRC", ch.year, listOf("TYER")) else put("TYER", ch.year, listOf("TDRC"))
        ch.lyrics?.let { lyr ->
            // USLT：文字コード・言語（und＝不明）・説明（空）・本文。時刻付き（SYLT）は新しい歌詞と食い違うので外す
            frames.removeAll { it.first == "USLT" || it.first == "SYLT" }
            if (lyr.isNotEmpty()) {
                val body = if (major == 4) byteArrayOf(3) + "und".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + lyr.toByteArray(Charsets.UTF_8)
                else byteArrayOf(1) + "und".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) + lyr.toByteArray(Charsets.UTF_16LE).let { byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + it }
                frames.add("USLT" to (byteArrayOf(0, 0) + body))
            }
        }
        ch.cover?.let { img ->
            frames.removeAll { it.first == "APIC" }
            // 文字コード 0・MIME・種類 3（表ジャケット）・説明なし・画像
            frames.add("APIC" to (byteArrayOf(0, 0, 0) + ch.coverMime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + img))
        }
        val body = ByteArrayOutputStream()
        frames.forEach { (id, fb) ->
            val len = fb.size - 2
            body.write(id.toByteArray(Charsets.ISO_8859_1))
            body.write(if (major == 4) syncsafeBytes(len) else byteArrayOf((len ushr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
            body.write(fb)
        }
        body.write(ByteArray(1024))
        val n = body.size()
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), major.toByte(), 0, 0) + syncsafeBytes(n) + body.toByteArray()
    }

    /** 非同期化（FF 00 → FF）を元に戻す。 */
    private fun deUnsync(b: ByteArray, from: Int): ByteArray {
        val o = ByteArrayOutputStream(b.size)
        o.write(b, 0, from)
        var i = from
        while (i < b.size) { o.write(b[i].toInt()); if (b[i] == 0xFF.toByte() && i + 1 < b.size && b[i + 1].toInt() == 0) i++; i++ }
        return o.toByteArray()
    }

    private val v22 = mapOf(
        "TT1" to "TIT1", "TT2" to "TIT2", "TT3" to "TIT3", "TP1" to "TPE1", "TP2" to "TPE2", "TP3" to "TPE3", "TP4" to "TPE4",
        "TAL" to "TALB", "TRK" to "TRCK", "TPA" to "TPOS", "TYE" to "TYER", "TCO" to "TCON", "TCM" to "TCOM", "TEN" to "TENC",
        "TBP" to "TBPM", "TCR" to "TCOP", "TPB" to "TPUB", "TSS" to "TSSE", "TXT" to "TEXT", "TLA" to "TLAN", "TLE" to "TLEN",
        "TXX" to "TXXX", "COM" to "COMM", "ULT" to "USLT", "UFI" to "UFID", "WXX" to "WXXX", "TCP" to "TCMP", "TS2" to "TSO2",
        "TSA" to "TSOA", "TSP" to "TSOP", "TST" to "TSOT", "TSC" to "TSOC",
    )

    /** v2.2 や非同期化した v2.3 のタグを、ふつうの v2.3 のタグに作り直す（分からない枠は捨てる）。 */
    private fun upgrade(t0: ByteArray): ByteArray {
        val major = t0[3].toInt()
        val unsync = t0[5].toInt() and 0x80 != 0
        val t = if (unsync) deUnsync(t0.copyOf(minOf(t0.size, 10 + syncsafe(t0, 6))), 10) else t0
        val end = t.size
        val out = ByteArrayOutputStream()
        fun frame(id: String, body: ByteArray) {
            out.write(id.toByteArray(Charsets.ISO_8859_1)); out.write(byteArrayOf((body.size ushr 24).toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()))
            out.write(0); out.write(0); out.write(body)
        }
        var p = 10
        if (major == 2) {
            while (p + 6 <= end) {
                if (t[p].toInt() == 0) break
                val id = String(t, p, 3, Charsets.ISO_8859_1)
                val len = ((t[p + 3].toInt() and 0xFF) shl 16) or ((t[p + 4].toInt() and 0xFF) shl 8) or (t[p + 5].toInt() and 0xFF)
                if (p + 6 + len > end) break
                val body = t.copyOfRange(p + 6, p + 6 + len)
                if (id == "PIC" && body.size > 5) {
                    // PIC：文字コード・形式 3 文字（JPG / PNG）→ APIC：文字コード・MIME
                    val fmt = String(body, 1, 3, Charsets.ISO_8859_1).uppercase()
                    val mime = if (fmt == "PNG") "image/png" else "image/jpeg"
                    frame("APIC", byteArrayOf(body[0]) + mime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + body.copyOfRange(4, body.size))
                } else v22[id]?.let { frame(it, body) }
                p += 6 + len
            }
        } else {
            if (t[5].toInt() and 0x40 != 0) p += 4 + be32(t, 10)
            while (p + 10 <= end) {
                if (t[p].toInt() == 0) break
                val len = be32(t, p + 4)
                if (len < 0 || p + 10 + len > end) break
                out.write(t, p, 10 + len)
                p += 10 + len
            }
        }
        val body = out.toByteArray()
        return byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0) + syncsafeBytes(body.size) + body
    }

    private fun decodeText(b: ByteArray): String? {
        if (b.isEmpty()) return null
        val cs = when (b[0].toInt()) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
        return String(b, 1, b.size - 1, cs).trimEnd('\u0000')
    }

    private fun syncsafe(b: ByteArray, p: Int) = ((b[p].toInt() and 0x7F) shl 21) or ((b[p + 1].toInt() and 0x7F) shl 14) or ((b[p + 2].toInt() and 0x7F) shl 7) or (b[p + 3].toInt() and 0x7F)
    private fun syncsafeBytes(n: Int) = byteArrayOf((n shr 21 and 0x7F).toByte(), (n shr 14 and 0x7F).toByte(), (n shr 7 and 0x7F).toByte(), (n and 0x7F).toByte())
    private fun be32(b: ByteArray, p: Int) = ((b[p].toInt() and 0xFF) shl 24) or ((b[p + 1].toInt() and 0xFF) shl 16) or ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)

    // ------------------------------------------------------------ MP4 / M4A

    private class Box(val type: String, val start: Long, val len: Long)

    private fun mp4(src: File, dst: File, ch: TagChange) {
        RandomAccessFile(src, "r").use { f ->
            val size = f.length()
            val boxes = ArrayList<Box>()
            var p = 0L
            while (p + 8 <= size) {
                f.seek(p)
                var len = f.readInt().toLong() and 0xFFFFFFFFL
                val t = ByteArray(4); f.readFully(t)
                if (len == 1L) len = f.readLong()
                if (len == 0L) len = size - p
                if (len < 8 || p + len > size) throw IOException("bad MP4")
                boxes += Box(String(t, Charsets.ISO_8859_1), p, len)
                p += len
            }
            val moovBox = boxes.singleOrNull { it.type == "moov" } ?: throw IOException("bad MP4")
            if (moovBox.len > 64L * 1024 * 1024) throw IOException("bad MP4")
            val moov = ByteArray(moovBox.len.toInt()); f.seek(moovBox.start); f.readFully(moov)
            val newMoov = editMoov(moov, ch)
            // 目次（moov）は ftyp のすぐ後ろへ（AV アンプなどが最初から順に読んで再生できる形）
            val order = ArrayList<Box>()
            val ftypAt = boxes.indexOfFirst { it.type == "ftyp" }
            boxes.forEachIndexed { i, b -> if (b !== moovBox) { order += b; if (i == ftypAt) order += moovBox } }
            if (ftypAt < 0) order.add(0, moovBox)
            // 音声（mdat）の移動量。mdat が複数あって移動量が違う場合は元の並びのまま
            val newStart = HashMap<Box, Long>()
            var q = 0L
            order.forEach { b -> newStart[b] = q; q += if (b === moovBox) newMoov.size.toLong() else b.len }
            val shifts = boxes.filter { it.type == "mdat" }.map { newStart.getValue(it) - it.start }.distinct()
            val final = if (shifts.size <= 1) order else boxes
            if (final === boxes) {
                newStart.clear(); q = 0L
                boxes.forEach { b -> newStart[b] = q; q += if (b === moovBox) newMoov.size.toLong() else b.len }
            }
            val delta = boxes.filter { it.type == "mdat" }.map { newStart.getValue(it) - it.start }.distinct().singleOrNull()
                ?: throw IOException("This MP4 layout can’t be edited")
            if (delta != 0L && !Mp4Faststart.shiftChunkOffsets(newMoov, 8, newMoov.size, delta)) throw IOException("file too large")
            dst.outputStream().buffered(1 shl 16).use { o ->
                final.forEach { b -> if (b === moovBox) o.write(newMoov) else copyRange(f, b.start, b.len, o) }
            }
        }
    }

    /** moov の udta › meta › ilst を書き換えた新しい moov。 */
    private fun editMoov(moov: ByteArray, ch: TagChange): ByteArray {
        val udta = child(moov, 8, moov.size, "udta")
        val udtaBody = udta?.let { moov.copyOfRange(it.first + 8, it.second) } ?: ByteArray(0)
        val meta = child(udtaBody, 0, udtaBody.size, "meta")
        val newMeta: ByteArray = if (meta == null) {
            M4aWriter.fullBox("meta", 0, 0) { m ->
                m.write(M4aWriter.fullBox("hdlr", 0, 0) { it.writeInt(0); it.writeBytes("mdir"); it.writeBytes("appl"); it.write(ByteArray(9)) })
                m.write(M4aWriter.box("ilst") { it.write(editIlst(ByteArray(0), ch)) })
            }
        } else {
            val mb = udtaBody.copyOfRange(meta.first, meta.second)
            // QuickTime 形式の meta は version/flags の 4 バイトが無い
            val qt = mb.size >= 16 && String(mb, 12, 4, Charsets.ISO_8859_1) == "hdlr"
            val cs = if (qt) 8 else 12
            val il = child(mb, cs, mb.size, "ilst")
            val ilBody = il?.let { mb.copyOfRange(it.first + 8, it.second) } ?: ByteArray(0)
            val newIl = M4aWriter.box("ilst") { it.write(editIlst(ilBody, ch)) }
            val inner = if (il != null) mb.copyOfRange(cs, il.first) + newIl + mb.copyOfRange(il.second, mb.size) else mb.copyOfRange(cs, mb.size) + newIl
            M4aWriter.box("meta") { it.write(mb, 8, cs - 8); it.write(inner) }
        }
        val newUdtaBody = if (meta != null) udtaBody.copyOfRange(0, meta.first) + newMeta + udtaBody.copyOfRange(meta.second, udtaBody.size) else udtaBody + newMeta
        val newUdta = M4aWriter.box("udta") { it.write(newUdtaBody) }
        val body = if (udta != null) moov.copyOfRange(8, udta.first) + newUdta + moov.copyOfRange(udta.second, moov.size) else moov.copyOfRange(8, moov.size) + newUdta
        return M4aWriter.box("moov") { it.write(body) }
    }

    /** 中の箱 type の [開始, 終了)。 */
    private fun child(b: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        var p = from
        while (p + 8 <= to) {
            val len = be32(b, p)
            if (len < 8 || p + len > to) return null
            if (String(b, p + 4, 4, Charsets.ISO_8859_1) == type) return p to p + len
            p += len
        }
        return null
    }

    private fun editIlst(body: ByteArray, ch: TagChange): ByteArray {
        val items = ArrayList<Pair<String, ByteArray>>() // (名前, 箱全体)
        var p = 0
        while (p + 8 <= body.size) {
            val len = be32(body, p)
            if (len < 8 || p + len > body.size) break
            items += String(body, p + 4, 4, Charsets.ISO_8859_1) to body.copyOfRange(p, p + len)
            p += len
        }
        fun data(name: String): ByteArray? = items.firstOrNull { it.first == name }?.second?.let { b -> child(b, 8, b.size, "data")?.let { (s, e) -> b.copyOfRange(s + 16, e) } }
        fun put(name: String, v: ByteArray?, type: Int) {
            val at = items.indexOfFirst { it.first == name }
            items.removeAll { it.first == name }
            if (v == null) return
            val nb = name.toByteArray(Charsets.ISO_8859_1)
            val item = M4aWriter.box(nb) { it.write(M4aWriter.box("data") { d -> d.writeInt(type); d.writeInt(0); d.write(v) }) }
            items.add(if (at >= 0) minOf(at, items.size) else items.size, name to item)
        }
        fun text(name: String, v: String?) { if (v != null) put(name, v.ifEmpty { null }?.toByteArray(Charsets.UTF_8), 1) }
        text("©nam", ch.title); text("©ART", ch.artist); text("aART", ch.albumArtist); text("©alb", ch.album); text("©day", ch.year)
        text("©lyr", ch.lyrics)
        ch.cover?.let { put("covr", it, if (ch.coverMime == "image/png") 14 else 13) }
        // trkn / disk：番号を変え、総数は残す
        fun num(name: String, n: Int?, len: Int) {
            if (n == null) return
            if (n <= 0) { put(name, null, 0); return }
            val b = data(name)?.takeIf { it.size >= 6 }?.copyOf(len) ?: ByteArray(len)
            b[2] = (n shr 8).toByte(); b[3] = n.toByte()
            put(name, b, 0)
        }
        num("trkn", ch.track, 8); num("disk", ch.disc, 6)
        return ByteArrayOutputStream().also { o -> items.forEach { o.write(it.second) } }.toByteArray()
    }

    // ------------------------------------------------------------ WAV

    private fun wav(src: File, dst: File, ch: TagChange) {
        RandomAccessFile(src, "r").use { f ->
            val size = f.length()
            data class Chunk(val id: String, val start: Long, val len: Long) // start＝中身の位置
            val chunks = ArrayList<Chunk>()
            var p = 12L
            while (p + 8 <= size) {
                f.seek(p)
                val id = ByteArray(4); f.readFully(id)
                val len = Integer.reverseBytes(f.readInt()).toLong() and 0xFFFFFFFFL
                val c = Chunk(String(id, Charsets.ISO_8859_1), p + 8, minOf(len, size - p - 8))
                chunks += c
                p += 8 + len + (len and 1)
            }
            fun read(c: Chunk): ByteArray { val b = ByteArray(c.len.toInt()); f.seek(c.start); f.readFully(b); return b }
            val infoChunk = chunks.firstOrNull { it.id == "LIST" && it.len >= 4 && String(read(it), 0, 4, Charsets.ISO_8859_1) == "INFO" }
            val id3Chunk = chunks.firstOrNull { it.id.equals("id3 ", true) }
            // LIST INFO：書き換える項目を入れ替え、ほかは残す
            val subs = ArrayList<Pair<String, ByteArray>>()
            infoChunk?.let { c ->
                val b = read(c); var q = 4
                while (q + 8 <= b.size) {
                    val l = (b[q + 4].toInt() and 0xFF) or ((b[q + 5].toInt() and 0xFF) shl 8) or ((b[q + 6].toInt() and 0xFF) shl 16) or ((b[q + 7].toInt() and 0xFF) shl 24)
                    if (l < 0 || q + 8 + l > b.size) break
                    subs += String(b, q, 4, Charsets.ISO_8859_1) to b.copyOfRange(q + 8, q + 8 + l)
                    q += 8 + l + (l and 1)
                }
            }
            fun sub(id: String, v: String?) {
                if (v == null) return
                val at = subs.indexOfFirst { it.first == id }
                subs.removeAll { it.first == id }
                if (v.isNotEmpty()) subs.add(if (at >= 0) minOf(at, subs.size) else subs.size, id to (v.toByteArray(Charsets.UTF_8) + 0.toByte()))
            }
            sub("INAM", ch.title); sub("IART", ch.artist); sub("IPRD", ch.album); sub("ICRD", ch.year); sub("ITRK", ch.track?.let { if (it > 0) "$it" else "" })
            val info = ByteArrayOutputStream().also { o ->
                o.write("INFO".toByteArray())
                subs.forEach { (id, b) -> o.write(id.toByteArray(Charsets.ISO_8859_1)); o.write(le(b.size)); o.write(b); if (b.size % 2 == 1) o.write(0) }
            }.toByteArray()
            val id3 = id3(id3Chunk?.let { read(it) }?.takeIf { it.size >= 10 && String(it, 0, 3, Charsets.ISO_8859_1) == "ID3" }, ch)
            dst.outputStream().buffered(1 shl 16).use { o ->
                // 大きさは後で分かるので、先に合計を計算
                var total = 4L
                val keep = chunks.filter { it !== infoChunk && it !== id3Chunk }
                keep.forEach { total += 8 + it.len + (it.len and 1) }
                total += 8 + info.size + (info.size and 1) + 8 + id3.size + (id3.size and 1)
                if (total > 0xFFFFFFFFL) throw IOException("file too large")
                o.write("RIFF".toByteArray()); o.write(le(total.toInt())); o.write("WAVE".toByteArray())
                keep.forEach { c ->
                    o.write(c.id.toByteArray(Charsets.ISO_8859_1)); o.write(le(c.len.toInt()))
                    copyRange(f, c.start, c.len, o); if (c.len % 2 == 1L) o.write(0)
                }
                o.write("LIST".toByteArray()); o.write(le(info.size)); o.write(info); if (info.size % 2 == 1) o.write(0)
                o.write("id3 ".toByteArray()); o.write(le(id3.size)); o.write(id3); if (id3.size % 2 == 1) o.write(0)
            }
        }
    }

    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v ushr 24).toByte())

    // ------------------------------------------------------------ 共通

    private fun readUpTo(inp: InputStream, b: ByteArray): Int {
        var n = 0
        while (n < b.size) { val k = inp.read(b, n, b.size - n); if (k <= 0) break; n += k }
        return n
    }

    private fun copyRest(f: RandomAccessFile, from: Long, o: OutputStream) = copyRange(f, from, f.length() - from, o)

    private fun copyRange(f: RandomAccessFile, from: Long, len: Long, o: OutputStream) {
        f.seek(from)
        val b = ByteArray(1 shl 16)
        var left = len
        while (left > 0) {
            val n = f.read(b, 0, minOf(b.size.toLong(), left).toInt())
            if (n <= 0) throw IOException("unexpected end of file")
            o.write(b, 0, n); left -= n
        }
    }
}
