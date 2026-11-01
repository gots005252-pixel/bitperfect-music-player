package jp.tokan.bitperfect

import android.content.ContentValues
import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.zip.CRC32

/** 取り込みの各トラックの結果。 */
enum class RipResult { OK, VERIFIED, CORRECTED, ERRORS, FAILED }

data class RipState(
    val phase: Phase = Phase.IDLE,
    val driveName: String = "",
    val toc: CdToc? = null,
    val info: DiscInfo? = null,
    val album: String = "",
    val artist: String = "",
    val year: String = "",
    val titles: Map<Int, String> = emptyMap(),
    val selected: Set<Int> = emptySet(),
    val lookupFailed: Boolean = false,
    val candidates: List<DiscInfo> = emptyList(), // MusicBrainz の候補（確からしい順）
    val candidate: Int = 0,
    val searching: Boolean = false, // 名前で探している途中
    val current: Int = 0,          // 取り込み中のトラック番号
    val progress: Float = 0f,      // 全体の進み具合 0〜1
    val speed: Float = 0f,         // 読み取り速度（等倍＝1）
    val step: String = "",         // "Reading" / "Verifying" / "Saving"
    val trackPos: Int = 0,         // 何曲目か（1〜）
    val trackCount: Int = 0,       // 取り込む曲数
    val trackProgress: Float = 0f, // いまの曲の進み具合 0〜1
    val etaSec: Int = -1,          // 残りのおおよその秒数（不明なら -1）
    val saved: Int = 0,            // 保存まで終わった曲数
    val perTrack: Map<Int, Float> = emptyMap(), // トラック番号 → 読み取り（照合を含む）の進み具合 0〜1
    val results: Map<Int, RipResult> = emptyMap(),
    val message: String? = null,
) {
    enum class Phase { IDLE, NO_DRIVE, NEED_PERMISSION, NOT_CD_DRIVE, NO_DISC, LOADING, READY, RIPPING, DONE, ERROR }
}

/**
 * CD の取り込み（リッピング）。
 * 1. USB の CD ドライブを探して開く → 目次・CD-TEXT を読む → MusicBrainz で曲名を調べる
 * 2. 各トラックを読む（確実モードは 2 回読んで照合し、食い違う箇所は読み直して多数決）
 * 3. FLAC（可逆）にしてタグ・ジャケットを付け、「Music/Tokan Player/アーティスト/アルバム」に保存
 */
object Ripper {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(RipState())
    val state: StateFlow<RipState> = _state
    private var drive: UsbCdDrive? = null
    private var device: UsbDevice? = null
    private var job: Job? = null
    private var cover: ByteArray? = null

    /** ジャケット画像を差し替える（Amazon の商品ページなどで見つけた画像）。 */
    fun setCoverUrl(url: String) {
        if (url.isBlank()) return
        scope.launch { runCatching { CoverArt.download(url) }.getOrNull()?.let { cover = it } }
    }

    // 設定（保存）
    var verify: Boolean
        get() = prefs?.getBoolean("rip_verify", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("rip_verify", v)?.apply() }
    var quiet: Boolean
        get() = prefs?.getBoolean("rip_quiet", false) ?: false
        set(v) { prefs?.edit()?.putBoolean("rip_quiet", v)?.apply() }
    /** ドライブの読み取りオフセット（サンプル数）。AccurateRip の一覧にある値（例 +6、+667）。0 なら補正しない。 */
    var readOffset: Int
        get() = prefs?.getInt("rip_offset", 0) ?: 0
        set(v) { prefs?.edit()?.putInt("rip_offset", v.coerceIn(-3000, 3000))?.apply() }
    /** ジャケット画像をファイルに埋め込む。 */
    var embedCover: Boolean
        get() = prefs?.getBoolean("rip_cover", true) ?: true
        set(v) { prefs?.edit()?.putBoolean("rip_cover", v)?.apply() }
    /** ファイル名に曲ごとのアーティストも入れる（「01 アーティスト - 曲名」）。 */
    var nameWithArtist: Boolean
        get() = prefs?.getBoolean("rip_name_artist", false) ?: false
        set(v) { prefs?.edit()?.putBoolean("rip_name_artist", v)?.apply() }
    /** 取り込みが終わったらディスクを出す。 */
    var ejectWhenDone: Boolean
        get() = prefs?.getBoolean("rip_eject", false) ?: false
        set(v) { prefs?.edit()?.putBoolean("rip_eject", v)?.apply() }
    /** 保存形式：flac / aac / mp3 / wav。 */
    var format: String
        get() = prefs?.getString("rip_format", "flac") ?: "flac"
        set(v) { prefs?.edit()?.putString("rip_format", v)?.apply() }
    /** FLAC の圧縮：0 速い / 1 標準 / 2 最高（どれも音は同じ）。 */
    var flacLevel: Int
        get() = prefs?.getInt("rip_flac_level", 1) ?: 1
        set(v) { prefs?.edit()?.putInt("rip_flac_level", v)?.apply() }
    /** AAC のビットレート（kbps）。 */
    var aacKbps: Int
        get() = prefs?.getInt("rip_aac_kbps", 256) ?: 256
        set(v) { prefs?.edit()?.putInt("rip_aac_kbps", v)?.apply() }
    /** MP3：「320」「256」「192」「128」＝固定ビットレート、「V0」「V2」＝可変ビットレート。 */
    var mp3Mode: String
        get() = prefs?.getString("rip_mp3", "320") ?: "320"
        set(v) { prefs?.edit()?.putString("rip_mp3", v)?.apply() }
    private var prefs: android.content.SharedPreferences? = null

