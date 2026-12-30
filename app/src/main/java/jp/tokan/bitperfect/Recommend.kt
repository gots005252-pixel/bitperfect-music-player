package jp.tokan.bitperfect

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 「あなたへのおすすめ」。聴いた曲の傾向に近い曲を、端末内で決まった手順で選ぶ（生成 AI は使わない）。
 *  版 169：聴いた曲を傾向ごとのグループ（k-means、最大 5 つ）に分け、各グループから聴いた量に応じて選ぶ。
 *  版 170：
 *   - 声（男声・女声・混声・インスト。Wikidata のアーティスト・メンバーの性別、分からなければ AI）を加えた
 *   - ライブラリ全体の割合と比べる（「聴いた曲での割合 ÷ ライブラリでの割合」）。ライブラリに多い傾向に流されない
 *   - 30 秒未満で飛ばした曲（スキップ）を減点。よく飛ばすアーティストも減点
 *   - 聴いた曲 60 曲はすべて調・テンポを解析。グループ分けは各項目を標準化して効き方をそろえる
 *   - 調・テンポを解析しなかった候補は「中くらい」の点にする（解析した曲だけが得をしないように）
 *  版 182：
 *   - 曲の知名度（Deezer の人気度、MusicWeb）をグループ分けの項目と点数に加えた。グループごとに「ふだん聴く曲の知名度」に近い曲ほど高い点
 *     （ヒット曲をよく聴くグループにはヒット曲、隠れた名曲を聴くグループには知名度の低い曲）。調べていない曲は中くらいの点
 *   - 5 秒未満で送った曲（素早いスキップ）も軽く減点（それまでは見回りの間隔のせいで記録から抜けていた）
 *  版 184：所持している曲の分類（地域・声・長さ）に引っ張られすぎていたのを直した。
 *   - 聴いたアーティストは 1 組 6 曲までなので、200 曲の大半は大まかな分類だけで選ばれ、ライブラリの縮図になっていた
 *   - 再生履歴とのつながりを加えた：よく聴くアーティストに「似ているアーティスト」（Deezer）、よく聴くアルバムの別の曲
 *   - ログに「履歴とつながる曲」の数を出す
 *  版 184（続き）：アーティストのつながりが強すぎて盲点の曲が出なかったので見直した。
 *   - 調・テンポの解析は各グループの上位 10 曲だけで、結果もメモリだけだった → 結果をファイルに覚え、作り直すたびに広げる
 *     （聴いたことのないアーティストの曲・未解析の曲も毎回解析）。裏でも少しずつ解析する（warm）
 *   - ビートの強さ（拍の規則性と強さ）を追加。点数の配分：つながり 約 25%、時代・声・テンポ・ビート・調・勢い・知名度が残り
 *   - 各グループの 3 分の 1 は「聴いたことのないアーティスト」の枠。つながりの点を除き、曲の中身だけで選ぶ
 * 調・テンポの解析結果はメモリ上だけ。最近 2 日に聴いた曲・最近 7 日に飛ばした曲は外す。
 */
object Recommend {
    private const val SEEDS = 150            // グループ分けに使う「よく聴いた曲」の数（すべて調・テンポを解析）
    private const val PER_CLUSTER_AUDIO = 10 // グループごとに調・テンポを解析する候補の数
    private const val SIZE = 200
    private const val ARTIST_MAX = 6         // 同じアーティストは全体で 6 曲まで
    private const val ARTIST_GROUP_MAX = 3   // 同じグループ内では 3 曲まで
    private const val MAX_K = 15
    private const val DAY = 86_400_000L

    private class Seed(val t: Track, val w: Double, val area: String, val voice: String, val lang: String, val ld: Double, val prof: MusicProfile.Profile?, val slot: DoubleArray)

    private class Taste(
        val share: Double,
        val durMean: Double, val durSd: Double,          // 長さ（ln 秒）
        val artist: Map<String, Double>,                 // アーティスト → 割合
        val area: Map<String, Double>,                   // JP / ASIA / WEST → 割合
        val voice: Map<String, Double>,                  // M / F / X / I → 割合（分かった曲の中で）
        val yearMean: Double, val yearSd: Double, val yearKnown: Boolean,
        val minor: Double?,                              // 短調の割合
        val bpmMean: Double?, val bpmSd: Double,
        val lang: Map<String, Double>,                   // 歌詞の言語 ja / en / ko / other → 割合
        val loudMean: Double?, val loudSd: Double,       // 音の大きさ（dBFS）
        val brightMean: Double?, val brightSd: Double,   // 音の明るさ（Hz）
        val slot: DoubleArray,                           // 時間帯ごとの再生の割合（朝・昼・夜・深夜）
        val album: Map<String, Double> = emptyMap(),     // アルバム → 割合
    ) {
        var related: Map<String, Double> = emptyMap()     // 似ているアーティスト → 0〜1（よく聴くアーティストからの近さ）
        var relFrom: Map<String, String> = emptyMap()     // 似ているアーティスト → 元のアーティスト名（理由の表示用）
        var energy: String? = null                       // 全体より勢いがある／落ち着いている（ラベル用）
        var famMean: Double? = null; var famSd = 0.15     // 知名度（0〜1）
        var beatMean: Double? = null; var beatSd = 0.1    // ビートの強さ（0〜1、版184）
        fun label(): String = listOfNotNull(
            area.maxByOrNull { it.value }?.key?.let { areaName(it) },
            voice.maxByOrNull { it.value }?.takeIf { it.value >= 0.5 }?.key?.let { voiceName(it) },
            fmtSec(exp(durMean)),
            minor?.let { if (it >= 0.5) tr("minor key") else tr("major key") },
            energy,
            bpmMean?.let { I18n.f("about {0} BPM", it.toInt()) },
        ).joinToString(" ")
    }

    private class Cand(val t: Track, val s: Double, val why: List<String>, val link: Double = 0.0)
    private class Meta(val link: Double, val prof: Double, val why: List<String>)

