package jp.tokan.bitperfect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/**
 * 自動のプレイリスト（編集・CD 書き込みはできない）。作った一覧は端末内に保存し、次に開いたときはすぐ出す。
 * 曲の追加・削除、日付の変わり目（日替わりの一覧）、主題歌の調べた結果が増えたときに作り直す。
 *  ranking：再生回数ランキング / shuffle：全曲ランダム / recent：最近リリースされた曲 /
 *  season：季節・天気のおすすめ / news：ニュースのおすすめ
 * 「おすすめ」は、曲名・アルバム名・ジャンル・アーティスト名と、季節・天気・ニュースの言葉を照らし合わせて選ぶ
 * （端末内で決まった手順で選ぶ方式。文章を作る生成 AI は使っていない）。
 */
object SmartLists {
    val kinds = listOf("recommend", "discover", "ranking", "shuffle", "recent", "season", "news", "anime", "drama", "film", "cm")

    fun title(kind: String) = when (kind) {
        "anime" -> "Anime theme songs"
        "drama" -> "TV drama theme songs"
        "film" -> "Movie theme songs"
        "cm" -> "CM songs"
        "recommend" -> "Recommended for you"
        "discover" -> "Songs you don’t have yet"
        "ranking" -> "Your most played"
        "shuffle" -> "All songs, shuffled"
        "recent" -> "Recently released"
        "season" -> "For the season & weather"
        in themeKinds -> kind.removePrefix("theme:")
        else -> "Picks from the news"
    }

    data class Result(val tracks: List<Track>, val note: String, val counts: Map<String, Int> = emptyMap(), val reasons: Map<String, String> = emptyMap())

    /** 一覧を作る（通信することがあるので UI スレッド外で呼ぶ）。 */
    // ------------------------------------------------ 保存（次に開いたときすぐ出す）

    /** 好きなテーマのプレイリスト（「theme:雨」など）。 */
    private object ThemeKinds { operator fun contains(k: String) = k.startsWith("theme:") }
    private val themeKinds = ThemeKinds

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
    private fun daily(kind: String) = kind in setOf("recommend", "discover", "shuffle", "season", "news", "anime", "drama", "film", "cm")

    private fun stamp(ctx: Context, kind: String) =
        if (kind == "recommend") PlayHistory.total(ctx) / 5L + ArtistRegion.version.value / 20L * 100_000L + Recommend.slotOf(System.currentTimeMillis()) * 1_000_000_000L // 時間帯が変わったら作り直す // 5 回聴くごとに作り直す
        else if (kind == "discover") PlayHistory.total(ctx) / 20L // 20 回聴くごとに作り直す
        else if (kind == "shuffle") ShuffleOrder.version(ctx) // 曲をかけるたびに並べ直す（もう一度開いても、かけた曲から始まらない）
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
        val rs = o.optJSONObject("r"); val reasons = HashMap<String, String>()
        rs?.keys()?.forEach { k -> reasons[k] = rs.getString(k) }
        val counts = if (kind == "ranking") PlayHistory.counts(ctx) else emptyMap()
        // アプリを更新したら作り直す（選び方を直しても、前の版で作った一覧が残り続けないように）
        val stale = o.optLong("sig") != signature(all) || o.optLong("app") != appVersion(ctx) || (daily(kind) && o.optInt("day") != today()) ||
            o.optLong("st") != stamp(ctx, kind) || kind == "ranking"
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
        for (k in kinds + (only?.filter { it.startsWith("theme:") } ?: emptyList())) {
            if (only != null && k !in only) continue
            if (!file(ctx, k).exists() || k == "ranking") continue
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
        "recommend" -> try { Recommend.build(ctx, all) } finally { Recommend.progress.value = "" }
        "discover" -> MusicWeb.discover(ctx, all)
        "shuffle" -> {
            // 一巡するまで同じ曲をかけない：まだかけていない曲を先に、かけた曲は後ろへ（ShuffleOrder）。ラジオ・ポッドキャストは入れない
            val pool = all.filter { !it.live && !it.podcast }
            Result(ShuffleOrder.order(ctx, pool), I18n.f("{0} in random order", countLabel(pool.distinctBy(ShuffleOrder::songKey).size, "song")) + "\n" +
                tr("Songs you have already played come last until every song has played once."))
        }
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
        "recent" -> {
            val l = all.filter { it.year > 0 }.sortedWith(compareByDescending<Track> { it.year }.thenByDescending { it.added }.thenBy { it.discNo }.thenBy { it.trackNo }).take(100)
            Result(l, tr("By release year (newest first)"))
        }
        "season" -> season(ctx, all)
        in themeKinds -> ThemeLists.build(ctx, kind.removePrefix("theme:"), all)
        else -> news(ctx, all)
    }

