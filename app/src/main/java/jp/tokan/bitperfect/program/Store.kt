package jp.tokan.bitperfect.program

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.ln

/** found: 初めて見つけた時刻。listed: 最後に一覧に載っていた時刻。read: 冒頭を取得済み（試して失敗した場合も含む）。drop: 有料・古いなどで使わない。 */
data class Entry(val item: Item, val found: Instant, val listed: Instant, val read: Boolean = false, val drop: Boolean = false) {
    fun json() = JSONObject().put("t", item.title).put("u", item.url).put("s", item.site).put("d", item.desc).put("at", item.date?.epochSecond ?: 0)
        .put("f", found.epochSecond).put("l", listed.epochSecond).put("r", read).put("x", drop)
    companion object {
        fun from(o: JSONObject) = Entry(Item(o.getString("t"), o.getString("u"), o.getString("s"), o.getLong("at").takeIf { it > 0 }?.let(Instant::ofEpochSecond), o.getString("d")),
            Instant.ofEpochSecond(o.getLong("f")), Instant.ofEpochSecond(o.getLong("l")), o.getBoolean("r"), o.getBoolean("x"))
    }
}

/** 集めた記事の置き場（1行1件）。本文は持たず、選別に使う見出しと冒頭だけを7日分残す。 */
class Store(private val file: File) {
    private val map: LinkedHashMap<String, Entry> by lazy {
        LinkedHashMap<String, Entry>().also { m ->
            if (file.exists()) file.forEachLine { l -> runCatching { Entry.from(JSONObject(l)) }.getOrNull()?.let { m[it.item.url] = it } }
        }
    }
    private val crawling = ReentrantLock()

    /** 一覧に載り続けている古い記事を「新着」に戻さないよう、一覧から消えて7日たつまで記録は残す。 */
    @Synchronized fun save(now: Instant = Instant.now()) {
        map.values.removeAll { Duration.between(it.listed, now).toDays() >= KEEP }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(map.values.joinToString("\n") { it.json().toString() })
        if (!tmp.renameTo(file)) throw IOException("記事を保存できません")
    }

    @Synchronized fun put(items: List<Item>, now: Instant = Instant.now()) = items.forEach { x ->
        map[x.url] = map[x.url]?.copy(listed = now) ?: Entry(x, now, now, read = x.desc.length >= 80 || x.url.contains(".pdf", true))
    }

    @Synchronized private fun update(e: Entry) { map[e.item.url] = e }
    @Synchronized private fun unread(site: String) = map.values.filter { it.item.site == site && !it.read && !it.drop }.sortedByDescending { it.item.date ?: it.found }

    /** 選別の候補。サイトごとに新しい順で1件ずつ取り、記事の多いサイトで埋まらないようにする。 */
    @Synchronized fun pool(sites: List<String>, seen: Set<String>, max: Int = MAX, now: Instant = Instant.now()): List<Item> {
        val fresh = map.values.filter { !it.drop && it.item.site in sites }.map { it.item.copy(date = it.item.date ?: it.found) }
            .filter { Duration.between(it.date, now).toDays() < KEEP }
        // 冒頭が同じ記事が並ぶのはサイト共通の紹介文なので使わない
        val same = fresh.groupingBy { it.site to it.desc.take(40) }.eachCount()
        val lanes = fresh.filter { it.url !in seen }.map { if (same.getValue(it.site to it.desc.take(40)) > 1) it.copy(desc = "") else it }.groupBy { it.site }.values.map { l -> l.sortedByDescending { it.date } }
        val picked = (0 until (lanes.maxOfOrNull { it.size } ?: 0)).asSequence().flatMap { n -> lanes.mapNotNull { it.getOrNull(n) } }.take(max).toList()
        return withCoverage(picked, fresh)
    }

    /** まだ1件も集めていないサイト。 */
    @Synchronized fun missing(sites: List<String>) = sites - map.values.map { it.item.site }.toSet()

    @Synchronized fun count() = map.values.count { !it.drop }

    /** サイトを巡回する。leads はサイトごとに冒頭を読む件数の上限。冒頭まで読む巡回は重ねず、別の巡回中なら何もせず false。 */
    fun crawl(web: Web, sites: List<String>, leads: Int, log: (String) -> Unit): Boolean {
        if (leads > 0 && !crawling.tryLock()) return false
        try {
            for (s in sites) {
                log("新着を確認中：$s")
                try {
                    put(web.list(s).take(30))
                    for (e in unread(s).take(leads)) update(
                        try { e.copy(item = e.item.copy(desc = web.article(e.item.url).text.replace('\n', ' ').take(LEAD).ifEmpty { e.item.desc }), read = true) }
                        catch (x: UnfitException) { e.copy(drop = true) }
                        catch (x: IOException) { e.copy(read = true) })
                } catch (e: InterruptedException) { throw e }
                catch (e: Exception) { log("取得できません：$s（${e.message}）") }
                finally { save() }
            }
        } finally { if (leads > 0) crawling.unlock() }
        return true
    }

    companion object {
        const val KEEP = 7L
        const val LEAD = 200
        const val MAX = 300

        /** 見出しの2文字組を、珍しい組ほど重く数えて比べ、似た見出しを出した他サイトの数を付ける。 */
        fun withCoverage(items: List<Item>, all: List<Item>): List<Item> {
            fun grams(s: String) = normalize(s).filter { it.isLetterOrDigit() }.windowed(2).filter { g -> g.any { it !in 'ぁ'..'ん' } }.toSet()
            val sets = all.map { (it.url.substringAfter("://").substringBefore('/')) to grams(it.title) }
            val df = HashMap<String, Int>()
            sets.forEach { (_, g) -> g.forEach { df.merge(it, 1, Int::plus) } }
            fun weight(g: Collection<String>) = g.sumOf { ln((all.size + 1.0) / (df[it] ?: 1)) }
            val weights = sets.map { weight(it.second) }
            return items.map { x ->
                val g = grams(x.title)
                val host = x.url.substringAfter("://").substringBefore('/')
                val w = weight(g)
                val near = sets.filterIndexed { i, (h, o) -> h != host && g.intersect(o).let { c -> c.size >= 4 && weight(c) >= 0.3 * minOf(w, weights[i]) } }
                x.copy(others = near.map { it.first }.distinct().size)
            }
        }
    }
}
