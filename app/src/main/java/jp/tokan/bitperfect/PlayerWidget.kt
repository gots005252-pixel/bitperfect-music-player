package jp.tokan.bitperfect

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.RemoteViews

/** ホーム画面のウィジェット（版194）：ジャケット・曲名・アーティストと、前へ・再生／一時停止・次へ。押すとアプリを開く。 */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, m: AppWidgetManager, ids: IntArray) = push(ctx, null, last?.first, last?.second ?: false)

    companion object {
        /** 今の表示（ジャケット・再生中か）。アプリが終了すると消え、曲名だけ保存した分から出す。 */
        @Volatile private var last: Pair<Bitmap?, Boolean>? = null
        private var artFrom: Bitmap? = null
        private var artSmall: Bitmap? = null

        /** 表示を更新する。t = null なら前に出した曲名のまま。hint はアーティストの代わりに出す案内。 */
        fun push(ctx: Context, t: Track?, art: Bitmap?, playing: Boolean, hint: String? = null) {
            val p = ctx.applicationContext.getSharedPreferences("widget", Context.MODE_PRIVATE)
            if (t != null && (p.getString("t", null) != t.displayTitle || p.getString("a", null) != t.displayArtist))
                p.edit().putString("t", t.displayTitle).putString("a", t.displayArtist).apply()
            last = art to playing
            val m = AppWidgetManager.getInstance(ctx) ?: return
            val ids = runCatching { m.getAppWidgetIds(ComponentName(ctx, PlayerWidget::class.java)) }.getOrNull() ?: return
            if (ids.isEmpty()) return
            I18n.init(ctx)
            val v = RemoteViews(ctx.packageName, R.layout.widget_player)
            v.setTextViewText(R.id.w_title, t?.displayTitle ?: p.getString("t", null) ?: ctx.getString(R.string.app_name))
            v.setTextViewText(R.id.w_artist, hint ?: t?.displayArtist ?: p.getString("a", null) ?: "")
            // 大きい画像はウィジェットへ渡せないので縮める
            if (art !== artFrom) { artFrom = art; artSmall = art?.let { b -> runCatching { (192f / maxOf(b.width, b.height)).coerceAtMost(1f).let { k ->
                Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true) } }.getOrNull() } }
            artSmall?.let { v.setImageViewBitmap(R.id.w_art, it) } ?: v.setImageViewResource(R.id.w_art, R.drawable.widget_note)
            v.setImageViewResource(R.id.w_play, if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            v.setContentDescription(R.id.w_play, tr(if (playing) "Pause" else "Play"))
            v.setContentDescription(R.id.w_prev, tr("Previous")); v.setContentDescription(R.id.w_next, tr("Next"))
            v.setOnClickPendingIntent(R.id.w_prev, PlaybackService.widgetAction(ctx, PlaybackService.ACTION_PREV))
            v.setOnClickPendingIntent(R.id.w_play, PlaybackService.widgetAction(ctx, PlaybackService.ACTION_TOGGLE))
            v.setOnClickPendingIntent(R.id.w_next, PlaybackService.widgetAction(ctx, PlaybackService.ACTION_NEXT))
            v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(ctx, 1, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            runCatching { m.updateAppWidget(ids, v) }
        }
    }
}
