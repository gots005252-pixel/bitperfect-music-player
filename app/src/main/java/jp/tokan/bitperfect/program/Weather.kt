package jp.tokan.bitperfect.program

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 予報を引くための場所。muni=市区町村名、area=気象庁の一次細分区域（例：長野県の南部）。 */
data class Place(val muni: String, val area: String, val pref: String, val class10: String, val office: String) {
    fun json() = JSONObject().put("muni", muni).put("area", area).put("pref", pref).put("class10", class10).put("office", office)
    companion object {
        fun from(s: String) = JSONObject(s).run { Place(getString("muni"), getString("area"), getString("pref"), getString("class10"), getString("office")) }
    }
}

/** 気象庁の予報データ（気象庁ホームページ）を場所から引き、読み上げ用の事実に直す。Android非依存。 */
class Weather(private val web: Web) {

    /** 緯度経度→市区町村（国土地理院）→予報区。送る座標は約1km単位に丸める。 */
    fun place(lat: Double, lon: Double): Place {
        val q = "lat=%.2f&lon=%.2f".format(java.util.Locale.ROOT, lat, lon)
        val muni = JSONObject(web.json("https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress?$q"))
            .optJSONObject("results")?.optString("muniCd").orEmpty()
        if (muni.isEmpty()) throw IOException("現在地の市区町村が分かりません（国内の陸上ではない可能性）")
        return resolve(JSONObject(web.json("$JMA/common/const/area.json")), muni.padStart(5, '0'))
    }

    fun facts(p: Place, today: LocalDate = LocalDate.now(ZoneId.of("Asia/Tokyo"))): String {
        val office = OFFICE[p.office] ?: p.office
        val fc = JSONArray(web.json("$JMA/forecast/data/forecast/$office.json"))
        val stations = JSONObject(web.json("$JMA/forecast/const/forecast_area.json"))
        return describe(fc, stations.optJSONArray(office), p, today)
    }

