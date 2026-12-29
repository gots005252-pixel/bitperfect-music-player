package jp.tokan.bitperfect

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaDescriptionCompat

/**
 * Android Auto（車の画面）に出す一覧（版191）。プレイリスト・アーティスト・アルバム → 曲。
 * 番号は「auto:種類」「theme:言葉」「p:番号」「ar:名前」「al:番号」。曲は「一覧の番号 改行 曲の uri」（uri が * ならランダム再生）。
 */
object CarBrowser {
    const val ROOT = "root"
    private const val MAX = 500

    @Volatile private var cache: Pair<Long, List<Track>>? = null
    /** 端末の曲（1 分間は使い回す）。 */
    private fun library(ctx: Context): List<Track> = cache?.takeIf { android.os.SystemClock.elapsedRealtime() - it.first < 60_000 }?.second
        ?: runCatching { with(Library) { queryMediaStore(ctx).sortedByName { it.displayTitle } } }.getOrDefault(emptyList())
            .also { cache = android.os.SystemClock.elapsedRealtime() to it }

    /** 一覧を見せてよい相手か：自分自身か、端末に最初から入っているアプリ（Android Auto・Bluetooth・OS）だけ。 */
    fun allowed(ctx: Context, pkg: String, uid: Int): Boolean {
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return true
        if (ctx.packageManager.getPackagesForUid(uid)?.contains(pkg) != true) return false
        return runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }.getOrDefault(false)
    }

    private fun folder(id: String, title: String, sub: String? = null) =
        MediaItem(MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).build(), MediaItem.FLAG_BROWSABLE)
    private fun song(parent: String, t: Track) =
        MediaItem(MediaDescriptionCompat.Builder().setMediaId(parent + "\n" + t.uri).setTitle(t.displayTitle).setSubtitle(t.displayArtist).build(), MediaItem.FLAG_PLAYABLE)

    fun children(ctx: Context, id: String): List<MediaItem> {
        val all = library(ctx)
        return when (id) {
            ROOT -> listOf(folder("pl", tr("Playlists")), folder("ar", tr("Artists")), folder("al", tr("Albums")))
            "pl" -> SmartLists.kinds.map { folder("auto:$it", tr(SmartLists.title(it))) } +
                Library.loadPlaylists(ctx).map { folder("p:" + it.id, it.name, countLabel(it.uris.size, "song")) } +
                ThemeLists.list(ctx).map { folder("theme:$it", it) }
            "ar" -> Library.artistsOf(Library.albumsOf(all)).map { folder("ar:" + it.name, it.name, countLabel(it.trackCount, "song")) }
            "al" -> Library.albumsOf(all).map { folder("al:" + it.id, it.title, it.artist) }
            else -> tracks(ctx, id).take(MAX).let { l -> if (l.isEmpty()) emptyList() else
                listOf(MediaItem(MediaDescriptionCompat.Builder().setMediaId("$id\n*").setTitle(tr("Shuffle")).build(), MediaItem.FLAG_PLAYABLE)) + l.map { song(id, it) } }
        }
    }

    private fun tracks(ctx: Context, id: String): List<Track> {
        val all = library(ctx); val v = id.substringAfter(':')
        return when (id.substringBefore(':')) {
            // 前に作った一覧をすぐ出す（作り直しはアプリの画面で。運転中に待たせない）。無ければ作る
            "auto", "theme" -> (if (id.startsWith("auto:")) v else id).let { k -> (SmartLists.saved(ctx, k, all)?.first ?: SmartLists.ensure(ctx, k, all)).tracks }
            "p" -> all.associateBy { it.uri }.let { by -> Library.loadPlaylists(ctx).firstOrNull { it.id.toString() == v }?.uris.orEmpty().mapNotNull { by[it] } }
            "ar" -> Library.artistsOf(Library.albumsOf(all)).firstOrNull { it.name == v }?.tracks.orEmpty()
            "al" -> Library.albumsOf(all).firstOrNull { it.id.toString() == v }?.tracks.orEmpty()
            "q" -> search(ctx, v)
            else -> emptyList()
        }
    }

    /** 選ばれた曲 → 流す一覧・始める曲の番号・ランダムか。 */
    fun pick(ctx: Context, mediaId: String): Triple<List<Track>, Int, Boolean>? {
        val l = tracks(ctx, mediaId.substringBefore('\n')).ifEmpty { return null }
        val u = mediaId.substringAfter('\n')
        return if (u == "*") Triple(l, 0, true) else Triple(l, l.indexOfFirst { it.uri.toString() == u }.coerceAtLeast(0), false)
    }

    /** 曲名・アーティスト・アルバムのどれかに、言葉が全部含まれる曲。名前がぴったり合うものを先に。 */
    fun search(ctx: Context, query: String): List<Track> {
        fun n(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase()
        val q = n(query).trim(); val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return library(ctx).filter { t -> val s = n(listOfNotNull(t.displayTitle, t.artist, t.albumArtist, t.album).joinToString(" ")); words.all { it in s } }
            .sortedByDescending { t -> if (n(t.displayTitle) == q) 2 else if (n(t.displayArtist) == q) 1 else 0 }.take(100)
    }
    fun searchItems(ctx: Context, query: String): List<MediaItem> = search(ctx, query).map { song("q:" + query.replace('\n', ' '), it) }
}