    private fun areaName(a: String) = when (a) { "JP" -> tr("Japanese"); "ASIA" -> tr("Asian"); else -> tr("Western") }
    private fun voiceName(v: String) = when (v) { "M" -> tr("male vocals"); "F" -> tr("female vocals"); "X" -> tr("mixed vocals"); else -> tr("instrumental") }

    /** 時間帯：0 朝（5〜11 時）・1 昼（11〜17 時）・2 夜（17〜23 時）・3 深夜（23〜5 時）。 */
    fun slotOf(ms: Long): Int { val h = java.util.Calendar.getInstance().apply { timeInMillis = ms }.get(java.util.Calendar.HOUR_OF_DAY)
        return when (h) { in 5..10 -> 0; in 11..16 -> 1; in 17..22 -> 2; else -> 3 } }
    private fun slotName(i: Int) = tr(listOf("morning", "daytime", "evening", "late night")[i])

    /**
     * 歌詞の言語：取得済みの歌詞（メモリ上）があればその文字から、無ければ曲名（ひらがな・漢字→日本語、ハングル→韓国語）、
     * それも無ければアーティストの地域から推す（日本→日本語、洋楽→英語）。洋楽歌手の日本語曲・邦楽の英語曲を見分けるため。
     */
    private fun langOf(t: Track, area: String): String {
        fun of(s: String): String? {
            val letters = s.filter { it.isLetter() }; if (letters.length < 2) return null
            val ja = letters.count { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' }
            val ko = letters.count { it in '\uAC00'..'\uD7AF' }
            val lat = letters.count { it.code < 0x250 }
            return when { ja >= letters.length * 0.3 -> "ja"; ko >= letters.length * 0.3 -> "ko"; lat >= letters.length * 0.7 -> null; else -> "other" }
        }
        LyricsStore.cached(t)?.text?.takeIf { it.length > 40 }?.let { txt ->
            of(txt)?.let { return it }
            return if (Regex("(?i)\\b(the|you|and|love|my|me)\\b").findAll(txt).count() >= 3) "en" else "other"
        }
        of(t.displayTitle)?.let { return it }
        return when (area) { "JP" -> "ja"; "WEST" -> "en"; else -> "other" }
    }
    private fun langName(l: String) = when (l) { "ja" -> tr("Japanese lyrics"); "en" -> tr("English lyrics"); "ko" -> tr("Korean lyrics"); else -> tr("other languages") }

    private fun voiceOf(ctx: Context, t: Track): String =
        ArtistRegion.voice(ctx, t.displayArtist)?.takeIf { it.isNotEmpty() } ?: t.albumArtist?.let { ArtistRegion.voice(ctx, it) }?.takeIf { it.isNotEmpty() } ?: ""

    /**
     * 再生の記録が少ない端末（入れたばかりなど）で、記録の代わりに使う「手元の曲の傾向」（版190）。
     * その端末に曲の多いアーティスト 30 組から 5 曲ずつ。再生 30 回に向けて薄れ、あとは再生の記録だけで選ぶ。
     */
    fun starter(ctx: Context, local: List<Track>): Map<String, Double> {
        val fade = 1 - PlayHistory.total(ctx) / 30.0
        if (fade <= 0) return emptyMap()
        val out = HashMap<String, Double>()
        local.filter { it.displayArtist != Track.UNKNOWN_ARTIST && it.durationMs > 45_000 }.groupBy { ShuffleOrder.artistKey(it.displayArtist) }
            .filterKeys { it.isNotEmpty() }.values.sortedByDescending { it.size }.take(30)
            .forEach { ts -> ts.shuffled(java.util.Random(ts.size.toLong())).take(5).forEach { out[it.uri.toString()] = 0.1 * fade * ln(1.0 + ts.size) } }
        return out
    }

    fun build(ctx: Context, all: List<Track>): SmartLists.Result {
        val local = all.filter { !it.isRemote && !it.live && !it.podcast && it.durationMs > 0 && !jp.tokan.bitperfect.Taste.blocked(ctx, it) }
        val byUri = local.associateBy { it.uri.toString() }
        val counts = PlayHistory.counts(ctx)
        val plays = PlayHistory.recent(ctx) // 新しい順 (uri, 時刻)
        val skips = PlayHistory.skips(ctx)
        val qskips = PlayHistory.quickSkips(ctx)
        val now = System.currentTimeMillis()

        // 1. 聴いた曲の重み：最近の再生（半減期 14 日）＋ 回数（対数で頭打ち）。よく飛ばす曲は軽く
        val w = HashMap<String, Double>()
        val nowSlot = slotOf(now)
        val slotPlays = HashMap<String, DoubleArray>()
        for ((u, at) in plays) if (u in byUri) {
            val sl = slotOf(at); slotPlays.getOrPut(u) { DoubleArray(4) }[sl] += 1.0
            // 今と同じ時間帯に聴いた再生は少し重く
            w[u] = (w[u] ?: 0.0) + exp(-(now - at) / (14.0 * DAY) * ln(2.0)) * (if (sl == nowSlot) 1.3 else 1.0)
        }
        for ((u, c) in counts) if (u in byUri) w[u] = (w[u] ?: 0.0) + 0.3 * ln(1.0 + c)
        for ((u, sk) in skips) w[u]?.let { w[u] = it / (1 + 0.5 * sk.first) }
        for ((u, sk) in qskips) w[u]?.let { w[u] = it / (1 + 0.15 * sk.first) }
        val likes = jp.tokan.bitperfect.Taste.keys(ctx, "liked")
        if (likes.isNotEmpty()) for (t in local) if (ShuffleOrder.songKey(t) in likes) t.uri.toString().let { u -> w[u] = (w[u] ?: 0.0) + 1.5 } // 「好き」は最近 1〜2 回聴いたのと同じ重み
        val start = starter(ctx, local)
        for ((u, x) in start) w[u] = (w[u] ?: 0.0) + x
        if (w.isEmpty()) return SmartLists.Result(emptyList(), tr("Play some songs first. Recommendations follow the songs you listen to (30 seconds or more)."))
        progress.value = tr("Collecting what you play…")
        PlaylistLog.line("seeds: ${w.size} songs (recent plays ${plays.size}, counted ${counts.size}, skipped ${skips.size}, quick-skipped ${qskips.size})")

        // 2. ライブラリ全体の割合（比べる基準）
        val areaOf = HashMap<String, String>(); val voiceOfT = HashMap<String, String>(); val langOfT = HashMap<String, String>()
        for (t in local) { val u = t.uri.toString(); areaOf[u] = SmartLists.area(t); voiceOfT[u] = voiceOf(ctx, t); langOfT[u] = langOf(t, areaOf[u]!!) }
        val baseLang = local.groupingBy { langOfT[it.uri.toString()]!! }.eachCount().mapValues { it.value.toDouble() / local.size }
        val baseArea = local.groupingBy { areaOf[it.uri.toString()]!! }.eachCount().mapValues { it.value.toDouble() / local.size }
        val known = local.filter { voiceOfT[it.uri.toString()]!!.isNotEmpty() }
        val baseVoice = known.groupingBy { voiceOfT[it.uri.toString()]!! }.eachCount().mapValues { it.value.toDouble() / max(1, known.size) }
        PlaylistLog.line("library: area ${baseArea.fmt()}; voice ${baseVoice.fmt()} (known for ${pct(known.size.toDouble() / local.size)})")

        // 3. よく聴いた 60 曲をすべて解析してから、グループ分け
        val top = w.entries.sortedByDescending { it.value }.take(SEEDS)
        val prof = analyse(ctx, top.mapNotNull { byUri[it.key] }, 30_000, "songs you play")
        progress.value = tr("Looking up how well-known the songs are…")
        val famNew = MusicWeb.lookup(ctx, top.mapNotNull { byUri[it.key] }, 15_000)
        val seeds = top.map { (u, x) -> val t = byUri[u]!!; Seed(t, x, areaOf[u]!!, voiceOfT[u]!!, langOfT[u]!!, ln(t.durationMs / 1000.0), prof[u], slotPlays[u] ?: DoubleArray(4)) }
        val g = tasteOf(seeds, 1.0, null)
        val totW = seeds.sumOf { it.w }
        fun famStat(grp: List<Seed>, t: Taste, fb: Taste?) {
            val v = grp.mapNotNull { sd -> MusicWeb.fame(ctx, sd.t)?.let { sd.w to it } }; val vw = v.sumOf { it.first }
            if (v.size >= 3 && vw > 0) { val m = v.sumOf { it.first * it.second } / vw
                t.famMean = m; t.famSd = sqrt(v.sumOf { it.first * (it.second - m) * (it.second - m) } / vw).coerceAtLeast(0.06) }
            else if (fb != null) { t.famMean = fb.famMean; t.famSd = fb.famSd }
        }
        famStat(seeds, g, null)
        val clusters = cluster(ctx, seeds).map { grp -> tasteOf(grp, grp.sumOf { s -> s.w } / totW, g).also { famStat(grp, it, g) } }.sortedByDescending { it.share }
        // よく聴くアーティストの「似ているアーティスト」（版184）
        val artistName = HashMap<String, String>(); for (s in seeds) artistName.putIfAbsent(ArtistRegion.key(s.t.displayArtist), ShuffleOrder.mainArtist(s.t.displayArtist))
        val topArtists = g.artist.entries.sortedByDescending { it.value }.take(30).map { artistName[it.key] ?: it.key }
        progress.value = tr("Looking up similar artists…")
        val relNew = MusicWeb.lookupRelated(ctx, topArtists, 15_000)
        clusters.forEach { relatedFor(ctx, it, artistName) }
        PlaylistLog.line("similar artists: known for ${topArtists.count { MusicWeb.relatedOf(ctx, it) != null }}/${topArtists.size} of your top artists (looked up $relNew now)")
        for (c in clusters) if (c.loudMean != null && g.loudMean != null) c.energy = when {
            c.loudMean - g.loudMean > 1.5 || (c.brightMean != null && g.brightMean != null && c.brightMean - g.brightMean > g.brightSd) -> tr("energetic")
            c.loudMean - g.loudMean < -1.5 -> tr("calm"); else -> null }
        // 時間帯：最近の再生が 30 回以上あれば、今の時間帯によく聴くグループの曲を増やす
        val useSlot = plays.size >= 30 && g.slot.sum() > 0
        val slotBoost = clusters.map { c -> if (!useSlot || c.slot.sum() <= 0) 1.0 else
            ((c.slot[nowSlot] / c.slot.sum() + 0.05) / (g.slot[nowSlot] / g.slot.sum() + 0.05)).coerceIn(0.5, 2.0) }
        PlaylistLog.line("now: ${slotName(nowSlot)}" + (if (useSlot) "; boost " + slotBoost.joinToString { "%.2f".format(it) } else " (not enough recent plays for time of day)"))
        PlaylistLog.line("listened: area ${g.area.fmt()}; voice ${g.voice.fmt()}; lyrics ${g.lang.fmt()}; analysed ${prof.size}/${seeds.size}" +
            (g.loudMean?.let { "; loudness %.1f dB ±%.1f".format(it, g.loudSd) } ?: "") + (g.brightMean?.let { "; brightness %.0f Hz ±%.0f".format(it, g.brightSd) } ?: ""))
        PlaylistLog.line("library: lyrics ${baseLang.fmt()}")
        PlaylistLog.line("fame: known for ${seeds.count { MusicWeb.fame(ctx, it.t) != null }}/${seeds.size} (looked up $famNew now)" + (g.famMean?.let { "; songs you play %.2f ±%.2f".format(it, g.famSd) } ?: ""))
        clusters.forEachIndexed { i, c -> PlaylistLog.line("group ${i + 1} (${pct(c.share)}): ${c.label()}; fame ${c.famMean?.let { "%.2f".format(it) } ?: "?"}; voice ${c.voice.fmt()}; artists ${c.artist.entries.sortedByDescending { it.value }.take(3).joinToString { "${it.key} ${pct(it.value)}" }}") }

        // 4. 候補：最近 2 日に聴いた曲・7 日以内に飛ばした曲は外す
        // 同じ曲の別ファイル（アルバムとベスト盤など）も外す。30 秒未満でも、かけ始めた曲は「聴いた」とみなす（ShuffleOrder の記録）
        val heardKeys = plays.filter { now - it.second < 2 * DAY }.mapNotNull { byUri[it.first]?.let(ShuffleOrder::songKey) }.toSet()
        val cands = local.filter { val u = it.uri.toString()
            ShuffleOrder.songKey(it) !in heardKeys && now - ShuffleOrder.lastPlayed(ctx, it) >= 2 * DAY && (skips[u]?.second ?: 0L) < now - 7 * DAY }
        if (cands.isEmpty()) return SmartLists.Result(emptyList(), tr("You have played every song recently. Try again later."))
        // よく飛ばすアーティスト（飛ばした回数 3 回以上で、聴いた回数より多い割合ほど減点）
        val aPlays = HashMap<String, Int>(); val aSkips = HashMap<String, Int>()
        for ((u, c) in counts) byUri[u]?.let { aPlays.merge(ArtistRegion.key(it.displayArtist), c) { a, b -> a + b } }
        for ((u, sk) in skips) byUri[u]?.let { aSkips.merge(ArtistRegion.key(it.displayArtist), sk.first) { a, b -> a + b } }
        for ((u, sk) in qskips) byUri[u]?.let { aSkips.merge(ArtistRegion.key(it.displayArtist), (sk.first + 1) / 3) { a, b -> a + b } } // 素早いスキップは 3 回で 1 回分
        fun skipPenalty(t: Track): Double {
            val own = skips[t.uri.toString()]?.first ?: 0
            val a = ArtistRegion.key(t.displayArtist); val sk = aSkips[a] ?: 0
            val ar = if (sk >= 3) sk.toDouble() / (sk + (aPlays[a] ?: 0)) else 0.0
            return 0.08 * minOf(own, 3) + 0.03 * minOf(qskips[t.uri.toString()]?.first ?: 0, 3) + 0.15 * ar
        }

        // 4b. 調・テンポ・ビートの解析（版184）：結果はファイルに覚えるので、作り直すたびに解析済みの曲が増える。
        //     つながりの点が高い曲だけでなく、聴いたことのないアーティストの曲・まだ解析していない曲も解析する（盲点を見つけるため）
        val metaAll = clusters.map { c -> cands.map { t -> val u = t.uri.toString()
            val m = metaScore(t, c, baseArea, baseVoice, areaOf[u]!!, voiceOfT[u]!!, counts[u] ?: 0)
            val why = m.why.toMutableList()
            val lf = lift(c.lang, baseLang, langOfT[u]!!) ?: 0.5
            if (lf > 0.8 && langOfT[u] != (if (areaOf[u] == "JP") "ja" else "en")) why += langName(langOfT[u]!!) // 地域から思うのと違う言語のときだけ理由に出す
            Cand(t, m.link + m.prof + 0.07 * lf - skipPenalty(t), why, m.link) } }
        fun unheard(t: Track) = (aPlays[ArtistRegion.key(t.displayArtist)] ?: 0) == 0
        val toAnalyse = LinkedHashSet<Track>()
        for (l in metaAll) l.sortedByDescending { it.s }.take(PER_CLUSTER_AUDIO).forEach { toAnalyse += it.t }
        for (l in metaAll) l.filter { unheard(it.t) }.sortedByDescending { it.s - it.link }.take(PER_CLUSTER_AUDIO).forEach { toAnalyse += it.t }
        cands.filter { !MusicProfile.known(it) }.shuffled(java.util.Random(now / DAY)).take(40).forEach { toAnalyse += it }
        val cprof = analyse(ctx, toAnalyse.toList(), 35_000, "candidates")
        progress.value = tr("Looking up how well-known the songs are…")
        val famC = MusicWeb.lookup(ctx, toAnalyse.toList(), 20_000)
        val profKnown = cands.count { MusicProfile.cached(it) != null }
        PlaylistLog.line("audio: ${cprof.size} analysed now; key/tempo/beat known for $profKnown/${cands.size} candidates · fame: $famC looked up now")

        // 5. グループごとに、時代・声・調・テンポ・ビート・勢い・知名度を足す（解析していない曲は中くらいの点）
        fun full(c: Taste, m: Cand): Cand {
            val p = cprof[m.t.uri.toString()] ?: MusicProfile.cached(m.t)
            var sc = m.s; val why = m.why.toMutableList()
            if (c.minor != null) {
                val mo = minorOf(p)
                val fit = if (mo == null) 0.5 else if (mo) c.minor else 1 - c.minor
                sc += 0.08 * fit; if (mo != null && fit >= 0.65) why += if (mo) tr("minor key") else tr("major key")
            }
            if (c.bpmMean != null) {
                val fit = if (p == null || p.bpm <= 0) 0.5 else { val z = (p.bpm - c.bpmMean) / c.bpmSd; exp(-0.5 * z * z) }
                sc += 0.14 * fit; if (p != null && fit > 0.6) why += I18n.f("about {0} BPM", p.bpm)
            }
            if (c.beatMean != null) {
                val fit = if (p == null || p.beat < 0) 0.5 else { val z = (p.beat - c.beatMean!!) / c.beatSd; exp(-0.5 * z * z) }
                sc += 0.08 * fit
                if (p != null && p.beat >= 0 && fit > 0.7) { if (p.beat >= 0.5) why += tr("strong beat") else if (p.beat < 0.25) why += tr("gentle rhythm") }
            }
            // 曲の勢い（音の大きさ・明るさ）。解析していない曲は中くらい
            if (c.loudMean != null) {
                val fl = if (p == null || p.loud == 0.0) 0.5 else { val z = (p.loud - c.loudMean) / c.loudSd; exp(-0.5 * z * z) }
                val fb = if (p == null || p.bright <= 0 || c.brightMean == null) 0.5 else { val z = (p.bright - c.brightMean) / c.brightSd; exp(-0.5 * z * z) }
                sc += 0.05 * fl + 0.05 * fb
                if (p != null && fl > 0.7 && fb > 0.7 && c.energy != null) why += c.energy!!
            }
            // 知名度：グループでふだん聴く曲の知名度に近いほど高い点（調べていない曲は中くらい）
            c.famMean?.let { fm ->
                val fa = MusicWeb.fame(ctx, m.t)
                val fit = if (fa == null) 0.5 else { val z = (fa - fm) / c.famSd; exp(-0.5 * z * z) }
                sc += 0.08 * fit
                if (fa != null && fit > 0.7) { if (fa >= 0.85) why += tr("well-known song") else if (fa < 0.55) why += tr("lesser-known song") }
            }
            return Cand(m.t, sc, why.filter { it.isNotEmpty() }, m.link)
        }
        val lists = clusters.mapIndexed { i, c -> metaAll[i].map { full(c, it) }.sortedByDescending { it.s }.take(120) }
        // 盲点の枠：聴いたことのないアーティストの曲を、つながりの点を除いた「曲の中身」の点だけで選ぶ。
        // 時代か調・テンポのどちらかが分かっている曲に限る（何も分からない曲を当てずっぽうで入れない）
        val disc = clusters.mapIndexed { i, c -> metaAll[i].filter { unheard(it.t) && (it.t.year > 0 || MusicProfile.cached(it.t) != null) }
            .map { full(c, it).let { x -> Cand(x.t, x.s - x.link, listOf(tr("new to you")) + x.why.filter { w -> w != tr("artist you play") }, x.link) } }
            .sortedByDescending { it.s }.take(80) }

        // 6. 聴いた量に応じた数（最低 3 曲）を、グループを順にまわって選ぶ。3 分の 1 は盲点の枠。同じアーティストは全体で 6 曲・グループ内で 3 曲まで
        val quota = quotas(clusters.mapIndexed { i, c -> c.share * slotBoost[i] })
        PlaylistLog.line("quota: " + quota.joinToString())
        val out = ArrayList<Track>(); val reasons = HashMap<String, String>(); val chosen = HashSet<String>(); val chosenSongs = HashSet<String>()
        val perA = HashMap<String, Int>(); val perCA = HashMap<String, Int>()
        var nDisc = 0; val pickedPer = IntArray(clusters.size)
        fun pick(ci: Int, c: Cand, cap2: Boolean, discovery: Boolean = false): Boolean {
            // 同じ曲（別ファイル）は 1 つだけ。アーティストの上限は feat.・& の前の主なアーティストで数える。盲点の枠は 1 アーティスト 2 曲まで
            val u = c.t.uri.toString(); val a = ShuffleOrder.artistKey(c.t.displayArtist); val sk = ShuffleOrder.songKey(c.t)
            if (u in chosen || sk in chosenSongs || (perA[a] ?: 0) >= (if (discovery) 2 else ARTIST_MAX) || (cap2 && (perCA["$ci/$a"] ?: 0) >= ARTIST_GROUP_MAX)) return false
            chosen += u; chosenSongs += sk; perA[a] = (perA[a] ?: 0) + 1; perCA["$ci/$a"] = (perCA["$ci/$a"] ?: 0) + 1; out += c.t
            if (discovery) nDisc++; pickedPer[ci]++
            reasons[u] = (listOf(I18n.f("Group {0}", ci + 1)) + c.why).take(4).joinToString(" · ")
            PlaylistLog.line("  %.3f  g%d%s  %s / %s [%s %s]  %s".format(c.s, ci + 1, if (discovery) " new" else "", c.t.displayTitle, c.t.displayArtist, areaOf[u], voiceOfT[u]!!.ifEmpty { "?" }, c.why.joinToString(", ")))
            return true
        }
        fun roundRobin(src: List<List<Cand>>, want: IntArray, discovery: Boolean) {
            val pos = IntArray(clusters.size); var moved = true
            while (moved && out.size < SIZE) {
                moved = false
                for (ci in clusters.indices) {
                    if (want[ci] <= 0 || out.size >= SIZE) continue
                    while (pos[ci] < src[ci].size) { if (pick(ci, src[ci][pos[ci]++], true, discovery)) { want[ci]--; moved = true; break } }
                    if (pos[ci] >= src[ci].size) want[ci] = 0
                }
            }
        }
        val discWant = IntArray(clusters.size) { Math.round(quota[it] / 3.0).toInt() }
        roundRobin(disc, discWant.copyOf(), true)
        roundRobin(lists, IntArray(clusters.size) { (quota[it] - pickedPer[it]).coerceAtLeast(0) }, false)
        if (out.size < SIZE) lists.withIndex().flatMap { (ci, l) -> l.map { ci to it } }.sortedByDescending { it.second.s }.forEach { (ci, c) -> if (out.size < SIZE) pick(ci, c, false) }
        PlaylistLog.line("new to you (artists you have never played): $nDisc/${out.size}")

        progress.value = ""
        // ランダムで聴けるよう、最後に並びを混ぜる（日替わり。グループ順の交互だと同じ傾向が近くに並ぶため）
        out.shuffle(java.util.Random(java.util.Calendar.getInstance().let { it.get(java.util.Calendar.YEAR) * 1000L + it.get(java.util.Calendar.DAY_OF_YEAR) }))
        ShuffleOrder.spread(out.toList()).let { out.clear(); out.addAll(it) } // 同じアーティストが続かないように
        val vOut = out.mapNotNull { voiceOfT[it.uri.toString()]?.takeIf { v -> v.isNotEmpty() } }.groupingBy { it }.eachCount()
        val linked = out.count { t -> val k = ArtistRegion.key(t.displayArtist); clusters.any { c -> k in c.artist || (c.related[k] ?: 0.0) > 0.15 || albumKey(t)?.let { it in c.album } == true } }
        PlaylistLog.line("linked to your history (artist you play, similar artist, album you play): $linked/${out.size}")
        PlaylistLog.line("picked voice: " + vOut.entries.joinToString { "${it.key} ${it.value}" })
        val note = (if (start.isEmpty()) "" else tr("Until you have played about 30 songs on this device, the artists you have most songs by are used too.") + "\n") +
            I18n.f("Your listening falls into {0} groups; songs are picked from each", clusters.size) + "\n" +
            clusters.take(4).mapIndexed { i, c -> I18n.f("Group {0}", i + 1) + " " + pct(c.share) + ": " + c.label() }.joinToString("\n") +
            (if (clusters.size > 4) "\n" + I18n.f("…and {0} more groups (see the log)", clusters.size - 4) else "") + "\n" +
            tr("Compared with your whole library. Songs you skip (under 30 seconds) count against.") + "\n" +
            tr("How well-known a song is (Deezer popularity) is matched to what you play in each group.") + "\n" +
            tr("About a third are by artists you have never played, matched only by era, voice, key, tempo and beat.") + "\n" +
            (if (useSlot) I18n.f("More of what you usually play in the {0}.", slotName(nowSlot)) + "\n" else "") +
            tr("Songs played in the last 2 days are left out. Changes daily.")
        return SmartLists.Result(out, note, reasons = reasons)
    }

    /** 聴いた曲の傾向でグループ分け（重み付き k-means）。各項目は標準化し、効き方の重みをそろえる。分からない値は平均（0）。 */
    private fun cluster(ctx: Context, seeds: List<Seed>): List<List<Seed>> {
        val n = seeds.size
        val k = Math.round(n / 10.0).toInt().coerceIn(1, MAX_K) // 聴いた曲 10 曲ごとに 1 グループが目安
        if (k == 1) return listOf(seeds)
        val nan = Double.NaN
        // 列：長さ・年・短調・テンポ・地域 3・声 4
        val raw = seeds.map { s -> doubleArrayOf(
            s.ld, if (s.t.year > 0) s.t.year.toDouble() else nan,
            minorOf(s.prof)?.let { if (it) 1.0 else 0.0 } ?: nan, s.prof?.bpm?.takeIf { it > 0 }?.toDouble() ?: nan,
            if (s.area == "JP") 1.0 else 0.0, if (s.area == "ASIA") 1.0 else 0.0, if (s.area == "WEST") 1.0 else 0.0,
            if (s.voice.isEmpty()) nan else if (s.voice == "M") 1.0 else 0.0, if (s.voice.isEmpty()) nan else if (s.voice == "F") 1.0 else 0.0,
            if (s.voice.isEmpty()) nan else if (s.voice == "X") 1.0 else 0.0, if (s.voice.isEmpty()) nan else if (s.voice == "I") 1.0 else 0.0,
            s.prof?.loud?.takeIf { it != 0.0 } ?: nan, s.prof?.bright?.takeIf { it > 0 } ?: nan,
            if (s.lang == "ja") 1.0 else 0.0, if (s.lang == "en") 1.0 else 0.0, if (s.lang != "ja" && s.lang != "en") 1.0 else 0.0,
            MusicWeb.fame(ctx, s.t) ?: nan, s.prof?.beat?.takeIf { it >= 0 } ?: nan,
        ) }
        // 列：長さ・年・短調・テンポ・地域 3・声 4・音の大きさ・明るさ・歌詞の言語 3（地域と重なりやすいので軽め）
        // 最後の列：知名度（版182）
        // 年（時代）・声・テンポ・ビートを重めに（版184）
        val colW = doubleArrayOf(0.8, 1.0, 0.8, 1.0, 0.6, 0.6, 0.6, 0.8, 0.8, 0.8, 0.8, 0.7, 0.7, 0.4, 0.4, 0.4, 0.7, 0.8)
        val dim = colW.size
        val f = Array(n) { DoubleArray(dim) }
        for (d in 0 until dim) {
            val idx = (0 until n).filter { !raw[it][d].isNaN() }; val tw = idx.sumOf { seeds[it].w }
            if (tw <= 0) continue
            val m = idx.sumOf { seeds[it].w * raw[it][d] } / tw
            val sd = sqrt(idx.sumOf { seeds[it].w * (raw[it][d] - m) * (raw[it][d] - m) } / tw)
            if (sd < 1e-6) continue // 全曲同じ値の列は分ける役に立たない
            for (i in 0 until n) f[i][d] = if (raw[i][d].isNaN()) 0.0 else colW[d] * ((raw[i][d] - m) / sd).coerceIn(-3.0, 3.0)
        }
        fun d2(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) }
        val cent = ArrayList<DoubleArray>(); cent += f[seeds.indices.maxByOrNull { seeds[it].w }!!].copyOf()
        while (cent.size < k) cent += f[seeds.indices.maxByOrNull { i -> seeds[i].w * cent.minOf { d2(f[i], it) } }!!].copyOf()
        var asg = IntArray(n)
        repeat(25) {
            asg = IntArray(n) { i -> cent.indices.minByOrNull { d2(f[i], cent[it]) }!! }
            for (c in cent.indices) {
                val m = seeds.indices.filter { asg[it] == c }; val tw = m.sumOf { seeds[it].w }
                if (tw > 0) for (d in 0 until dim) cent[c][d] = m.sumOf { seeds[it].w * f[it][d] } / tw
            }
        }
        val tot = seeds.sumOf { it.w }
        val groups = cent.indices.map { c -> seeds.filterIndexed { i, _ -> asg[i] == c } }.filter { it.sumOf { s -> s.w } >= 0.02 * tot }
        return groups.ifEmpty { listOf(seeds) }
    }

