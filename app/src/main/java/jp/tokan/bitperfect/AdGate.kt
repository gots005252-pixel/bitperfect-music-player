package jp.tokan.bitperfect

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd

/**
 * 起動時に 1 回だけ出す広告（Google AdMob の「アプリ起動広告」）。
 * 閉じた・出せなかった・4 秒以内に読み込めなかった、のどれでも onFinish を 1 回だけ呼ぶ（その後に前回の続きを再生）。
 * 広告の閉じるボタン・スキップできるまでの時間は Google 側が決める（アプリからは変えられない決まり）。
 * ID はビルド時に差し込む（BuildConfig.ADMOB_OPEN_AD_UNIT）。自分の ID が無ければ Google のテスト広告。
 */
object AdGate {
    @Volatile private var started = false

    fun showOnce(activity: Activity, onFinish: () -> Unit) {
        if (started) return
        started = true
        val main = Handler(Looper.getMainLooper())
        var finished = false
        val finish = { if (!finished) { finished = true; onFinish() } }
        val timeout = Runnable { finish() } // 読み込みが遅ければ広告なしで進む（音楽を待たせない）
        main.postDelayed(timeout, 4000)
        try {
            MobileAds.initialize(activity) {}
            AppOpenAd.load(activity, BuildConfig.ADMOB_OPEN_AD_UNIT, AdRequest.Builder().build(), object : AppOpenAd.AppOpenAdLoadCallback() {
                override fun onAdLoaded(ad: AppOpenAd) {
                    if (finished || activity.isFinishing || activity.isDestroyed) return
                    main.removeCallbacks(timeout)
                    ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                        override fun onAdDismissedFullScreenContent() { finish() }
                        override fun onAdFailedToShowFullScreenContent(adError: AdError) { finish() }
                    }
                    ad.show(activity)
                }
                override fun onAdFailedToLoad(error: LoadAdError) { main.removeCallbacks(timeout); finish() }
            })
        } catch (_: Throwable) { main.removeCallbacks(timeout); finish() }
    }
}