    /** 画面を開く前に設定だけ読みたいとき。 */
    fun loadPrefs(ctx: Context) { if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("rip", Context.MODE_PRIVATE) }

    private const val BATCH = 26 * 10 // 1 回に読むセクタ数（約 0.6MB、3.5 秒分）

    /** ドライブを探して、ディスクを読み込む。 */
    fun start(ctx: Context, keep: Boolean = false) {
        // 画面が作り直されただけ（カメラから戻った・回転など）なら、読み込んだディスクと入力した名前をそのまま使う
        if (keep && drive != null && _state.value.phase in setOf(RipState.Phase.READY, RipState.Phase.DONE, RipState.Phase.RIPPING)) return
        val app = ctx.applicationContext
        prefs = app.getSharedPreferences("rip", Context.MODE_PRIVATE)
        if (job?.isActive == true) return
        // 前回中断したときの一時ファイルを消す
        app.cacheDir.listFiles()?.filter { it.name.startsWith("rip_") }?.forEach { it.delete() }
        job = scope.launch { connect(app) }
    }

    private suspend fun connect(ctx: Context) {
        val cur = _state.value
        if (cur.phase == RipState.Phase.RIPPING) return
        _state.value = RipState(phase = RipState.Phase.LOADING, step = "Looking for a CD drive…")
        // ドライブは取り込み・書き込みで共有（一度開いたら抜かれるまで開いたまま）。
        // 使用許可が出るまでは何も読まない（許可前に読みに行って失敗するのを防ぐ）
        val dr = when (val r = CdDriveHub.acquire(ctx) { _state.value = RipState(phase = RipState.Phase.NEED_PERMISSION) }) {
            is CdDriveHub.Result.Ok -> r.drive
            CdDriveHub.Result.NoDrive -> { drive = null; _state.value = RipState(phase = RipState.Phase.NO_DRIVE); return }
            CdDriveHub.Result.Denied -> { _state.value = RipState(phase = RipState.Phase.NEED_PERMISSION); return }
            CdDriveHub.Result.NotCd -> { _state.value = RipState(phase = RipState.Phase.NOT_CD_DRIVE); return }
        }
        drive = dr; device = dr.device
        _state.value = RipState(phase = RipState.Phase.LOADING, driveName = dr.name, step = "Reading the disc…")
        // ディスクが回り始めるまで待つ（最大 30 秒）。通信が乱れただけ（立て直し済み）のときも待って聞き直す
        var waited = 0
        while (true) {
            try { dr.testUnitReady(); break } catch (e: CdException) {
                if (e.kind == CdException.Kind.NO_DISC) { _state.value = RipState(phase = RipState.Phase.NO_DISC, driveName = dr.name); return }
                if (e.kind == CdException.Kind.DISCONNECTED) { CdDriveHub.invalidate(); _state.value = RipState(phase = RipState.Phase.ERROR, driveName = dr.name, message = e.message); return }
                if (waited >= 30000) { _state.value = RipState(phase = RipState.Phase.ERROR, driveName = dr.name, message = e.message); return }
                delay(1000); waited += 1000
            } catch (e: Exception) {
                _state.value = RipState(phase = RipState.Phase.ERROR, driveName = dr.name, message = e.message); return
            }
        }
        val toc = try { dr.readToc() } catch (e: Exception) {
            _state.value = RipState(phase = RipState.Phase.ERROR, driveName = dr.name, message = e.message); return
        }
        if (toc.tracks.none { it.audio }) {
            _state.value = RipState(phase = RipState.Phase.ERROR, driveName = dr.name, toc = toc, message = "This disc has no music tracks."); return
        }
        ScanJob.reset() // 前のディスクの読み取り結果を消す
        val (cdTitles, cdPerformers) = dr.readCdText()
        val audio = toc.tracks.filter { it.audio }
        val base = RipState(
            phase = RipState.Phase.READY, driveName = dr.name, toc = toc,
            album = cdTitles[0] ?: "", artist = NameRules.apply(NameRules.load(ctx), cdPerformers[0] ?: ""),
            titles = audio.associate { it.number to (cdTitles[it.number] ?: "") },
            selected = audio.map { it.number }.toSet(),
            step = "Looking up the album…",
        )
        _state.value = base
        cover = null
        val all = runCatching { MusicBrainz.lookupAll(toc).map { NameRules.apply(ctx, it) } }.getOrDefault(emptyList())
        val i = all.firstOrNull()
        if (i != null) {
            cdTextBase = base
            _state.update { it.copy(candidates = all, candidate = 0) }
            useCandidate(0)
        } else {
            _state.update { it.copy(lookupFailed = true, step = "", info = if (cdTitles.isNotEmpty()) DiscInfo(it.album, it.artist, "", cdTitles, cdPerformers, "CD-TEXT") else null) }
        }
    }