    /** グループの割合（少ないグループが消えないよう 0.7 乗でならす）から、各グループの曲数を決める。最低 2 曲。 */
    private fun quotas(shares: List<Double>): List<Int> {
        val q = shares.map { Math.pow(it, 0.7) }.let { l -> val s = l.sum(); l.map { it / s * SIZE } }
        val base = q.map { max(3, it.toInt()) }.toIntArray()
        while (base.sum() > SIZE) { val i = base.indices.filter { base[it] > 3 }.maxByOrNull { base[it] - q[it] } ?: break; base[i]-- }
        while (base.sum() < SIZE) { val i = base.indices.maxByOrNull { q[it] - base[it] }!!; base[i]++ }
        return base.toList()
    }

    private fun tasteOf(seeds: List<Seed>, share: Double, g: Taste?): Taste {
        val tot = seeds.sumOf { it.w }
        val dm = seeds.sumOf { it.w * it.ld } / tot
        val dsd = sqrt(seeds.sumOf { it.w * (it.ld - dm) * (it.ld - dm) } / tot).coerceAtLeast(0.15)
        val art = HashMap<String, Double>(); val area = HashMap<String, Double>(); val voice = HashMap<String, Double>()
        var ym = 0.0; var yw = 0.0
        val vw = seeds.filter { it.voice.isNotEmpty() }.sumOf { it.w }
        for (s in seeds) {
            art.merge(ArtistRegion.key(s.t.displayArtist), s.w / tot) { a, b -> a + b }
            area.merge(s.area, s.w / tot) { a, b -> a + b }
            if (s.voice.isNotEmpty()) voice.merge(s.voice, s.w / vw) { a, b -> a + b }
            if (s.t.year > 0) { ym += s.w * s.t.year; yw += s.w }
        }
        val yMean = if (yw > 0) ym / yw else 0.0
        val ySd = if (yw > 0) sqrt(seeds.filter { it.t.year > 0 }.sumOf { it.w * (it.t.year - yMean) * (it.t.year - yMean) } / yw).coerceAtLeast(4.0) else 10.0
        val an = seeds.filter { it.prof != null }
        val mk = seeds.filter { minorOf(it.prof) != null }; val mw = mk.sumOf { it.w }
        val minor = if (mw > tot * 0.2) mk.sumOf { if (minorOf(it.prof) == true) it.w else 0.0 } / mw else g?.minor
        val bp = an.mapNotNull { s -> s.prof?.takeIf { it.bpm > 0 }?.let { s.w to it.bpm.toDouble() } }; val bw = bp.sumOf { it.first }
        val bMean = if (bw > 0) bp.sumOf { it.first * it.second } / bw else g?.bpmMean
        val bSd = if (bw > 0 && bp.size >= 2) sqrt(bp.sumOf { it.first * (it.second - bMean!!) * (it.second - bMean) } / bw).coerceAtLeast(10.0) else (g?.bpmSd ?: 20.0)
        val lang = HashMap<String, Double>(); for (s in seeds) lang.merge(s.lang, s.w / tot) { a, b -> a + b }
        fun stat(f: (MusicProfile.Profile) -> Double?, floor: Double, gm: Double?, gs: Double?): Pair<Double?, Double> {
            val v = seeds.mapNotNull { s -> s.prof?.let(f)?.let { s.w to it } }; val vw2 = v.sumOf { it.first }
            if (vw2 <= 0 || v.size < 2) return gm to (gs ?: floor)
            val m = v.sumOf { it.first * it.second } / vw2
            return m to sqrt(v.sumOf { it.first * (it.second - m) * (it.second - m) } / vw2).coerceAtLeast(floor)
        }
        val (lm, ls) = stat({ p -> p.loud.takeIf { it != 0.0 } }, 1.5, g?.loudMean, g?.loudSd)
        val (bm2, bs) = stat({ p -> p.bright.takeIf { it > 0 } }, 80.0, g?.brightMean, g?.brightSd)
        val (btm, bts) = stat({ p -> p.beat.takeIf { it >= 0 } }, 0.06, g?.beatMean, g?.beatSd)
        val slot = DoubleArray(4); for (s in seeds) for (i in 0 until 4) slot[i] += s.slot[i]
        val alb = HashMap<String, Double>(); for (s in seeds) albumKey(s.t)?.let { alb.merge(it, s.w / tot) { a, b -> a + b } }
        return Taste(share, dm, dsd, art, area, if (vw > tot * 0.2) voice else g?.voice ?: emptyMap(), yMean, ySd, yw > tot * 0.3, minor, bMean, bSd,
            lang, lm, ls, bm2, bs, slot, alb).also { it.beatMean = btm; it.beatSd = bts }
    }

