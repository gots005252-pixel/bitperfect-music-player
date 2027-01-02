package jp.tokan.bitperfect.program

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import jp.tokan.bitperfect.FlacEncoder
import jp.tokan.bitperfect.LyricsTranslate
import jp.tokan.bitperfect.MusicWeb
import jp.tokan.bitperfect.PlayHistory
import jp.tokan.bitperfect.PlayHistory.toJson
import jp.tokan.bitperfect.PlayerEngine
import jp.tokan.bitperfect.ShuffleOrder
import jp.tokan.bitperfect.SmartLists
import jp.tokan.bitperfect.Taste
import jp.tokan.bitperfect.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlin.concurrent.thread

private val DEFAULT_SITES = """
https://www.mlit.go.jp/pressrelease.rdf
https://www.soumu.go.jp/news.rdf
https://www.kantei.go.jp/index-jnews.rdf
https://www.env.go.jp/press/
https://prtimes.jp/index.rdf
""".trim()

data class SiteCheck(val url: String, val count: Int, val titles: List<String>, val chars: Int)

fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("program", Context.MODE_PRIVATE)
fun siteText(p: SharedPreferences) = p.getString("sites", DEFAULT_SITES).orEmpty()
fun sites(p: SharedPreferences) = siteText(p).lines().map { it.trim() }.filter { it.isNotEmpty() }

/** 音声1ファイル分。from: 先頭の項目の番号。starts: 各項目の語り出し（ミリ秒）。 */
data class Block(val file: File, val from: Int, val size: Int, val ms: Long, val starts: List<Long>) {
    fun json(): JSONObject = JSONObject().put("f", file.name).put("i", from).put("n", size).put("ms", ms).put("s", JSONArray(starts))
}

/** ニュース番組を作り、Tuneingam の再生キューに曲と交互に並べる。アプリ全体で1つ（画面を閉じても作成を続ける）。 */
class ProgramModel private constructor(private val ctx: Application) {
    val prefs = prefs(ctx)
    private val home = File(ctx.filesDir, "program").apply { mkdirs() }
    private val saved = File(home, "program.json")
    private val raw = File(home, "raw").apply { mkdirs() }
    private val mixed = File(home, "mix").apply { mkdirs() }
    private val store = CrawlJob.store(ctx)
    private val main = Handler(Looper.getMainLooper())

