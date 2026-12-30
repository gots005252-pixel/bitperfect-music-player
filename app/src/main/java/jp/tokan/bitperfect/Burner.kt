package jp.tokan.bitperfect

import android.content.Context
import android.media.AudioFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

data class BurnState(
    val phase: Phase = Phase.IDLE,
    val driveName: String = "",
    val canWrite: Boolean = true,
    val disc: UsbCdDrive.DiscInfo? = null,
    val step: String = "",
    val current: Int = 0,
    val total: Int = 0,
    val progress: Float = 0f,
    val message: String? = null,
) {
    enum class Phase { IDLE, LOADING, NO_DRIVE, NEED_PERMISSION, NOT_CD_DRIVE, NO_DISC, READY, PREPARING, WRITING, FINALIZING, DONE, ERROR }
    val busy get() = phase == Phase.PREPARING || phase == Phase.WRITING || phase == Phase.FINALIZING
}

/**
 * プレイリストから音楽 CD を作る（USB の CD/DVD ドライブ・空の CD-R）。
 * 1. 準備：各曲をデコードし、CD の形式（44.1kHz・16bit・ステレオ）にそろえて一時ファイルへ
 *    （すでに CD 形式の曲は値をそのまま。違う周波数は高精度に変換、16bit を超える音源は TPDF ディザで 16bit に）
 * 2. 書き込み：Track-At-Once（曲間 2 秒）で 1 曲ずつ書き、最後にディスクを閉じる（普通の CD プレーヤーで再生可）
 */