    /**
     * 分類の項目の合い方（0〜1）：「聴いた曲での割合 ÷ ライブラリでの割合」を一番高い分類で 1 にそろえる。
     * ライブラリに多いだけの分類は低くなる。分からなければ null。
     */
    private fun lift(share: Map<String, Double>, base: Map<String, Double>, x: String): Double? {
        if (x.isEmpty() || share.isEmpty()) return null
        fun l(k: String) = ((share[k] ?: 0.0) + 0.02) / ((base[k] ?: 0.0) + 0.02)
        val mx = (share.keys + base.keys).maxOf { l(it) }
        return l(x) / mx
    }

    /** タグ・声・地域の点数と理由。 */
    private fun metaScore(t: Track, c: Taste, baseArea: Map<String, Double>, baseVoice: Map<String, Double>, area: String, voice: String, plays: Int): Meta {
        val why = ArrayList<String>()
        val z = (ln(t.durationMs / 1000.0) - c.durMean) / c.durSd
        val dur = exp(-0.5 * z * z)
        if (dur > 0.7) why += tr("similar length")
        val maxA = c.artist.values.maxOrNull() ?: 1.0
        val a = ((c.artist[ArtistRegion.key(t.displayArtist)] ?: t.albumArtist?.let { c.artist[ArtistRegion.key(it)] } ?: 0.0) / maxA)
        if (a > 0) why.add(0, tr("artist you play"))
        val ar = lift(c.area, baseArea, area) ?: 0.5
        val vo = lift(c.voice, baseVoice, voice) ?: 0.5
        if (voice.isNotEmpty() && vo > 0.7) why += voiceName(voice)
        val yr = if (c.yearKnown && t.year > 0) { val zy = (t.year - c.yearMean) / c.yearSd; exp(-0.5 * zy * zy) } else 0.5
        if (c.yearKnown && t.year > 0 && yr > 0.7) why += I18n.f("{0}s", t.year / 10 * 10)
        val fresh = if (plays == 0) 1.0 else 1.0 / (1 + plays)
        // 再生履歴とのつながり（版184）：似ているアーティスト・よく聴くアルバム
        val rk = ArtistRegion.key(t.displayArtist)
        val rel = if (a > 0) 0.0 else (c.related[rk] ?: t.albumArtist?.let { c.related[ArtistRegion.key(it)] } ?: 0.0)
        if (rel > 0.15) c.relFrom[rk]?.let { why.add(0, I18n.f("Similar to {0}", it)) }
        val maxAl = c.album.values.maxOrNull() ?: 1.0
        val al = (albumKey(t)?.let { c.album[it] } ?: 0.0) / maxAl
        if (al > 0) why += tr("album you play")
        // 版184：つながり（アーティスト・似ているアーティスト・アルバム）は全体の 4 分の 1 ほどにとどめ、
        // 時代・声を重く（曲の中身の点は full() で足す：調・テンポ・ビート・勢い・知名度）
        val link = 0.16 * sqrt(a) + 0.10 * sqrt(rel) + 0.05 * sqrt(al)
        val prof = 0.05 * dur + 0.08 * ar + 0.14 * vo + 0.14 * yr + 0.03 * fresh + 0.02 * pseudo(t)
        return Meta(link, prof, why)
    }

