package jp.tokan.bitperfect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * バックグラウンド再生用のフォアグラウンドサービス。
 * 再生処理そのものは PlayerEngine が持ち、ここは「通知・ロック画面・イヤホンボタン」と OS への常駐宣言だけを担う。
 */
class PlaybackService : androidx.media.MediaBrowserServiceCompat() {
    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 1
        private const val QUEUE_BLOCK = 50
        private const val ART_WAIT_MS = 1000L
        const val ACTION_TOGGLE = "toggle"
        const val ACTION_NEXT = "next"
        const val ACTION_PREV = "prev"
        private const val ACTION_STOP = "stop"
        private const val CUSTOM_LIKE = "like"
        private const val CUSTOM_BACK = "back15"
        private const val CUSTOM_FORWARD = "forward30"

        private const val ACTION_RESUME_ON = "resumeOn"
        // Android Auto から見えるようサービスを公開しているので、他のアプリからの操作の命令は受け付けない（この鍵の付いたものだけ）
        // ウィジェットのボタンはアプリの終了後も残るので、鍵は端末内に保存して使い続ける（版194）
        @Volatile private var savedKey: String? = null
        private fun key(ctx: Context): String = savedKey ?: ctx.applicationContext.getSharedPreferences("service_key", Context.MODE_PRIVATE).let { p ->
            (p.getString("k", null) ?: java.util.UUID.randomUUID().toString().also { p.edit().putString("k", it).apply() }).also { savedKey = it } }

        /** ウィジェットのボタン。アプリが動いていないときも押せるよう、常駐の開始として送る。 */
        fun widgetAction(ctx: Context, what: String): PendingIntent = PendingIntent.getForegroundService(ctx, ("w$what").hashCode(),
            Intent(ctx, PlaybackService::class.java).setAction(what).putExtra("key", key(ctx)), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH

        /** 選んだ Bluetooth 機器がつながった：音の出力先になるのを待って、前回の続きを流す（版191）。 */
        fun resumeOn(ctx: Context, names: Array<String>) {
            try { ctx.startForegroundService(Intent(ctx, PlaybackService::class.java).setAction(ACTION_RESUME_ON).putExtra("key", key(ctx)).putExtra("names", names)) }
            catch (e: Exception) { DiagLog.add("device", "couldn’t start for auto-resume: $e") }
        }

        /** 再生のセッション（画面側で音量ボタンをこのセッションへ直接送るため）。 */
        @Volatile var token: MediaSession.Token? = null

        fun start(ctx: Context) {
            try { ctx.startForegroundService(Intent(ctx, PlaybackService::class.java)) } catch (_: Exception) {}
        }
    }

    private lateinit var engine: PlayerEngine
    private lateinit var session: MediaSession
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stopJob: kotlinx.coroutines.Job? = null
    private var waitJob: kotlinx.coroutines.Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    private var foreground = false

