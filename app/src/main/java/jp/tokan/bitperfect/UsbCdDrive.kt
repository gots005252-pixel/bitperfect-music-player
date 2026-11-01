package jp.tokan.bitperfect

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock

/** CD の 1 トラック（TOC の内容）。lba は開始セクタ、sectors は長さ。 */
data class CdTrack(val number: Int, val lba: Int, val sectors: Int, val audio: Boolean) {
    val durationMs: Long get() = sectors * 1000L / 75
}

/** CD の目次。leadout は最終トラックの終わり（セクタ）。 */
data class CdToc(val first: Int, val last: Int, val tracks: List<CdTrack>, val leadout: Int)

class CdException(message: String, val kind: Kind = Kind.OTHER) : IOException(message) {
    /**
     * DISCONNECTED＝ドライブが本当に外れた（USB の一覧から消えた）。開き直すしかない。
     * TRANSPORT＝つながったまま通信が乱れた・返事が遅れた（立て直し済み）。同じ接続のまま、やり直せばよい。
     */
    enum class Kind { NO_DISC, NOT_READY, DISCONNECTED, TRANSPORT, OTHER }
}

/**
 * 一般的な USB 接続の CD/DVD ドライブ（パソコン用の外付けドライブ）を直接操作する。
 *
 * Android は光学ドライブをマウントしないため、USB マスストレージ（Bulk-Only Transport）で
 * SCSI MMC コマンドを送る：INQUIRY（機種名）、READ TOC（目次）、READ CD（音楽データ 2352 バイト/セクタ）、
 * START STOP UNIT（取り出し）。OS の音声処理は通らず、ディスクのデータをそのまま読む。
 */