    private var cdTextBase: RipState? = null

    /** MusicBrainz の候補を切り替える（曲名・アーティスト・年・ジャケット）。 */
    fun useCandidate(index: Int) {
        val s = _state.value
        val i = s.candidates.getOrNull(index) ?: return
        val b = cdTextBase ?: s
        _state.update {
            it.copy(
                info = i, candidate = index, album = i.album.ifEmpty { b.album }, artist = i.albumArtist.ifEmpty { b.artist }, year = i.year,
                titles = b.titles.mapValues { (n, t) -> i.titles[n]?.ifEmpty { null } ?: t }, step = "",
            )
        }
        cover = null
        scope.launch {
            val c = if (i.coverUrl.isNotEmpty()) runCatching { CoverArt.download(i.coverUrl) }.getOrNull() else MusicBrainz.cover(i.releaseId)
            if (_state.value.info === i) cover = c
        }
    }

    /** ジャケットのバーコードで探す。 */
    fun searchByBarcode(ctx: Context, code: String) {
        val s = _state.value
        val toc = s.toc ?: return
        if (s.phase != RipState.Phase.READY || s.searching) return
        val app = ctx.applicationContext
        if (cdTextBase == null) cdTextBase = s
        _state.update { it.copy(searching = true, message = null) }
        scope.launch {
            val found = runCatching { DiscSearch.byBarcode(toc, code).map { NameRules.apply(app, it) } }.getOrDefault(emptyList())
            if (found.isEmpty()) _state.update { it.copy(searching = false, message = I18n.f("No album with barcode {0} and the same number of tracks was found.", code)) }
            else { _state.update { it.copy(searching = false, candidates = found, candidate = 0, lookupFailed = false) }; useCandidate(0) }
        }
    }

    /** アーティスト名・アルバム名で探す（ディスクの ID で見つからなかったとき）。 */
    fun searchByName(ctx: Context) {
        val s = _state.value
        val toc = s.toc ?: return
        if (s.phase != RipState.Phase.READY || s.searching) return
        val app = ctx.applicationContext
        if (cdTextBase == null) cdTextBase = s
        _state.update { it.copy(searching = true, message = null) }
        scope.launch {
            val found = runCatching { DiscSearch.search(toc, s.artist.trim(), s.album.trim()).map { NameRules.apply(app, it) } }.getOrDefault(emptyList())
            if (found.isEmpty()) _state.update { it.copy(searching = false, message = "No album with matching track lengths was found. Check the names, or look it up in a browser.") }
            else { _state.update { it.copy(searching = false, candidates = found, candidate = 0, lookupFailed = false) }; useCandidate(0) }
        }
    }

    fun edit(album: String? = null, artist: String? = null, year: String? = null) = _state.update {
        it.copy(album = album ?: it.album, artist = artist ?: it.artist, year = year ?: it.year)
    }
    fun editTitle(n: Int, title: String) = _state.update { it.copy(titles = it.titles + (n to title)) }
    fun toggle(n: Int) = _state.update { it.copy(selected = if (n in it.selected) it.selected - n else it.selected + n) }
    fun selectAll(on: Boolean) = _state.update { s -> s.copy(selected = if (on) s.toc?.tracks?.filter { it.audio }?.map { it.number }?.toSet() ?: emptySet() else emptySet()) }