    private fun albumKey(t: Track): String? = t.album?.takeIf { it.isNotBlank() }?.let { ArtistRegion.key(t.groupArtist) + "/" + it.lowercase() }

    /** グループの「似ているアーティスト」：聴いたアーティストの割合 × 似ている順位で重み（同じ人の日本語名と英語名が並ぶので順位は半分に数える）、一番を 1 にそろえる。 */
    private fun relatedFor(ctx: Context, c: Taste, names: Map<String, String>) {
        val r = HashMap<String, Double>(); val from = HashMap<String, String>()
        for ((a, share) in c.artist) {
            val list = MusicWeb.relatedOf(ctx, names[a] ?: a) ?: continue
            list.forEachIndexed { i, n -> val k = ArtistRegion.key(n); if (k.isEmpty() || k in c.artist) return@forEachIndexed
                val x = share / (1.0 + 0.075 * i); if (x > (r[k] ?: 0.0)) from[k] = names[a] ?: a; r[k] = (r[k] ?: 0.0) + x }
        }
        val mx = r.values.maxOrNull() ?: return
        c.related = r.mapValues { it.value / mx }; c.relFrom = from
    }

    private fun Map<String, Double>.fmt() = entries.sortedByDescending { it.value }.joinToString(" ") { "${it.key.ifEmpty { "?" }} ${pct(it.value)}" }

