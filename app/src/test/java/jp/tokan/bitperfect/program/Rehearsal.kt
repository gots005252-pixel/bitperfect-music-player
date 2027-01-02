package jp.tokan.bitperfect.program

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 番組作りを本番と同じコードで通し、台本を実行ログに出す（REHEARSE=1 のときだけ）。AIは GEMINI_KEY があれば本番と同じもの、なければ手元で動かした小型のGemma。 */
class Rehearsal {
    private class Local : Gemini("", "") {
        override fun ask(prompt: String, schema: String?, readUrls: Boolean): String {
            if (readUrls) return "なし"
            val b = JSONObject().put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt))).put("temperature", 0.8).put("max_tokens", 3000).put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            if (schema != null) b.put("response_format", JSONObject().put("type", "json_schema").put("json_schema", JSONObject().put("schema", JSONObject(schema.replace(Regex("\"type\":\"([A-Z]+)\"")) { "\"type\":\"${it.groupValues[1].lowercase()}\"" }.replace(Regex(",\"propertyOrdering\":\\[[^]]*]"), "")))))
            val t = System.currentTimeMillis()
            val c = URL("http://127.0.0.1:8080/v1/chat/completions").openConnection() as HttpURLConnection
            c.readTimeout = 1_500_000; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(b.toString().toByteArray()) }
            if (c.responseCode != 200) throw GeminiException(c.errorStream.use { String(it.readBytes()) }.take(300))
            val r = JSONObject(c.inputStream.use { String(it.readBytes()) })
            println("R|AI ${(System.currentTimeMillis() - t) / 1000}秒 入力${r.optJSONObject("usage")?.optInt("prompt_tokens")} 出力${r.optJSONObject("usage")?.optInt("completion_tokens")}")
            return r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        }
    }

    @Test fun show() {
        assumeTrue(System.getenv("REHEARSE") == "1")
        fun log(s: String) = s.lines().forEach { println("R|$it") }
        val key = System.getenv("GEMINI_KEY").orEmpty()
        val ai = if (key.isEmpty()) Local() else Gemini(key, "gemini-3.5-flash-lite", ::log, next = "gemma-4-31b-it")
        val pen = if (key.isEmpty()) ai else Gemini(key, "gemma-4-31b-it", ::log, 1.0)
        val web = Web()
        val made = ArrayList<Segment>()
        val st = Studio(web, ai, pen = pen, log = ::log)
        if (key.isNotEmpty()) {
            val sites = listOf("https://www.soumu.go.jp/news.rdf", "https://www.env.go.jp/press/", "https://prtimes.jp/index.rdf", "https://www.fnn.jp/", "https://www.afpbb.com/", "https://www.itmedia.co.jp/news/", "https://www.watch.impress.co.jp/", "https://gigazine.net/")
            val f = File.createTempFile("store", "").also { it.delete() }
            Store(f).crawl(web, sites, 3) {}
            st.make(Store(f).pool(sites, emptySet()).filter { web.allowed(it.url) }, emptyList(), 10) { made += it; log("原稿 ${it.title}\n${it.script}\nメモ ${it.memo.joinToString("／")}") }
        } else made += FIXED // 小型のGemmaは遅いので、原稿まではできているものを使う
        val facts = "1月2日土曜日。飯田市の天気：きょうは雪のちくもり、最高気温2度。あすは晴れ時々くもり、朝の最低気温は氷点下5度"
        val (h, g) = Cast.pick(true, emptyList())
        var all: List<Segment> = made + Segment("天気予報", "飯田市は、きょうは雪、のちくもり。最高気温は2度です。", emptyList(), "", weather = true)
        // 曲紹介：実際の曲名で、知ったかぶりや表記の崩れが出ないかを見る
        val songs = listOf(Slot("夜に駆ける", "YOASOBI", "THE BOOK", 2021, "よく聴いている"), Slot("Don't Know Why", "Norah Jones", "Come Away With Me", 2002), Slot("卒業写真", "荒井由実", "COBALT HOUR", 1975, "好きな曲に入れている"),
            Slot("ワダツミの木", "元ちとせ", "ハイヌミカゼ", 2002), Slot("Shape of You", "Ed Sheeran", "÷", 2017), Slot("サウダージ", "ポルノグラフィティ", "foo?", 2001, "このアプリではまだ聴いていない"))
        if (key.isNotEmpty()) all = st.talks(st.banter(all, facts, h, g), facts, emptyList(), listOf(listOf(h, g)))
        val groups = Show.groups(all, 1)
        val slots = songs.take(groups.size + 1).mapIndexed { i, x -> x.copy(before = if (i == 0) "番組の初めの挨拶" else groups[i - 1].last().let { it.title + if (Studio.grave(it)) "（深刻な話題）" else "" }) }
        st.links(slots, facts, h, g).forEachIndexed { i, t -> log("♪ 直前：${slots[i].before}\n$t") }
        if (key.isEmpty()) return // 小型のGemmaは遅いので、曲紹介だけを試す
        log("==== 台本\n${st.opening}")
        all.forEach { log("■${it.title}\n${it.script}\n${it.comment}") }
        log(st.closing)
        val units = Segment.units(all).mapIndexed { i, u -> Segment.spoken(u, i == 0) }
        log("音声 ${units.size}回")
        val said = units.flatten().flatMap { l -> l.map { it.text } }
        val auto = st.readings(said)
        log("読み " + auto.values.flatMap { it.entries }.map { "${it.key}=${it.value}" }.distinct().joinToString("、"))
        log("==== 読み上げ\n" + said.joinToString("\n") { Yomi.read(it, auto, emptyMap()) })
    }

    private companion object {
        fun n(title: String, script: String, vararg memo: String) = Segment(title, script, emptyList(), "", memo = memo.toList())
        val FIXED = listOf(
            n("箱根駅伝 早稲田が19年ぶり往路優勝", "新春恒例の箱根駅伝は、早稲田大学が19年ぶり14回目の往路優勝を果たしました。トップと1分26秒差の4位でたすきを受けた5区の工藤慎作選手が、残り5キロで中央大学をとらえ、逆転しました。", "工藤選手は4年連続で5区を任された", "2区では鈴木琉胤選手が13人を抜いた", "中央大学の本間颯選手は、史上初の3年連続区間賞", "5区は強い向かい風だった"),
            n("トランプ氏、イラン最高指導者を標的に大規模攻撃", "トランプ米大統領は、イラン最高指導者と革命防衛隊トップを標的とした大規模攻撃があったと説明しました。米国軍は核兵器を除けば最大の破壊力を持つ爆弾を使ったということです。", "最高指導者の生死について、50対50、あるいは70対30かもしれないと述べた", "交渉は望まず、勝利を目的としていると表明した"),
            n("静岡パルコ 最後の初売り", "今月末で閉店する静岡市の静岡パルコで、最後の初売りが始まりました。開店前から1800人以上が並び、予定より20分早く店を開けました。閉店まで、各店のセールや期間限定の店を続けるということです。", "朝6時から並んだ客もいた", "思い出のある店なので雰囲気を味わいに来た、という客がいた", "新しいコートを買いに来た客もいた"),
            n("薬が苦いのはなぜか", "薬の約3分の2には、舌の苦みを感じる部分を刺激する成分が含まれていると、薬学の専門家が解説しました。苦みを完全になくそうとすると薬の効き目が落ちるため、製薬会社は錠剤を膜で包むなどの工夫をしています。", "飲み込んでから溶け始める薬もある", "液体の薬は舌に直接触れるので、イチゴ味やオレンジ味で味をごまかす", "細かい粒を一つずつ包む技術もある"),
            n("北日本・東日本で警報級の大雪の恐れ", "気象庁によりますと、3日にかけて強い冬型の気圧配置となり、北日本と東日本では警報級の大雪となる見込みです。大雪や路面凍結による交通障害に警戒が必要です。", "大雪のピークは3日の朝まで", "4日以後もしばらくは日本海側を中心に雪が続く"),
            n("石投げの世界大会で不正", "スコットランドの島で開かれる水切りの世界大会で、石に細工をした選手2人が失格になっていたことが分かりました。工具で石の形を整えるなどしていたということです。主催者は、選手の名前を公表していません。", "大会が開かれるのは人口60人の島で、何千人もが集まる", "ほかの選手は誰がやったか知っているが、だれも名前を明かさない", "優勝賞品はトロフィーとビールとウイスキー", "選手はよい石を探して各地を旅する"))
    }
}
