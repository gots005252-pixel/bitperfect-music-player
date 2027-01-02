package jp.tokan.bitperfect.program

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.io.File
import kotlin.concurrent.thread

/** 約3時間おき、Wi-Fi接続中だけ記事を集める。AIは使わない。 */
class CrawlJob : JobService() {
    private var work: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = thread {
            try {
                var bad = 0
                Diary.write(this, "---- 自動巡回を開始")
                // 件数が多いので、失敗だけを残す
                val done = store(this).crawl(Web { if (it.startsWith("取得失敗")) Diary.write(this, it) }, sites(prefs(this)), 15) { if (it.startsWith("取得できません")) { bad++; Diary.write(this, it) } }
                Diary.write(this, "---- 自動巡回を終了 集めた記事${store(this).count()}件 巡回できないサイト${bad}件")
                if (done) prefs(this).edit().putLong("crawled", System.currentTimeMillis()).apply()
                jobFinished(params, false)
            } catch (e: InterruptedException) { Diary.write(this, "---- 自動巡回をOSが中断") } // onStopJobで再実行を頼んである
            catch (e: Exception) { Diary.write(this, "---- 自動巡回に失敗 $e"); jobFinished(params, true) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { work?.interrupt(); return true }

    companion object {
        private const val ID = 196
        private var shared: Store? = null

        /** 画面と定期巡回で同じ置き場を使う。 */
        @Synchronized fun store(ctx: Context) = shared ?: Store(File(ctx.filesDir.resolve("program").apply { mkdirs() }, "articles.jsonl")).also { shared = it }

        fun schedule(ctx: Context, on: Boolean) {
            val js = ctx.getSystemService(JobScheduler::class.java)
            if (!on) js.cancel(ID)
            else if (js.getPendingJob(ID) == null) js.schedule(JobInfo.Builder(ID, ComponentName(ctx, CrawlJob::class.java)).setPeriodic(3 * 3600_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setRequiresBatteryNotLow(true).setPersisted(true).build())
        }
    }
}
