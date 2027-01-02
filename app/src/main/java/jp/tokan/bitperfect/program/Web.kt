package jp.tokan.bitperfect.program

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class Item(val title: String, val url: String, val site: String, val date: Instant? = null, val desc: String = "", val others: Int = 0)
data class Article(val text: String, val pdfs: List<String>)

/** 時間をおいても使えない記事。 */
class UnfitException(m: String) : IOException(m)

fun normalize(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC).replace(Regex("\\s+"), "")

/** 登録サイトの巡回と本文抽出。Androidに依存しないのでJVMテストで実サイトを測れる。 */
class Web(private val trace: (String) -> Unit = {}) {
    private inline fun <T> traced(url: String, work: () -> T): T {
        val t = System.currentTimeMillis()
        try { return work().also { trace("取得 $url ${System.currentTimeMillis() - t}ms") } }
        catch (e: IOException) { trace("取得失敗 $url ${System.currentTimeMillis() - t}ms ${e.javaClass.simpleName}: ${e.message}"); throw e }
    }

    private val robots = HashMap<String, String?>()
    private val lastHit = HashMap<String, Long>()

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "ja")
        return c
    }

    /** 自動取得してはいけない理由。なければnull。記事はAIに渡すので、AI用クローラーを断っているサイトも対象外にする。 */
    fun refusal(url: String): String? {
        val u = URI(url)
        TERMS.find { u.host == it || u.host.endsWith(".$it") }?.let { return "利用規約で自動収集が禁止されています" }
        val txt = robots.getOrPut(u.host) {
            val c = open("https://${u.host}/robots.txt")
            try {
                when (c.responseCode) {
                    200 -> c.inputStream.use { String(it.readNBytes(500_000)) }
                    in 500..599 -> null
                    else -> ""
                }
            } finally { c.disconnect() }
        } ?: return "robots.txtを確認できません"
        val path = (u.rawPath.ifEmpty { "/" }) + (u.rawQuery?.let { "?$it" } ?: "")
        if (!robotsAllow(parseRobots(txt), path)) return "robots.txtで自動取得が禁止されています"
        if (AI_AGENTS.any { !robotsAllow(parseRobots(txt, it), path) }) return "このサイトはAIでの利用を断っています"
        return null
    }

    fun allowed(url: String) = refusal(url) == null

    /** 文字情報だけ取得する。画像・JSは読まない。上限2MB。 */
    fun get(rawUrl: String): Document = traced(rawUrl) { fetch(rawUrl) }

    private fun fetch(rawUrl: String): Document {
        val url = https(rawUrl)
        refusal(url)?.let { throw IOException(it) }
        val host = URI(url).host
        val wait = (lastHit[host] ?: 0) + 1000 - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        lastHit[host] = System.currentTimeMillis()
        val c = open(url)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val type = c.contentType.orEmpty()
            if (type.isNotEmpty() && !type.contains("octet-stream") && !type.contains("html") && !type.contains("xml") && !type.startsWith("text/")) throw IOException("文書ではありません ($type)")
            val bytes = c.inputStream.use { upTo(it, 2_000_000) }
            val charset = Regex("charset=\"?([\\w-]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)
            val head = String(bytes, 0, minOf(bytes.size, 600), Charsets.ISO_8859_1)
            val parser = if (Regex("<(rss|rdf:RDF|feed)[\\s>]").containsMatchIn(head)) Parser.xmlParser() else Parser.htmlParser()
            return Jsoup.parse(ByteArrayInputStream(bytes), charset, c.url.toString(), parser)
        } finally { c.disconnect() }
    }

    /** 公的機関の公開データ（JSON）を取得する。 */
    fun json(url: String): String = traced(url.substringBefore('?')) { fetchJson(url) } // ?以降には現在地が入るので記録しない

    private fun fetchJson(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.use { String(upTo(it, 2_000_000)) }
        } finally { c.disconnect() }
    }

    /** サイトURL（RSSでも通常ページでも可）から新着候補を集める。 */
    fun list(site: String): List<Item> {
        val doc = get(site)
        if (isFeed(doc)) return parseFeed(doc, site)
        // 「政治」などの分野ページは、サイト全体のRSSより表示中の一覧を優先する
        val links = parseLinks(doc, site)
        if (URI(https(site)).path.orEmpty().length > 1 && links.size >= 5) return links
        val feed = doc.selectFirst("link[rel=alternate][type~=(rss|atom)]")?.absUrl("href")
        if (!feed.isNullOrEmpty()) {
            val items = runCatching { parseFeed(get(feed), site) }.getOrDefault(emptyList())
            if (items.isNotEmpty()) return items
        }
        return links
    }

    fun article(url: String): Article {
        val d = get(url)
        val html = d.select("script[type=application/ld+json]").joinToString("\n") { it.data() }
        if (Regex("\"isAccessibleForFree\"\\s*:\\s*\"?false", RegexOption.IGNORE_CASE).containsMatchIn(html)) throw UnfitException("有料記事です")
        val at = date(d.selectFirst("meta[property=article:published_time]")?.attr("content")) ?: date(Regex("\"datePublished\"\\s*:\\s*\"([^\"]+)").find(html)?.groupValues?.get(1))
        if (at != null && Duration.between(at, Instant.now()).toDays() > 7) throw UnfitException("古い記事です")
        return extract(d).also { trace("本文${it.text.length}字・PDF${it.pdfs.size}件") }
    }

    companion object {
        const val UA = "PersonalRadio/0.1 (personal news reader)"

        fun https(u: String) = u.trim().let {
            if (it.startsWith("http://")) "https://" + it.drop(7) else if (it.contains("://")) it else "https://$it"
        }

        // 規約で自動収集の禁止を確認したサイト
        private val TERMS = listOf("nikkei.com", "yomiuri.co.jp")
        private val AI_AGENTS = listOf("gptbot", "chatgpt-user", "oai-searchbot", "google-extended", "google-cloudvertexbot", "claudebot", "claude-web", "anthropic-ai", "ccbot", "perplexitybot", "applebot-extended")

        fun parseRobots(txt: String, agent: String = "*"): List<Pair<Boolean, String>> {
            val rules = ArrayList<Pair<Boolean, String>>()
            var star = false
            var inAgents = false
            for (line in txt.lineSequence()) {
                val s = line.substringBefore('#').trim()
                val v = s.substringAfter(':', "").trim()
                when (s.substringBefore(':').trim().lowercase()) {
                    "user-agent" -> { star = (inAgents && star) || v.equals(agent, true); inAgents = true }
                    "allow" -> { inAgents = false; if (star && v.isNotEmpty()) rules += true to v }
                    "disallow" -> { inAgents = false; if (star && v.isNotEmpty()) rules += false to v }
                }
            }
            return rules
        }

        fun robotsAllow(rules: List<Pair<Boolean, String>>, path: String): Boolean =
            rules.filter { (_, p) ->
                val end = p.endsWith("$")
                val re = p.removeSuffix("$").split("*").joinToString(".*") { Regex.escape(it) }
                Regex(re + if (end) "$" else "").matchesAt(path, 0)
            }.maxWithOrNull(compareBy({ it.second.length }, { it.first }))?.first ?: true

        fun isFeed(d: Document) = d.selectFirst("rss, rdf|RDF, feed") != null

        fun parseFeed(d: Document, site: String): List<Item> = d.select("item, entry").mapNotNull { e ->
            val link = e.children().filter { it.tagName() == "link" }
                .sortedBy { it.attr("rel").let { r -> r != "" && r != "alternate" } }
                .firstOrNull()?.let { it.attr("href").ifEmpty { it.text() } }.orEmpty()
            val title = e.selectFirst("title")?.text().orEmpty()
            if (link.isEmpty() || title.isEmpty()) null
            else Item(title, https(link), site, date(e.selectFirst("pubDate, dc|date, updated, published")?.text()),
                Jsoup.parse(e.selectFirst("description, summary")?.text().orEmpty()).text().take(200))
        }.filter { it.date == null || Duration.between(it.date, Instant.now()).toDays() < 4 }.distinctBy { it.url }

        private fun date(s: String?): Instant? = s?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull()
        }

        /** RSSがないページ用。同じサイト内で、見出しらしい長さのリンクだけ拾う（不要なものは選別でAIが除く）。 */
        fun parseLinks(d: Document, site: String): List<Item> {
            val host = URI(d.location()).host
            val links = d.select("a[href]").filter { it.closest("nav,header,footer,aside") == null }
            // 日付が添えられたリンクが並んでいれば、それを新着一覧とみなす
            val dated = links.filter { a -> generateSequence(a) { it.parent() }.take(4).any { e ->
                e.select("a").size <= 2 && (DATE.containsMatchIn(e.text()) || e.previousElementSibling()?.let { it.text().length < 30 && DATE.containsMatchIn(it.text()) } == true) } }
            fun items(l: List<Element>) = l.map { it.text().trim() to it.absUrl("href").substringBefore('#') }
                .filter { (t, u) -> t.length in 12..150 && runCatching { URI(u).host == host }.getOrDefault(false) }
                .map { (t, u) -> Item(t, https(u), site) }.distinctBy { it.url }
            return items(dated).ifEmpty { null }?.takeIf { it.size >= 5 } ?: articleLinks(items(links))
        }

        /** 記事らしいURL（4桁以上の番号か長い語句を含む）のうち、同じ型が3件以上並ぶものだけ残す。少なければ絞り込まない。 */
        fun articleLinks(items: List<Item>): List<Item> {
            fun shape(u: String) = u.substringAfter("://").split('/', '?', '&').joinToString("/") { if (it.length >= 20 || it.count { c -> c == '-' } >= 3) "*" else it.replace(Regex("\\d+"), "9") }
            val kept = items.filter { Regex("\\d{4,}").containsMatchIn(it.url) || shape(it.url).contains('*') }
                .groupBy { shape(it.url) }.values.filter { it.size >= 3 }.flatten().toSet()
            return if (kept.size >= 5) items.filter { it in kept } else items
        }

        fun extract(d: Document): Article {
            val pdfs = d.select("a[href~=(?i)\\.pdf($|\\?)]").map { https(it.absUrl("href")) }.distinct()
            val ld = jsonLdBody(d)
            val body = density(d)
            return Article(if (ld.length >= body.length * 0.8) ld else body, pdfs)
        }

        fun jsonLdBody(d: Document): String {
            var best = ""
            fun walk(o: Any?) {
                when (o) {
                    is JSONObject -> for (k in o.keys()) {
                        val v = o.opt(k)
                        if (k == "articleBody" && v is String) Jsoup.parse(v).text().let { if (it.length > best.length) best = it } else walk(v)
                    }
                    is JSONArray -> for (i in 0 until o.length()) walk(o.opt(i))
                }
            }
            d.select("script[type=application/ld+json]").forEach { s -> runCatching { walk(JSONTokener(s.data()).nextValue()) } }
            return best
        }

        /** 日本語向けの本文推定：リンクでない文章の量を親要素に集計し、最も集まる要素を本文とみなす。 */
        fun density(src: Document): String {
            val d = src.clone()
            d.select("script,style,noscript,nav,header,footer,aside,form,button,iframe,svg,figure,[hidden],[aria-hidden=true]").remove()
            val score = HashMap<Element, Double>()
            fun own(e: Element) = e.textNodes().sumOf { it.text().trim().length } +
                e.children().filter { it.tagName() in INLINE }.sumOf { if (it.tagName() == "a") 0 else it.text().length }
            val blocks = d.body().select("p,div,section,article,td,li,dd,h2,h3,h4,pre,blockquote").filter { own(it) >= 15 }
            for (b in blocks) {
                val t = b.text()
                val w = own(b) * (if (t.contains('。') || t.contains('、')) 1.0 else 0.3)
                var p: Element? = b
                var f = 1.0
                repeat(4) { p?.let { x -> score.merge(x, w * f, Double::plus) }; p = p?.parent(); f *= 0.75 }
            }
            val top = score.maxByOrNull { it.value }?.key ?: return ""
            // 段落ごとに箱が分かれるページ向けに、文章の大半を含む祖先があれば広げる
            var root = top
            var up = top.parent()
            while (up != null && up.tagName() != "body" && up.tagName() != "html") {
                val links = up.select("a").sumOf { it.text().length }
                if (up.text().length > root.text().length * 1.15 && links < up.text().length * 0.25) root = up
                up = up.parent()
            }
            val kept = blocks.filter { b -> b === root || b.parents().contains(root) }
            return kept.filter { b -> b.select("a").sumOf { it.text().length } < b.text().length * 0.5 }
                .map { b -> b.clone().also { c -> c.select("p,div,section,article,td,li,dd,h2,h3,h4,pre,blockquote,table,ul,ol,dl").filter { it !== c }.forEach { it.remove() } }.text().trim() }
                .filter { it.length >= 10 && !NOISE.containsMatchIn(it) }.distinct().joinToString("\n")
        }

        private val DATE = Regex("(20\\d\\d|令和\\s?\\d+)\\s?[年./-]\\s?\\d{1,2}\\s?[月./-]\\s?\\d{1,2}")
        private val NOISE = Regex("All Rights Reserved|Copyright|Adobe|PDFファイル|(>|＞).*(>|＞)", RegexOption.IGNORE_CASE)
        private val INLINE = setOf("span", "b", "strong", "em", "i", "font", "u", "a", "small", "mark", "ruby", "time")
    }
}

/** 先頭から最大 max バイトまで読む（InputStream.readNBytes は Android 13 から）。 */
private fun upTo(i: java.io.InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(16384)
    while (out.size() < max) { val n = i.read(b, 0, minOf(b.size, max - out.size())); if (n < 0) break; out.write(b, 0, n) }
    return out.toByteArray()
}
