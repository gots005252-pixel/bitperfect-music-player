package jp.tokan.bitperfect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.IBinder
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
class PlaybackService : Service() {
    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 1
        private const val ACTION_TOGGLE = "toggle"
        private const val ACTION_NEXT = "next"
        private const val ACTION_PREV = "prev"
        private const val ACTION_STOP = "stop"

        fun start(ctx: Context) {
            try { ctx.startForegroundService(Intent(ctx, PlaybackService::class.java)) } catch (_: Exception) {}
        }
    }

    private lateinit var engine: PlayerEngine
    private lateinit var session: MediaSession
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stopJob: kotlinx.coroutines.Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    private var foreground = false

    /** 通知の作り直しが必要な項目だけ（再生位置の毎秒更新では作り直さない）。 */
    private data class Key(val track: Track?, val state: PlayState, val art: Bitmap?, val durationMs: Long, val seekMark: Long)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = PlayerEngine.get(application)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Now playing"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        session = MediaSession(this, "TokanPlayer").apply {
            setCallback(object : MediaSession.Callback() {
                // イヤホン・Bluetooth 機器のボタン、ロック画面・車からの操作もここに来る（勝手に止まる原因の切り分け用に記録）
                override fun onPlay() { DiagLog.add("control", "play (headset button / lock screen / car)"); engine.play() }
                override fun onPause() { DiagLog.add("control", "pause (headset button / lock screen / car)"); engine.pause() }
                override fun onSkipToNext() { DiagLog.add("control", "next (headset button / lock screen / car)"); engine.next() }
                override fun onSkipToPrevious() { DiagLog.add("control", "previous (headset button / lock screen / car)"); engine.previous() }
                override fun onStop() { DiagLog.add("control", "stop (headset / lock screen / car)"); engine.stop() }
                override fun onSeekTo(pos: Long) { DiagLog.add("control", "seek to ${pos / 1000}s (external)"); engine.seekTo(pos) }
            })
            setSessionActivity(openAppIntent())
            isActive = true
        }
        scope.launch {
            combine(engine.state, engine.artwork) { s, art ->
                // シーク時だけ通知の位置を更新するため、位置の「飛び」を検出する目印を作る
                Key(s.current, s.playState, art, s.durationMs, s.seekMark)
            }.distinctUntilChanged().collect { update(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // フォアグラウンドサービスは開始から数秒以内に通知を出す必要がある
        if (!foreground) update(Key(engine.state.value.current, engine.state.value.playState, engine.artwork.value, engine.state.value.durationMs, 0))
        intent?.action?.let { DiagLog.add("control", "notification: $it") }
        when (intent?.action) {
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
            if (!foreground) startFg(
                Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_note).setContentTitle(getString(R.string.app_name)).build(),
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            session.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_STOPPED, 0, 0f).build())
            stopSelf()
        }
    }

    private fun updateNotification(k: Key, t: Track, playing: Boolean) {
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t.displayTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t.displayArtist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, t.displayAlbum)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, k.durationMs)
                .apply { k.art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build()
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
                )
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, engine.state.value.positionMs, if (playing) 1f else 0f, SystemClock.elapsedRealtime())
                .build()
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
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
        this, a.hashCode(), Intent(this, PlaybackService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE,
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
        session.release()
        super.onDestroy()
    }
}