    fun eject() {
        val d = drive ?: return
        scope.launch {
            runCatching { d.eject() }
            _state.value = RipState(phase = RipState.Phase.NO_DISC, driveName = d.name)
        }
    }

    fun cancel() { job?.cancel(); _state.update { it.copy(phase = RipState.Phase.READY, step = "", message = "Cancelled") } }

    fun close() {
        if (_state.value.phase == RipState.Phase.RIPPING) return
        job?.cancel(); closeDrive(); _state.value = RipState()
    }

    // ドライブ自体は CdDriveHub が持つ（ここでは手放すだけ。閉じない）
    private fun closeDrive() { drive = null; device = null }

    // ---- 取り込み ----

    fun rip(ctx: Context, onSaved: () -> Unit) {
        val app = ctx.applicationContext
        val s0 = _state.value
        val dr = drive ?: return
        val toc = s0.toc ?: return
        val tracks = toc.tracks.filter { it.audio && it.number in s0.selected }
        if (tracks.isEmpty()) return
        job = scope.launch {
            _state.update { it.copy(phase = RipState.Phase.RIPPING, results = emptyMap(), perTrack = emptyMap(), progress = 0f, message = null, saved = 0, trackPos = 0, trackCount = tracks.size, etaSec = -1) }
            RipService.start(app) // 画面を消しても・別のアプリに切り替えても止めない
            // 常駐サービスとは別に、取り込みそのものでも CPU を起こしておく（サービスの開始が遅れた・断られたときの備え）
            val wl = (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TokanPlayer:rip").apply { setReferenceCounted(false); acquire(8 * 60 * 60 * 1000L) }
            kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { runCatching { wl.release() } }
            RipService.askOnce(app) // スタンバイ中に止められないよう、電池の最適化の対象外にするか 1 回だけ尋ねる
            appCtx = app; active = dr; lowPower = false; reconnects = 0
            if (quiet) dr.setSpeed(8 * 176) else dr.setSpeed(0xFFFF) // 8 倍速 ＝ 静か
            DiagLog.add("cd", "import started: ${dr.name} · ${tracks.size} tracks · ${if (verify) "secure (2 passes)" else "1 pass"} · ${if (quiet) "quiet 8x" else "max speed"} · offset $readOffset · ${format}")
            val passes = if (verify) 2 else 1
            val totalSectors = tracks.sumOf { it.sectors }.toLong() * passes
            var doneSectors = 0L
            var trackDone = 0L
            var lastTrack = -1
            val t0 = System.nanoTime()
            fun advance(n: Int, step: String, track: Int) {
                if (track != lastTrack) { lastTrack = track; trackDone = 0 }
                doneSectors += n; trackDone += n
                val sec = (System.nanoTime() - t0) / 1e9
                val per = tracks.firstOrNull { it.number == track }?.sectors?.toLong()?.times(passes) ?: 1L
                val rate = if (sec > 3) doneSectors / sec else 0.0 // セクタ／秒
                _state.update {
                    it.copy(
                        progress = doneSectors.toFloat() / totalSectors, speed = if (sec > 0) (doneSectors / 75.0 / sec).toFloat() else 0f,
                        step = step, current = track, trackPos = tracks.indexOfFirst { t -> t.number == track } + 1, trackCount = tracks.size,
                        trackProgress = (trackDone.toFloat() / per).coerceAtMost(1f),
                        perTrack = it.perTrack + (track to (trackDone.toFloat() / per).coerceAtMost(1f)),
                        etaSec = if (rate > 0) ((totalSectors - doneSectors) / rate).toInt() else -1,
                    )
                }
            }
            val s = _state.value
            val saving = ArrayList<kotlinx.coroutines.Deferred<Unit>>()
            var stoppedByDisconnect = false
            for (t in tracks) {
                if (!isActive) break
                try {
                    val (readResult, raw, skip) = ripTrack(app, dr, toc, t, ::advance)
                    DiagLog.add("cd", "track ${t.number} read: $readResult")
                    // FLAC 化と保存は次のトラックを読みながら（1 曲ずつ順に）
                    saving += async(encoder) {
                        val r = try { encodeAndSave(app, raw, skip, toc, t, s); readResult } catch (e: Exception) {
                            _state.update { it.copy(message = e.message) }; RipResult.FAILED
                        } finally { raw.delete() }
                        _state.update { it.copy(results = it.results + (t.number to r), saved = it.saved + 1) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                    _state.update { it.copy(message = e.message, results = it.results + (t.number to RipResult.FAILED)) }
                    DiagLog.add("cd", "track ${t.number} failed: ${e.javaClass.simpleName}: ${e.message}")
                    if (e is CdException && e.kind == CdException.Kind.DISCONNECTED) { CdDriveHub.invalidate(); stoppedByDisconnect = true; break }
                }
            }
            if (saving.any { it.isActive }) _state.update { it.copy(step = "Saving", progress = 1f) }
            saving.forEach { it.await() }
            DiagLog.add("cd", "import finished: " + _state.value.results.values.groupingBy { it }.eachCount().entries.joinToString { "${it.key}=${it.value}" } +
                " · reconnects $reconnects" + (if (lowPower) " · continued at reduced speed" else "") + (if (stoppedByDisconnect) " · stopped: drive lost" else ""))
            _state.update { st ->
                // 途中で止まったら、まだ終わっていない曲だけを選んだ状態にして「取り込む」で続きから再開できるように
                val ok = st.results.filterValues { it != RipResult.FAILED }.keys
                val remaining = tracks.map { it.number }.filter { it !in ok }.toSet()
                st.copy(phase = RipState.Phase.DONE, step = "", progress = 1f,
                    selected = if (stoppedByDisconnect && remaining.isNotEmpty()) remaining else st.selected,
                    message = if (stoppedByDisconnect) "Connection to the drive was lost. Reconnect it and tap “Import again” to continue with the remaining tracks."
                        else if (lowPower) I18n.f("The drive dropped off USB {0} time(s), usually because the phone can't supply enough power, so the rest was read at 8x. A powered USB hub or the drive's own power adapter makes importing stable.", reconnects)
                        else st.message)
            }
            onSaved()
            if (ejectWhenDone) runCatching { (active ?: dr).eject() }
        }
    }

    // 圧縮・保存は専用の低い優先度のスレッドで（同時に音楽・ラジオを再生しても音切れさせず、取り込みも止めない）
    private val encoder = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "rip-encoder")
    }.asCoroutineDispatcher()

    // 取り込み中のドライブ（通信が切れてつなぎ直したら差し替わる）
    @Volatile private var active: UsbCdDrive? = null
    /** 本当に外れて戻ってきたあと、回転を落として読んでいる（USB の電力不足で外れることが多いため）。 */
    @Volatile private var lowPower = false
    @Volatile private var reconnects = 0
    private var appCtx: Context? = null

    /**
     * ドライブが本当に外れたとき（USB の一覧から消えた）：戻るのを最大 3 分待ってつなぎ直し、同じディスクか確かめてから続きを読む。
     * 読み終えた部分は一時ファイルに残っているので、切れた位置から再開できる。
     * つながったままの通信の乱れはここに来ない（UsbCdDrive が立て直して同じ接続でやり直す）。
     * 外れる原因の多くはスマホからの給電不足（回転を上げるときに電流が増える）なので、戻ったあとは 8 倍速に落として読む。
     */
    private suspend fun reconnect(toc: CdToc): UsbCdDrive {
        val ctx = appCtx ?: throw CdException("Lost connection to the CD drive", CdException.Kind.DISCONNECTED)
        CdDriveHub.invalidate()
        reconnects++
        DiagLog.add("cd", "drive disappeared from USB (reconnect #$reconnects) — waiting up to 3 min for it to come back")
        val prevStep = _state.value.step
        _state.update { it.copy(step = "Reconnecting") }
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw kotlinx.coroutines.CancellationException()
            val r = CdDriveHub.acquire(ctx) { _state.update { it.copy(step = "Allow access to the drive") } }
            if (r is CdDriveHub.Result.Ok) {
                val d = r.drive
                try {
                    var waited = 0
                    while (true) {
                        try { d.testUnitReady(); break } catch (e: CdException) {
                            if (e.kind == CdException.Kind.DISCONNECTED) throw e
                            if (e.kind == CdException.Kind.NO_DISC) throw CdException("The disc was removed")
                            if (waited > 60_000) throw e
                            delay(1000); waited += 1000
                        }
                    }
                    val t2 = d.readToc()
                    if (t2.leadout != toc.leadout || t2.tracks.size != toc.tracks.size) throw CdException("A different disc is in the drive")
                    lowPower = true
                    d.setSpeed(8 * 176) // 給電不足で外れた可能性が高いので、静かな速さ（8 倍速）で続ける
                    DiagLog.add("cd", "drive is back (${d.name}) — same disc, continuing at 8x to reduce power draw")
                    drive = d; device = d.device; active = d
                    _state.update { it.copy(step = prevStep, driveName = d.name) }
                    return d
                } catch (e: CdException) {
                    if (e.kind == CdException.Kind.TRANSPORT) { delay(1500); continue } // 戻った直後で通信が落ち着かない：もう一度
                    if (e.kind != CdException.Kind.DISCONNECTED) { DiagLog.add("cd", "reconnect gave up: ${e.message}"); throw e }
                    CdDriveHub.invalidate()
                }
            }
            delay(1500)
        }
        DiagLog.add("cd", "drive did not come back within 3 min")
        throw CdException("The drive did not come back", CdException.Kind.DISCONNECTED)
    }