    /**
     * DAC 直結（ビットパーフェクト）のあいだは OS が音量を固定するため、スマホの音量ボタンが効かない。
     * そのあいだだけ音量ボタン（と OS の音量パネル）をこのアプリの音量につなぐ（MediaSession の「リモート音量」）。
     * 1 段 2 dB・0〜30 段（−60〜0 dB）。音量の計算は 64bit 浮動小数点で 1 回だけ行い、16bit 出力ではディザをかける。
     * OS 経由・Bluetooth のときは OS の音量（Bluetooth はヘッドホン側の音量）がそのまま効くので、普段どおり OS に任せる。
     */
    /** 音量ボタンの行き先："app"＝アプリ内音量（DAC 直結）、"amp"＝送り先のアンプの音量、"system"＝OS の音量。 */
    private var keysMode = "system"
    private var ampProvider: VolumeProvider? = null
    private fun ampProviderFor(a: AmpState): VolumeProvider {
        ampProvider?.let { if (it.maxVolume == a.max) return it }
        return object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, a.max, a.volume) {
            override fun onSetVolumeTo(volume: Int) { DiagLog.add("control", "volume panel → amp $volume"); engine.ampSetVolume(volume) }
            override fun onAdjustVolume(direction: Int) {
                when (direction) {
                    android.media.AudioManager.ADJUST_RAISE -> engine.ampStep(1)
                    android.media.AudioManager.ADJUST_LOWER -> engine.ampStep(-1)
                    android.media.AudioManager.ADJUST_MUTE, android.media.AudioManager.ADJUST_UNMUTE, android.media.AudioManager.ADJUST_TOGGLE_MUTE -> engine.ampToggleMute()
                }
            }
        }.also { ampProvider = it }
    }
    private var beforeMute: Float? = null
    private var currentRemote: VolumeProvider? = null
    private fun step(db: Float) = ((db - Gain.MIN_DB) / 2f).toInt().coerceIn(0, 30)
    private val volumeProvider by lazy {
        object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 30, step(engine.state.value.volumeDb)) {
            override fun onSetVolumeTo(volume: Int) { setDb(Gain.MIN_DB + volume.coerceIn(0, 30) * 2f, "set") }
            override fun onAdjustVolume(direction: Int) {
                val now = engine.state.value.volumeDb
                when (direction) {
                    android.media.AudioManager.ADJUST_RAISE -> setDb(now + 2f, "up")
                    android.media.AudioManager.ADJUST_LOWER -> setDb(now - 2f, "down")
                    android.media.AudioManager.ADJUST_MUTE -> { beforeMute = now; setDb(Gain.MIN_DB, "mute") }
                    android.media.AudioManager.ADJUST_UNMUTE -> setDb(beforeMute ?: -20f, "unmute")
                    android.media.AudioManager.ADJUST_TOGGLE_MUTE -> if (now <= Gain.MIN_DB) setDb(beforeMute ?: -20f, "unmute") else { beforeMute = now; setDb(Gain.MIN_DB, "mute") }
                }
            }
        }
    }
    private fun setDb(db: Float, how: String) {
        engine.setVolumeDb(db)
        volumeProvider.currentVolume = step(engine.state.value.volumeDb)
        DiagLog.add("control", "volume key ($how) → ${"%.0f".format(engine.state.value.volumeDb)} dB (app volume, DAC direct)")
    }

    /** 通知の作り直しが必要な項目だけ（再生位置の毎秒更新では作り直さない）。 */
    private data class Key(val track: Track?, val state: PlayState, val art: Bitmap?, val durationMs: Long, val seekMark: Long,
                           val queue: List<Track> = emptyList(), val index: Int = -1, val artDone: Boolean = true, val liked: Boolean = false)

    /**
     * 車・Bluetooth 機器へ渡すキュー。Android は「再生中の曲の番号（activeQueueItemId）」が無いと、曲が変わったことを
     * 車へ知らせない（曲名などのタグが表示されない。版190）。50 曲ごとの区切りで渡す（車から見た曲の番号が曲ごとに変わるように）。
     */
    private var sentQueue: List<Track> = emptyList()
    private fun sendQueue(k: Key) {
        val from = (k.index / QUEUE_BLOCK).coerceAtLeast(0) * QUEUE_BLOCK
        val part = k.queue.subList(from.coerceAtMost(k.queue.size), (from + QUEUE_BLOCK).coerceAtMost(k.queue.size))
        if (part == sentQueue && from == sentFrom) return
        sentQueue = part.toList(); sentFrom = from
        session.setQueue(part.mapIndexed { i, t ->
            MediaSession.QueueItem(MediaDescription.Builder().setMediaId((from + i).toString())
                .setTitle(t.displayTitle).setSubtitle(t.displayArtist).setDescription(t.displayAlbum).build(), (from + i).toLong())
        })
    }
    private var sentFrom = -1

    // 「好き」かどうか（再生中は 0.25 秒ごとに聞かれるので、曲か印が変わったときだけ調べる）
    private var likedFor: Pair<Track, Int>? = null
    private var likedIs = false
    private fun liked(t: Track?): Boolean {
        if (t == null || t.live || t.podcast) return false
        val k = t to Taste.changes.value
        if (k != likedFor) { likedFor = k; likedIs = Taste.liked(this, t) }
        return likedIs
    }

    /** 通知・ロック画面に足すボタン：曲はハート、ポッドキャストは 15 秒戻し・30 秒送り（版195）。 */
    private fun extraButtons(t: Track, liked: Boolean): List<PlaybackState.CustomAction> = when {
        t.live -> emptyList()
        t.podcast -> listOf(
            PlaybackState.CustomAction.Builder(CUSTOM_BACK, I18n.f("Back {0} seconds", 15), R.drawable.ic_back15).build(),
            PlaybackState.CustomAction.Builder(CUSTOM_FORWARD, I18n.f("Forward {0} seconds", 30), R.drawable.ic_forward30).build(),
        )
        else -> listOf(PlaybackState.CustomAction.Builder(CUSTOM_LIKE, tr(if (liked) "Remove like" else "Like"), if (liked) R.drawable.ic_heart else R.drawable.ic_heart_line).build())
    }

    /**
     * 曲の情報は1曲につき1回で渡す（版192）。Android は情報が少しでも変わるたびに（画像が付いた・長さが数ミリ秒変わった）
     * 「曲が変わった」と車へ知らせ、車はそのたびに曲名・アーティスト・アルバムを読み直す。読んでいる途中で次の知らせが届くと、
     * 一部が空のままになる車がある。ジャケットを読み終えるまで（最大 1 秒）待ってから、まとめて渡す。
     */
    private var sentTrack: Track? = null
    private var sentIndex = -1
    private var sentArt: Bitmap? = null
    private var sentDuration = 0L
    private var newSince = 0L
    private var newKey: Pair<Track, Int>? = null
    private var holdJob: kotlinx.coroutines.Job? = null
    private var songSends = 0

    private fun sendSong(k: Key, t: Track, playing: Boolean) {
        holdJob?.cancel()
        val isNew = t != sentTrack || k.index != sentIndex
        if (isNew && !k.artDone) {
            val now = SystemClock.elapsedRealtime()
            if (newKey != t to k.index) { newKey = t to k.index; newSince = now }
            val left = newSince + ART_WAIT_MS - now
            if (left > 0) { holdJob = scope.launch { kotlinx.coroutines.delay(left); update(k) }; return }
        }
        newKey = null
        sendQueue(k) // キュー → 曲の情報 → 再生中の番号 の順（最後の番号がそろったところで車へ伝わる）
        // 長さは、読み込み後のわずかな補正では送り直さない
        val dur = if (!isNew && sentDuration > 0 && kotlin.math.abs(k.durationMs - sentDuration) < 2000) sentDuration else k.durationMs
        val art = if (!isNew && (!k.artDone || (k.art !== sentArt && k.art != null && sentArt?.sameAs(k.art) == true))) sentArt else k.art // 同じ曲の開き直し（切断から戻ったときなど）では画像を消して送り直さない
        if (isNew || art !== sentArt || dur != sentDuration) {
            songSends = if (isNew) 1 else songSends + 1
            sentTrack = t; sentIndex = k.index; sentArt = art; sentDuration = dur
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, t.displayTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, t.displayArtist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, t.displayAlbum)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
                    .apply { art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                    .build()
            )
            DiagLog.add("control", if (songSends == 1) "song info for car / Bluetooth: “${t.displayTitle}” / “${t.displayArtist}” / “${t.displayAlbum}” (queue item ${k.index}, cover=${art != null})"
                else "song info sent again (#$songSends, cover=${art != null}, ${dur} ms)")
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(ACTIONS)
                .setActiveQueueItemId(k.index.toLong())
                .apply { extraButtons(t, k.liked).forEach { addCustomAction(it) } }
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, engine.state.value.positionMs, if (!playing) 0f else if (t.podcast && engine.state.value.castName == null) engine.state.value.podSpeed else 1f, SystemClock.elapsedRealtime())
                .build()
        )
    }

    // ------------------------------------------------ Android Auto（車の画面）に出す一覧

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: android.os.Bundle?): BrowserRoot? {
        if (!CarBrowser.allowed(this, clientPackageName, clientUid)) { DiagLog.add("control", "browse request refused: $clientPackageName"); return null }
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null
        engine.refreshCar()
        return BrowserRoot(CarBrowser.ROOT, android.os.Bundle().apply { putBoolean("android.media.browse.SEARCH_SUPPORTED", true) })
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<android.support.v4.media.MediaBrowserCompat.MediaItem>>) =
        reply(result) { CarBrowser.children(this, parentId) }

    override fun onSearch(query: String, extras: android.os.Bundle?, result: Result<MutableList<android.support.v4.media.MediaBrowserCompat.MediaItem>>) =
        reply(result) { CarBrowser.searchItems(this, query) }

    private fun reply(result: Result<MutableList<android.support.v4.media.MediaBrowserCompat.MediaItem>>, make: () -> List<android.support.v4.media.MediaBrowserCompat.MediaItem>) {
        result.detach()
        scope.launch(Dispatchers.IO) { result.sendResult(runCatching(make).onFailure { DiagLog.add("control", "car list failed: $it") }.getOrDefault(emptyList()).toMutableList()) }
    }

    private fun playFound(find: () -> Triple<List<Track>, Int, Boolean>?) {
        scope.launch {
            val p = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching(find).getOrNull() } ?: return@launch
            engine.playList(p.first, p.second, p.third)
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = PlayerEngine.get(application)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Now playing"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        session = MediaSession(this, "TokanPlayer").apply {
            setCallback(object : MediaSession.Callback() {
                // イヤホン・Bluetooth 機器のボタン、ロック画面・車からの操作もここに来る（勝手に止まる原因の切り分け用に記録）
                override fun onPlay() { DiagLog.add("control", "play (headset button / lock screen / car)"); if (!engine.resumeLast()) engine.play() }
                override fun onPlayFromMediaId(id: String, extras: android.os.Bundle?) { DiagLog.add("control", "picked from the car’s list"); playFound { CarBrowser.pick(this@PlaybackService, id) } }
                override fun onPlayFromSearch(query: String?, extras: android.os.Bundle?) {
                    DiagLog.add("control", "voice search (car)")
                    if (query.isNullOrBlank()) onPlay()
                    else playFound { CarBrowser.search(this@PlaybackService, query).takeIf { it.isNotEmpty() }?.let { Triple(it, 0, false) } }
                }
                override fun onPause() { DiagLog.add("control", "pause (headset button / lock screen / car)"); engine.pause() }
                override fun onSkipToNext() { DiagLog.add("control", "next (headset button / lock screen / car)"); engine.next() }
                override fun onSkipToPrevious() { DiagLog.add("control", "previous (headset button / lock screen / car)"); engine.previous() }
                override fun onSkipToQueueItem(id: Long) {
                    DiagLog.add("control", "picked song ${id + 1} of the queue (car)")
                    if (id in engine.state.value.queue.indices) engine.playAt(id.toInt())
                }
                override fun onCustomAction(what: String, extras: android.os.Bundle?) {
                    DiagLog.add("control", "$what (notification / lock screen / car)")
                    when (what) {
                        CUSTOM_LIKE -> engine.state.value.current?.let { Taste.toggle(this@PlaybackService, it, "liked") }
                        CUSTOM_BACK -> engine.seekBy(-15_000)
                        CUSTOM_FORWARD -> engine.seekBy(30_000)
                    }
                }
                override fun onStop() { DiagLog.add("control", "stop (headset / lock screen / car)"); engine.stop() }
                override fun onSeekTo(pos: Long) { DiagLog.add("control", "seek to ${pos / 1000}s (external)"); engine.seekTo(pos) }
            })
            setSessionActivity(openAppIntent())
            setPlaybackState(PlaybackState.Builder().setActions(ACTIONS).setState(PlaybackState.STATE_NONE, 0, 0f).build())
        }
        token = session.sessionToken
        sessionToken = android.support.v4.media.session.MediaSessionCompat.Token.fromToken(session.sessionToken)
        // 音量ボタンの行き先：DAC 直結のあいだはアプリの音量、それ以外は OS の音量
        scope.launch {
            engine.state.collect { s ->
                // アンプへ送っている間はアンプの音量。曲の切り替え中（経路が未定 = null）は今の行き先のまま（曲ごとに切り替えない）
                val amp = s.amp?.takeIf { s.castName != null && it.canSet }
                val want = when {
                    amp != null -> "amp"
                    s.castName != null || s.current == null -> "system"
                    s.routeOk == null -> keysMode
                    s.routeOk == true -> "app"
                    else -> "system"
                }
                val ampProv = amp?.let { ampProviderFor(it) }
                if (want != keysMode || (want == "amp" && ampProv !== currentRemote)) {
                    keysMode = want
                    when (want) {
                        "app" -> { volumeProvider.currentVolume = step(s.volumeDb); session.setPlaybackToRemote(volumeProvider); currentRemote = volumeProvider }
                        "amp" -> { ampProv!!.currentVolume = amp!!.volume; session.setPlaybackToRemote(ampProv); currentRemote = ampProv }
                        else -> { session.setPlaybackToLocal(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()); currentRemote = null }
                    }
                    DiagLog.add("control", when (want) {
                        "app" -> "volume keys now control the app volume (DAC direct: system volume is fixed)"
                        "amp" -> "volume keys now control the amp volume (${s.castName})"
                        else -> "volume keys control the system volume"
                    })
                } else if (want == "app" && volumeProvider.currentVolume != step(s.volumeDb)) {
                    volumeProvider.currentVolume = step(s.volumeDb) // 画面のつまみで変えたとき、OS の音量パネルの表示も合わせる
                } else if (want == "amp" && ampProv != null && ampProv.currentVolume != amp.volume) {
                    ampProv.currentVolume = amp.volume
                }
            }
        }
        scope.launch {
            combine(engine.state, engine.artwork, engine.artDone, Taste.changes) { s, art, done, _ ->
                // シーク時だけ通知の位置を更新するため、位置の「飛び」を検出する目印を作る
                Key(s.current, s.playState, art, s.durationMs, s.seekMark, s.queue, s.index, done == s.current, liked(s.current))
            }.distinctUntilChanged().collect { update(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // フォアグラウンドサービスは開始から数秒以内に通知を出す必要がある
        // 版 166〜：startForegroundService のたびに startForeground が要る（常駐中でも）。
        // 以前は常駐中なら呼ばず、その後に止めると「startForeground を呼ばなかった」で落ちていた（USB DAC が抜けて戻った直後など）
        foreground = false
        val action = intent?.action?.takeIf { intent.getStringExtra("key") == key(this) }
        if (action == ACTION_RESUME_ON && engine.state.value.playState == PlayState.IDLE) {
            // 音の出力先になるまで（最大 20 秒）待つ。待つ間も常駐の通知が要る
            startFg(placeholder(tr("Connecting…")))
            foreground = true
            waitJob?.cancel()
            waitJob = scope.launch {
                val ok = engine.resumeOn(intent.getStringArrayExtra("names")?.toList().orEmpty())
                waitJob = null
                if (!ok && engine.state.value.playState == PlayState.IDLE) shutdown()
            }
            return START_NOT_STICKY
        }
        if (engine.state.value.playState == PlayState.IDLE && (action == ACTION_TOGGLE || action == ACTION_NEXT || action == ACTION_PREV)) {
            // 止まっているとき（アプリの終了後も）にウィジェットから押された：前回の続きを流す。鳴り始めるまで常駐の通知を出しておく
            DiagLog.add("control", "widget: $action")
            startFg(placeholder())
            foreground = true
            stopJob?.cancel(); waitJob?.cancel()
            waitJob = scope.launch {
                if (!engine.resumeLast()) { if (action == ACTION_NEXT) engine.next() else engine.togglePlay() }
                for (i in 0 until 40) {
                    kotlinx.coroutines.delay(250)
                    if (engine.state.value.let { it.playState == PlayState.PLAYING || it.playState == PlayState.PAUSED || it.askSpeaker }) break
                }
                waitJob = null
                if (engine.state.value.playState == PlayState.IDLE) {
                    shutdown()
                    if (engine.state.value.askSpeaker) PlayerWidget.push(this@PlaybackService, null, null, false, tr("Tap to choose where to play"))
                }
            }
            return START_NOT_STICKY
        }
        engine.state.value.let { s -> update(Key(s.current, s.playState, engine.artwork.value, s.durationMs, 0, s.queue, s.index, engine.artDone.value == s.current, liked(s.current))) }
        action?.let { DiagLog.add("control", "notification: $it") }
        when (action) {
            ACTION_TOGGLE -> engine.togglePlay()
            ACTION_NEXT -> engine.next()
            ACTION_PREV -> engine.previous()
            ACTION_STOP -> engine.stop()
        }
        return START_NOT_STICKY
    }

    private fun update(k: Key) {
        val t = k.track
        if (t == null || k.state == PlayState.IDLE) {
            holdJob?.cancel()
            if (waitJob?.isActive == true) return // 車の接続待ち
            // 曲送りの瞬間も一時的に「停止」を通るので、2 秒続いたときだけ常駐をやめる
            if (stopJob?.isActive != true) stopJob = scope.launch {
                kotlinx.coroutines.delay(2000)
                val s = engine.state.value
                if (s.current == null || s.playState == PlayState.IDLE) shutdown()
            }
            if (foreground) return
            shutdown()
            return
        }
        stopJob?.cancel()
        val playing = k.state == PlayState.PLAYING || k.state == PlayState.LOADING
        updateNotification(k, t, playing)
    }

    private fun shutdown() {
        run {
            // 停止したら常駐をやめて通知を消す
            releaseWifi()
            releaseWake()
            // startForegroundService で起動された直後は、止める場合でも一度 startForeground が必要
            if (!foreground) startFg(placeholder())
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            session.setPlaybackState(PlaybackState.Builder().setActions(ACTIONS).setState(PlaybackState.STATE_STOPPED, 0, 0f).build())
            session.isActive = false
            PlayerWidget.push(this, engine.state.value.current, engine.artwork.value, false)
            stopSelf()
        }
    }

    private fun updateNotification(k: Key, t: Track, playing: Boolean) {
        if (!session.isActive) session.isActive = true
        sendSong(k, t, playing)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tuneingam)
            .setContentTitle(t.displayTitle)
            .setContentText(t.subtitle)
            .setLargeIcon(k.art)
            .setContentIntent(openAppIntent())
            .setDeleteIntent(action(ACTION_STOP))
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_prev), tr("Previous"), action(ACTION_PREV)).build())
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                    tr(if (playing) "Pause" else "Play"), action(ACTION_TOGGLE),
                ).build()
            )
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_next), tr("Next"), action(ACTION_NEXT)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
        if (!foreground) {
            startFg(n)
            foreground = true
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
        }
        PlayerWidget.push(this, t, k.art, playing)
        // ネットワーク（DLNA）の曲を画面オフで流し続けるため Wi-Fi を起こしておく
        // AV アンプへ送っている間も（アンプがスマホから曲を取りに来るため）
        if (playing && (t.isRemote || PlayerEngine.get(application).state.value.castName != null)) acquireWifi() else releaseWifi()
        // 画面が消えても音を作る処理（デコード・音量補正）を止めさせない（機種によってはスタンバイで Bluetooth の音が途切れる）
        if (playing) acquireWake() else releaseWake()
    }

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        wake = (getSystemService(POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TokanPlayer:play").apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) runCatching { it.release() } }
        wake = null
    }

    /** 曲の情報が決まる前に出しておく通知。 */
    private fun placeholder(title: String = getString(R.string.app_name)): Notification =
        Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_tuneingam).setContentTitle(title).build()

    /** 常駐開始（種類「メディア再生」の指定は Android 10 から）。 */
    private fun startFg(n: Notification) {
        if (android.os.Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIF_ID, n)
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(a: String) = PendingIntent.getService(
        this, a.hashCode(), Intent(this, PlaybackService::class.java).setAction(a).putExtra("key", key(this)), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @Suppress("DEPRECATION")
    private fun acquireWifi() {
        if (wifiLock?.isHeld == true) return
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TokanPlayer:stream").apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseWifi() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWifi()
        releaseWake()
        token = null
        session.release()
        super.onDestroy()
    }
}
