package jp.tokan.bitperfect.program

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    @Test fun robots() {
        val r = Web.parseRobots("User-agent: bad\nDisallow: /\n\nUser-agent: *\nDisallow: /private\nAllow: /private/ok\nDisallow: /*.cgi$\n")
        assertTrue(Web.robotsAllow(r, "/news/1.html"))
        assertFalse(Web.robotsAllow(r, "/private/a"))
        assertTrue(Web.robotsAllow(r, "/private/ok/a"))
        assertFalse(Web.robotsAllow(r, "/x/a.cgi"))
        assertFalse(Web.robotsAllow(Web.parseRobots("User-agent: *\nUser-agent: foo\nDisallow: /"), "/"))
    }

    @Test fun feeds() {
        val rdf = Jsoup.parse("""<rdf:RDF xmlns:rdf="r" xmlns:dc="d"><item rdf:about="x"><title>見出し</title><link>http://a.jp/1</link></item></rdf:RDF>""", "", Parser.xmlParser())
        assertTrue(Web.isFeed(rdf))
        assertEquals("https://a.jp/1", Web.parseFeed(rdf, "s").single().url)
        val atom = Jsoup.parse("""<feed><entry><title>T</title><link rel="edit" href="https://a.jp/e"/><link href="https://a.jp/2"/><updated>2001-01-01T00:00:00+09:00</updated></entry><entry><title>N</title><link href="https://a.jp/3"/></entry></feed>""", "", Parser.xmlParser())
        assertEquals(listOf("https://a.jp/3"), Web.parseFeed(atom, "s").map { it.url }) // 古い記事は除く
    }

    @Test fun body() {
        val para = "国土交通省は、新しい道路の計画を発表しました。工事は来年度に始まる予定です。"
        val html = "<body><nav><a href=/>トップページへ戻るリンクです</a></nav><div id=m><h1>題</h1>" + (1..5).joinToString("") { "<p>$it 番、$para</p>" } +
            "</div><ul>" + (1..9).joinToString("") { "<li><a href=/$it>関連するほかの記事の見出しです、$it</a></li>" } + "</ul></body>"
        val t = Web.extract(Jsoup.parse(html, "https://a.jp/")).text
        assertEquals(5, Regex("発表しました").findAll(t).count())
        assertFalse(t.contains("関連する"))
    }

    @Test fun checks() {
        val src = "参加者は１，２００人で、「安全第一」を掲げた。"
        assertEquals(emptyList<String>(), Studio.unsupported("1200人が「安全第一」と話しました。", src))
        assertEquals(listOf("1300", "危険"), Studio.unsupported("1300人が「危険」と話しました。", src))
        assertEquals(listOf("a"), Studio.verifiedFacts("""[{"fact":"a","quote":"参加者は1,200人"},{"fact":"b","quote":"参加者は9,999人"}]""", src))
    }

    @Test fun audio() {
        fun res(b: ByteArray) = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/wav","data":"${java.util.Base64.getEncoder().encodeToString(b)}"}}]}}]}"""
        val pcm = ByteArray(2000)
        val wav = Gemini.wavOf(res(pcm))
        assertEquals(2044, wav.size)
        assertArrayEquals(wav, Gemini.wavOf(res(wav))) // WAVで届いたらそのまま
        assertThrows(java.io.IOException::class.java) { Gemini.wavOf("""{"candidates":[{"finishReason":"OTHER"}]}""") }
    }

    @Test fun weather() {
        val fc = org.json.JSONArray(javaClass.getResource("/forecast_200000.json")!!.readText())
        val st = org.json.JSONArray("""[{"class10":"200030","amedas":["48767"]}]""")
        val p = Place("飯田市", "南部", "長野県", "200030", "200000")
        val f = Weather.describe(fc, st, p, java.time.LocalDate.of(2026, 12, 31))
        println(f); println(Weather.plain(f, p))
        assertTrue(f.contains("1月1日（金曜日・あす）：くもり朝から昼過ぎ雪か雨、降水確率は最大50パーセント、朝の最低気温3度、日中の最高気温5度"))
        assertTrue(f.contains("週間予報（中部・南部、気温は松本）"))
        assertTrue(f.contains("1月3日（日曜日）：くもり一時雪、降水確率60パーセント、最低氷点下4度、最高2度"))
        assertTrue(Weather.describe(fc, null, p.copy(area = "北部", class10 = "200010"), java.time.LocalDate.of(2026, 12, 31)).contains("1月2日（土曜日・あさって）：雪、降水確率90パーセント"))
        assertEquals(emptyList<String>(), Studio.unsupported(Weather.plain(f, p), f))
        assertEquals(p, Place.from(p.json().toString()))
    }

    @Test fun units() {
        fun s(t: String, w: Boolean = false) = Segment(t, t, emptyList(), "", w)
        val u = Segment.units(listOf(s("1"), s("2"), s("3"), s("天", true)))
        assertEquals(listOf(listOf("1", "2", "3", "天")), u.map { x -> x.map { it.title } })
        assertEquals(listOf(listOf(Line(null, "1")), listOf(Line(null, "次のニュースです。2"))), Segment.spoken(u[0], true).take(2))
        assertTrue(Segment.spoken(u[0], false)[3][0].text.startsWith("続いて、天気予報です。"))
        assertTrue(Segment.spoken(u[0], false)[0][0].text.endsWith("。1") && Segment.spoken(u[0], false)[0][0].text.contains("ニュース"))
        fun n(t: String, who: String) = Segment(t, "あ".repeat(390), emptyList(), "", comment = "$who：はい。")
        assertEquals(listOf(3, 1), Segment.units(List(4) { n("$it", "スズ") }).map { it.size }) // 長さで分ける
        assertEquals(listOf(1, 1), Segment.units(listOf(Segment("a", "スズ：あ。\nテツ：い。", emptyList(), "", talk = true), Segment("b", "イト：う。", emptyList(), "", talk = true))).map { it.size }) // 声は二人まで
    }

    private fun lines(vararg l: String) = l.joinToString(",", "[", "]") { """{"who":"${it.substringBefore('：')}","text":"${it.substringAfter('：')}"}""" }

    @Test fun banter() {
        val asked = ArrayList<String>()
        val good = lines("サク：県が<cough>夜中も雪をかくんですか。<chuckle>", "カナメ：（笑いながら）", "カナメ：来月からです。", "カナメ：（間）山沿いだけですが。", "サク：夜型の人、募集してそう。")
        val ai = object : Gemini("", "") {
            override fun ask(prompt: String, schema: String?, readUrls: Boolean): String {
                if (prompt.contains("審査")) return if (prompt.contains("交渉の窓口")) """[{"id":1,"why":"話が飛ぶ","ng":true}]""" else "[]"
                asked += prompt
                return if (asked.size == 1) """[{"id":0,"lines":$good},{"id":1,"lines":${lines("カナメ：長野県では三日にかけて大雪となる見込みです。", "サク：気象庁は警戒を呼びかけています。")}},
                        {"id":2,"lines":${lines("サク：参加者は500人ですか。", "カナメ：多いですね、ずいぶんと。")}},{"id":3,"lines":${lines("カナメ：上空の寒気が強いので、当分は冷え込むと見ておいたほうがよさそうです。")}},
                        {"id":-1,"lines":${lines("カナメ：進行のカナメです。きょうも時間どおりに参ります。", "サク：相方のサクです。もう二秒遅れてます。")}}]"""
                    else if (asked.size == 3) """[{"id":1,"lines":${lines("サク：上空の寒気が居座ると、うちは布団から出られません。", "カナメ：夜間の除雪の音で、目が覚めそうですね。")}}]"""
                    else """[{"id":1,"lines":${lines("サク：来月から夜間の除雪が増えるんですね。", "カナメ：交渉の窓口がないんです。")}},{"id":2,"lines":${lines("サク：700人ですか。", "カナメ：違います、だいぶ違いますよ。")}}]"""
            }
        }
        val news = List(4) { Segment("$it", "気象庁によりますと、長野県では三日にかけて大雪となる見込みです。気象庁は警戒を呼びかけています。", emptyList(), "", memo = listOf("県は来月から夜間の除雪を増やす", "上空に強い寒気が入り込んでいる")) }
        val st = Studio(Web(), ai) {}
        val r = st.banter(news + Segment("天", "天", emptyList(), "", true), "1月1日", Cast.KANAME, Cast.SAKU)
        assertEquals("サク：県が夜中も雪をかくんですか。<chuckle>\nカナメ：来月からです。山沿いだけですが。\nサク：夜型の人、募集してそう。", r[0].comment) // 知らない指定は除き、同じ人の発言はつなぐ
        assertTrue(r[1].comment.startsWith("サク：上空の寒気が居座る")) // 審査で落ちたものは書き直す
        assertEquals(listOf("", "", ""), r.drop(2).map { it.comment }) // 素材にない数字、一人だけの発言は使わない
        assertTrue(st.opening.startsWith("カナメ：進行のカナメ") && st.closing.isEmpty())
        assertEquals(3, asked.size)
        assertTrue(asked[2].contains("編集長の指摘：話が飛ぶ"))
        assertTrue(!asked[1].contains("【id 0】") && asked[1].contains("原稿の繰り返し") && asked[1].contains("一人しか話していない"))
        assertEquals(r[0], Segment.from(r[0].json()))
        val said = Segment.spoken(listOf(r[0].copy(script = "きょうのニュースです。\nカナメ：どうも。\n最初のニュースです。" + r[0].script)), true)[0]
        assertEquals(listOf(false, true, false, true, true, true), said.map { it.chat })
        assertEquals(listOf(false, false, false, true, false, true), said.map { it.who == Cast.SAKU })
        assertTrue(said.none { it.text.contains("：") })
    }

    /** 上位のモデルが上限に達したら、いつものモデルで書く。 */
    @Test fun penFallsBack() {
        var n = 0
        val pen = object : Gemini("", "") { override fun ask(prompt: String, schema: String?, readUrls: Boolean): String { n++; throw GeminiException("上限") } }
        val ai = object : Gemini("", "") { override fun ask(prompt: String, schema: String?, readUrls: Boolean) = """[{"s":0,"word":"飯田市","kana":"いいだし"}]""" }
        val s = Studio(Web(), ai, pen = pen) {}
        repeat(2) { assertEquals(mapOf("飯田市です。" to mapOf("飯田市" to "いいだし")), s.readings(listOf("飯田市です。"))) }
        assertEquals(1, n)
        val broken = object : Gemini("", "") { override fun ask(prompt: String, schema: String?, readUrls: Boolean) = "考えました。[" }
        assertEquals(1, Studio(Web(), ai, pen = broken) {}.readings(listOf("飯田市です。")).size)
    }

    @Test fun talks() {
        val ai = object : Gemini("", "") {
            override fun ask(prompt: String, schema: String?, readUrls: Boolean) = if (prompt.contains("審査")) "[]" else """[{"m":-1,"title":"湯気の楽しみ","lines":${lines("イト：外は冷えますね。こんな日は、台所の湯気がごちそうに思えませんか。", "ゲンゾウ：湯気でおなかがふくれたら、楽でいいですね。", "イト：ふたを開けた瞬間がいちばんです。香りを運びますから。", "ゲンゾウ：じゃあ、ふたを開ける係をやります。", "イト：いちばんいい所だけ取るんですね。次のニュースです。")}}]"""
        }
        val news = (1..5).map { Segment("$it", "原稿$it", emptyList(), "") }
        val r = Studio(Web(), ai) {}.talks(news + Segment("天", "天", emptyList(), "", true), "1月1日", emptyList(), listOf(listOf(Cast.ITO, Cast.GENZO)))
        assertEquals(listOf("1", "2", "3", "4", "湯気の楽しみ", "5", "天"), r.map { it.title })
        assertEquals(listOf(false, true, false, true, false), Segment.spoken(listOf(r[4]), false)[0].map { it.who == Cast.GENZO })
        assertTrue(Segment.spoken(listOf(r[4]), false)[0].none { it.text.contains("：") || !it.chat })
        val one = Studio(Web(), ai) {}.talks(news, "1月1日", emptyList(), listOf(listOf(Cast.ITO)))[4]
        assertTrue(Segment.spoken(listOf(one), false)[0].all { it.who == Cast.ITO })
    }

    @Test fun readings() {
        val t = listOf("長野県の飯田市では、大荒れの天気です。", "本年は日本年金機構の人気が出ました。", "本年はここまで。")
        val y = Studio.yomi("""[{"s":0,"word":"飯田市","kana":"いいだし"},{"s":0,"word":"大荒れ","kana":"おおあれ"},{"s":0,"word":"長野県","kana":"nagano"},
            {"s":0,"word":"伊那市","kana":"いなし"},{"s":0,"word":"天気です","kana":"てんき"},{"s":1,"word":"人気","kana":"いちじつ"},{"s":9,"word":"本年","kana":"ほんねん"},{"s":2,"word":"本年","kana":"ほんねん"}]""", t)
        assertEquals(mapOf(t[0] to setOf("飯田市", "大荒れ"), t[2] to setOf("本年")), y.mapValues { it.value.keys }) // かな以外の読み、文にない語、送りがなの欠けた読みは採らない
        assertEquals(y, Yomi.load(Yomi.save(y)))
        assertEquals("長野県のはんだ市では、おおあれの天気です。本年は日本年金機構の人気が出ました。ほんねんはここまで。", Yomi.read(t.joinToString(""), y, Studio.dictionary("飯田=はんだ\n書きかけ")))
        assertEquals("そのまま", Yomi.read("そのまま", emptyMap(), emptyMap()))
    }

    /** 曲から曲までを1回で読ませ、曲の後は曲名を受けてからニュースに戻る。 */
    @Test fun show() {
        fun n(t: String) = Segment(t, "原稿$t", emptyList(), "")
        val talk = Segment("雑", "スズ：はい。", emptyList(), "", talk = true); val sky = Segment("天", "晴れ", emptyList(), "", weather = true)
        val g = Show.groups(listOf(n("1"), n("2"), n("3"), n("4"), talk, n("5"), sky), 2)
        assertEquals(listOf("1 2", "3 4 雑", "5 天"), g.map { x -> x.joinToString(" ") { it.title } })
        val open = Segment("開", "こんにちは。", emptyList(), "", talk = true)
        val songs = List(4) { Slot("曲$it", "歌手$it") to Segment("♪$it", "スズ：歌手${it}で、曲${it}。", emptyList(), "", track = "{}") }
        val all = Show.weave(listOf(listOf(open)) + g, songs) { Cast.SUZU }
        assertEquals("開 ♪0 1 2 ♪1 3 4 雑 ♪2 5 天 ♪3", all.joinToString(" ") { it.title })
        val u = Segment.units(all)
        assertEquals(listOf(2, 3, 4, 3), u.map { it.size })
        val said = Segment.spoken(u[1], false)
        assertEquals("歌手0の、曲0でした。", said[0][0].text); assertTrue(said[0][0].chat && !said[0][1].chat && said[0][1].text.contains("ニュース"))
        assertEquals("次のニュースです。原稿2", said[1].single().text)
        assertEquals(listOf(Line(Cast.SUZU, "歌手1で、曲1。", true)), said[2])
        assertEquals(all, all.map { Segment.from(it.json()) })
        assertEquals("♪0 1 2 3", Show.weave(Show.groups(listOf(n("1"), n("2"), n("3")), 2), emptyList()) { Cast.SUZU }.joinToString(" ", "♪0 ") { it.title }) // 曲がなければニュースだけ
        assertEquals("Let It Be", Show.spoken("Let It Be (Remastered 2009)")); assertEquals("Yesterday", Show.spoken("Yesterday - 2009 Remaster")); assertEquals("(Untitled)", Show.spoken("(Untitled)"))
    }

    /** 曲紹介は、歌手名と曲名で終わらないもの、知ったかぶりを落とし、だめなら定型文にする。 */
    @Test fun links() {
        val s = Slot("坂道 2", "山田 海", year = 1998)
        fun why(vararg l: String) = Studio.badLink(l.toList(), s, "1月2日。最低氷点下5度", true)
        assertEquals(null, why("夕方の5度は、手袋がないとつらいですね。", "ポケットに手を入れて帰りましょう。山田海で、坂道2。"))
        assertTrue(why("山田 海の、坂道 2です。", "ポケットに手を入れて帰りましょう。")!!.contains("最後の一言"))
        assertTrue(why("寒いですね。", "1997年の大晦日を思い出します。山田 海で、坂道 2。")!!.contains("1997"))
        assertTrue(why("寒いですね、外は。", "当時の大ヒットです。山田 海で、坂道 2。")!!.contains("根拠のない"))
        assertTrue(why("不安な時は、呼吸を整える時間も要ります。", "山田 海で、坂道 2。")!!.contains("気分"))
        val ai = object : Gemini("", "") {
            override fun ask(prompt: String, schema: String?, readUrls: Boolean) = if (prompt.contains("審査")) "[]" else
                """[{"id":0,"lines":${lines("スズ：夕方は、手袋がないとつらいですね。", "サク：ポケットに手を入れて帰りましょう。山田 海で、坂道 2。")}},{"id":1,"lines":${lines("スズ：冷えますね。", "サク：名曲をどうぞ。")}}]"""
        }
        val r = Studio(Web(), ai) {}.links(listOf(s, s.copy(title = "夜道"), s.copy(calm = true)), "1月2日", Cast.SUZU, Cast.SAKU)
        assertEquals("スズ：続いては、この曲です。山田 海で、坂道 2。", r[2]) // 深刻なニュースの後は、世間話をしない
        assertTrue(r[0].endsWith("サク：ポケットに手を入れて帰りましょう。山田 海で、坂道 2。"))
        assertEquals("スズ：それでは、音楽をどうぞ。山田 海で、夜道。", r[1])
        val down = object : Gemini("", "") { override fun ask(prompt: String, schema: String?, readUrls: Boolean): String = throw GeminiException("上限") }
        assertEquals(1, Studio(Web(), down) {}.links(listOf(s), "", Cast.SUZU, null).size)
    }

    private fun tone(sec: Double, amp: Double, rate: Int, hz: Double = 440.0) = ShortArray((sec * rate).toInt()) { (amp * 32767 * kotlin.math.sin(2 * Math.PI * hz * it / rate)).toInt().toShort() }

    /** 語りの大きさをそろえ、短い音楽の間はBGMを止める。 */
    @Test fun mix() {
        val up = Wav.read(Wav.of(ByteArray(48000).also { b -> tone(1.0, .5, 24000).forEachIndexed { i, v -> b[i * 2] = v.toByte(); b[i * 2 + 1] = (v.toInt() shr 8).toByte() } }, 24000))
        assertEquals(48000, up.frames)
        val want = tone(1.0, .5, 48000)
        assertTrue((1000 until 47000).all { kotlin.math.abs(up.data[it] - want[it]) < 60 }) // 補間の誤差は -54dB 以下
        fun music(hz: Double, sec: Double) = Pcm(tone(sec, .3, 48000, hz).let { t -> ShortArray(t.size * 2) { t[it / 2] } }, 2)
        val tunes = mapOf(Tune.OPEN to music(300.0, 3.0), Tune.STING to music(200.0, 2.0), Tune.BED_NEWS to music(1000.0, 1.5), Tune.BED_TALK to music(1500.0, 1.5))
        val quiet = Pcm(tone(4.0, .03, 48000), 1)
        val p = Mix.plan(listOf(Part(quiet, Kind.TALK), Part(quiet, Kind.NEWS), Part(quiet, Kind.LINK)), { tunes[it] }, true, false, true, -19.0)
        assertEquals(3, p.starts.size)
        assertEquals(listOf(2400L, 7800L, 12500L), p.starts)
        val out = java.io.ByteArrayOutputStream(); Mix.render(p) { b, n -> out.write(b, 0, n) }
        assertEquals(p.frames * 4, out.size().toLong())
        val bb = java.nio.ByteBuffer.wrap(out.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun power(ms: Long, hz: Double): Double { val from = (ms * 48).toInt(); var re = 0.0; var im = 0.0 // その高さの音の大きさ（dBFS、実効値）
            for (i in 0 until 9600) { val x = bb.getShort((from + i) * 4) / 32768.0; re += x * kotlin.math.cos(2 * Math.PI * hz * i / 48000); im += x * kotlin.math.sin(2 * Math.PI * hz * i / 48000) }
            return 10 * kotlin.math.log10((re * re + im * im) * 2 / 9600 / 9600 + 1e-12) }
        assertEquals(-18.0, power(4000, 440.0), .5)   // 小さく録れた語りも同じ大きさに（上限 +18dB の内側）
        assertEquals(-37.0, power(4000, 1500.0), 1.0) // 雑談のBGMは語りの19dB下
        assertEquals(-37.0, power(9000, 1000.0), 1.0) // ニュースでは曲が替わる
        assertTrue(power(9000, 1500.0) < -60)
        assertEquals(-19.0, power(7000, 200.0), 1.0)  // ニュースの前の短い音楽
        assertEquals(-37.0, power(14000, 1500.0), 1.0) // 曲紹介は雑談のBGM
    }

    /** 予備は番組の後に回し、分けて読む。出演者は男女一人ずつで、前回の顔ぶれを避ける。 */
    @Test fun stockAndCast() {
        val main = List(3) { Segment("$it", "$it", emptyList(), "") }
        val stock = List(5) { Segment("予$it", (if (it == 0) Segment.STOCK_INTRO + "\n" else "") + "予$it", emptyList(), "", stock = true) }
        val u = Segment.units(main + stock)
        assertEquals(listOf(3, 5), u.map { it.size })
        assertEquals(Segment.STOCK_INTRO + "予0", Segment.spoken(u[1], false)[0].single().text)
        assertEquals("次のニュースです。予1", Segment.spoken(u[1], false)[1].single().text)
        assertTrue(Segment.from(stock[0].json()).stock)
        repeat(50) {
            val (h, g) = Cast.pick(true, listOf(Cast.KANAME, Cast.SAKU))
            assertTrue(h.female && !g.female && h != Cast.KANAME && g != Cast.SAKU)
        }
        assertEquals(8, Cast.entries.map { it.voice }.distinct().size)
    }

    /** 2027-01-01の実機で、AIが間違えた読みを含む。 */
    @Test fun numbers() {
        fun eq(kana: String, text: String) = assertEquals(kana, Yomi.read(text, emptyMap(), emptyMap()))
        eq("にせんにじゅうななねんいちがつよっか", "二〇二七年一月四日")
        eq("令和くねん、いちがつついたち、じゅういちがつついたち、はつか、にじゅうよっか、じゅうにがつにじゅうくにち", "令和9年、1月1日、11月1日、20日、２４日、十二月二十九日")
        eq("ひとり、ふたり、じゅうよにん、さんまんごせんにん、いってんにまん人", "1人、2人、14人、3万5000人、1.2万人")
        eq("いっぽん、さんぼん、ろっぽん、にじゅっぷん、さんぷん、さんぶんの1、れいじ、しちじ", "1本、3本、6本、20分、3分、3分の1、0時、7時")
        eq("いっかげつ、さんがい、はちじゅっけん、はたち、ふたつ、じゅうにたい7", "1か月、3階、80件、20歳、2つ、12対7")
        eq("くもり、のち晴れ。くもりのち雨。みっかご。そのご。終わったあと。今年後半。午後。あすから。明日香村。大雪山。", "くもり、のち晴れ。くもり後雨。3日後。その後。終わった後。今年後半。午後。明日から。明日香村。大雪山。")
        // 決められないもの、紛れるものには触らない
        "1日、三日月、四日市市、三重県、十分、数十人、GPT4、Grok 5、5G、10:30、300円、2兆5000億円".let { eq(it, it) }
    }

    /** 通信が切れている間は話題を使い切らず、戻ったら続け、戻らなければ止める。 */
    @Test fun offline() {
        val ai = object : Gemini("", "") {
            override fun ask(prompt: String, schema: String?, readUrls: Boolean) = """[{"title":"甲社","genre":"社会","ids":[0]},{"title":"乙社","genre":"経済","ids":[1]}]"""
        }
        val items = listOf("a" to "甲社", "b" to "乙社").map { (it, t) -> Item(t, "https://$it.invalid/1", "https://$it.invalid/") }
        fun run(net: () -> Boolean) = ArrayList<String>().also { l -> runCatching { Studio(Web(), ai, net, 1) { l += it }.make(items, emptyList(), 2) {} }.onFailure { l += it.message!! } }
        var n = 0
        val back = run { ++n > 3 }
        assertEquals(3, back.count { it.startsWith("通信が切れました") })
        assertEquals(2, back.count { it.startsWith("飛ばしました") && it.contains("invalid 通信エラー（UnknownHostException）") })
        val dead = run { false }
        assertEquals(0, dead.count { it.startsWith("飛ばしました") })
        assertEquals("通信が切れたため、ニュースは途中までです", dead.last())
    }

    @Test fun split() {
        // 声の代わりの音と無音を並べる（秒。負の値が無音）
        fun wav(vararg sec: Double): ByteArray {
            val b = java.io.ByteArrayOutputStream()
            for (s in sec) repeat((kotlin.math.abs(s) * 24000).toInt()) { i -> val v = if (s < 0) 20 else (8000 * kotlin.math.sin(i * .1)).toInt(); b.write(v and 255); b.write(v shr 8) }
            return Wav.of(b.toByteArray(), 24000)
        }
        fun sec(b: ByteArray) = (b.size - 44) / 48000.0
        val p = Wav.split(wav(5.0, -.4, 6.0, -1.2, 7.0, -.5, 5.0, -1.3, 6.0), listOf(114, 125, 60))!!
        assertEquals(listOf(11.6, 12.9, 6.2), p.map { Math.round(sec(it) * 10) / 10.0 })
        assertEquals(null, Wav.split(wav(5.0, -.4, 6.0, -.4, 7.0), listOf(1, 1))) // 短い無音しかない
        assertEquals(null, Wav.split(wav(9.0, -1.0, 1.0, -1.0, 9.0), listOf(1, 1))) // どちらか決められない
        assertEquals(1, Wav.split(wav(3.0), listOf(9))!!.size)
    }

    @Test fun aiRobots() {
        val t = "User-agent: *\nDisallow: /x\n\nUser-agent: GPTBot\nUser-agent: Google-Extended\nDisallow: /\n\nUser-agent: CCBot\nAllow: /"
        assertFalse(Web.robotsAllow(Web.parseRobots(t, "google-extended"), "/news"))
        assertTrue(Web.robotsAllow(Web.parseRobots(t, "ccbot"), "/news"))
        assertTrue(Web.robotsAllow(Web.parseRobots(t, "claudebot"), "/news"))
        assertTrue(Web.robotsAllow(Web.parseRobots(t), "/news"))
    }

    @Test fun articleLinks() {
        fun i(u: String) = Item("t", "https://a.jp/$u", "s")
        val news = (1..6).map { i("articles/-/${98760 + it}") }
        assertEquals(news, Web.articleLinks(listOf(i("about"), i("help/2024")) + news))
        assertEquals(2, Web.articleLinks(listOf(i("about"), news[0])).size)
    }

    @Test fun balance() {
        fun t(n: Int, g: String, s: String) = Topic("$n", g, listOf(Item("", "", s)))
        val rest = (1..8).map { t(it, "経済", "a") } + t(9, "国際", "b") + t(10, "社会", "b")
        val made = ArrayList<Topic>(); val r = rest.toMutableList()
        while (made.size < 8) Studio.next(r, made, 8, 4).let { r -= it; made += it }
        assertEquals(listOf("1", "2", "9", "10", "3", "4", "5", "6"), made.map { it.title })
        assertEquals("国際", Studio.topics("""[{"title":"郵便料金の値上げ","genre":"国際","ids":[0,5]},{"title":"y","genre":"社会","ids":[9]},{"title":"首相が大納会に出席","genre":"社会","ids":[0]}]""", // 題名と違う記事は外す
            listOf(Item("郵便料金、10月から値上げへ", "", "a"))).single().genre)
    }

    /** リハーサルで小型のGemmaが書いた悪い会話を落とし、よい会話は通す。 */
    @Test fun talkQuality() {
        fun bad(s: Segment, vararg l: String) = l.map { Cast.KANAME to it }.let { Studio.flaw(it, true, 20..300) } ?: Studio.weak(l.toList(), s)
        val ekiden = Segment("箱根駅伝 早稲田が19年ぶり往路優勝", "新春恒例の箱根駅伝は、早稲田大学が19年ぶり14回目の往路優勝を果たしました。5区の工藤慎作選手が、残り5キロで中央大学をとらえ、逆転しました。", emptyList(), "", memo = listOf("工藤選手は4年連続で5区を任された", "5区は強い向かい風だった"))
        val parco = Segment("静岡パルコ 最後の初売り", "今月末で閉店する静岡市の静岡パルコで、最後の初売りが始まりました。開店前から1800人以上が並びました。", emptyList(), "", memo = listOf("朝6時から並んだ客もいた", "新しいコートを買いに来た客もいた"))
        val drug = Segment("薬が苦いのはなぜか", "苦みを完全になくそうとすると薬の効き目が落ちるため、製薬会社は錠剤を膜で包むなどの工夫をしています。", emptyList(), "", memo = listOf("液体の薬は舌に直接触れるので、イチゴ味やオレンジ味で味をごまかす"))
        assertTrue(bad(ekiden, "早稲田大学が箱根駅伝で往路優勝したのですね。", "そういえば、工藤選手は4年連続で5区を走られたそうですよ。")!!.contains("言い直し"))
        assertTrue(bad(parco, "静岡パルコの最後の初売り、すごい賑わいだったのですね。", "朝6時から並んでいらっしゃった方もいらっしゃったと聞きました。") != null)
        assertTrue(bad(drug, "薬の苦みについての解説は、不思議に感じます。", "イチゴ味などでごまかされている場合もあるそうですよ。") != null)
        assertEquals("取材メモの新しい事実が入っていない", bad(ekiden, "追いかける展開は、見ているこちらも息が詰まりますね。", "うちも、お餅を持ったまま見ていました。"))
        assertEquals(null, bad(ekiden, "追いかける展開は、見ているこちらも息が詰まりますね。", "5区は向かい風が強かったそうです。うちの洗濯物も飛びそうな風でした。"))
        assertEquals(null, bad(parco, "お正月に寄っていた店が、なくなるのは寂しいですね。", "朝6時から並んだ人もいたそうですよ。", "私なら、まず温かい飲み物を買いに行きます。"))
        assertEquals(null, bad(drug, "粉薬を水で流し込むとき、うちは全員、変な顔になります。", "液体の薬は、イチゴ味やオレンジ味にしてあるそうです。", "舌に直接触れるから、味をごまかすんですね。"))
        fun grave(t: String) = Studio.grave(Segment(t, "", emptyList(), ""))
        assertTrue(grave("米軍がイランを攻撃") && grave("雪崩で3人死亡") && !grave("Googleにサイバー攻撃") && !grave("大雪で62便が欠航"))
    }

    /** 放送済みに近い話題は後に回す。Gemmaが番号を振り直しても、別のニュースに付けない。 */
    @Test fun orderAndNumbers() {
        val ai = object : Gemini("", "") {
            override fun ask(prompt: String, schema: String?, readUrls: Boolean) = if (prompt.contains("審査")) "[]" else if (prompt.contains("編集長")) """[{"title":"郵便料金の値上げ","genre":"経済","ids":[0]},{"title":"大根の無人販売","genre":"経済","ids":[1]}]"""
                else "[" + Regex("【id (-?\\d+)】").findAll(prompt).toList().mapIndexed { n, m -> """{"id":$n,"lines":${lines("スズ：これは${"甲乙丙丁戊己庚辛"[m.groupValues[1].toInt() + 2]}の棚に置く物なんです。", "テツ：棚が足りないと、床に積むことになりますね。")}}""" }.joinToString(",") + "]"
        }
        val st = Studio(Web(), ai) {}
        st.make(listOf(Item("郵便料金を値上げ", "", "a"), Item("大根を無人販売", "b", "b")), listOf("郵便料金 10月から値上げ"), 0) {}
        assertEquals(listOf("大根の無人販売", "郵便料金の値上げ"), st.spare.map { it.title })
        val r = st.banter(List(5) { Segment("$it", "原稿", emptyList(), "") }, "", Cast.SUZU, Cast.TETSU)
        assertEquals("丙丁戊己庚", r.map { it.comment[6] }.joinToString("")) // 7件を6件と1件に分けて頼む
        assertTrue(st.opening.contains("乙の棚") && st.closing.contains("甲の棚"))
    }

    private val now = java.time.Instant.parse("2027-01-10T00:00:00Z")
    private fun ago(d: Long) = now.minusSeconds(d * 86400)
    private fun tmp() = java.io.File.createTempFile("store", "").also { it.delete(); it.deleteOnExit() }

    @Test fun storeKeepsSevenDays() {
        val f = tmp()
        val s = Store(f)
        s.put(listOf(Item("古い見出し", "https://a.jp/1", "a"), Item("消えた見出し", "https://a.jp/2", "a")), ago(8))
        s.put(listOf(Item("古い見出し", "https://a.jp/1", "a"), Item("新しい見出し", "https://a.jp/3", "a", desc = "冒頭"), Item("放送済み", "https://b.jp/4", "b"), Item("解除したサイト", "https://c.jp/5", "c")), now)
        s.save(now)
        val r = Store(f) // 読み直しても同じ
        assertEquals(listOf("z"), r.missing(listOf("a", "z")))
        assertEquals(4, r.count()) // 一覧から消えて7日たった記事だけ消える
        val p = r.pool(listOf("a", "b"), setOf("https://b.jp/4"), now = now)
        assertEquals(listOf("https://a.jp/3"), p.map { it.url }) // 一覧に残る8日前の記事は新着に戻らない
        assertEquals("冒頭", p[0].desc)
    }

    @Test fun poolIsFair() {
        val s = Store(tmp())
        s.put((1..50).map { Item("多い$it", "https://a.jp/$it", "a", ago(0).minusSeconds(it.toLong())) } + Item("少ない", "https://b.jp/1", "b", ago(3)), now)
        assertEquals(listOf("多い1", "少ない", "多い2"), s.pool(listOf("a", "b"), emptySet(), 3, now).map { it.title })
    }

    @Test fun commonIntroIsDropped() {
        val s = Store(tmp())
        s.put(listOf(Item("一", "https://a.jp/1", "a", desc = "番組の紹介"), Item("二", "https://a.jp/2", "a", desc = "番組の紹介"), Item("三", "https://a.jp/3", "a", desc = "記事の冒頭")), now)
        assertEquals(listOf("", "", "記事の冒頭"), s.pool(listOf("a"), emptySet(), now = now).map { it.desc })
    }

    @Test fun coverage() {
        val all = listOf("長野県南部で震度5弱の地震、津波の心配なし" to "a", "長野県で震度5弱　津波の心配はありません" to "b", "震度5弱の地震 長野・飯田市で観測" to "c",
            "長野県の観光客数が過去最多に" to "d", "日銀が政策金利を据え置き" to "e", "日銀、政策金利の据え置きを決定" to "a", "新型スマートフォンを来月発売" to "f", "令和8年度の補正予算案を閣議決定" to "g")
            .mapIndexed { i, (t, h) -> Item(t, "https://$h.jp/$i", h) }
        assertEquals(listOf(2, 1, 1, 0, 1, 1, 0, 0), Store.withCoverage(all, all).map { it.others })
    }

    @Test fun selection() {
        val p = Studio.selectPrompt(listOf(Item("見出し", "https://a.jp/1", "a", ago(2), "冒頭の文", 3), Item("今日", "https://b.jp/1", "b", now)), 5, now)
        assertTrue(p.contains("0 [a.jp・他3サイト・2日前] 見出し｜冒頭の文\n1 [b.jp] 今日"))
    }
}
