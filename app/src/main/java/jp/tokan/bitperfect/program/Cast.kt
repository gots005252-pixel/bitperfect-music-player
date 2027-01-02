package jp.tokan.bitperfect.program

/**
 * 出演者。ニュースの合間に世間話をする架空の人物。個性は、話の拾い方と話しぶりににじむ程度にとどめる。
 * voice: Geminiの音声。manner: 声の演技。about: 台本を書くAIに渡す人物像。
 */
enum class Cast(val label: String, val type: String, val female: Boolean, val voice: String, val manner: String, val about: String) {
    KANAME("カナメ", "きちんと屋", true, "Kore", "clear, composed and friendly.", "段取りのよい、落ち着いた人。暮らしの手続きや期限、準備のことによく気がつく。"),
    MIZORE("ミゾレ", "気さく", true, "Gacrux", "mature, warm and unhurried.", "人生経験のある気さくな人。家事やご近所の感覚で話を受け止め、うちもそうです、と身近に引き寄せる。"),
    SUZU("スズ", "好奇心", true, "Leda", "bright, gentle and curious.", "素直で好奇心のある若手。分からないことは分からないと言い、だれもが聞きたい基本の疑問を口にする。"),
    ITO("イト", "家計の目線", true, "Autonoe", "cheerful and down-to-earth.", "買い物や家計の感覚がしっかりした人。値段や手間が暮らしでどう変わるかを、明るく話す。"),
    GENZO("ゲンゾウ", "昔を知る", false, "Algenib", "deep, easy and kindly.", "穏やかな年長者。昔はこうだった、という比べ方をよくするが、説教はしない。季節の移り変わりに敏感。"),
    SAKU("サク", "のんびり", false, "Umbriel", "relaxed, soft and easygoing.", "のんびりした人。飾らずに本音を言い、少しだけ面倒がりなところがある。相手の話をよく聞く。"),
    HAKARU("ハカル", "物知り", false, "Charon", "calm, low and thoughtful.", "物静かな物知り。仕組みや理由を、短くかみくだいて話す。知識をひけらかさない。"),
    TETSU("テツ", "食と外出", false, "Puck", "light, friendly and lively.", "食べることと出かけることが好きな、人当たりのよい人。話が旅先や季節の味に向きやすい。");

    companion object {
        fun of(label: String) = entries.find { it.label == label }

        /** 進行（ニュースも読む）は設定した声の性別から、相方はもう一方から選ぶ。前回と同じ顔ぶれは避ける。 */
        fun pick(female: Boolean, last: Collection<Cast>): Pair<Cast, Cast> {
            fun one(f: Boolean) = entries.filter { it.female == f }.let { l -> l.filter { it !in last }.ifEmpty { l } }.random()
            return one(female) to one(!female)
        }
    }
}
