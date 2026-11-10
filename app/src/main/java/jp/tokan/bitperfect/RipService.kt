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
 * CD の取り込み・書き込み、ジャケットの検索・埋め込み、主題歌の確認（Wikipedia）の間だけ動く常駐サービス。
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

        /** CD ドライブを使っている最中か（USB の通信を乱さないよう、ほかの重い処理を後回しにするため）。 */
        val driveBusy get() = Ripper.state.value.phase == RipState.Phase.RIPPING || Burner.state.value.busy

        /** 電池の最適化の対象外か（対象だとスタンバイ中に止められやすい）。 */
        fun unrestricted(ctx: Context) = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

        /** 電池の最適化の対象外にするよう、システムの確認画面を出す。 */
        fun askUnrestricted(ctx: Context) {
            if (unrestricted(ctx)) return
            runCatching {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        /** 初めて長い処理を始めるときに 1 回だけ尋ねる。 */
        fun askOnce(ctx: Context) {
            val p = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
            if (unrestricted(ctx) || p.getBoolean("askedBattery", false)) return
            p.edit().putBoolean("askedBattery", true).apply()
            askUnrestricted(ctx)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loop: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("CD"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TokanPlayer:cd").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        // 画面が消えても Wi-Fi を切らない（曲の情報・ジャケット・Wikipedia を調べるため）
        wifi = runCatching {
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TokanPlayer:work").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg(build())
        runCatching { if (wake?.isHeld != true) wake?.acquire(6 * 60 * 60 * 1000L) }
        if (loop?.isActive != true) loop = scope.launch {
            delay(1500) // 開始直後の状態の切り替わりを待つ
            while (true) {
                val busy = Ripper.state.value.phase == RipState.Phase.RIPPING || Burner.state.value.busy || CoverJob.busy || ThemeSongs.busy
                if (!busy) break
                // Bluetooth で再生中は、CD を使っていなければ Wi-Fi を全力で起こしておかない（電波の取り合いで音が途切れるため）
                val wantWifi = !PlayerEngine.btPlaying || Ripper.state.value.phase == RipState.Phase.RIPPING
                wifi?.let { w -> runCatching { if (wantWifi && !w.isHeld) { w.acquire(); DiagLog.add("bg", "Wi-Fi lock on") } else if (!wantWifi && w.isHeld) { w.release(); DiagLog.add("bg", "Wi-Fi lock off during Bluetooth playback") } } }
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
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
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
            ThemeSongs.busy -> Triple(tr("Finding theme songs"), ThemeSongs.status(),
                if (ThemeSongs.total > 0) ThemeSongs.done.toFloat() / ThemeSongs.total else 0f)
            else -> Triple(tr("CD"), "", 1f)
        }
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tuneingam)
            .setContentTitle(title).setContentText(text)
            .setProgress(1000, (progress * 1000).toInt().coerceIn(0, 1000), false)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .build()
    }

    private fun startFg(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            val usb = Ripper.state.value.phase == RipState.Phase.RIPPING || Burner.state.value.busy
            // USB 機器（CD ドライブ）を使う処理。USB の使用許可を得ていることが条件
            if (usb) try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE); return } catch (_: Exception) {}
            try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC); return } catch (_: Exception) {}
            try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE); return } catch (_: Exception) {}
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