    // ------------------------------------------------ 季節・天気

    // 季節・天気・時間帯の言葉（日本語と英語を同じくらいの量で）。英語は単語単位で照合する
    private val words = mapOf(
        "spring" to listOf("春", "桜", "さくら", "サクラ", "卒業", "旅立", "花びら", "spring", "cherry", "blossom", "bloom", "april", "may", "garden", "flower", "flowers", "fresh", "new day", "butterfly", "green"),
        "rainy" to listOf("雨", "梅雨", "紫陽花", "あじさい", "傘", "雫", "rain", "rainy", "raindrops", "umbrella", "drizzle", "puddle", "grey", "gray", "tears", "purple rain"),
        "summer" to listOf("夏", "海", "花火", "太陽", "夏祭", "ひまわり", "向日葵", "波", "summer", "sun", "sunshine", "beach", "sea", "ocean", "surf", "wave", "waves", "island", "tropical", "hot", "july", "august", "vacation", "holiday"),
        "autumn" to listOf("秋", "紅葉", "夕焼", "枯葉", "月夜", "autumn", "fall", "leaves", "harvest", "october", "september", "november", "sunset", "golden", "moonlight", "harvest moon"),
        "winter" to listOf("冬", "雪", "聖夜", "正月", "白い", "クリスマス", "winter", "snow", "snowfall", "christmas", "xmas", "december", "january", "cold", "frozen", "ice", "silent night", "fireplace"),
        "clear" to listOf("晴", "青空", "太陽", "光", "sun", "sunny", "sunshine", "blue sky", "sky", "shine", "shining", "bright", "light", "daylight", "good day", "beautiful day"),
        "cloudy" to listOf("曇", "雲", "影", "cloud", "clouds", "cloudy", "grey", "gray", "shadow", "overcast", "fog", "mist"),
        "snow" to listOf("雪", "白", "snow", "snowflake", "white", "winter", "frozen"),
        "storm" to listOf("雷", "嵐", "風", "thunder", "storm", "lightning", "wind", "hurricane", "rider on the storm"),
        "night" to listOf("夜", "星", "月", "真夜中", "night", "midnight", "moon", "star", "stars", "dream", "dreams", "nocturne", "after hours", "late"),
        "morning" to listOf("朝", "日の出", "始まり", "morning", "sunrise", "dawn", "wake", "wake up", "breakfast", "new day", "good morning"),
    )
    // 雰囲気（ジャンル）。英語圏のジャンル名も含める
    private val upbeat = listOf("pop", "rock", "dance", "reggae", "latin", "electronic", "anime", "disco", "funk", "ska", "edm", "house")
    private val calm = listOf("jazz", "ballad", "acoustic", "bossa", "soul", "r&b", "ambient", "classical", "piano", "folk", "lounge", "chill")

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

    private fun genreHit(t: Track, gs: List<String>) = gs.any { g -> (t.genre ?: "").lowercase().contains(g) }