class UsbCdDrive private constructor(
    private val conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    val device: UsbDevice,
    private val um: UsbManager,
) : AutoCloseable {
    var vendor = ""; private set
    var product = ""; private set
    private var tag = 1
    private val lun = 0

    val name: String get() = listOf(vendor, product).filter { it.isNotBlank() }.joinToString(" ").ifBlank { device.productName ?: "USB CD drive" }

    /** USB の一覧にまだ居るか（本当に外れたのか、つながったまま通信が乱れただけかの見分け）。 */
    fun attached(): Boolean = runCatching { um.deviceList.values.any { it.deviceName == device.deviceName } }.getOrDefault(true)

    private val memoKey get() = "%04x:%04x".format(device.vendorId, device.productId)

    companion object {
        private const val ACTION_PERMISSION = "jp.tokan.bitperfect.USB_CD_PERMISSION"
        const val SECTOR = 2352
        // 1 回に読むセクタ数の段階：52＝122,304 バイト（多くのドライブの上限 120KB 程度）→ 26＝61,152 バイト（64KB 以内）→ 13＝30,576 バイト。
        // 大きな転送を受け付けない USB 変換チップは、断る代わりに黙って止まる（待ち時間切れになる）ことが多い。
        // そのときは段階を下げて同じ場所を読み直し、うまくいった大きさはドライブごとに覚えて次回から使う
        private val CHUNKS = intArrayOf(52, 26, 13)
        private val chunkMemo = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private var memoPrefs: android.content.SharedPreferences? = null
        private fun loadMemo(ctx: Context) {
            if (memoPrefs != null) return
            memoPrefs = ctx.applicationContext.getSharedPreferences("cd_drives", Context.MODE_PRIVATE).also { p ->
                p.all.forEach { (k, v) -> (v as? Int)?.takeIf { it in CHUNKS }?.let { chunkMemo[k] = it } }
            }
        }
        private fun rememberChunk(key: String, n: Int) { chunkMemo[key] = n; memoPrefs?.edit()?.putInt(key, n)?.apply() }

        /** 接続中の USB マスストレージ（Bulk-Only）機器。CD ドライブかどうかは開いて INQUIRY で確かめる。 */
        fun candidates(ctx: Context): List<UsbDevice> {
            val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            // CD/DVD ドライブが名乗ることの多いサブクラス 2（MMC）を先に
            return um.deviceList.values.filter { d -> massStorage(d) != null }.sortedBy { if (massStorage(it)?.interfaceSubclass == 2) 0 else 1 }
        }

        private fun massStorage(d: UsbDevice): UsbInterface? =
            (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && it.interfaceProtocol == 0x50 // Bulk-Only
            }

        fun hasPermission(ctx: Context, d: UsbDevice) = (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).hasPermission(d)

        /** 利用者に USB 機器の使用許可を求める（ダイアログ）。 */
        suspend fun requestPermission(ctx: Context, d: UsbDevice): Boolean {
            val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            if (um.hasPermission(d)) return true
            return suspendCancellableCoroutine { cont ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        runCatching { ctx.unregisterReceiver(this) }
                        if (cont.isActive) cont.resume(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                    }
                }
                val filter = IntentFilter(ACTION_PERMISSION)
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else @Suppress("UnspecifiedRegisterReceiverFlag") ctx.registerReceiver(receiver, filter)
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ACTION_PERMISSION).setPackage(ctx.packageName), flags)
                um.requestPermission(d, pi)
                cont.invokeOnCancellation { runCatching { ctx.unregisterReceiver(receiver) } }
            }
        }

        /** 開いて CD/DVD ドライブか確かめる。違えば null。 */
        fun open(ctx: Context, d: UsbDevice): UsbCdDrive? {
            val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            loadMemo(ctx)
            val intf = massStorage(d) ?: return null
            var epIn: UsbEndpoint? = null; var epOut: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val e = intf.getEndpoint(i)
                if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (e.direction == UsbConstants.USB_DIR_IN) epIn = e else epOut = e
            }
            if (epIn == null || epOut == null) return null
            val conn = um.openDevice(d) ?: return null
            // OS のストレージ用ドライバが掴んでいても、切り離して使う（force = true）
            if (!conn.claimInterface(intf, true)) { conn.close(); return null }
            val drive = UsbCdDrive(conn, intf, epIn, epOut, d, um)
            // 接続直後・許可直後は OS のストレージ用ドライバがまだドライブとやり取りしていることがあり、
            // 途中のデータが残っていると最初の命令が失敗する。通信を初期化し、少し待ってから何度か確かめる
            var lastErr: Exception? = null
            repeat(4) { attempt ->
                try {
                    drive.recover()
                    Thread.sleep(if (attempt == 0) 300L else 700L)
                    val ok = drive.inquiry()
                    DiagLog.add("cd", "opened ${drive.name} (USB ${"%04x:%04x".format(d.vendorId, d.productId)}, attempt ${attempt + 1}) · ${if (ok) "CD/DVD drive" else "not a CD drive"} · read size ${drive.chunk} sectors")
                    return if (ok) drive else { drive.close(); null }
                } catch (e: Exception) { lastErr = e }
            }
            drive.close()
            DiagLog.add("cd", "open failed for ${d.productName ?: d.deviceName}: ${lastErr?.let { it.javaClass.simpleName + ": " + it.message }}")
            return null
        }
    }

    override fun close() {
        runCatching { conn.releaseInterface(intf) }
        conn.close()
    }

    // ---- SCSI コマンド ----

    /** INQUIRY：機種名を読み、CD/DVD ドライブ（周辺機器の種類 5）なら true。 */
    private fun inquiry(): Boolean {
        val r = command(byteArrayOf(0x12, 0, 0, 0, 36, 0), 36, timeoutMs = 5000)
        vendor = String(r, 8, 8, Charsets.US_ASCII).trim()
        product = String(r, 16, 16, Charsets.US_ASCII).trim()
        return (r[0].toInt() and 0x1F) == 5
    }

    /** ディスクが読める状態か。読めなければ理由を CdException で。 */
    fun testUnitReady() {
        // ディスクを入れ替えた直後は「状態が変わった」（UNIT ATTENTION）が 1〜2 回返るので、すぐ聞き直す
        repeat(3) {
            try { command(ByteArray(6), 0, timeoutMs = 5000); return } catch (e: ScsiError) {
                if (e.senseKey == 6) return@repeat
                throw unitError(e)
            }
        }
        try {
            command(ByteArray(6), 0, timeoutMs = 5000)
        } catch (e: ScsiError) { throw unitError(e) }
    }

    private fun unitError(e: ScsiError): CdException = when (e.asc) {
        0x3A -> CdException("No disc", CdException.Kind.NO_DISC)
        0x04, 0x28, 0x29 -> CdException("Drive is getting ready", CdException.Kind.NOT_READY)
        else -> CdException("Drive not ready (${e.describe()})", CdException.Kind.NOT_READY)
    }

    /** 通信の立て直し（Bulk-Only のリセットと送受信の足並みの合わせ直し。残っている応答も読み捨てる）。 */
    @Synchronized
    fun recover() {
        resetRecovery()
        val junk = ByteArray(512)
        repeat(4) { if (conn.bulkTransfer(epIn, junk, junk.size, 50) <= 0) return }
    }


    /** READ TOC（形式 0）：トラックの開始位置と、音楽かデータか。 */
    fun readToc(): CdToc {
        val r = command(byteArrayOf(0x43, 0, 0, 0, 0, 0, 1, 0x03, 0x24.toByte(), 0), 804, timeoutMs = 15000)
        val len = ((r[0].toInt() and 0xFF) shl 8) or (r[1].toInt() and 0xFF)
        val first = r[2].toInt() and 0xFF
        val last = r[3].toInt() and 0xFF
        data class E(val no: Int, val control: Int, val lba: Int)
        val es = mutableListOf<E>()
        var p = 4
        while (p + 8 <= minOf(len + 2, r.size)) {
            val control = r[p + 1].toInt() and 0x0F
            val no = r[p + 2].toInt() and 0xFF
            val lba = ByteBuffer.wrap(r, p + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            es += E(no, control, lba)
            p += 8
        }
        val lead = es.firstOrNull { it.no == 0xAA } ?: throw CdException("Could not read the disc's table of contents")
        val tr = es.filter { it.no in 1..99 }.sortedBy { it.no }
        if (tr.isEmpty()) throw CdException("No tracks on this disc")
        val tracks = tr.mapIndexed { i, e ->
            val next = tr.getOrNull(i + 1)?.lba ?: lead.lba
            // 次がデータトラック（CD-EXTRA）なら、その前のセッション間の空き 11,400 セクタは含めない
            val end = if (next != lead.lba && tr[i + 1].control and 0x04 != 0 && e.control and 0x04 == 0) next - 11400 else next
            CdTrack(e.no, e.lba, (end - e.lba).coerceAtLeast(0), e.control and 0x04 == 0)
        }
        return CdToc(first, last, tracks, lead.lba)
    }

    /** CD-TEXT（ディスクに記録された曲名など）。なければ空。添字 0 がアルバム、1〜 が各トラック。 */
    fun readCdText(): Pair<Map<Int, String>, Map<Int, String>> {
        val r = try {
            val head = command(byteArrayOf(0x43, 0, 5, 0, 0, 0, 0, 0, 4, 0), 4, timeoutMs = 8000)
            val len = (((head[0].toInt() and 0xFF) shl 8) or (head[1].toInt() and 0xFF)) + 2
            if (len <= 4) return emptyMap<Int, String>() to emptyMap()
            command(byteArrayOf(0x43, 0, 5, 0, 0, 0, 0, (len shr 8).toByte(), len.toByte(), 0), len, timeoutMs = 8000)
        } catch (_: Exception) { return emptyMap<Int, String>() to emptyMap() }
        return CdText.parse(r)
    }

    /**
     * READ CD：音楽セクタを読む（2352 バイト/セクタ、16bit リトルエンディアンのステレオ）。
     * [count] セクタを [dst] へ。読めない箇所は CdException。
     */
    // 1 回に読むセクタ数。大きいほど往復が減って速い。断られた・止まったら段階を下げる（ドライブごとに覚える）
    @Volatile var chunk = chunkMemo[memoKey] ?: CHUNKS[0]; private set

    fun readAudio(lba: Int, count: Int, dst: ByteArray, off: Int = 0) {
        var done = 0
        var transportRetries = 0
        while (done < count) {
            val n = minOf(chunk, count - done)
            val l = lba + done
            val cdb = byteArrayOf(
                0xBE.toByte(), 0x04, // 期待するセクタ種別：CD-DA
                (l shr 24).toByte(), (l shr 16).toByte(), (l shr 8).toByte(), l.toByte(),
                (n shr 16).toByte(), (n shr 8).toByte(), n.toByte(),
                0x10, 0, 0, // ユーザーデータのみ（サブチャンネルなし）
            )
            try {
                commandInto(cdb, dst, off + done * SECTOR, n * SECTOR, timeoutMs = 20000)
            } catch (e: IOException) {
                // 本当に外れた：上で開き直す。ディスクの読み取りエラー（傷など）：上で小さく区切って読み直す
                if (e !is CdException || e.kind != CdException.Kind.TRANSPORT) throw e
                // 通信が止まった（大きな転送を受け付けないドライブに多い）：1 段小さくして同じ場所をもう一度（通信は立て直し済み）
                val smaller = CHUNKS.firstOrNull { it < chunk }
                if (smaller != null && n > smaller) {
                    DiagLog.add("cd", "read at sector $l (${n} sectors) failed: ${e.message} — reading ${smaller} sectors at a time from now on")
                    chunk = smaller; rememberChunk(memoKey, smaller)
                    continue
                }
                // 通信が乱れただけ（立て直し済み）なら、同じ大きさで 2 回まではやり直す
                if (++transportRetries <= 2) {
                    DiagLog.add("cd", "read at sector $l (${n} sectors): ${e.message} — retrying (${transportRetries}/2)")
                    continue
                }
                throw e
            }
            done += n
            transportRetries = 0
        }
    }

    /** 回転速度を下げる（静かに読む）。KB/s 単位、0xFFFF で最大。対応しないドライブは無視する。 */
    fun setSpeed(kbPerSec: Int) {
        runCatching {
            command(byteArrayOf(0xBB.toByte(), 0, (kbPerSec shr 8).toByte(), kbPerSec.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0, 0, 0, 0, 0, 0), 0, timeoutMs = 5000)
        }
    }

    /** トレイを開ける（ディスクを取り出す）。 */
    fun eject() {
        runCatching { command(byteArrayOf(0x1E, 0, 0, 0, 0, 0), 0, timeoutMs = 3000) } // 取り出し禁止の解除
        command(byteArrayOf(0x1B, 0, 0, 0, 0x02, 0), 0, timeoutMs = 15000)
    }

    // ---- 書き込み（CD-R に音楽 CD を作る）----

    /** ディスクの状態。blank＝空の CD-R/RW、capacitySectors＝書ける量、erasable＝CD-RW。 */
    data class DiscInfo(val blank: Boolean, val appendable: Boolean, val erasable: Boolean, val capacitySectors: Int)

    /** READ DISC INFORMATION。 */
    fun discInfo(): DiscInfo {
        val r = command(byteArrayOf(0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0), 34, timeoutMs = 10000)
        val status = r[2].toInt() and 3
        val m = r[21].toInt() and 0xFF; val sec = r[22].toInt() and 0xFF; val f = r[23].toInt() and 0xFF
        val leadOut = (m * 60 + sec) * 75 + f - 150
        return DiscInfo(status == 0, status == 1, r[2].toInt() and 0x10 != 0, if (status == 0 && m in 1..99) leadOut else 0)
    }

    /** このドライブが CD-R に書けるか（モードページ 2A の機能情報）。分からなければ true とみなす。 */
    fun canWriteCdR(): Boolean = try {
        val r = command(byteArrayOf(0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0), 64, timeoutMs = 5000)
        val p = 8 + (((r[6].toInt() and 0xFF) shl 8) or (r[7].toInt() and 0xFF))
        if ((r[p].toInt() and 0x3F) != 0x2A) true else (r[p + 3].toInt() and 0x01) != 0
    } catch (_: Exception) { true }

    /**
     * 書き込みの設定（モードページ 05）：Track-At-Once・音楽（2352 バイト／セクタ）・最後に閉じる（普通の CD プレーヤーで再生可）。
     * [test] = true なら試し書き（レーザーを当てずに動作だけ確かめる）。
     */
    fun setWriteParameters(test: Boolean) {
        val cur = command(byteArrayOf(0x5A, 0x08, 0x05, 0, 0, 0, 0, 0, 68, 0), 68, timeoutMs = 5000)
        val blockDescLen = ((cur[6].toInt() and 0xFF) shl 8) or (cur[7].toInt() and 0xFF)
        val p = 8 + blockDescLen
        val pageLen = (cur[p + 1].toInt() and 0xFF) + 2
        val page = cur.copyOfRange(p, minOf(cur.size, p + pageLen))
        page[0] = (page[0].toInt() and 0x3F).toByte()                         // PS ビットは落とす
        page[2] = ((0x40) or (if (test) 0x10 else 0) or 0x01).toByte()        // BUFE（バッファ不足防止）・試し書き・TAO
        page[3] = 0x00                                                        // 1 セッションで閉じる・音楽トラック（2ch・強調なし）
        page[4] = 0x00                                                        // データ形式：音楽 2352 バイト
        page[8] = 0x00                                                        // セッション形式：CD-DA
        val buf = ByteArray(8 + page.size)
        System.arraycopy(page, 0, buf, 8, page.size)
        commandInto(byteArrayOf(0x55, 0x10, 0, 0, 0, 0, 0, (buf.size shr 8).toByte(), buf.size.toByte(), 0), buf, 0, buf.size, 10000, out = true)
    }

    /** 書き込みの速さ（KB/s、0xFFFF＝最高）。対応しないドライブは無視。 */
    fun setWriteSpeed(kbPerSec: Int) {
        runCatching {
            command(byteArrayOf(0xBB.toByte(), 0, 0xFF.toByte(), 0xFF.toByte(), (kbPerSec shr 8).toByte(), kbPerSec.toByte(), 0, 0, 0, 0, 0, 0), 0, timeoutMs = 5000)
        }
    }

    /** 次に書ける位置（READ TRACK INFORMATION、書き込み中のトラック）。 */
    fun nextWritableAddress(): Int {
        val r = command(byteArrayOf(0x52, 0x01, 0, 0, 0, 0xFF.toByte(), 0, 0, 36, 0), 36, timeoutMs = 10000)
        return ByteBuffer.wrap(r, 12, 4).order(ByteOrder.BIG_ENDIAN).int
    }

    /** WRITE(10)：音楽セクタ（2352 バイト）を [count] 個書く。 */
    fun writeAudio(lba: Int, count: Int, src: ByteArray, off: Int = 0) {
        val cdb = byteArrayOf(0x2A, 0, (lba shr 24).toByte(), (lba shr 16).toByte(), (lba shr 8).toByte(), lba.toByte(), 0, (count shr 8).toByte(), count.toByte(), 0)
        var tries = 0
        while (true) {
            try { commandInto(cdb, src, off, count * SECTOR, 30000, out = true); return } catch (e: ScsiError) {
                // ドライブのバッファが一杯（準備中）なら少し待って同じ場所をもう一度
                if (e.senseKey == 2 && e.asc == 0x04 && ++tries < 200) { Thread.sleep(50); continue }
                throw CdException("Write error (${e.describe()})")
            }
        }
    }

    /** 書き込みを確定（キャッシュの書き出し）。 */
    fun synchronizeCache() { command(byteArrayOf(0x35, 0x02, 0, 0, 0, 0, 0, 0, 0, 0), 0, timeoutMs = 10000); waitReady(600_000) }

    /** トラックを閉じる（TAO）。 */
    fun closeTrack(number: Int) { command(byteArrayOf(0x5B, 0x01, 0x01, 0, (number shr 8).toByte(), number.toByte(), 0, 0, 0, 0), 0, timeoutMs = 10000); waitReady(600_000) }

    /** セッションを閉じる＝ディスクを完成させる（目次を書く。1〜2 分かかる）。 */
    fun closeSession() { command(byteArrayOf(0x5B, 0x01, 0x02, 0, 0, 0, 0, 0, 0, 0), 0, timeoutMs = 10000); waitReady(900_000) }

    /** CD-RW を消去する（短時間の消去）。 */
    fun eraseQuick() { command(byteArrayOf(0xA1.toByte(), 0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0, timeoutMs = 10000); waitReady(900_000) }

    /** 長い処理（Immed で返った後の書き込み・確定）が終わるまで待つ。 */
    fun waitReady(maxMs: Long) {
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            try { command(ByteArray(6), 0, timeoutMs = 5000); return } catch (e: ScsiError) {
                if (e.senseKey == 2 && e.asc == 0x04) { Thread.sleep(500); continue } // まだ処理中
                throw CdException("Drive error (${e.describe()})")
            }
        }
        throw CdException("The drive did not finish in time")
    }

    // ---- Bulk-Only Transport ----

    private class ScsiError(val senseKey: Int, val asc: Int, val ascq: Int) : IOException("SCSI error") {
        fun describe() = "sense %X/%02X/%02X".format(senseKey, asc, ascq)
    }

    private fun command(cdb: ByteArray, dataLen: Int, timeoutMs: Int): ByteArray {
        val buf = ByteArray(dataLen)
        commandInto(cdb, buf, 0, dataLen, timeoutMs)
        return buf
    }

    @Synchronized
    private fun commandInto(cdb: ByteArray, dst: ByteArray, off: Int, len: Int, timeoutMs: Int, out: Boolean = false) {
        val status = try { transfer(cdb, dst, off, len, timeoutMs, out) } catch (e: CdException) {
            DiagLog.add("cd", "command 0x%02X: %s".format(cdb[0].toInt() and 0xFF, e.message) + if (e.kind == CdException.Kind.DISCONNECTED) " (drive no longer on USB)" else " (still connected, link reset)")
            throw e
        }
        if (status != 0) {
            val sense = requestSense()
            throw ScsiError(sense[2].toInt() and 0x0F, sense[12].toInt() and 0xFF, sense[13].toInt() and 0xFF)
        }
    }

    private fun requestSense(): ByteArray {
        val s = ByteArray(18)
        transfer(byteArrayOf(0x03, 0, 0, 0, 18, 0), s, 0, 18, 5000)
        return s
    }

    /**
     * 通信の失敗の後始末と、その種類の判定。
     * ・USB の一覧から消えていれば DISCONNECTED（開き直すしかない）
     * ・つながったままなら、Bulk-Only の決まり（リセット回復）で立て直してから TRANSPORT（同じ接続でやり直せる）
     */
    private fun failure(what: String): CdException {
        if (attached()) {
            if (runCatching { resetRecovery() }.getOrDefault(false)) return CdException("USB transfer problem ($what)", CdException.Kind.TRANSPORT)
            // 立て直しの命令も通らない：抜けた直後で一覧の更新が遅れているだけかもしれないので、少し待って確かめ直す
            Thread.sleep(500)
            if (attached() && runCatching { resetRecovery() }.getOrDefault(false)) return CdException("USB transfer problem ($what)", CdException.Kind.TRANSPORT)
        }
        return CdException("Lost connection to the CD drive ($what)", CdException.Kind.DISCONNECTED)
    }

    /**
     * bulkTransfer の失敗（-1）は「止められた（STALL）」と「待ち時間切れ」の区別が付かない。
     * すぐ返ってきたら STALL、待ち時間いっぱいかかったら時間切れとみなす。
     * 時間切れのときに停止解除（CLEAR_FEATURE）を送ると、ドライブ側だけ送受信の順番（データトグル）が初期化され、
     * スマホ側と食い違って以後の通信がすべて失敗する。時間切れはリセット回復で立て直す。
     */
    private fun timedOut(startedAt: Long, timeoutMs: Int) = android.os.SystemClock.elapsedRealtime() - startedAt >= timeoutMs * 8L / 10

    /** CBW → データ → CSW。戻り値は CSW の状態（0 = 成功）。 */
    @android.annotation.SuppressLint("NewApi") // offset 付き bulkTransfer は API 28+（それ未満は scratch 経由）
    private fun transfer(cdb: ByteArray, dst: ByteArray, off: Int, len: Int, timeoutMs: Int, out: Boolean = false): Int {
        val t = tag++
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        cbw.putInt(0x43425355).putInt(t).putInt(len)
        cbw.put(if (len > 0 && !out) 0x80.toByte() else 0).put(lun.toByte()).put(cdb.size.toByte())
        cbw.put(cdb.copyOf(16))
        val c = cbw.array()
        if (conn.bulkTransfer(epOut, c, 31, 5000) != 31) throw failure("command not accepted")
        var got = 0
        var stalled = false
        val scratch = if (Build.VERSION.SDK_INT >= 28) null else ByteArray(minOf(len, 16384).coerceAtLeast(1))
        // 書き込み（パソコン → ドライブ）のデータ
        if (out) {
            while (got < len) {
                val want = if (scratch == null) len - got else minOf(16384, len - got)
                val t0 = android.os.SystemClock.elapsedRealtime()
                val n = if (scratch == null) conn.bulkTransfer(epOut, dst, off + got, want, timeoutMs)
                else { System.arraycopy(dst, off + got, scratch, 0, want); conn.bulkTransfer(epOut, scratch, want, timeoutMs) }
                if (n <= 0) { if (timedOut(t0, timeoutMs)) throw failure("timed out sending data"); stalled = true; break }
                got += n
            }
            if (stalled) clearHalt(epOut)
            got = len // 受信の繰り返しは行わない
        }
        while (got < len) {
            val want = if (scratch == null) len - got else minOf(16384, len - got) // Android 9 以降は一度に、古い Android は 16KB ずつ
            val t0 = android.os.SystemClock.elapsedRealtime()
            val n = if (scratch == null) {
                conn.bulkTransfer(epIn, dst, off + got, want, timeoutMs)
            } else {
                conn.bulkTransfer(epIn, scratch, want, timeoutMs).also { if (it > 0) System.arraycopy(scratch, 0, dst, off + got, it) }
            }
            if (n < 0) {
                // 時間切れ（大きな転送で黙って止まるドライブなど）：停止解除は送らず、リセット回復で立て直す
                if (timedOut(t0, timeoutMs)) throw failure("timed out after ${got} of ${len} bytes")
                stalled = true; break
            }
            if (n == 0) break
            got += n
            if (n < want) break // 短いパケット＝データ終わり
        }
        if (stalled) clearHalt(epIn)
        // CSW（13 バイト）。止まっていれば解除して読み直す
        val csw = ByteArray(13)
        var t1 = android.os.SystemClock.elapsedRealtime()
        var r = conn.bulkTransfer(epIn, csw, 13, timeoutMs)
        if (r < 0 && !timedOut(t1, timeoutMs)) { clearHalt(epIn); t1 = android.os.SystemClock.elapsedRealtime(); r = conn.bulkTransfer(epIn, csw, 13, timeoutMs) }
        if (r != 13) throw failure(if (r < 0 && timedOut(t1, timeoutMs)) "no status from the drive in time" else "status not received")
        val bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != 0x53425355 || bb.getInt(4) != t) throw failure("unexpected response")
        val status = csw[12].toInt() and 0xFF
        if (status == 2) throw failure("phase error")
        if (status == 0 && stalled) return 1
        return status
    }

    private fun clearHalt(ep: UsbEndpoint) {
        conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 2000) // CLEAR_FEATURE(ENDPOINT_HALT)
    }

    /**
     * Bulk-Only のリセット回復（USB Mass Storage Bulk-Only Transport 1.0 の 5.3.4）：
     * Bulk-Only Mass Storage Reset でドライブの処理を打ち切り、SET_INTERFACE で両側の送受信の順番（データトグル）を
     * 初期化し直す（Linux はドライブが SET_INTERFACE を断っても、両方の端点の停止解除と自分側の初期化を行う）。
     * CLEAR_FEATURE だけだとドライブ側しか初期化されず、スマホ側と食い違うことがある。
     */
    private fun resetRecovery(): Boolean {
        val ok = conn.controlTransfer(0x21, 0xFF, 0, intf.id, null, 0, 2000) >= 0
        if (!conn.setInterface(intf)) { clearHalt(epIn); clearHalt(epOut) }
        return ok
    }
}

