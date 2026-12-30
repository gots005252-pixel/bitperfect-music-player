package jp.tokan.bitperfect

import android.content.Context
import java.util.Calendar

/**
 * 自動のプレイリスト（編集・CD 書き込みはできない）。作った一覧は端末内に保存し、次に開いたときはすぐ出す。
 * 曲の追加・削除、日付の変わり目（日替わりの一覧）、主題歌の調べた結果が増えたときに作り直す。
 *  recommend：あなたへのおすすめ / discover：持っていない曲 / ranking：再生回数ランキング / anime・drama・film・cm：主題歌など
 * 全曲ランダム・最近のリリース・季節と天気・ニュースは版190で廃止。おすすめはその端末の再生の記録と曲から選ぶ。
 */
object SmartLists {
    val kinds = listOf("recommend", "liked", "played", "ranking", "discover", "anime", "drama", "film", "cm")

    fun title(kind: String) = when (kind) {
        "anime" -> "Anime theme songs"
        "drama" -> "TV drama theme songs"
        "film" -> "Movie theme songs"
        "cm" -> "CM songs"
        "recommend" -> "Recommended for you"
        "discover" -> "Songs you don’t have yet"
        "ranking" -> "Your most played"
        "liked" -> "Liked songs"
        "played" -> "Recently played"
        else -> kind.removePrefix("theme:")
    }

    /** 開くたびにすぐ作れる一覧（裏で作り直さない・検索の記録も出さない）。 */
    val live = setOf("ranking", "liked", "played")

    data class Result(val tracks: List<Track>, val note: String, val counts: Map<String, Int> = emptyMap(), val reasons: Map<String, String> = emptyMap())

    /** 一覧を作る（通信することがあるので UI スレッド外で呼ぶ）。 */
    // ------------------------------------------------ 保存（次に開いたときすぐ出す）

    private fun file(ctx: Context, kind: String) = java.io.File(java.io.File(ctx.filesDir, "smart").apply { mkdirs() },
        if (kind.startsWith("theme:")) "theme_" + Integer.toHexString(kind.hashCode()) + ".json" else "$kind.json")

    /**
     * ライブラリの「形」：曲の追加・削除に加え、選曲に使うタグ（曲名・歌手・アルバム・年・ジャンル）の書き換えでも変わる。
     * 曲ごとの 64bit のかき混ぜ値の合計なので、並び順には左右されず、偶然の一致もまず起きない。
     */
    fun signature(all: List<Track>): Long {
        var acc = all.size.toLong()
        for (t in all) {
            val h = (t.uri.toString().hashCode().toLong() shl 32) xor
                (listOf(t.durationMs, t.title, t.artist, t.albumArtist, t.album, t.year, t.genre).hashCode().toLong() and 0xFFFFFFFFL)
            acc += mix64(h)
        }
        return acc
    }

    private fun mix64(x0: Long): Long { // splitmix64 の仕上げ
        var x = x0 + -0x61c8864680b583ebL
        x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
        x = (x xor (x ushr 27)) * -0x6b2fb644ecceee15L
        return x xor (x ushr 31)
    }

    // 一覧ごとの「作成中」の鍵。同じ一覧を同時に作らない（画面と裏の作り直しが重なっても 1 回だけ）
    private val buildLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * 一覧を返す唯一の窓口。保存した一覧が新しければそれを、古ければ作り直して保存する。
     * 同じ一覧を別のスレッドが作っている最中なら、それが終わるのを待ってから（多くは）その結果を使う。
     * force = true（「更新」）のときは必ず作り直す。
     */
    fun ensure(ctx: Context, kind: String, all: List<Track>, force: Boolean = false): Result {
        if (all.isEmpty()) return build(ctx, kind, all)
        synchronized(buildLocks.getOrPut(kind) { Any() }) {
            if (!force) saved(ctx, kind, all)?.let { (r, stale) -> if (!stale) return r }
            return buildAndSave(ctx, kind, all)
        }
    }

