package jp.tokan.bitperfect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * CD の取り込み・書き込み中だけ動く常駐サービス。
 * 画面を消したり別のアプリに切り替えても処理が止まらないよう、通知（進み具合つき）を出し、CPU を起こしておく。
 * 終わったら自動で止まる。
 */
class RipService : Service() {
    companion object {
        private const val CHANNEL = "cd"
        private const val NOTIF_ID = 7
        fun start(ctx: Context) {
            try { ctx.startForegroundService(Intent(ctx, RipService::class.java)) } catch (_: Exception) {}
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loop: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("CD"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TokanPlayer:cd").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg(build())
        if (loop?.isActive != true) loop = scope.launch {
            delay(1500) // 開始直後の状態の切り替わりを待つ
            while (true) {
                val busy = Ripper.state.value.phase == RipState.Phase.RIPPING || Burner.state.value.busy || CoverJob.busy
                if (!busy) break
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build())
                delay(1000)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        loop?.cancel()
        runCatching { wake?.release() }
        super.onDestroy()
    }

    private fun build(): Notification {
        val r = Ripper.state.value
        val b = Burner.state.value
        val (title, text, progress) = when {
            r.phase == RipState.Phase.RIPPING -> Triple(
                tr("Importing CD"),
                listOfNotNull(
                    if (r.trackCount > 0) I18n.f("Track {0} / {1}", r.trackPos, r.trackCount) else null,
                    tr(r.step).ifEmpty { null },
                    if (r.etaSec >= 0) I18n.f("about {0} left", etaText(r.etaSec)) else null,
                ).joinToString(" · "),
                r.progress,
            )
            b.busy -> Triple(tr("Burning a CD"), listOfNotNull(tr(b.step).ifEmpty { null }, if (b.total > 0) "${b.current} / ${b.total}" else null).joinToString(" · "), b.progress)
            CoverJob.busy -> Triple(
                tr(if (CoverJob.phase == CoverJob.Phase.SEARCHING) "Searching for cover art" else "Embedding cover art"),
                "${CoverJob.done} / ${CoverJob.total}", if (CoverJob.total > 0) CoverJob.done.toFloat() / CoverJob.total else 0f,
            )
            else -> Triple(tr("CD"), "", 1f)
        }
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(title).setContentText(text)
            .setProgress(1000, (progress * 1000).toInt().coerceIn(0, 1000), false)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
    }

    private fun startFg(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            // USB 機器（CD ドライブ）を使う処理。USB の使用許可を得ていることが条件
            try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE); return } catch (_: Exception) {}
            try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC); return } catch (_: Exception) {}
        }
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF_ID, n)
    }
}

/** 秒 → 「4分」「1時間5分」など。 */
fun etaText(sec: Int): String {
    val m = (sec + 59) / 60
    return if (m >= 60) I18n.f("{0} h {1} min", m / 60, m % 60) else I18n.f("{0} min", maxOf(1, m))
}