    /** 現在地の天気（Open-Meteo、登録不要）。おおよその位置の許可がある場合だけ。(説明, 種類, 気温) */
    private fun weather(ctx: Context): Triple<String, String, Double>? {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val loc = lm.getProviders(true).mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time } ?: return null
        val url = "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code".format(java.util.Locale.US, loc.latitude, loc.longitude)
        val j = CoverArt.json(url)?.optJSONObject("current") ?: return null
        val code = j.optInt("weather_code"); val temp = j.optDouble("temperature_2m")
        val (label, kind) = when (code) {
            0, 1 -> "Clear" to "clear"
            2, 3 -> "Cloudy" to "cloudy"
            45, 48 -> "Fog" to "cloudy"
            in 51..67, in 80..82 -> "Rain" to "rainy"
            in 71..77, 85, 86 -> "Snow" to "snow"
            in 95..99 -> "Thunderstorm" to "storm"
            else -> "Cloudy" to "cloudy"
        }
        return Triple(label, kind, temp)
    }

    /** 二十四節気（おおよその始まりの日）と、その頃の言葉。 */
    private val solarTerms = listOf(
        Triple(1, 6, "小寒") to listOf("寒", "cold", "frost", "ice", "冬"), Triple(1, 20, "大寒") to listOf("寒", "cold", "frozen", "snow", "雪"),
        Triple(2, 4, "立春") to listOf("春", "spring", "梅", "new", "begin"), Triple(2, 19, "雨水") to listOf("雨", "rain", "melt", "雪解け"),
        Triple(3, 6, "啓蟄") to listOf("春", "spring", "wake", "目覚め", "life"), Triple(3, 21, "春分") to listOf("春", "spring", "桜", "cherry", "bloom"),
        Triple(4, 5, "清明") to listOf("花", "flower", "green", "清", "fresh"), Triple(4, 20, "穀雨") to listOf("雨", "rain", "green", "garden"),
        Triple(5, 6, "立夏") to listOf("夏", "summer", "green", "breeze", "風"), Triple(5, 21, "小満") to listOf("green", "sunshine", "光", "緑"),
        Triple(6, 6, "芒種") to listOf("雨", "rain", "梅雨", "紫陽花"), Triple(6, 21, "夏至") to listOf("夏", "summer", "sun", "longest day", "光"),
        Triple(7, 7, "小暑") to listOf("夏", "summer", "hot", "七夕", "star"), Triple(7, 23, "大暑") to listOf("夏", "summer", "heat", "hot", "beach", "海"),
        Triple(8, 8, "立秋") to listOf("秋", "summer", "夏の終わり", "end of summer", "蝉"), Triple(8, 23, "処暑") to listOf("夏の終わり", "breeze", "風", "evening"),
        Triple(9, 8, "白露") to listOf("露", "dew", "morning", "朝", "秋"), Triple(9, 23, "秋分") to listOf("秋", "autumn", "moon", "月", "harvest"),
        Triple(10, 8, "寒露") to listOf("秋", "autumn", "leaves", "紅葉", "cool"), Triple(10, 23, "霜降") to listOf("霜", "frost", "autumn", "leaves", "枯葉"),
        Triple(11, 7, "立冬") to listOf("冬", "winter", "cold", "寒"), Triple(11, 22, "小雪") to listOf("雪", "snow", "冬", "winter"),
        Triple(12, 7, "大雪") to listOf("雪", "snow", "white", "冬"), Triple(12, 22, "冬至") to listOf("冬", "winter", "night", "夜", "candle"),
    )

    /** 日付で決まる行事・季節の話題。 */
    private val events = listOf(
        Triple(1, 1..7, "Shogatsu") to listOf("正月", "new year", "新年", "初", "happy new year"),
        Triple(2, 10..14, "Valentine's Day") to listOf("バレンタイン", "valentine", "love", "愛", "恋", "chocolate", "heart"),
        Triple(3, 1..3, "Hinamatsuri") to listOf("ひな", "桃", "girl", "princess"),
        Triple(3, 8..31, "Graduation") to listOf("卒業", "graduation", "goodbye", "さよなら", "旅立", "farewell", "memories"),
        Triple(4, 1..15, "New beginnings") to listOf("始まり", "新", "begin", "start", "new", "fresh", "桜"),
        Triple(7, 1..7, "Tanabata") to listOf("七夕", "星", "star", "stars", "milky way", "天の川", "wish"),
        Triple(8, 10..16, "Obon") to listOf("盆", "祭", "花火", "summer", "home", "故郷", "fireworks"),
        Triple(10, 20..31, "Halloween") to listOf("halloween", "ハロウィン", "ghost", "monster", "magic", "night", "witch", "thriller"),
        Triple(12, 15..25, "Christmas") to listOf("クリスマス", "christmas", "xmas", "santa", "silent night", "聖夜", "bell", "snow", "白い"),
        Triple(12, 26..31, "Year's end") to listOf("年末", "goodbye", "memories", "ありがとう", "thank you", "auld lang syne", "last"),
    )

    private fun weekday(c: Calendar): Pair<String, List<String>> = when (c.get(Calendar.DAY_OF_WEEK)) {
        Calendar.MONDAY -> "Monday" to listOf("monday", "月曜", "start", "begin", "manic monday")
        Calendar.FRIDAY -> "Friday" to listOf("friday", "金曜", "weekend", "週末", "party", "tonight")
        Calendar.SATURDAY -> "Saturday" to listOf("saturday", "土曜", "weekend", "週末", "holiday", "party", "dance")
        Calendar.SUNDAY -> "Sunday" to listOf("sunday", "日曜", "lazy", "relax", "holiday", "休日", "morning")
        else -> "Weekday" to listOf("work", "day", "日々", "everyday")
    }

    private fun season(ctx: Context, all: List<Track>): Result {
        val cal = Calendar.getInstance()
        val month = cal.get(Calendar.MONTH) + 1; val hour = cal.get(Calendar.HOUR_OF_DAY)
        // 北半球（日本）の季節。6 月は梅雨
        val season = when (month) { 3, 4, 5 -> "spring"; 6 -> "rainy"; 7, 8 -> "summer"; 9, 10, 11 -> "autumn"; else -> "winter" }
        val w = runCatching { weather(ctx) }.getOrNull()
        val time = when (hour) { in 5..9 -> "morning"; in 19..23, in 0..4 -> "night"; else -> null }
        // 毎日変わる言葉：二十四節気・曜日・行事（＋天気・時間帯）
        val md = month * 100 + cal.get(Calendar.DAY_OF_MONTH)
        val term = solarTerms.lastOrNull { (k, _) -> k.first * 100 + k.second <= md } ?: solarTerms.last()
        val event = events.firstOrNull { (k, _) -> k.first == month && cal.get(Calendar.DAY_OF_MONTH) in k.second }
        val wd = weekday(cal)
        val keys = words.getValue(season) + term.second + term.second + (event?.second?.let { it + it } ?: emptyList()) + wd.second +
            (w?.second?.let { words[it] } ?: emptyList()) + (time?.let { words[it] } ?: emptyList()) +
            (if ((w?.third ?: 15.0) >= 28) words.getValue("summer") else emptyList()) + (if ((w?.third ?: 15.0) <= 5) words.getValue("winter") else emptyList())
        // 晴れ・暑い日は明るめのジャンル、雨・曇り・雪・夜は落ち着いたジャンルを足す
        val gentle = w?.second in setOf("rainy", "cloudy", "snow", "storm") || time == "night" || season == "winter"
        val genres = if (gentle) calm else upbeat
        val scored = all.associateWith { hit(it, keys).toDouble() }.filterValues { it > 0 }
        val list = djSequence(scored, all, { genreHit(it, genres) || (if (gentle) energy(it) <= 0.55 else energy(it) >= 0.55) }, rng = dayRandom("season"))
        val seasonName = tr(when (season) { "spring" -> "Spring"; "rainy" -> "Rainy season"; "summer" -> "Summer"; "autumn" -> "Autumn"; else -> "Winter" })
        val note = listOfNotNull(seasonName + "（" + term.first.third + "）", event?.first?.third?.let { tr(it) }, tr(wd.first),
            w?.let { "${tr(it.first)} ${"%.0f".format(it.third)}℃" }, time?.let { tr(if (it == "night") "Night" else "Morning") }).joinToString(" · ") +
            "\n" + tr("Today’s words:") + " " + (term.second + (event?.second ?: emptyList()) + wd.second + (w?.second?.let { words[it] } ?: emptyList()) +
                (time?.let { words[it] } ?: emptyList()) + words.getValue(season)).distinct().take(14).joinToString(" ") +
            (if (w == null) "\n" + tr("Allow location to also use the weather") else "") +
            "\n" + I18n.f("{0} matched", scored.size)
        return Result(list, note)
    }

    // ------------------------------------------------ ニュース

    /** 国内（NHK）と海外（BBC）の見出し。洋楽のアーティストや英語の曲名にも当たるように両方読む。 */
    private fun headlines(): List<String> =
        listOf("https://www3.nhk.or.jp/rss/news/cat0.xml", "https://feeds.bbci.co.uk/news/world/rss.xml", "https://feeds.bbci.co.uk/news/entertainment_and_arts/rss.xml")
            .flatMap { runCatching { feed(it) }.getOrDefault(emptyList()) }

    private fun feed(url: String): List<String> {
        Lan.require(url)
        val c = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 15000; setRequestProperty("User-Agent", "Tuneingam/1.1") }
        val xml = try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else return emptyList() } finally { c.disconnect() }
        return Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>(?:.*?<description>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</description>)?", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { (it.groupValues[1] + " " + it.groupValues[2]).replace(Regex("<[^>]+>"), " ").replace("&amp;", "&").trim() }.toList()
    }

    /** 話題 → 曲を選ぶ言葉。 */
    private val topics = listOf(
        listOf("優勝", "勝利", "金メダル", "メダル", "快挙", "win", "wins", "victory", "champion", "champions", "gold medal", "title") to
            listOf("勝", "夢", "走", "翼", "ヒーロー", "victory", "champion", "champions", "hero", "heroes", "winner", "glory", "dream", "run", "fly", "celebrate", "celebration", "we are the champions", "eye of the tiger"),
        listOf("台風", "大雨", "豪雨", "storm", "rain", "flood", "floods") to words.getValue("rainy"),
        listOf("雪", "寒波", "snow", "blizzard", "cold snap") to words.getValue("winter"),
        listOf("猛暑", "暑さ", "熱中症", "heatwave", "heat wave") to words.getValue("summer"),
        listOf("桜", "開花", "cherry blossom") to words.getValue("spring"),
        listOf("紅葉", "autumn") to words.getValue("autumn"),
        listOf("地震", "災害", "被害", "戦争", "disaster", "earthquake", "war", "conflict", "wildfire") to
            listOf("希望", "祈", "明日", "光", "愛", "ありがとう", "hope", "pray", "prayer", "tomorrow", "light", "love", "home", "heal", "peace", "imagine", "stand by me", "bridge over troubled water", "together"),
        listOf("宇宙", "ロケット", "月面", "space", "rocket", "nasa", "moon landing", "astronaut") to
            listOf("宇宙", "星", "月", "space", "star", "stars", "moon", "galaxy", "rocket", "planet", "starman", "space oddity", "rocket man"),
        listOf("祭", "花火", "festival", "fireworks", "carnival") to listOf("祭", "花火", "festival", "dance", "party", "fireworks", "carnival", "celebrate"),
        listOf("選挙", "election", "vote") to listOf("change", "freedom", "people", "revolution", "未来", "時代"),
        listOf("経済", "株価", "economy", "market", "inflation") to listOf("money", "gold", "rich", "dollar", "cash", "お金"),
    )

    private fun news(ctx: Context, all: List<Track>): Result {
        val heads = runCatching { headlines() }.getOrDefault(emptyList())
        if (heads.isEmpty()) return Result(emptyList(), tr("Couldn’t get the news. Check the connection."))
        val text = heads.joinToString("\n")
        val low = text.lowercase()
        fun mentioned(name: String): Boolean {
            val n = name.trim(); if (n.isEmpty()) return false
            val latin = n.all { it.code < 0x2E80 }
            if (latin && n.length < 4) return false
            if (!latin && n.length < 2) return false
            return if (latin) Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(n.lowercase()) + "(?![\\p{L}\\p{N}])").containsMatchIn(low) else text.contains(n)
        }
        val reasons = LinkedHashSet<String>()
        val score = HashMap<Track, Int>()
        // ニュースに名前が出たアーティストの曲・題名が出た曲
        val artists = all.flatMap { listOfNotNull(it.artist, it.albumArtist) }.distinct().filter { it != Track.UNKNOWN_ARTIST && mentioned(it) }
        for (a in artists) {
            all.filter { it.artist == a || it.albumArtist == a }.forEach { score[it] = (score[it] ?: 0) + 5 }
            heads.firstOrNull { it.contains(a, true) }?.let { reasons += it.take(60) }
        }
        all.filter { t -> t.title?.let { it.length >= 3 && mentioned(it) } == true }.forEach { score[it] = (score[it] ?: 0) + 4 }
        // 話題に合う言葉の曲
        for ((trig, keys) in topics) {
            val h = heads.firstOrNull { line -> val l = line.lowercase(); trig.any { has(l, it.lowercase()) } } ?: continue
            reasons += h.take(60)
            all.forEach { t -> val k = hit(t, keys); if (k > 0) score[t] = (score[t] ?: 0) + k }
        }
        val picked = if (score.isEmpty()) emptyList() else djSequence(score.mapValues { it.value.toDouble() }, score.keys.toList(), { true }, minOf(50, score.size), dayRandom("news"))
        val note = if (picked.isEmpty()) tr("No songs matched today’s news.") else tr("From:") + " " + reasons.take(3).joinToString(" / ")
        return Result(picked, note)
    }
}