object Burner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(BurnState())
    val state: StateFlow<BurnState> = _state
    private var drive: UsbCdDrive? = null
    private var job: Job? = null

    private var prefs: android.content.SharedPreferences? = null
    /** 書き込み速度（倍速。0 = 最高）。遅いほど古いプレーヤーで読みやすいことがある。 */
    var speed: Int
        get() = prefs?.getInt("burn_speed", 0) ?: 0
        set(v) { prefs?.edit()?.putInt("burn_speed", v)?.apply() }
    /** 本番の前に試し書き（レーザーを当てずに最後まで流す）をする。 */
    var testFirst: Boolean
        get() = prefs?.getBoolean("burn_test", false) ?: false
        set(v) { prefs?.edit()?.putBoolean("burn_test", v)?.apply() }
    var ejectWhenDone: Boolean
        get() = prefs?.getBoolean("burn_eject", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("burn_eject", v)?.apply() }

    const val GAP_SECTORS = 150   // TAO の曲間（2 秒）
    const val MIN_SECTORS = 300   // 1 曲は最低 4 秒（CD の規格）

    fun loadPrefs(ctx: Context) { if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("burn", Context.MODE_PRIVATE) }

    /** 曲の長さ → CD 上のセクタ数（1 セクタ = 1/75 秒）。 */
    fun sectorsOf(t: Track) = maxOf(MIN_SECTORS, ((t.durationMs * 75 + 999) / 1000).toInt())
    fun sectorsNeeded(tracks: List<Track>) = tracks.sumOf { sectorsOf(it) } + GAP_SECTORS * tracks.size

    /** ドライブとディスクを確かめる。 */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        loadPrefs(app)
        if (job?.isActive == true || _state.value.busy) return
        job = scope.launch { connect(app) }
    }

    private suspend fun connect(ctx: Context) {
        _state.value = BurnState(phase = BurnState.Phase.LOADING, step = "Looking for a CD drive…")
        val dr = when (val r = CdDriveHub.acquire(ctx) { _state.value = BurnState(phase = BurnState.Phase.NEED_PERMISSION) }) {
            is CdDriveHub.Result.Ok -> r.drive
            CdDriveHub.Result.NoDrive -> { drive = null; _state.value = BurnState(phase = BurnState.Phase.NO_DRIVE); return }
            CdDriveHub.Result.Denied -> { _state.value = BurnState(phase = BurnState.Phase.NEED_PERMISSION); return }
            CdDriveHub.Result.NotCd -> { _state.value = BurnState(phase = BurnState.Phase.NOT_CD_DRIVE); return }
        }
        drive = dr
        val canWrite = dr.canWriteCdR()
        var waited = 0
        while (true) {
            try { dr.testUnitReady(); break } catch (e: CdException) {
                if (e.kind == CdException.Kind.NO_DISC) { _state.value = BurnState(BurnState.Phase.NO_DISC, dr.name, canWrite); return }
                if (waited >= 30000) { _state.value = BurnState(BurnState.Phase.ERROR, dr.name, canWrite, message = e.message); return }
                delay(1000); waited += 1000
            } catch (e: Exception) { _state.value = BurnState(BurnState.Phase.ERROR, dr.name, canWrite, message = e.message); return }
        }
        val info = runCatching { dr.discInfo() }.getOrElse { e -> _state.value = BurnState(BurnState.Phase.ERROR, dr.name, canWrite, message = e.message); return }
        _state.value = BurnState(BurnState.Phase.READY, dr.name, canWrite, info)
    }

    fun eject() {
        val d = drive ?: return
        scope.launch { runCatching { d.eject() }; _state.update { BurnState(BurnState.Phase.NO_DISC, d.name, it.canWrite) } }
    }

    /** CD-RW を消して空にする。 */
    fun erase(ctx: Context) {
        val d = drive ?: return
        job = scope.launch {
            _state.update { it.copy(phase = BurnState.Phase.FINALIZING, step = "Erasing the CD-RW…", progress = 0f) }
            try { d.eraseQuick(); connect(ctx.applicationContext) } catch (e: Exception) {
                _state.update { it.copy(phase = BurnState.Phase.ERROR, message = e.message) }
            }
        }
    }

    private const val CANCELLED = "Cancelled. A partly written CD-R can't be reused."

    fun cancel() {
        job?.cancel()
        _state.update { it.copy(phase = BurnState.Phase.ERROR, message = CANCELLED) }
    }

    fun close() {
        if (_state.value.busy) return
        job?.cancel(); closeDrive(); _state.value = BurnState()
    }

    private fun closeDrive() { drive = null } // ドライブ自体は CdDriveHub が持つ

    // ---- 書き込み ----

    fun burn(ctx: Context, tracks: List<Track>) {
        val app = ctx.applicationContext
        val dr = drive ?: return
        if (tracks.isEmpty()) return
        job = scope.launch {
            RipService.start(app) // 画面を消しても・別のアプリに切り替えても止めない
            val files = ArrayList<File>()
            try {
                // 1. 準備（デコード・変換）
                for ((i, t) in tracks.withIndex()) {
                    _state.update { it.copy(phase = BurnState.Phase.PREPARING, step = "Preparing", current = i + 1, total = tracks.size, progress = i.toFloat() / tracks.size, message = null) }
                    files += prepare(app, t, i) { if (!isActive) throw kotlinx.coroutines.CancellationException() }
                }
                val sectors = files.sumOf { (it.length() / UsbCdDrive.SECTOR).toInt() } + GAP_SECTORS * files.size
                val disc = dr.discInfo()
                if (!disc.blank) throw CdException("Insert a blank CD-R (this disc already has data)")
                if (disc.capacitySectors in 1 until sectors) throw CdException("Too long for this disc (${sectors / 75 / 60} min needed, ${disc.capacitySectors / 75 / 60} min available)")
                dr.setWriteSpeed(if (speed <= 0) 0xFFFF else speed * 176)
                // 2. 試し書き（希望時）→ 本番
                if (testFirst) {
                    write(dr, files, test = true)
                    // 試し書きの後はドライブが位置を戻すまで少し待つ
                    dr.waitReady(120_000)
                }
                write(dr, files, test = false)
                _state.update { it.copy(phase = BurnState.Phase.DONE, step = "", progress = 1f) }
                if (ejectWhenDone) runCatching { dr.eject() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 中止の直後に進み具合の更新が重なっても「作業中」のまま残らないように
                _state.update { if (it.busy) it.copy(phase = BurnState.Phase.ERROR, message = CANCELLED) else it }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(phase = BurnState.Phase.ERROR, message = e.message) }
            } finally {
                files.forEach { it.delete() }
            }
        }
    }

    private suspend fun write(dr: UsbCdDrive, files: List<File>, test: Boolean) {
        dr.setWriteParameters(test)
        val totalBytes = files.sumOf { it.length() }.toDouble()
        var doneBytes = 0L
        val chunk = 26
        val buf = ByteArray(chunk * UsbCdDrive.SECTOR)
        for ((i, f) in files.withIndex()) {
            val n = i + 1
            _state.update { it.copy(phase = BurnState.Phase.WRITING, step = if (test) "Test writing" else "Writing", current = n, total = files.size) }
            var lba = dr.nextWritableAddress()
            f.inputStream().buffered(1 shl 20).use { inp ->
                while (true) {
                    if (!currentCoroutineContext().isActive) throw kotlinx.coroutines.CancellationException()
                    var got = 0
                    while (got < buf.size) { val r = inp.read(buf, got, buf.size - got); if (r <= 0) break; got += r }
                    if (got == 0) break
                    val sectors = got / UsbCdDrive.SECTOR
                    dr.writeAudio(lba, sectors, buf)
                    lba += sectors; doneBytes += got
                    _state.update { it.copy(progress = (doneBytes / totalBytes).toFloat()) }
                    if (got < buf.size) break
                }
            }
            dr.synchronizeCache()
            dr.closeTrack(n)
        }
        _state.update { it.copy(phase = BurnState.Phase.FINALIZING, step = if (test) "Test finishing" else "Finishing the disc (1–2 min)…") }
        dr.closeSession()
    }

    /** 1 曲を CD 形式（44.1kHz・16bit・ステレオ、リトルエンディアン）の一時ファイルにする。セクタ単位に切りそろえる。 */
    private fun prepare(ctx: Context, t: Track, i: Int, check: () -> Unit): File {
        val out = File(ctx.cacheDir, "burn_$i.pcm")
        PcmSources.open(ctx, t.uri).use { src ->
            val f = src.output
            val bps = f.bytesPerSample
            val exact = f.encoding == AudioFormat.ENCODING_PCM_16BIT && f.sampleRate == 44100 && f.channels == 2
            val rs = if (f.sampleRate != 44100) Resampler(f.sampleRate, 44100, 2) else null
            val dither = !exact
            val inBuf = ByteArray(f.frameBytes * 4096)
            var written = 0L
            out.outputStream().buffered(1 shl 20).use { o ->
                val bb = ByteBuffer.wrap(inBuf).order(ByteOrder.LITTLE_ENDIAN)
                val rnd = Random(i)
                fun emit16(samples: FloatArray, n: Int) {
                    val b = ByteArray(n * 2)
                    for (k in 0 until n) {
                        // TPDF ディザ（±1 LSB）で 16bit へ
                        val d = if (dither) (rnd.nextFloat() - rnd.nextFloat()) else 0f
                        val v = Math.round(samples[k] * 32767f + d).coerceIn(-32768, 32767)
                        b[2 * k] = v.toByte(); b[2 * k + 1] = (v shr 8).toByte()
                    }
                    o.write(b); written += b.size
                }
                while (true) {
                    check() // 準備中の「中止」にすぐ応じる
                    val n = src.read(inBuf)
                    if (n <= 0) {
                        rs?.let { r -> val y = r.process(FloatArray(0), 0, last = true); emit16(y, y.size) }
                        break
                    }
                    if (exact) { o.write(inBuf, 0, n); written += n; continue }
                    // float・ステレオにそろえる（モノラルは両方へ、3ch 以上は前の 2ch）
                    val frames = n / f.frameBytes
                    val x = FloatArray(frames * 2)
                    for (fr in 0 until frames) for (c in 0 until 2) {
                        val ch = if (f.channels == 1) 0 else c
                        val p = fr * f.frameBytes + ch * bps
                        x[fr * 2 + c] = when (f.encoding) {
                            AudioFormat.ENCODING_PCM_16BIT -> bb.getShort(p) / 32768f
                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> ((inBuf[p].toInt() and 0xFF) or ((inBuf[p + 1].toInt() and 0xFF) shl 8) or (inBuf[p + 2].toInt() shl 16)) / 8388608f
                            AudioFormat.ENCODING_PCM_32BIT -> bb.getInt(p) / 2147483648f
                            AudioFormat.ENCODING_PCM_FLOAT -> bb.getFloat(p)
                            else -> 0f
                        }
                    }
                    val y = rs?.process(x, frames) ?: x
                    emit16(y, y.size)
                }
                // セクタ（2352 バイト）単位にそろえ、4 秒未満なら無音で延ばす
                val minBytes = MIN_SECTORS.toLong() * UsbCdDrive.SECTOR
                var pad = ((UsbCdDrive.SECTOR - written % UsbCdDrive.SECTOR) % UsbCdDrive.SECTOR)
                if (written + pad < minBytes) pad = minBytes - written
                if (pad > 0) o.write(ByteArray(pad.toInt()))
            }
        }
        return out
    }
}