/** CD-TEXT の解析（18 バイトのパック）。日本語盤の多くは Shift_JIS（MS-JIS）。 */
object CdText {
    fun parse(r: ByteArray): Pair<Map<Int, String>, Map<Int, String>> {
        val titles = HashMap<Int, String>()
        val performers = HashMap<Int, String>()
        for ((type, target) in listOf(0x80 to titles, 0x81 to performers)) {
            val bytes = java.io.ByteArrayOutputStream()
            var firstTrack = -1
            var dbcs = false
            var p = 4
            while (p + 18 <= r.size) {
                val t = r[p].toInt() and 0xFF
                val block = (r[p + 3].toInt() shr 4) and 0x07
                if (t == type && block == 0) {
                    if (firstTrack < 0) { firstTrack = r[p + 1].toInt() and 0x7F; dbcs = r[p + 3].toInt() and 0x80 != 0 }
                    bytes.write(r, p + 4, 12)
                }
                p += 18
            }
            if (firstTrack < 0) continue
            val all = bytes.toByteArray()
            val cs = if (dbcs) charset("Shift_JIS") else Charsets.ISO_8859_1
            val step = if (dbcs) 2 else 1
            var track = firstTrack
            var start = 0
            var prev = ""
            var i = 0
            while (i + step <= all.size && track <= 99) {
                val isNul = if (dbcs) all[i] == 0.toByte() && all[i + 1] == 0.toByte() else all[i] == 0.toByte()
                if (isNul) {
                    var s = String(all, start, i - start, cs).trim()
                    if (s == "\t" || s == "\t\t") s = prev // 前と同じ
                    if (s.isNotEmpty()) target[track] = s
                    prev = s; track++; start = i + step
                }
                i += step
            }
        }
        return titles to performers
    }
}