    var segments by mutableStateOf(emptyList<Segment>()); private set
    var blocks by mutableStateOf(emptyList<Block>()); private set
    var status by mutableStateOf(""); private set
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false); private set
    /** 番組はできていて、予備のニュースを作っている。 */
    var ready by mutableStateOf(false); private set
    private var job: Thread? = null
    private val trace = { s: String -> Diary.write(ctx, s) }

    init { load() }

    var key: String
        get() = LyricsTranslate.get(ctx, "gemini").trim() // 設定の「AI と翻訳」と同じ鍵
        set(v) = LyricsTranslate.set(ctx, mapOf("gemini" to v.trim()))

    /** 集めた記事の件数と、最後に自動で集めた時刻。 */
    fun collected(): String {
        val at = prefs.getLong("crawled", 0)
        return "集めた記事 ${store.count()}件" + if (at == 0L) "" else "（自動巡回 ${DateUtils.getRelativeTimeSpanString(at)}）"
    }

    private fun load() {
        runCatching {
            val o = JSONObject(saved.readText())
            segments = o.getJSONArray("segments").let { a -> List(a.length()) { Segment.from(a.getJSONObject(it)) } }
            blocks = o.getJSONArray("blocks").let { a -> List(a.length()) { a.getJSONObject(it) } }.map { b ->
                Block(File(mixed, b.getString("f")), b.getInt("i"), b.getInt("n"), b.getLong("ms"), b.getJSONArray("s").let { s -> List(s.length()) { s.getLong(it) } }) }.filter { it.file.exists() }
        }
    }

    private fun save(list: List<Segment>, b: List<Block>) {
        val tmp = File(saved.path + ".tmp")
        tmp.writeText(JSONObject().put("segments", JSONArray(list.map { it.json() })).put("blocks", JSONArray(b.map { it.json() })).toString())
        if (!tmp.renameTo(saved)) throw IOException("番組を保存できません")
    }

    fun stop() { job?.interrupt() }

    // ------------------------------------------------ 再生

    /** 再生キューに並べる曲と語り。library: 今の端末の曲（消えた曲は外す）。 */
    private fun queue(list: List<Segment>, b: List<Block>, library: Map<Uri, Track>): List<Pair<Int, Track>> = b.flatMap { x ->
        val part = list.subList(x.from, minOf(x.from + x.size, list.size))
        val names = part.filter { !it.song }.joinToString("／") { it.title }.ifEmpty { "曲紹介" }
        val talk = Track(uri = Uri.fromFile(x.file), fileName = x.file.name, title = names, artist = NAME, album = NAME, durationMs = x.ms, podcast = true)
        listOfNotNull(x.from to talk, part.lastOrNull()?.takeIf { it.song }?.let { s -> library[PlayHistory.track(JSONObject(s.track)).uri]?.let { x.from + x.size to it } })
    }

    /** from 番目の項目から流す。 */
    fun play(library: List<Track>, from: Int = 0) {
        val q = queue(segments, blocks, library.associateBy { it.uri })
        val b = blocks.lastOrNull { it.from <= from } ?: return
        val i = q.indexOfFirst { it.first == b.from }
        if (i < 0) return
        PlayerEngine.get(ctx).playList(q.map { it.second }, i, startMs = if (from == 0) 0 else ((b.starts.getOrNull(from - b.from) ?: b.starts.lastOrNull() ?: 0) - 300).coerceAtLeast(0))
    }

    // ------------------------------------------------ 選曲

    /** 番組で流す曲。source: recommend（おすすめ中心）・liked（好きな曲）・all（全曲から）。最近2日に流した曲は後回し、同じアーティストは続けない。 */
    private fun pick(all: List<Track>, n: Int, source: String): List<Track> {
        val ok = all.filter { !it.isRemote && !it.live && !it.podcast && !MusicWeb.isPreview(it) && it.durationMs in 90_000..480_000 && !it.title.isNullOrBlank() && !it.artist.isNullOrBlank() && !Taste.blocked(ctx, it) }
        val set = ok.mapTo(HashSet()) { it.uri }
        val rest = ok.shuffled()
        val likes = Taste.keys(ctx, "liked").let { k -> rest.filter { ShuffleOrder.songKey(it) in k } }
        val best = SmartLists.saved(ctx, "recommend", all)?.first?.tracks.orEmpty().filter { it.uri in set }.shuffled()
        val order = when (source) {
            "liked" -> likes + best + rest
            "all" -> rest
            else -> best.take(n * 3).zip(likes + best.drop(n * 3) + rest) { a, b -> listOf(a, b) }.flatten() + rest
        }.distinctBy { ShuffleOrder.songKey(it) }
        val since = System.currentTimeMillis() - 2 * 86_400_000L
        val (old, new) = order.take(n * 20).partition { ShuffleOrder.lastPlayed(ctx, it) > since }
        val seen = HashSet<String>()
        val (one, more) = (new + old).partition { seen.add(ShuffleOrder.artistKey(it.displayArtist)) }
        return ShuffleOrder.spread((one + more).take(n))
    }

    private fun slot(t: Track, before: List<Segment>, counts: Map<String, Int>): Slot {
        val n = counts[t.uri.toString()] ?: 0
        val last = before.lastOrNull { !it.song }
        return Slot(Show.spoken(t.displayTitle), Show.spoken(t.displayArtist), Show.spoken(t.album.orEmpty()), t.year,
            listOfNotNull(if (Taste.liked(ctx, t)) "好きな曲に入れている" else null, if (n >= 8) "よく聴いている" else if (n == 0) "このアプリではまだ聴いていない" else null).joinToString("、"),
            when { last == null -> "番組の初めの挨拶"; last.weather -> "天気予報と、番組の終わりの挨拶"; else -> last.title + if (Studio.grave(last)) "（深刻な話題）" else "" })
    }

    private fun song(t: Track, link: String) = Segment("♪ ${t.displayTitle} — ${t.displayArtist}", link, emptyList(), "", track = t.toJson().toString())

    // ------------------------------------------------ 作成

    fun make(library: List<Track>) {
        if (busy) return
        val key = key
        val sites = sites(prefs)
        if (key.isEmpty() || sites.isEmpty()) { error = "設定でGeminiのAPIキーと対象サイトを入力してください"; return }
        busy = true
        error = null
        if (!prefs.contains("crawl")) prefs.edit().putBoolean("crawl", true).apply() // 自動巡回は、番組を一度作ってから始める
        CrawlJob.schedule(ctx, prefs.getBoolean("crawl", true))
        val warns = ArrayList<String>()
        job = thread { WorkService.during(ctx) {
            val made = ArrayList<Segment>()
            val skips = ArrayList<String>()
            val dead = ArrayList<String>()
            val log = { it: String -> status = it; trace(it); if (it.startsWith("取得できません")) dead += it; if (it.startsWith("飛ばしました")) skips += it }
            val web = Web(trace)
            val studio = Studio(web, Gemini(key, prefs.getString("model", MODEL).orEmpty().trim().ifEmpty { MODEL }, trace, next = PEN), pen = Gemini(key, PEN, trace, 1.0), log = log)
            val count = prefs.getInt("topics", TOPICS)
            trace("==== 番組作成を開始 Tuneingam ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName} Android ${Build.VERSION.RELEASE} ${Build.MODEL} 登録${sites.size}サイト 曲${library.size}曲")
            var stopped = false
            val w = Weather(Web(trace))
            var here: Place? = null
            var lost: String? = null
            try {
                // 画面を見ているうちの方が測位しやすいので、場所は最初に調べておく
                if (prefs.getBoolean("weather", true)) try { status = "現在地を確認中"; here = place(w) }
                catch (e: InterruptedException) { throw e }
                catch (e: Exception) { lost = e.message }
                val seen = prefs.getString("seen", "").orEmpty().lines().filter { it.isNotEmpty() }
                // 直前に集めていなければ全サイト、集めていれば追加したばかりのサイトだけ一覧を見る（冒頭は読まず、待ち時間と通信量を抑える）
                store.crawl(web, if (System.currentTimeMillis() - prefs.getLong("crawled", 0) > 3600_000L) sites else store.missing(sites), 0, log)
                studio.make(store.pool(sites, seen.toSet()).filter { web.allowed(it.url) }, prefs.getString("told", "").orEmpty().lines().filter { it.isNotEmpty() }, count, STOCK) { made += it }
                if (made.isEmpty()) throw Exception("ニュースの原稿を作れませんでした")
                if (made.size < count) warns += "新しい話題が足りず、ニュースは${made.size}本です"
            } catch (e: InterruptedException) { warns += "中止しました"; stopped = true }
            catch (e: Exception) { warns += e.message ?: e.toString() }
            val news = made.size
            // 画面には要点だけを出し、1件ずつの理由はログに残す
            if (skips.isNotEmpty()) warns += "${skips.size}件の話題を飛ばしました（うち通信エラー${skips.count { "通信エラー" in it }}件）"
            if (dead.isNotEmpty()) warns += "${dead.size}件のサイトを巡回できませんでした"
            val day = LocalDate.now()
            var facts = "${day.monthValue}月${day.dayOfMonth}日"
            if (!stopped && prefs.getBoolean("weather", true)) try {
                status = "天気予報を確認中"
                val p = here ?: throw IOException(lost ?: "現在地が分かりません")
                val f = w.facts(p)
                facts += "\n$f"
                made += studio.weather(f, p)
            } catch (e: InterruptedException) { warns += "中止しました"; stopped = true }
            catch (e: Exception) { warns += "天気予報を入れられませんでした（${e.message}）" }
            val two = prefs.getBoolean("two", true)
            val (host, partner) = Cast.pick(prefs.getBoolean("female", true), prefs.getString("cast", "").orEmpty().split(",").mapNotNull { Cast.of(it) })
            val guest = partner.takeIf { two }
            prefs.edit().putString("cast", "${host.label},${partner.label}").apply()
            trace("出演 ${host.label}（${host.type}）${if (two) "と${partner.label}（${partner.type}）" else ""}")
            // 掛け合いと雑談は別々に作り、片方が失敗してももう片方は入れる
            fun extra(name: String, work: () -> List<Segment>) {
                if (stopped || news == 0 || !prefs.getBoolean("chat", true)) return
                status = "${name}を書いています"
                try { val all = work(); made.clear(); made += all }
                catch (e: InterruptedException) { warns += "中止しました"; stopped = true }
                catch (e: Exception) { warns += "${name}を入れられませんでした（${e.message}）" }
            }
            extra("掛け合い") { studio.banter(made, facts, host, guest) }
            extra("雑談") {
                val past = prefs.getString("talks", "").orEmpty().lines().filter { it.isNotEmpty() }
                studio.talks(made, facts, past, listOf(listOfNotNull(host, guest))).also { all -> prefs.edit().putString("talks", (all.filter { it.talk }.map { it.title } + past).take(12).joinToString("\n")).apply() }
            }
            // 途中で止まっても、できた分は番組として残す。1本もなければ前回の番組を消さない
            if (made.isNotEmpty()) try {
                Thread.interrupted()
                val menu = listOfNotNull(if (news > 0) "ニュース${news}項目" else null, if (made.any { it.weather }) "天気予報" else null).joinToString("と、")
                val end = made.last()
                val bye = (if (studio.closing.isEmpty()) "" else "\n" + studio.closing) + "\n${host.label}：お相手は、" + listOfNotNull(host, guest).joinToString("と、") { it.label } + "でした。"
                made[made.lastIndex] = end.copy(comment = (end.comment + bye).trim())
                // 曲を選び、まとまりの間に挟む
                val per = prefs.getInt("per", PER)
                val groups = listOf(listOf(Segment("オープニング", "", emptyList(), "", talk = true))) + Show.groups(made, if (per == 0) Int.MAX_VALUE else per)
                val spares = STOCK / STOCK_PER
                val songs = if (per == 0) emptyList() else { status = "曲を選んでいます"; pick(library, groups.size + spares, prefs.getString("songs", "recommend").orEmpty()) }
                if (per > 0 && songs.size < groups.size) warns += if (songs.isEmpty()) "流せる曲が見つからないため、ニュースだけの番組です" else "流せる曲が少ないため、曲は${songs.size}曲です"
                trace("曲 " + songs.joinToString("、") { "${it.displayArtist}／${it.displayTitle}" })
                val counts = PlayHistory.counts(ctx)
                val onAir = songs.take(groups.size)
                val slots = onAir.mapIndexed { i, t -> slot(t, if (i == 0) emptyList() else groups[i], counts) }
                val links = if (slots.isEmpty()) emptyList() else if (stopped || !prefs.getBoolean("chat", true)) slots.mapIndexed { i, s -> Studio.plainLink(s, host, i) }
                    else { status = "曲紹介を書いています"; studio.links(slots, facts, host, guest) }
                val hello = "${day.monthValue}月${day.dayOfMonth}日、${menu}を、${if (songs.isEmpty()) "" else "音楽と一緒に"}お届けします。\n" + studio.opening
                val show = Show.weave(listOf(listOf(groups[0][0].copy(script = hello.trim()))) + groups.drop(1), onAir.mapIndexed { i, t -> slots[i] to song(t, links[i]) }) { i -> if (i % 2 == 1 && guest != null) guest else host }
                // 出来を後から確かめられるよう、台本をログに残す
                for (s in show) if (s.talk || s.song || s.comment.isNotEmpty()) trace("台本 ${s.title}\n" + listOf(s.lead, if (s.news || s.weather) "" else s.script, s.comment).filter { it.isNotEmpty() }.joinToString("\n"))
                raw.listFiles()?.forEach { it.delete() }
                val stamp = System.currentTimeMillis() / 1000
                val b = voice(studio, show, 0, stamp, warns)
                publish(show, b)
                told(made)
                if (news > 0 && !stopped) stock(studio, show, b, stamp, songs.drop(groups.size), slots.lastOrNull()?.takeIf { slots.size == groups.size }, host, library, warns)
            } catch (e: InterruptedException) { warns += "中止しました" }
            catch (e: Exception) { warns += e.message ?: e.toString(); trace("作成エラー ${e.stackTraceToString().take(1500)}") }
            ready = false
            warns.forEach { trace("注意 $it") }
            trace("==== 番組作成を終了 ニュース$news/${count}本 飛ばした話題${skips.size}件 巡回できないサイト${dead.size}件 裏での動作${if (WorkService.running) "可" else "不可"}")
            status = ""
            error = warns.joinToString("\n").ifEmpty { null }
            busy = false
        } }
    }

    /** 番組として保存し、画面に出す。古い番組の音声は、再生中かもしれないので一つ前の分まで残す。 */
    private fun publish(list: List<Segment>, b: List<Block>) {
        save(list, b)
        segments = list; blocks = b
        val keep = mixed.listFiles().orEmpty().map { it.name.substringBefore('-') }.distinct().sortedDescending().take(2)
        mixed.listFiles()?.forEach { if (it.name.substringBefore('-') !in keep) it.delete() }
    }

    private fun told(list: List<Segment>) = prefs.edit()
        .putString("seen", (list.filter { !it.weather }.flatMap { it.sources } + prefs.getString("seen", "").orEmpty().lines()).distinct().take(400).joinToString("\n"))
        .putString("told", (list.filter { it.news }.map { it.title } + prefs.getString("told", "").orEmpty().lines()).distinct().take(40).joinToString("\n")).apply()

    /** from 番目以降の読みを調べて、音声にする。 */
    private fun voice(studio: Studio, list: List<Segment>, from: Int, stamp: Long, warns: MutableList<String>): List<Block> {
        status = "読み方を確認しています"
        val auto = try { studio.readings(spoken(list).drop(Segment.units(list).runningFold(0) { a, u -> a + u.size }.indexOf(from)).flatten().flatMap { l -> l.map { it.text } }) } catch (e: InterruptedException) { throw e }
            catch (e: Exception) { warns += "読み方を確認できませんでした（${e.message}）"; emptyMap() }
        trace("読み " + auto.values.flatMap { it.entries }.map { "${it.key}=${it.value}" }.distinct().joinToString("、"))
        prefs.edit().putString("yomiAuto", Yomi.save(if (from == 0) auto else Yomi.load(prefs.getString("yomiAuto", "").orEmpty()) + auto)).apply()
        return voiceAll(list, stamp, warns, from)
    }

    /** 番組の後に続けて流す予備のニュース。STOCK_PER 本ごとに曲を挟む。できた番組は、その間も再生できる。途中で止めた分は入れない。 */
    private fun stock(studio: Studio, show: List<Segment>, b: List<Block>, stamp: Long, songs: List<Track>, last: Slot?, host: Cast, library: List<Track>, warns: MutableList<String>) {
        ready = true
        trace("---- 予備のニュースを作成")
        val extra = ArrayList<Segment>()
        try { studio.more(STOCK) { extra += it.copy(stock = true) } }
        catch (e: InterruptedException) { throw e }
        catch (e: Exception) { warns += "予備のニュースは${extra.size}本です（${e.message}）" }
        if (extra.isEmpty()) return
        told(extra)
        extra[0] = extra[0].copy(script = Segment.STOCK_INTRO + "\n" + extra[0].script, lead = last?.let { Studio.after(it, host, 0) }.orEmpty())
        val slots = songs.map { slot(it, emptyList(), emptyMap()) }
        val all = show + Show.weave(Show.groups(extra, STOCK_PER), songs.mapIndexed { i, t -> slots[i] to song(t, Studio.plainLink(slots[i], host, i)).copy(stock = true) }) { host }
        val more = voice(studio, all, show.size, stamp, warns)
        publish(all, b + more)
        val add = queue(all, more, library.associateBy { it.uri }).map { it.second }
        main.post { // 番組を流している（流し終えた）ところなら、後ろに足す
            val e = PlayerEngine.get(ctx)
            if (e.state.value.queue.any { it.uri == Uri.fromFile(b.last().file) }) e.enqueue(add)
        }
        trace("---- 予備のニュース ${extra.size}本")
    }

    private fun narrator(delivery: Delivery, host: Cast) =
        Narrator(ctx, key.ifEmpty { null }?.let { Gemini(it, MODEL, trace) }, delivery, host,
            Yomi.load(prefs.getString("yomiAuto", "").orEmpty()), Studio.dictionary(prefs.getString("yomi", "").orEmpty()))

    val delivery get() = Delivery.entries.find { it.name == prefs.getString("delivery", null) } ?: Delivery.CASTER

    /** 音声1回分ごとの読み上げ文。 */
    private fun spoken(list: List<Segment>) = Segment.units(list).mapIndexed { i, u -> Segment.spoken(u, i == 0) }

    private fun host() = prefs.getString("cast", "").orEmpty().split(",").firstNotNullOfOrNull { Cast.of(it) } ?: voiceOf(prefs.getBoolean("female", true))
    private fun voiceOf(female: Boolean) = if (female) Cast.KANAME else Cast.HAKARU

    private fun wav(i: Int) = File(raw, "s$i.wav")

    /** 語りを音声にし（remix なら録音済みのものを使い）、音楽を重ねて1まとまり1ファイルにする。 */
    private fun voiceAll(list: List<Segment>, stamp: Long, warns: MutableList<String>, from: Int = 0, remix: Boolean = false): List<Block> = narrator(delivery, host()).use { v ->
        var device = 0
        val units = Segment.units(list); val lines = spoken(list)
        val out = ArrayList<Block>()
        val tunes = HashMap<Tune, Pcm?>()
        fun tune(t: Tune) = tunes.getOrPut(t) { runCatching { t.load(ctx) }.onFailure { trace("音楽を読めません ${t.label}（$it）") }.getOrNull() }
        val lastMain = units.indexOfLast { !it[0].stock }
        var at = 0
        units.forEachIndexed { i, u ->
            if (at >= from) {
                if (Thread.interrupted()) throw InterruptedException()
                // 曲紹介は前の項目に続けて読ませる（切れ目が少ないほど、項目の間の無音を見分けやすい）
                val heads = u.indices.filter { it == 0 || !u[it].song }
                if (!remix) {
                    status = "音声を作成中 ${i + 1}/${units.size}"
                    if (v.save(heads.map { h -> lines[i][h] + (if (h + 1 < u.size && u[h + 1].song) lines[i][h + 1] else emptyList()) }, heads.map { wav(at + it) }, u[0].stock) == Delivery.DEVICE.label) device++
                }
                status = "音楽を重ねています ${i + 1}/${units.size}"
                // 切り分けられなかった録音は、先頭の項目にまとめて入っている
                val found = heads.filter { wav(at + it).exists() }
                if (found.isEmpty()) throw IOException("録音が残っていません。「音声を作り直す」を押してください")
                val parts = found.map { k -> Part(Wav.read(wav(at + k).readBytes()), u[k].run { when { song -> Kind.LINK; weather -> Kind.WEATHER; talk -> Kind.TALK; else -> Kind.NEWS } }) }
                val p = Mix.plan(parts, ::tune, i == 0, (i == lastMain || i == units.lastIndex) && !u.last().song, prefs.getBoolean("jingles", true), LEVELS[prefs.getInt("bgm", 2).coerceIn(LEVELS.indices)].second)
                val f = File(mixed, "$stamp-$i.flac"); val tmp = File(f.path + ".tmp")
                FlacEncoder(tmp, Mix.RATE, 2, listOf("TITLE" to u.joinToString("／") { it.title }, "ARTIST" to NAME), level = 0).use { e -> Mix.render(p) { b, n -> e.write(b, 0, n) } }
                if (!tmp.renameTo(f)) throw IOException("番組を保存できません")
                out += Block(f, at, u.size, p.frames * 1000 / Mix.RATE, u.indices.map { k -> p.starts[found.indexOfLast { it <= k }.coerceAtLeast(0)] })
            }
            at += u.size
        }
        trace("番組 ${out.size}ファイル・${out.sumOf { it.ms } / 1000}秒・${out.sumOf { it.file.length() } / 1_000_000}MB")
        if (delivery != Delivery.DEVICE && device > 0) warns += "${device}か所は端末の音声で作りました（${v.problem}）"
        out
    }

    /** 現在地の予報区。測位できなければ前回の場所を使う。 */
    private fun place(w: Weather): Place {
        val last = prefs.getString("place", null)
        val err = try {
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) "位置情報が許可されていません"
            else locate(ctx)?.let { l -> return w.place(l.latitude, l.longitude).also { prefs.edit().putString("place", it.json().toString()).apply() } } ?: "現在地を測れません。端末の位置情報がオンか確認してください"
        } catch (e: IOException) { e.message }
        return last?.let { Place.from(it) } ?: throw IOException(err)
    }

    /** 原稿はそのままで、今の設定で音声を作り直す。remix: 録音はそのままで、BGMと短い音楽だけを変える（AIの無料枠を使わない）。 */
    fun revoice(remix: Boolean) = background { warns ->
        trace("==== ${if (remix) "音楽" else "音声"}だけ作り直し")
        WorkService.during(ctx) { val list = segments; publish(list, voiceAll(list, System.currentTimeMillis() / 1000, warns, remix = remix)) }
    }

    fun preview(delivery: Delivery, female: Boolean) = background { warns ->
        status = "試し聞きを作成中"
        val f = File(ctx.cacheDir, "preview.wav")
        val used = narrator(delivery, voiceOf(female)).use { v -> v.save(listOf(listOf(Line(null, PREVIEW))), listOf(f)).also { if (it != delivery.label) warns += "端末の音声で再生しています（${v.problem}）" } }
        main.post { PlayerEngine.get(ctx).pause() }
        sample?.release()
        sample = MediaPlayer().apply { setDataSource(f.path); prepare(); start() }
        warns += "再生中：$used"
    }

    var candidate by mutableStateOf<SiteCheck?>(null)

    /** 番組作成と同じ方法で一覧と記事を取ってみて、登録できるかを確かめる。 */
    fun checkSite(url: String) = background {
        val web = Web(trace)
        status = "記事を探しています"
        val list = web.list(url)
        if (list.size < 3) throw IOException("記事の一覧を読み取れません。ニュースの一覧が並ぶページで試してください")
        var reason: String? = null
        val chars = list.take(6).asSequence().mapNotNull { x ->
            status = "本文を確認しています"
            try { web.article(x.url).text.length.takeIf { it >= 80 } } catch (e: IOException) { reason = e.message; null }
        }.take(3).toList()
        if (chars.isEmpty()) throw IOException("本文を読み取れません（${reason ?: "文章が見つかりません"}）")
        candidate = SiteCheck(url, list.size, list.take(5).map { it.title }, chars.average().toInt())
    }

    fun addSite(url: String) { prefs.edit().putString("sites", (sites(prefs) + url).distinct().joinToString("\n")).apply() }

    private var sample: MediaPlayer? = null

    private fun background(work: (MutableList<String>) -> Unit) {
        if (busy) return
        busy = true
        error = null
        job = thread {
            val warns = ArrayList<String>()
            try { work(warns) } catch (e: InterruptedException) { warns += "中止しました" }
            catch (e: Exception) { warns += e.message ?: e.toString() }
            warns.forEach { trace("注意 $it") }
            status = ""
            error = warns.joinToString("\n").ifEmpty { null }
            busy = false
        }
    }

    companion object {
        const val NAME = "ニュース＆ミュージック"
        const val TOPICS = 10
        /** 曲と曲の間に読むニュースの本数。0 は曲なし。 */
        const val PER = 2
        /** 番組の後に続けて流す予備のニュースの本数と、曲と曲の間に読む本数。 */
        const val STOCK = 12
        const val STOCK_PER = 4
        const val MODEL = "gemini-3.5-flash-lite"
        /** 掛け合い・曲紹介・読みに使う。無料で1日14,400回。原稿用の MODEL（1日500回）が尽きたときの代わりにもなる。 */
        const val PEN = "gemma-4-31b-it"
        private const val PREVIEW = "ニュースをお伝えします。北日本では、あすにかけて雪が強まる見込みです。気象庁は、交通への影響に注意するよう呼びかけています。"

        @Volatile private var one: ProgramModel? = null
        fun get(ctx: Context): ProgramModel = one ?: synchronized(this) { one ?: ProgramModel(ctx.applicationContext as Application).also { one = it } }
    }
}