    /** 同点を日替わりでばらす小さな値（0〜1）。 */
    private fun pseudo(t: Track): Double {
        val c = java.util.Calendar.getInstance()
        val h = (t.uri.toString().hashCode() * 31 + c.get(java.util.Calendar.DAY_OF_YEAR) * 7919 + c.get(java.util.Calendar.YEAR)) * -0x61c88647
        return (h ushr 8) / (1 shl 24).toDouble()
    }

    /** 裏で少しずつ曲を解析しておく（再生していないときだけ。まだ一度も聴いていない曲から）。 */
    fun warm(ctx: Context, all: List<Track>, budgetMs: Long) {
        MusicProfile.load(ctx)
        val counts = PlayHistory.counts(ctx)
        val todo = all.filter { !it.isRemote && !it.live && !it.podcast && it.durationMs > 45_000 && !MusicProfile.known(it) }
            .sortedBy { counts[it.uri.toString()] ?: 0 }.take(200)
        if (todo.isEmpty()) return
        val deadline = System.currentTimeMillis() + budgetMs
        for (t in todo) {
            if (System.currentTimeMillis() > deadline) break
            if (PlayerEngine.get(ctx.applicationContext as android.app.Application).state.value.playState.let { it == PlayState.PLAYING || it == PlayState.LOADING }) break
            runCatching { MusicProfile.of(ctx, t) }
        }
        MusicProfile.save()
    }