    private fun today(): Int { val c = Calendar.getInstance(); return c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR) }

    /** 日替わりの一覧（その日のうちは同じ、日が変わると作り直す）。 */
    private fun daily(kind: String) = kind in setOf("recommend", "discover", "anime", "drama", "film", "cm")

    private fun stamp(ctx: Context, kind: String) =
        if (kind == "recommend") PlayHistory.total(ctx) / 5L + ArtistRegion.version.value / 20L * 100_000L + Recommend.slotOf(System.currentTimeMillis()) * 1_000_000_000L + Taste.stamp(ctx) * 10_000_000_000L // 時間帯が変わったら作り直す // 5 回聴くごとに作り直す
        else if (kind == "discover") PlayHistory.total(ctx) / 20L + Taste.stamp(ctx) / 5L * 1_000_000_000L // 20 回聴くごとに作り直す
        else if (kind in setOf("anime", "drama", "film", "cm") || (kind.startsWith("theme:") && ThemeLists.isCm(kind.removePrefix("theme:")))) ThemeSongs.dataStamp(ctx)
        else if (kind.startsWith("theme:") && ThemeLists.usesRegion(kind.removePrefix("theme:"))) ArtistRegion.version.value / 5L // 国が分かったアーティストが増えたら作り直す
        else 0L

    /** 前回作った一覧（端末から消えた曲は除く）と、作り直しが要るか。無ければ null。 */
    fun saved(ctx: Context, kind: String, all: List<Track>): Pair<Result, Boolean>? = runCatching {
        val o = org.json.JSONObject(file(ctx, kind).readText())
        val byUri = all.associateBy { it.uri.toString() }
        val arr = o.getJSONArray("u")
        // 持っていない曲の試聴（ライブラリに無い）は、保存した曲の情報から戻す（版182）
        val ext = HashMap<String, Track>()
        o.optJSONArray("x")?.let { xa -> for (i in 0 until xa.length()) { val x = xa.getJSONObject(i)
            ext[x.getString("u")] = Track(uri = android.net.Uri.parse(x.getString("u")), fileName = "preview.mp3", title = x.optString("t").ifEmpty { null },
                artist = x.optString("a").ifEmpty { null }, album = x.optString("l").ifEmpty { null }, durationMs = 30_000, artUrl = x.optString("c").ifEmpty { null }) } }
        val tracks = (0 until arr.length()).mapNotNull { byUri[arr.getString(it)] ?: ext[arr.getString(it)] }
            .filterNot { kind in setOf("recommend", "discover") && Taste.blocked(ctx, it) }
        val rs = o.optJSONObject("r"); val reasons = HashMap<String, String>()
        rs?.keys()?.forEach { k -> reasons[k] = rs.getString(k) }
        val counts = if (kind == "ranking") PlayHistory.counts(ctx) else emptyMap()
        // アプリを更新したら作り直す（選び方を直しても、前の版で作った一覧が残り続けないように）
        val stale = o.optLong("sig") != signature(all) || o.optLong("app") != appVersion(ctx) || (daily(kind) && o.optInt("day") != today()) ||
            o.optLong("st") != stamp(ctx, kind) || kind in live
        Result(tracks, o.optString("n"), counts, reasons) to stale
    }.getOrNull()

    private fun appVersion(ctx: Context): Long = runCatching {
        val i = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
    }.getOrDefault(0L)

    /** 作った一覧を保存する。 */
    fun save(ctx: Context, kind: String, all: List<Track>, r: Result) {
        if (r.tracks.isEmpty() && r.note.isEmpty()) return
        val o = org.json.JSONObject().put("sig", signature(all)).put("app", appVersion(ctx)).put("day", today()).put("st", stamp(ctx, kind)).put("n", r.note)
            .put("u", org.json.JSONArray().apply { r.tracks.forEach { put(it.uri.toString()) } })
            .put("r", org.json.JSONObject().apply { r.reasons.forEach { (k, v) -> put(k, v) } })
            .put("x", org.json.JSONArray().apply { r.tracks.filter(MusicWeb::isPreview).forEach { t ->
                put(org.json.JSONObject().put("u", t.uri.toString()).put("t", t.title ?: "").put("a", t.artist ?: "").put("l", t.album ?: "").put("c", t.artUrl ?: "")) } })
        runCatching { file(ctx, kind).writeText(o.toString()) }
    }

    /** 作って保存する。 */
    fun buildAndSave(ctx: Context, kind: String, all: List<Track>): Result = build(ctx, kind, all).also { if (all.isNotEmpty()) save(ctx, kind, all, it) }

    /** 曲の追加・削除や Wikipedia の結果が増えたとき、一度開いたことのある一覧を裏で作り直しておく。 */
    fun refreshStale(ctx: Context, all: List<Track>, only: Set<String>? = null) {
        if (all.isEmpty()) return
        for (k in listOf("shuffle", "recent", "season", "news")) file(ctx, k).delete() // 廃止した一覧の保存分（版190）
        for (k in kinds + (only?.filter { it.startsWith("theme:") } ?: emptyList())) {
            if (only != null && k !in only) continue
            if (!file(ctx, k).exists() || k in live) continue
            // おすすめは曲の解析で重い：再生中は裏で作らない（音の途切れ・アンプへの送り出しの遅れを防ぐ。開いたときに作る。版180）
            if (k == "recommend" && PlayerEngine.get(ctx.applicationContext as android.app.Application).state.value.playState.let { it == PlayState.PLAYING || it == PlayState.LOADING }) continue // ランキングは開くたびに作るので裏では作らない
            runCatching { ensure(ctx, k, all) }
        }
        // おすすめ用に、裏で曲の調・テンポ・ビートを少しずつ解析しておく（再生中はしない。版184）
        if (PlayerEngine.get(ctx.applicationContext as android.app.Application).state.value.playState.let { it != PlayState.PLAYING && it != PlayState.LOADING })
            runCatching { Recommend.warm(ctx, all, 30_000) }
    }

    fun build(ctx: Context, kind: String, all: List<Track>): Result =
        if (all.isEmpty()) Result(emptyList(), tr("The library is still loading. Try again in a moment."))
        else try { prepareRegion(ctx, all); PlaylistLog.record(ctx, kind, all) { buildInner(ctx, kind, all).let(::dedupe) }.also { DiagLog.add("list", "built “${title(kind)}”: ${it.tracks.size} songs") } } catch (e: Throwable) {
            // 失敗の理由を表示する（空の一覧だけでは原因が分からないため）
            Result(emptyList(), tr("Couldn’t make this list:") + " " + e.javaClass.simpleName + ": " + (e.message ?: ""))
        }

    /** 同じ曲の別ファイル（アルバムとベスト盤など）が一覧に二度出ないようにする（先に出た方を残す）。 */
    private fun dedupe(r: Result): Result {
        val seen = HashSet<String>()
        val l = r.tracks.filter { it.live || it.podcast || MusicWeb.isPreview(it) || seen.add(ShuffleOrder.songKey(it)) }
        return if (l.size == r.tracks.size) r else r.copy(tracks = l)
    }

    private fun buildInner(ctx: Context, kind: String, all: List<Track>): Result = when (kind) {
        "ranking" -> {
            val c = PlayHistory.counts(ctx)
            val l = all.filter { (c[it.uri.toString()] ?: 0) > 0 }.sortedByDescending { c[it.uri.toString()] }.take(100)
            Result(l, if (l.isEmpty()) tr("Songs you play for 30 seconds or more are counted.") else tr("Counted when you play a song for 30 seconds or more."), c)
        }
        "liked" -> Taste.keys(ctx, "liked").let { ks -> all.filter { ShuffleOrder.songKey(it) in ks } }.let { l ->
            Result(l, if (l.isEmpty()) tr("Tap the heart on the player, or a song’s ⋮ → Like.") else "") }
        "played" -> all.associateBy { it.uri.toString() }.let { by -> PlayHistory.recent(ctx).mapNotNull { by[it.first] }.distinct().take(100) }.let { l ->
            Result(l, if (l.isEmpty()) tr("Songs you play for 30 seconds or more are counted.") else "") }
        "recommend" -> try { Recommend.build(ctx, all) } finally { Recommend.progress.value = "" }
        "discover" -> MusicWeb.discover(ctx, all).let { r -> r.copy(tracks = r.tracks.filterNot { Taste.blocked(ctx, it) }) }
        "anime", "drama", "film", "cm" -> {
            val (found0, fromWiki) = ThemeSongs.find(ctx, kind, all)
            val found = LinkedHashMap(found0)
            // 100 曲を超えるときは日替わりで 100 曲
            val pick = if (found.size > 100) found.keys.shuffled(dayRandom(kind)).take(100).toSet() else found.keys
            val l = pick.sortedWith(compareByDescending<Track> { it.year }.thenBy { found[it] }.thenBy { it.album }.thenBy { it.trackNo })
            val total = found.size
            val lines = ArrayList<String>()
            if (total == 0) lines += tr("No theme songs found. Songs are found from Wikipedia/Wikidata and from tags such as genre “Anime”/“Soundtrack” or words like 主題歌・劇場版・ドラマ in titles.")
            else lines += I18n.f("{0} theme songs found ({1} from Wikipedia/Wikidata, {2} from tags)", total, fromWiki, total - fromWiki)
            if (found.size > 100) lines += tr("100 songs picked for today (changes daily)")
            ThemeSongs.status().takeIf { it.isNotEmpty() }?.let { lines += it + " " + tr("More songs will appear when it finishes (Refresh).") }
            ThemeSongs.problem().takeIf { it.isNotEmpty() }?.let { lines += tr("Couldn’t check Wikipedia:") + " " + it }
            Result(l, lines.joinToString("\n"), reasons = found.filterValues { it.isNotEmpty() }.mapKeys { it.key.uri.toString() })
        }
        else -> ThemeLists.build(ctx, kind.removePrefix("theme:"), all)
    }

    private val wordRe = HashMap<String, Regex>()
    /** 言葉が含まれるか。英語などは単語単位（「sun」が「Sunday」に当たらないように）、日本語は文字列で。 */
    private fun has(text: String, k: String): Boolean {
        val latin = k.all { it.code < 0x2E80 }
        if (!latin) return text.contains(k)
        val re = synchronized(wordRe) { wordRe.getOrPut(k) { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(k.lowercase()) + "(?![\\p{L}\\p{N}])") } }
        return re.containsMatchIn(text)
    }

    /** 曲名（重め）・アルバム名・ジャンルに言葉がいくつ当たるか。日本語 1 文字の言葉は当たりやすいので軽く数える。 */
    internal fun hit(t: Track, keys: List<String>): Int {
        val title = (t.title ?: "").lowercase(); val album = (t.album ?: "").lowercase(); val genre = (t.genre ?: "").lowercase()
        return keys.distinct().sumOf { k0 ->
            val k = k0.lowercase(); val w = if (k.length == 1 && k[0].code >= 0x2E80) 1 else 2
            (if (has(title, k)) w else 0) + (if (has(album, k)) 1 else 0) + (if (has(genre, k)) 1 else 0)
        }
    }

    /** 邦楽・アジア・洋楽の区分（"JP" / "ASIA" / "WEST"）。prepareRegion の後に呼ぶ。 */
    internal fun area(t: Track): String = region[t.uri.toString()]?.area ?: if (hasJa(t.displayTitle + " " + t.displayArtist)) "JP" else "WEST"

    /** 洋楽か（日本・アジア以外）。 */
    internal fun western(t: Track): Boolean = region[t.uri.toString()]?.let { it.area == "WEST" } ?: !hasJa(t.displayTitle + " " + t.displayArtist)

    /** 日本語の文字（かな・漢字・半角カナ・「〜」などの和文記号）を含むか。 */
    internal fun hasJa(s: String) = s.any { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' || it in '\uFF66'..'\uFF9F' || it in '\u3000'..'\u303F' || it in '\u31F0'..'\u31FF' }
    private fun hangul(s: String) = s.any { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' || it in '\u3130'..'\u318F' }
    private fun kanjiKana(s: String) = s.any { it in '\u3040'..'\u309F' || it in '\u4E00'..'\u9FFF' || it in '\u3000'..'\u303F' }

    /** 曲ごとの判定：area＝"JP"／"ASIA"（日本以外のアジア）／"WEST"、countries＝Wikidata の国（分からなければ空）、why＝理由。 */
    internal class Region(val area: String, val countries: List<String>, val why: String)
    @Volatile private var region: Map<String, Region> = emptyMap()
    @Volatile private var regionSig = 0L

    /**
     * 洋楽／邦楽の判定（ジャンルのタグは付け方がばらばらなので使わない）：
     *  1. アーティストの国（Wikidata の国籍・出身国。裏で調べて端末に覚える）＝確かな答え
     *  2. まだ分からないアーティストは仮に：名前に漢字・ひらがな・「〜」→ 日本、ハングル → アジア、
     *     カタカナだけの名前 → 曲名の多くが英語なら洋楽（洋楽歌手の日本語表記）、そうでなければ日本、
     *     ローマ字の名前 → 曲名の 3 割以上に日本語（カタカナも含む）があれば日本（YUKI・Superfly など）
     *  3. オムニバス・不明なアーティスト：その曲名で
     */
    fun prepareRegion(ctx: Context, all: List<Track>) = synchronized(regionLock) { prepareRegionLocked(ctx, all) }
    private val regionLock = Any()

    private fun prepareRegionLocked(ctx: Context, all: List<Track>) {
        val sig = signature(all) + ArtistRegion.version.value * 7919L
        if (sig == regionSig && region.isNotEmpty()) return
        val verdict = HashMap<String, Region>()
        for ((k, ts) in all.groupBy { ArtistRegion.key(it.displayArtist) }) {
            val name = ts.first().displayArtist
            if (Regex("(?i)various|unknown|オムニバス|^v\\.?a\\.?$").containsMatchIn(name) || name == Track.UNKNOWN_ARTIST) continue
            val cs = ArtistRegion.countries(ctx, name)?.takeIf { it.isNotEmpty() }
                ?: ts.firstNotNullOfOrNull { t -> t.albumArtist?.takeIf { it != name }?.let { ArtistRegion.countries(ctx, it) }?.takeIf { it.isNotEmpty() } }
            val jaTitles = ts.count { hasJa(it.displayTitle) }
            val latinTitles = ts.size - jaTitles
            verdict[k] = when {
                cs != null -> Region(if (ArtistRegion.JAPAN in cs) "JP" else if (cs.any { it in ArtistRegion.ASIA }) "ASIA" else "WEST", cs,
                    if (ArtistRegion.byAi(ctx, name)) "AI" else "Wikidata")
                kanjiKana(name) -> Region("JP", emptyList(), "name (unconfirmed)")
                hangul(name) -> Region("ASIA", emptyList(), "name (unconfirmed)")
                hasJa(name) -> Region(if (latinTitles * 2 > ts.size) "WEST" else "JP", emptyList(), "katakana name + titles (unconfirmed)")
                (jaTitles > 0 && jaTitles * 10 >= ts.size * 3) || ts.any { kanjiKana(it.displayTitle) } -> Region("JP", emptyList(), "song titles (unconfirmed)")
                else -> Region("WEST", emptyList(), "Latin name and titles (unconfirmed)")
            }
        }
        val m = HashMap<String, Region>(all.size * 2)
        for (t in all) m[t.uri.toString()] = verdict[ArtistRegion.key(t.displayArtist)]
            ?: Region(if (hasJa(t.displayTitle)) "JP" else "WEST", emptyList(), "title (various artists)")
        region = m; regionSig = sig
    }

    internal fun regionOf(t: Track): Region? = region[t.uri.toString()]

    /** 判定の理由（記録用）。 */
    internal fun regionWhy(t: Track): String = region[t.uri.toString()]?.why ?: "characters"

    /** ジャンルからの「勢い」0〜1（分からなければ 0.5）。 */
    private val energyOf = listOf("ambient" to .1, "new age" to .15, "classical" to .2, "piano" to .2, "soundtrack" to .35, "jazz" to .35, "bossa" to .35,
        "ballad" to .3, "folk" to .35, "acoustic" to .35, "singer" to .4, "blues" to .45, "soul" to .5, "r&b" to .5, "reggae" to .5, "city pop" to .55, "country" to .5,
        "j-pop" to .6, "pop" to .6, "idol" to .7, "anime" to .7, "hip hop" to .7, "hip-hop" to .7, "rap" to .7, "latin" to .7, "rock" to .75, "funk" to .75,
        "disco" to .8, "electronic" to .8, "dance" to .85, "house" to .85, "techno" to .9, "edm" to .95, "metal" to .9, "punk" to .9, "drum" to .9)
    private fun energy(t: Track): Double { val g = (t.genre ?: "").lowercase(); return energyOf.firstOrNull { g.contains(it.first) }?.second ?: 0.5 }

    /**
     * DJ のような並べ方：
     *  1. 邦楽・洋楽を、手元の曲の割合どおりに入れる（どちらかに偏らない）
     *  2. 同じアーティストは 2 曲まで、続けて流さない
     *  3. 落ち着いた曲から始めて盛り上げ、終盤で落ち着かせる（ジャンルから見た勢いの山）
     *  4. 隣り合う曲はジャンル・年代が近いものをつなぐ
     * scored＝合う度合いの点数（高いほど優先）、fill＝足りないときに足す曲（雰囲気に合うジャンル）。
     */
    /** その日のうちは同じ並び、日が変わると変わる乱数。 */
    private fun dayRandom(kind: String): java.util.Random {
        val c = Calendar.getInstance()
        return java.util.Random((c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR)) * 31 + kind.hashCode())
    }

    internal fun djSequence(scored: Map<Track, Double>, all: List<Track>, fill: (Track) -> Boolean, size: Int = 50, rng: java.util.Random = java.util.Random()): List<Track> {
        if (all.isEmpty()) return emptyList()
        val westRatio = all.count(::western).toDouble() / all.size
        val wantWest = if (westRatio in 0.05..0.95) (size * westRatio.coerceIn(0.2, 0.8)).toInt() else if (westRatio > 0.95) size else 0
        fun pick(pool: List<Track>, n: Int): List<Track> {
            val perArtist = HashMap<String, Int>()
            val noise = pool.associateWith { rng.nextDouble() * 0.8 }
            val ranked = pool.sortedByDescending { (scored[it] ?: 0.0) + (if (fill(it)) 0.5 else 0.0) + noise.getValue(it) }
            val out = ArrayList<Track>()
            for (t in ranked) {
                if (out.size >= n) break
                val a = t.displayArtist
                if ((perArtist[a] ?: 0) >= 2) continue
                perArtist[a] = (perArtist[a] ?: 0) + 1; out += t
            }
            return out
        }
        val west = all.filter(::western); val jp = all.filterNot(::western)
        var chosen = pick(west, wantWest) + pick(jp, size - wantWest)
        if (chosen.size < size) chosen = chosen + pick(all.filter { it !in chosen }, size - chosen.size)
        // 勢いの山に沿って並べ、その中で隣り合う曲がつながりやすいように
        val jitter = chosen.associateWith { rng.nextDouble() * 0.15 }
        val byEnergy = chosen.sortedBy { energy(it) + jitter.getValue(it) }
        val low = byEnergy.take(byEnergy.size / 3); val high = byEnergy.drop(byEnergy.size / 3)
        val curve = low.take(low.size / 2).shuffled(rng) + high.sortedBy { energy(it) } + low.drop(low.size / 2).sortedByDescending { energy(it) }
        val seq = ArrayList<Track>()
        val left = curve.toMutableList()
        while (left.isNotEmpty()) {
            val prev = seq.lastOrNull()
            // 近い順番の候補（先頭から 4 曲）から、同じアーティストを避け、ジャンル・年代が近いものを選ぶ
            val window = left.take(4)
            val next = window.filter { prev == null || it.displayArtist != prev.displayArtist }
                .minByOrNull { c -> if (prev == null) 0.0 else (if ((c.genre ?: "") == (prev.genre ?: "")) 0.0 else 1.0) + kotlin.math.abs(c.year - prev.year).coerceAtMost(30) / 30.0 }
                ?: window.first()
            seq += next; left.remove(next)
        }
        return seq
    }
}