/**
 * USB の CD ドライブを 1 つだけ開いて、取り込み（Ripper）と書き込み（Burner）で共有する。
 * 画面を切り替えるたびに開き直すと、そのたびに OS のドライバと奪い合いになり失敗しやすいため、
 * 一度開いたら抜かれるまで開いたままにする。
 */
object CdDriveHub {
    sealed class Result {
        class Ok(val drive: UsbCdDrive) : Result()
        object NoDrive : Result()
        object Denied : Result()
        object NotCd : Result()
    }

    private var drive: UsbCdDrive? = null
    private val mutex = kotlinx.coroutines.sync.Mutex()

    /** ドライブを得る（必要なら使用許可を求めて開く）。[onAsking] は許可の確認を出す直前に呼ぶ。 */
    suspend fun acquire(ctx: Context, onAsking: () -> Unit): Result = mutex.withLock {
        run {
            val devs = UsbCdDrive.candidates(ctx)
            if (devs.isEmpty()) { closeHeld(); return Result.NoDrive }
            drive?.let { d -> if (devs.any { it.deviceName == d.device.deviceName }) return Result.Ok(d) else closeHeld() }
            var permitted = false
            for (d in devs) {
                if (!UsbCdDrive.hasPermission(ctx, d)) {
                    onAsking()
                    if (!UsbCdDrive.requestPermission(ctx, d)) continue
                    // 許可した直後は OS 側の初期化と重なりやすいので少し待つ
                    kotlinx.coroutines.delay(1000)
                }
                permitted = true
                val opened = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { UsbCdDrive.open(ctx, d) }
                if (opened != null) { drive = opened; return Result.Ok(opened) }
            }
            if (permitted) Result.NotCd else Result.Denied
        }
    }

    /** 通信が切れたとき：閉じて、次は開き直す。 */
    fun invalidate() { closeHeld() }

    private fun closeHeld() { runCatching { drive?.close() }; drive = null }
}