    /** 作成中の進み具合（画面に出す）。 */
    val progress = kotlinx.coroutines.flow.MutableStateFlow("")

    /**
     * 調・テンポを並行で解析（budgetMs で打ち切り。打ち切った曲は「分からない」扱い）。
     * 解析済み（メモリ上）の曲は待たずに使う。時計は端末が眠っている間も進むので、裏で止められても長く待たない。
     */
    private fun analyse(ctx: Context, ts: List<Track>, budgetMs: Long, label: String): Map<String, MusicProfile.Profile> {
        MusicProfile.load(ctx)
        val out = HashMap<String, MusicProfile.Profile>()
        val todo = ArrayList<Track>()
        for (t in ts.distinctBy { it.uri }) { MusicProfile.cached(t)?.let { out[t.uri.toString()] = it }; if (!MusicProfile.known(t)) todo += t }
        val total = ts.distinctBy { it.uri }.size
        progress.value = I18n.f("Analysing key and tempo ({0}) {1}/{2}", tr(label), total - todo.size, total)
        if (todo.isEmpty()) return out
        // 解析は裏の処理：再生・アンプへの送り出しの邪魔をしないよう優先度を下げる（版179）
        val pool = Executors.newFixedThreadPool(4) { r -> Thread { runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }; r.run() }.apply { isDaemon = true } }
        val done = java.util.concurrent.atomic.AtomicInteger(total - todo.size)
        val fs = todo.map { t -> t to pool.submit<MusicProfile.Profile?> {
            runCatching { MusicProfile.of(ctx, t) }.getOrNull().also { progress.value = I18n.f("Analysing key and tempo ({0}) {1}/{2}", tr(label), done.incrementAndGet(), total) } } }
        pool.shutdown()
        val deadline = System.currentTimeMillis() + budgetMs
        for ((t, f) in fs) runCatching { f.get(max(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) }.getOrNull()?.let { out[t.uri.toString()] = it }
        pool.shutdownNow() // まだ始まっていない曲は取りやめ
        MusicProfile.save()
        return out
    }

    /** 短調か（長調・短調の区別があいまいな曲・自信の低い曲は null＝分からない）。 */
    private fun minorOf(p: MusicProfile.Profile?): Boolean? = p?.takeIf { it.relative == null && it.keyConfidence >= 0.3 }?.minor

    private fun pct(x: Double) = "${(x * 100).toInt()}%"
    private fun fmtSec(s: Double): String { val n = s.toInt(); return "%d:%02d".format(n / 60, abs(n % 60)) }
}