    /** 読む（通信が切れたら、つなぎ直して同じ場所をもう一度）。 */
    private suspend fun readResilient(toc: CdToc, lba: Int, n: Int, dst: ByteArray): Int {
        while (true) {
            val d = active ?: reconnect(toc)
            try { return readClamped(d, toc, lba, n, dst) } catch (e: CdException) {
                if (e.kind != CdException.Kind.DISCONNECTED) throw e
                active = null
                reconnect(toc)
            }
        }
    }

    /** 1 トラックを読んで一時ファイル（PCM）にする。 */
    private suspend fun ripTrack(ctx: Context, dr: UsbCdDrive, toc: CdToc, t: CdTrack, advance: (Int, String, Int) -> Unit): Triple<RipResult, File, Int> {
        val raw = File(ctx.cacheDir, "rip_${t.number}.pcm")
        // 読み取りオフセットの補正：本来の位置（lba × 588 サンプル ＋ オフセット）から読むため、
        // セクタ単位で少し広く読み、保存するときに先頭 skip バイトを捨てる
        val startByte = t.lba.toLong() * UsbCdDrive.SECTOR + readOffset.toLong() * 4
        val first = Math.floorDiv(startByte, UsbCdDrive.SECTOR.toLong()).toInt()
        val skip = (startByte - first.toLong() * UsbCdDrive.SECTOR).toInt()
        val count = t.sectors + (if (skip > 0) 1 else 0)
        val bytes = ByteArray(BATCH * UsbCdDrive.SECTOR)
        val crcs = ArrayList<Long>()
        var errors = 0
        // 1 回目：読んで一時ファイルへ
        raw.outputStream().buffered(1 shl 20).use { out ->
            var pos = 0
            while (pos < count) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw kotlinx.coroutines.CancellationException()
                val n = minOf(BATCH, count - pos)
                errors += readResilient(toc, first + pos, n, bytes)
                out.write(bytes, 0, n * UsbCdDrive.SECTOR)
                crcs += crc(bytes, n * UsbCdDrive.SECTOR)
                pos += n
                advance(n, "Reading", t.number)
            }
        }
        var corrected = false
        var unresolved = false
        if (verify) {
            // 2 回目：読み直して照合（ドライブのキャッシュを避けるため、短い曲は先に別の場所を読む）
            if (t.sectors < 4000) active?.let { runCatching { flushCache(it, toc, t) } }
            java.io.RandomAccessFile(raw, "rw").use { f ->
                var pos = 0; var b = 0
                while (pos < count) {
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw kotlinx.coroutines.CancellationException()
                    val n = minOf(BATCH, count - pos)
                    readResilient(toc, first + pos, n, bytes)
                    val c = crc(bytes, n * UsbCdDrive.SECTOR)
                    if (c != crcs[b]) {
                        // 食い違い：何度か読み直し、同じ内容が 2 回出たものを採用
                        val seen = HashMap<Long, Int>(); seen[crcs[b]] = 1; seen[c] = (seen[c] ?: 0) + 1
                        var agreed: Long? = seen.entries.firstOrNull { it.value >= 2 }?.key
                        var tries = 0
                        while (agreed == null && tries < 8) {
                            active?.let { runCatching { flushCache(it, toc, t) } }
                            readResilient(toc, first + pos, n, bytes)
                            val c2 = crc(bytes, n * UsbCdDrive.SECTOR)
                            seen[c2] = (seen[c2] ?: 0) + 1
                            if (seen[c2]!! >= 2) agreed = c2
                            tries++
                        }
                        if (agreed != null && agreed != crcs[b]) {
                            // 採用した内容が 1 回目と違えば書き換える（直前に読んだものが採用値のはず）
                            if (crc(bytes, n * UsbCdDrive.SECTOR) == agreed) {
                                f.seek(pos.toLong() * UsbCdDrive.SECTOR); f.write(bytes, 0, n * UsbCdDrive.SECTOR)
                            } else unresolved = true
                        }
                        if (agreed == null) unresolved = true else corrected = true
                    }
                    pos += n; b++
                    advance(n, "Verifying", t.number)
                }
            }
        }
        val result = when {
            errors > 0 || unresolved -> RipResult.ERRORS
            corrected -> RipResult.CORRECTED
            verify -> RipResult.VERIFIED
            else -> RipResult.OK
        }
        return Triple(result, raw, skip)
    }

    /** FLAC にしてタグ・ジャケットを付け、保存する。 */
    private fun encodeAndSave(ctx: Context, raw: File, skip: Int, toc: CdToc, t: CdTrack, s: RipState) {
        val title = s.titles[t.number].orEmpty().ifBlank { "Track %02d".format(t.number) }
        val trackArtist = s.info?.artists?.get(t.number)?.ifBlank { null } ?: s.artist
        val audioTracks = toc.tracks.filter { it.audio }
        val tags = buildList {
            add("TITLE" to title); add("ARTIST" to trackArtist); add("ALBUM" to s.album); add("ALBUMARTIST" to s.artist)
            add("TRACKNUMBER" to t.number.toString()); add("TRACKTOTAL" to audioTracks.size.toString())
            if (s.year.isNotBlank()) add("DATE" to s.year)
            s.info?.let { i ->
                if (i.discNumber > 0) { add("DISCNUMBER" to i.discNumber.toString()); add("DISCTOTAL" to i.discTotal.toString()) }
                if (i.releaseId.isNotEmpty()) add("MUSICBRAINZ_ALBUMID" to i.releaseId)
            }
            add("MUSICBRAINZ_DISCID" to runCatching { MusicBrainz.discId(toc) }.getOrDefault(""))
        }
        val fmt = format
        val ext = when (fmt) { "aac" -> "m4a"; "mp3" -> "mp3"; "wav" -> "wav"; else -> "flac" }
        val rt = RipTags(title, trackArtist, s.album, s.artist, t.number, audioTracks.size,
            s.info?.discNumber ?: 0, s.info?.discTotal ?: 0, s.year, cover?.takeIf { embedCover }, tags)
        val out = File(ctx.cacheDir, "rip_${t.number}.$ext")
        // 形式ごとの書き手（どれも 16bit / 44.1kHz / ステレオの PCM を受け取る）
        val write: (ByteArray, Int, Int) -> Unit
        val finish: () -> Unit
        when (fmt) {
            "aac" -> { val e = AacEncoder(out, 44100, 2, aacKbps * 1000, rt); write = e::write; finish = e::close }
            "mp3" -> {
                val vbr = mp3Mode.startsWith("V")
                val e = Mp3Encoder(out, 44100, 2, if (vbr) 0 else mp3Mode.toIntOrNull() ?: 320, if (vbr) mp3Mode.drop(1).toIntOrNull() ?: 0 else 0, rt)
                write = e::write; finish = e::close
            }
            "wav" -> { val e = WavWriter(out).also { it.tags = rt }; write = e::write; finish = e::close }
            else -> {
                val e = FlacEncoder(out, tags = tags, picture = rt.cover?.let { FlacEncoder.Picture("image/jpeg", it) }, level = flacLevel)
                write = { b, o, n -> e.write(b, o, n) }; finish = e::close
            }
        }
        try {
            raw.inputStream().buffered(1 shl 20).use { inp ->
                skipFully(inp, skip.toLong())
                var left = t.sectors.toLong() * UsbCdDrive.SECTOR
                val b = ByteArray(1 shl 16)
                while (left > 0) { val n = inp.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n <= 0) break; write(b, 0, n); left -= n }
            }
        } finally { finish() }
        val base = if (nameWithArtist && trackArtist.isNotBlank()) "%02d %s - %s".format(t.number, trackArtist, title) else "%02d %s".format(t.number, title)
        try { save(ctx, out, s.artist, s.album, base, ext) } finally { out.delete() }
    }

    /** ディスクの範囲外（先頭より前・最後より後）は無音とし、範囲内だけ読む。 */
    private fun readClamped(dr: UsbCdDrive, toc: CdToc, lba: Int, n: Int, dst: ByteArray): Int {
        val lo = maxOf(lba, 0); val hi = minOf(lba + n, toc.leadout)
        if (lo > lba) java.util.Arrays.fill(dst, 0, (lo - lba) * UsbCdDrive.SECTOR, 0)
        if (hi < lba + n) java.util.Arrays.fill(dst, (maxOf(hi, lba) - lba) * UsbCdDrive.SECTOR, n * UsbCdDrive.SECTOR, 0)
        if (hi <= lo) return 0
        if (lo == lba) return readSafe(dr, lo, hi - lo, dst)
        val tmp = ByteArray((hi - lo) * UsbCdDrive.SECTOR)
        val bad = readSafe(dr, lo, hi - lo, tmp)
        System.arraycopy(tmp, 0, dst, (lo - lba) * UsbCdDrive.SECTOR, tmp.size)
        return bad
    }

    /** 読めない箇所は小さく区切って読み直し、それでも駄目なセクタは無音で埋める。戻り値は読めなかったセクタ数。 */
    private fun readSafe(dr: UsbCdDrive, lba: Int, n: Int, dst: ByteArray): Int {
        repeat(3) {
            try { dr.readAudio(lba, n, dst); return 0 } catch (e: CdException) {
                // USB から外れた（電力不足など）：無音で埋めずに中断し、つなぎ直してから同じ場所を読む
                if (e.kind == CdException.Kind.DISCONNECTED) throw e
            } catch (_: java.io.IOException) {}
        }
        var bad = 0
        for (i in 0 until n) {
            var ok = false
            repeat(5) {
                if (!ok) try { dr.readAudio(lba + i, 1, dst, i * UsbCdDrive.SECTOR); ok = true } catch (e: CdException) {
                    if (e.kind == CdException.Kind.DISCONNECTED) throw e
                } catch (_: java.io.IOException) {}
            }
            if (!ok) { java.util.Arrays.fill(dst, i * UsbCdDrive.SECTOR, (i + 1) * UsbCdDrive.SECTOR, 0); bad++ }
        }
        return bad
    }

    /** ドライブの先読みキャッシュ（数 MB）を追い出すため、離れた場所を約 5MB 読む。 */
    private fun flushCache(dr: UsbCdDrive, toc: CdToc, t: CdTrack) {
        val audio = toc.tracks.filter { it.audio }
        val end = audio.last().let { it.lba + it.sectors }
        val far = if (t.lba > end / 2) audio.first().lba else (end - 2200).coerceAtLeast(0)
        val tmp = ByteArray(BATCH * UsbCdDrive.SECTOR)
        var p = 0
        while (p < 2200) { runCatching { dr.readAudio(far + p, minOf(BATCH, 2200 - p), tmp) }; p += BATCH }
    }

    private fun crc(b: ByteArray, n: Int): Long = CRC32().apply { update(b, 0, n) }.value

    // ---- 保存 ----

    private fun safe(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trimEnd('.').ifEmpty { "Unknown" }.take(80)

    /** 「Music/Tokan Player/アーティスト/アルバム/NN 曲名.拡張子」に保存し、ライブラリに載せる。 */
    @android.annotation.SuppressLint("NewApi", "InlinedApi")
    private fun save(ctx: Context, src: File, artist: String, album: String, baseName: String, ext: String) {
        val mime = when (ext) { "m4a" -> "audio/mp4"; "mp3" -> "audio/mpeg"; "wav" -> "audio/x-wav"; else -> "audio/flac" }
        val dir = listOf("Tokan Player", safe(artist.ifBlank { "Unknown artist" }), safe(album.ifBlank { "Unknown album" }))
        val name = safe(baseName) + "." + ext
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, (listOf(Environment.DIRECTORY_MUSIC) + dir).joinToString("/") + "/")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
                ?: throw java.io.IOException("Could not save $name")
            try {
                cr.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 16) } }
                cr.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { cr.delete(uri, null, null); throw e }
        } else {
            @Suppress("DEPRECATION")
            val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), dir.joinToString("/"))
            d.mkdirs()
            val f = File(d, name)
            src.copyTo(f, overwrite = true)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null)
        }
    }

    /** Android 9 以前は保存に「ストレージへの書き込み」の許可が要る。 */
    fun needsWritePermission() = Build.VERSION.SDK_INT < 29
}
