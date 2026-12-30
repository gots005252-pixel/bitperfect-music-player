package jp.tokan.bitperfect

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** 「好き」「今後おすすめに出さない」の印（版191）。曲の鍵（アーティスト＋曲名）で覚えるので、同じ曲の別ファイルにも効く。 */
object Taste {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("taste", Context.MODE_PRIVATE)
    /** 印が変わるたびに増える（画面の更新用）。 */
    var version by mutableIntStateOf(0)
        private set

    /** 印が変わったことの知らせ（画面が無くても届く。通知・ロック画面のハート用）。 */
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun keys(ctx: Context, what: String): Set<String> = prefs(ctx).getStringSet(what, null) ?: emptySet()
    fun liked(ctx: Context, t: Track) = ShuffleOrder.songKey(t) in keys(ctx, "liked")
    fun blocked(ctx: Context, t: Track) = ShuffleOrder.songKey(t) in keys(ctx, "blocked")

    /** 付け外し。「好き」と「出さない」は両方には付かない。付けたら true。 */
    fun toggle(ctx: Context, t: Track, what: String): Boolean {
        val k = ShuffleOrder.songKey(t); val other = if (what == "liked") "blocked" else "liked"
        val on = k !in keys(ctx, what)
        prefs(ctx).edit().putStringSet(what, if (on) keys(ctx, what) + k else keys(ctx, what) - k).putStringSet(other, keys(ctx, other) - k)
            .putLong("n", prefs(ctx).getLong("n", 0) + 1).apply()
        version++; changes.value++
        return on
    }

    /** 書き出したファイルから足す（すでに反対の印がある曲は今の印を優先）。 */
    fun merge(ctx: Context, liked: Set<String>, blocked: Set<String>) {
        val l = keys(ctx, "liked"); val b = keys(ctx, "blocked")
        val nl = l + (liked - b)
        prefs(ctx).edit().putStringSet("liked", nl).putStringSet("blocked", b + (blocked - nl)).putLong("n", prefs(ctx).getLong("n", 0) + 1).apply()
        version++; changes.value++
    }

    /** 付け外しの回数（おすすめを作り直す目安）。 */
    fun stamp(ctx: Context): Long = prefs(ctx).getLong("n", 0)
}