    companion object {
        private const val JMA = "https://www.jma.go.jp/bosai"
        const val SOURCE = "https://www.jma.go.jp/bosai/forecast/"
        // 予報が隣の気象台のファイルに含まれる地域（十勝、奄美）
        private val OFFICE = mapOf("014030" to "014100", "460040" to "460100")

        fun resolve(area: JSONObject, muni: String): Place {
            val c20 = area.getJSONObject("class20s")
            // 政令市の区は市の番号に丸める（例：14104→14100）。1市が複数に分かれる場合は先頭を使う
            val code = listOf(muni, muni.take(4) + "0", muni.take(3) + "00").firstNotNullOfOrNull { m -> c20.keys().asSequence().filter { it.startsWith(m) }.minOrNull() }
                ?: throw IOException("予報区が見つかりません（$muni）")
            val m = c20.getJSONObject(code)
            val c10 = area.getJSONObject("class15s").getJSONObject(m.getString("parent")).getString("parent")
            val a = area.getJSONObject("class10s").getJSONObject(c10)
            val office = a.getString("parent")
            return Place(m.getString("name"), a.getString("name"), area.getJSONObject("offices").getJSONObject(office).getString("name"), c10, office)
        }

        private fun JSONArray.objs() = (0 until length()).map { getJSONObject(it) }
        private fun JSONArray.strs() = (0 until length()).map { optString(it) }
        private fun JSONObject.code() = getJSONObject("area").getString("code")
        private fun JSONObject.times() = getJSONArray("timeDefines").strs().map { OffsetDateTime.parse(it) }
        /** 天気の「後」は「のち」と読む。「午後」「その後」は除く。 */
        private fun String.nochi() = replace(Regex("(?<![午の今])後"), "のち")
        private fun deg(s: String) = if (s.startsWith("-")) "氷点下${s.drop(1)}度" else "${s}度"

        fun describe(fc: JSONArray, stations: JSONArray?, p: Place, today: LocalDate): String {
            fun day(d: LocalDate) = "${d.monthValue}月${d.dayOfMonth}日（${"月火水木金土日"[d.dayOfWeek.value - 1]}曜日${when (ChronoUnit.DAYS.between(today, d)) { 0L -> "・きょう"; 1L -> "・あす"; 2L -> "・あさって"; else -> "" }}）"
            val out = StringBuilder("地域：${p.pref}${if (p.area == p.pref) "" else "の${p.area}"}（${p.muni}を含む）\n")
            val short = fc.getJSONObject(0)
            val ts = short.getJSONArray("timeSeries").objs()
            val reported = OffsetDateTime.parse(short.getString("reportDatetime"))
            if (ChronoUnit.DAYS.between(reported.toLocalDate(), today) > 1) throw IOException("天気予報が更新されていません")
            fun area(t: JSONObject) = t.getJSONArray("areas").objs().let { l -> l.find { it.code() == p.class10 } ?: l.first() }
            val pops = ts.getOrNull(1)?.let { t -> t.times().zip(area(t).optJSONArray("pops")?.strs().orEmpty()) }.orEmpty()
                .filter { it.second.isNotEmpty() }.groupBy({ it.first.toLocalDate() }, { it.second.toInt() })
            val spots = stations?.objs()?.find { it.optString("class10") == p.class10 }?.optJSONArray("amedas")?.strs().orEmpty()
            val temps = ts.getOrNull(2)?.let { t ->
                val l = t.getJSONArray("areas").objs()
                t.times().zip((l.find { it.code() in spots } ?: l.first()).optJSONArray("temps")?.strs().orEmpty())
            }.orEmpty().filter { it.second.isNotEmpty() }
            val w = area(ts[0])
            ts[0].times().forEachIndexed { i, time ->
                val d = time.toLocalDate()
                if (d < today) return@forEachIndexed
                out.append(day(d)).append("：").append(w.getJSONArray("weathers").strs()[i].replace("　", "").nochi())
                pops[d]?.let { out.append("、降水確率は最大${it.max()}パーセント") }
                // 0時の値が朝の最低、9時の値が日中の最高。発表当日の最低は過ぎた値なので使わない
                temps.find { it.first.toLocalDate() == d && it.first.hour == 0 && d > reported.toLocalDate() }?.let { out.append("、朝の最低気温${deg(it.second)}") }
                temps.find { it.first.toLocalDate() == d && it.first.hour == 9 }?.let { out.append("、日中の最高気温${deg(it.second)}") }
                w.optJSONArray("winds")?.strs()?.getOrNull(i)?.let { out.append("、風は").append(it.replace("　", "")) }
                out.append("\n")
            }
            fc.optJSONObject(1)?.let { wk ->
                val t = wk.getJSONArray("timeSeries").objs()
                val l = t[0].getJSONArray("areas").objs()
                // 週間は区域がまとめられることがある（例：中部・南部）。気温は同じ並び順の代表地点
                val k = l.indexOfFirst { it.code() == p.class10 }.takeIf { it >= 0 }
                    ?: l.indexOfFirst { it.getJSONObject("area").getString("name").contains(p.area) }.coerceAtLeast(0)
                val temp = t.getOrNull(1)?.getJSONArray("areas")?.objs()?.let { it.getOrNull(k) ?: it.firstOrNull() }
                out.append("週間予報（").append(l[k].getJSONObject("area").getString("name"))
                temp?.let { out.append("、気温は").append(it.getJSONObject("area").getString("name")) }
                out.append("）\n")
                val codes = l[k].getJSONArray("weatherCodes").strs()
                t[0].times().forEachIndexed { i, time ->
                    val d = time.toLocalDate()
                    if (d <= today) return@forEachIndexed
                    out.append(day(d)).append("：").append(TELOPS[codes[i]]?.nochi() ?: return@forEachIndexed)
                    fun v(o: JSONObject?, key: String) = o?.optJSONArray(key)?.optString(i)?.ifEmpty { null }
                    v(l[k], "pops")?.let { out.append("、降水確率${it}パーセント") }
                    v(temp, "tempsMin")?.let { out.append("、最低${deg(it)}") }
                    v(temp, "tempsMax")?.let { out.append("、最高${deg(it)}") }
                    out.append("\n")
                }
            }
            return out.toString().trim()
        }

        /** AIが使えないときの定型の読み上げ文。 */
        fun plain(facts: String, p: Place): String {
            val (near, week) = facts.lines().drop(1).let { l -> l.takeWhile { !it.startsWith("週間") } to l.dropWhile { !it.startsWith("週間") }.drop(1) }
            fun say(l: String) = l.replace(Regex("（.*?・(.+?)）")) { "、${it.groupValues[1]}" }.replace(Regex("（(.曜日)）"), "、$1").replaceFirst("：", "は、") + "。"
            return "${p.muni}がある、${p.pref}${if (p.area == p.pref) "" else "の${p.area}"}の天気です。\n" + near.take(2).joinToString("\n") { say(it.substringBefore("、風は")) } +
                "\n週間予報です。\n" + week.drop(1).joinToString("\n") { say(it) }
        }

        fun prompt(facts: String, p: Place) = """
あなたは日本のラジオの気象キャスターです。次の気象庁の予報から、天気予報の放送原稿を書いてください。
- 長さは260〜340字。です・ます調。「${p.muni}がある、${p.pref}${if (p.area == p.pref) "" else "の${p.area}"}の天気です。」で始める
- 前半は、きょうとあすの天気、気温、降水確率を具体的に伝える（夜の発表で「きょう」が残り少なければ、あすを中心にする）
- 後半は、週間の傾向を要約する。日付を順に読み上げず、「週の前半は」「○日ごろは」のように流れでまとめ、崩れる日や冷え込みの目立つ日だけを挙げる
- 数字と天気は予報のとおりに書く。予報にないこと（警報、交通への影響、体感の推測）は書かない
- 天気の移り変わりは「くもり、のち晴れ」のように、ひらがなの「のち」で書く。「後」の字は使わない
- 息継ぎの位置に「、」を打つ。記号や箇条書きは使わず、読み上げる文章だけを出力する

予報：
""".trim() + "\n" + facts

        private val TELOPS = "100晴,101晴時々くもり,102晴一時雨,103晴時々雨,104晴一時雪,105晴時々雪,106晴一時雨か雪,107晴時々雨か雪,108晴一時雨か雷雨,110晴後時々くもり,111晴後くもり,112晴後一時雨,113晴後時々雨,114晴後雨,115晴後一時雪,116晴後時々雪,117晴後雪,118晴後雨か雪,119晴後雨か雷雨,120晴朝夕一時雨,121晴朝の内一時雨,122晴夕方一時雨,123晴山沿い雷雨,124晴山沿い雪,125晴午後は雷雨,126晴昼頃から雨,127晴夕方から雨,128晴夜は雨,130朝の内霧後晴,131晴明け方霧,132晴朝夕くもり,140晴時々雨で雷を伴う,160晴一時雪か雨,170晴時々雪か雨,181晴後雪か雨,200くもり,201くもり時々晴,202くもり一時雨,203くもり時々雨,204くもり一時雪,205くもり時々雪,206くもり一時雨か雪,207くもり時々雨か雪,208くもり一時雨か雷雨,209霧,210くもり後時々晴,211くもり後晴,212くもり後一時雨,213くもり後時々雨,214くもり後雨,215くもり後一時雪,216くもり後時々雪,217くもり後雪,218くもり後雨か雪,219くもり後雨か雷雨,220くもり朝夕一時雨,221くもり朝の内一時雨,222くもり夕方一時雨,223くもり日中時々晴,224くもり昼頃から雨,225くもり夕方から雨,226くもり夜は雨,228くもり昼頃から雪,229くもり夕方から雪,230くもり夜は雪,231くもり海上海岸は霧か霧雨,240くもり時々雨で雷を伴う,250くもり時々雪で雷を伴う,260くもり一時雪か雨,270くもり時々雪か雨,281くもり後雪か雨,300雨,301雨時々晴,302雨時々止む,303雨時々雪,304雨か雪,306大雨,308雨で暴風を伴う,309雨一時雪,311雨後晴,313雨後くもり,314雨後時々雪,315雨後雪,316雨か雪後晴,317雨か雪後くもり,320朝の内雨後晴,321朝の内雨後くもり,322雨朝晩一時雪,323雨昼頃から晴,324雨夕方から晴,325雨夜は晴,326雨夕方から雪,327雨夜は雪,328雨一時強く降る,329雨一時みぞれ,340雪か雨,350雨で雷を伴う,361雪か雨後晴,371雪か雨後くもり,400雪,401雪時々晴,402雪時々止む,403雪時々雨,405大雪,406風雪強い,407暴風雪,409雪一時雨,411雪後晴,413雪後くもり,414雪後雨,420朝の内雪後晴,421朝の内雪後くもり,422雪昼頃から雨,423雪夕方から雨,425雪一時強く降る,426雪後みぞれ,427雪一時みぞれ,450雪で雷を伴う"
            .split(",").associate { it.take(3) to it.drop(3) }
    }
}
