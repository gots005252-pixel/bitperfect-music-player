package jp.tokan.bitperfect.program

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import jp.tokan.bitperfect.MainActivity
import jp.tokan.bitperfect.R
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 動作の記録。端末内だけに残し、APIキーと現在地の座標は書かない。 */
object Diary {
    private const val MAX = 1_000_000
    private val TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss")

    private fun file(ctx: Context) = File(ctx.filesDir, "program/log.txt")

    /** 記録に失敗しても本来の処理は止めない。 */
    @Synchronized fun write(ctx: Context, line: String) {
        runCatching {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            if (f.length() > MAX) f.writeText(f.readBytes().let { String(it, it.size - MAX / 2, MAX / 2) }.substringAfter('\n'))
            f.appendText("${LocalDateTime.now().format(TIME)} $line\n")
        }
    }

    @Synchronized fun read(ctx: Context): String = runCatching { file(ctx).readText() }.getOrDefault("")
}

/** 番組を作る間だけ動かす。Android 15以降は、これがないと画面を離れて数秒で通信を止められる。 */
class WorkService : Service() {
    private val net by lazy { getSystemService(ConnectivityManager::class.java) }
    private var lock: PowerManager.WakeLock? = null
    private val watch = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = log("通信 つながりました")
        override fun onLost(n: Network) = log("通信 切れました")
        override fun onBlockedStatusChanged(n: Network, blocked: Boolean) { if (blocked) log("通信 OSがこのアプリの通信を止めました") }
    }

    private fun log(s: String) = Diary.write(this, s)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 天気のための測位も、画面を離れると止められる
        val place = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("program", "番組の作成", NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "program").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("番組を作っています")
                .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or if (place) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            else startForeground(NOTE, n)
            running = true
        } catch (e: RuntimeException) { log("裏で動かせません（$e）") }
        lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tuneingam:program").apply { acquire(40 * 60_000L) }
        net.registerDefaultNetworkCallback(watch)
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int) = START_NOT_STICKY

    override fun onTimeout(id: Int, type: Int) { log("OSの時間制限で裏の動作を終えます"); stopSelf() }

    override fun onDestroy() {
        running = false
        net.unregisterNetworkCallback(watch)
        lock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val NOTE = 196
        @Volatile var running = false; private set

        fun <T> during(ctx: Context, work: () -> T): T {
            val i = Intent(ctx, WorkService::class.java)
            try { ctx.startService(i) } catch (e: IllegalStateException) { Diary.write(ctx, "裏で動かせません（$e）") }
            try { return work() } finally { ctx.stopService(i) }
        }
    }
}
