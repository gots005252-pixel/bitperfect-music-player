package jp.tokan.bitperfect

import android.content.Context
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import java.util.Locale

/**
 * 表示言語。"system"（端末に合わせる）/ "en" / "ja"。選んだ値は保存する。
 * 画面の文字は英語で書き、日本語のときは下の対訳表で置き換える（Text が自動で行う）。
 */
object I18n {
    var mode by mutableStateOf("system")
        private set
    private var prefs: android.content.SharedPreferences? = null

    /** 実際に使う言語（en / ja）。 */
    val lang: String get() = when (mode) {
        "en" -> "en"
        "ja" -> "ja"
        else -> if (Locale.getDefault().language == "ja") "ja" else "en"
    }

    fun locale(): Locale = if (lang == "ja") Locale.JAPANESE else Locale.ENGLISH

    fun init(ctx: Context) {
        if (prefs != null) return
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        mode = prefs?.getString("language", "system") ?: "system"
    }

    fun choose(m: String) {
        mode = m
        prefs?.edit()?.putString("language", m)?.apply()
        Podcasts.followLanguage(lang) // ポッドキャストの地域・検索言語も合わせる
    }

    fun tr(s: String): String = if (lang == "ja") ja[s] ?: s else s

    private val ja = mapOf(
        // 共通・ナビ
        "Music" to "音楽", "Podcasts" to "ポッドキャスト", "Settings" to "設定",
        "Songs" to "曲", "Albums" to "アルバム", "Artists" to "アーティスト", "Playlists" to "プレイリスト",
        "Search" to "検索", "Menu" to "メニュー", "Back" to "戻る", "Close" to "閉じる", "More" to "その他",
        "Cancel" to "キャンセル", "OK" to "OK", "Create" to "作成", "Rename" to "名前を変更", "Reload" to "再読み込み",
        "Dismiss" to "閉じる", "All" to "すべて", "Clear" to "クリア", "Retry" to "再試行",
        // 音楽
        "Open files…" to "ファイルを開く…", "Open files" to "ファイルを開く", "Rescan library" to "ライブラリを再読み込み",
        "No music found on this device.\nFiles in folders such as “Music” appear automatically." to "この端末に音楽が見つかりません。\n「Music」などのフォルダに入れると自動で表示されます。",
        "New playlist" to "新しいプレイリスト", "You can also use a song’s ⋮ → Add to playlist" to "曲の ⋮ →「プレイリストに追加」でも作れます",
        "Allow access to show your music" to "音楽を表示するには許可が必要です",
        "Lets the app list the songs on this device by album and artist. Your files never leave the device." to "端末内の曲をアルバム・アーティスト別に表示します。ファイルが外部に送られることはありません。",
        "Allow access to music" to "音楽へのアクセスを許可", "Open files without access" to "許可せずにファイルを開く",
        "Shuffle" to "シャッフル", "Play" to "再生", "Pause" to "一時停止", "Add all to playlist…" to "すべてプレイリストに追加…",
        "Album not found" to "アルバムが見つかりません", "Artist not found" to "アーティストが見つかりません",
        "No songs yet. Use a song’s ⋮ → Add to playlist." to "まだ曲がありません。曲の ⋮ →「プレイリストに追加」で追加できます。",
        "Songs, artists, albums" to "曲・アーティスト・アルバム", "No results" to "見つかりません",
        "Server not found (scan again in Settings)" to "サーバーが見つかりません（設定で再検索してください）",
        "Folder" to "フォルダ", "This folder is empty" to "このフォルダは空です",
        "Rename playlist" to "プレイリスト名を変更", "Playlist" to "プレイリスト", "Delete playlist" to "プレイリストを削除",
        "Move up" to "上へ移動", "Move down" to "下へ移動", "Remove from playlist" to "プレイリストから削除",
        "Play next" to "次に再生", "Add to queue" to "キューに追加", "Add to playlist…" to "プレイリストに追加…", "Add to playlist" to "プレイリストに追加",
        "New playlist name" to "新しいプレイリスト名", "Create & add" to "作成して追加",
        // 再生画面
        "Play/Pause" to "再生/一時停止", "Next" to "次の曲", "Previous" to "前の曲", "Repeat" to "リピート", "Output" to "出力",
        "Queue" to "再生キュー", "Go to album" to "アルバムへ移動", "Playback details" to "再生の詳細", "Nothing playing" to "再生していません",
        "Play on" to "再生先", "No output device" to "出力機器なし", "Sound" to "サウンド", "Volume" to "音量", "Mute" to "ミュート", "Max" to "最大",
        "Clear all" to "すべて消去", "The queue is empty. Pick something from Music or Podcasts." to "キューは空です。音楽かポッドキャストから選んでください。",
        "Remove from queue" to "キューから削除",
        "Play on the phone speaker?" to "スマホのスピーカーで再生しますか？",
        "No USB DAC, headphones or Bluetooth device is connected. Sound will come from the phone speaker." to "USB DAC・ヘッドホン・Bluetooth 機器がつながっていません。スマホのスピーカーから音が出ます。",
        "Use speaker" to "スピーカーで再生",
        // サウンド
        "Volume leveling" to "音量をそろえる", "Off" to "オフ", "Per track" to "曲ごとに一定", "Adaptive" to "連続可変",
        "Band optimization" to "帯域最適化", "Crossfeed" to "クロスフィード", "Loudness compensation" to "ラウドネス補償", "Always on" to "常に有効",
        "Evens out loudness between tracks to −14 LUFS (the level used by major streaming services).\n\nPer track: starts adaptive, then glides to one fixed gain for the whole track once it has been analyzed (ITU-R BS.1770).\nAdaptive: keeps following the loudness over a few seconds." to
            "曲ごとの音量差を −14 LUFS（主要な配信サービスと同じ基準）にそろえます。\n\n曲ごとに一定：再生開始は連続可変で、曲全体の解析（ITU-R BS.1770）が終わると曲全体で一定の補正へ滑らかに移ります。\n連続可変：数秒単位で音量に追従し続けます。",
        "Analyzes each track and removes the empty sub-bass and ultrasonic ranges with 4th-order filters, so the amplifier and headphones spend nothing on bands that carry no music." to
            "曲ごとに周波数を分析し、音の入っていない超低域・超高域を 4 次フィルターで取り除きます。音楽のない帯域にアンプやヘッドホンの力を使わせません。",
        "For headphones: mixes a little of each channel into the other below 700 Hz (Bauer method, 4.5 dB), so hard-panned sounds feel less “inside your head”, closer to listening to speakers." to
            "ヘッドホン向け：左右の音を 700 Hz 以下で少し反対側にも混ぜ（Bauer 方式・4.5 dB）、頭の中で鳴る感じを和らげてスピーカーで聴く感覚に近づけます。",
        "Our ears lose bass at low volume. When you lower the in-app volume, bass (below 180 Hz) and a little treble are raised to about 70% of the ISO 226 equal-loudness correction. Inactive at max volume." to
            "小さな音量では低音が聞こえにくくなります。アプリの音量を下げた分に応じて、低域（180 Hz 以下）と高域を少し持ち上げます（ISO 226 等ラウドネス曲線の約 7 割）。音量が最大のときは働きません。",
        // 出力先
        "This phone" to "このスマホ", "Speaker" to "スピーカー", "Network player" to "ネットワークプレーヤー", "Searching…" to "検索中…",
        "Find network players" to "ネットワークプレーヤーを探す", "Network players" to "ネットワークプレーヤー",
        "AV amplifiers and network players (DLNA / UPnP) on the same Wi-Fi. The amp receives the original file and decodes it itself.\n\nIf yours doesn’t appear, turn it on or enable “network standby”, and check it is on the same Wi-Fi." to
            "同じ Wi-Fi の AV アンプやネットワークプレーヤー（DLNA / UPnP）。アンプが元のファイルを受け取り、自分でデコードします。\n\n出てこないときは、アンプの電源を入れるか「ネットワークスタンバイ」をオンにし、同じ Wi-Fi か確認してください。",
        // 詳細
        "Output path" to "出力経路", "Path" to "経路", "Format sent" to "送る形式", "Routed device" to "実際の出力先", "Source" to "音源",
        "File format" to "ファイルの形式", "Decoder" to "デコーダー", "Decoded format" to "デコード後の形式", "Processing" to "処理",
        "Status" to "状態", "No processing" to "処理なし", "In-app volume" to "アプリ内音量", "Output device" to "出力機器", "Not connected" to "未接続",
        "Bit-perfect formats" to "ビットパーフェクト対応形式", "None (system mixer only)" to "なし（OS ミキサー経由のみ）", "Log" to "ログ",
        "DAC direct: audio goes to the DAC without the system mixer (no resampling, volume processing or mixing with other apps)." to
            "DAC 直結：OS のミキサー（リサンプル・音量処理・他アプリとの混合）を通さずに DAC へ送る経路。",
        "Processed in 64-bit floating point and sent at 24-bit or better (dithered when only 16-bit is available)." to
            "処理は 64bit 浮動小数点で行い、24bit 以上で送ります（16bit 経路のみの場合はディザ付き）。",
        "On: empty sub-bass/ultrasonic bands removed with 4th-order filters" to "オン：音の入っていない超低域・超高域を 4 次フィルターで除去",
        "On: adaptive at first, then glides to a fixed per-track gain once the whole track is analyzed (ITU-R BS.1770, −14 LUFS)" to "オン：最初は連続可変、曲全体の解析後に曲ごとの一定値へ滑らかに移行（ITU-R BS.1770・−14 LUFS）",
        "On: adaptive (follows over a few seconds)" to "オン：連続可変（数秒単位で追従）",
        "Always on: boosts bass (below 180 Hz) and a little treble in proportion to the in-app volume reduction, about 70% of the ISO 226 equal-loudness correction. Inactive at max volume." to "常時：アプリ内音量を下げた分に応じて低域（180 Hz 以下）と高域を少し持ち上げる（ISO 226 等ラウドネス曲線の約 7 割）。音量最大では働かない",
        "On: Bauer method, 700 Hz / 4.5 dB" to "オン：Bauer 方式・700 Hz / 4.5 dB",
        // ポッドキャスト
        "Search podcasts" to "番組を検索", "Close search" to "検索を閉じる", "All results" to "すべての結果", "Your shows" to "登録した番組",
        "Region" to "地域", "Subscribed" to "登録済み", "Subscribe" to "登録", "Unsubscribe" to "登録を解除", "No episodes." to "エピソードがありません。",
        "Played" to "再生済み",
        "North America" to "北米", "Latin America" to "中南米", "Western Europe" to "西ヨーロッパ", "Northern & Eastern Europe" to "北・東ヨーロッパ",
        "Middle East & Africa" to "中東・アフリカ", "East Asia" to "東アジア", "South & Southeast Asia" to "南・東南アジア", "Oceania" to "オセアニア",
        // 設定
        "No device connected" to "機器が接続されていません", "Phone speaker" to "スマホのスピーカー", "Bit-perfect ready" to "ビットパーフェクト対応",
        "Via system mixer" to "OS ミキサー経由", "Sources" to "音源", "Media servers" to "メディアサーバー", "None found" to "見つかりません",
        "Play music stored on a NAS or PC (DLNA / UPnP media server) on the same Wi-Fi." to "同じ Wi-Fi の NAS や PC（DLNA / UPnP メディアサーバー）の曲を再生します。",
        "Search again" to "再検索", "About" to "このアプリについて", "Language" to "表示言語", "System default" to "端末の設定に合わせる",
        "Connect a USB DAC, wired headphones or a Bluetooth device." to "USB DAC・有線ヘッドホン・Bluetooth 機器をつないでください。",
        // 通知・メッセージ
        "Now playing" to "再生中の曲", "Will play next" to "次に再生します",
        "Bluetooth device" to "Bluetooth 機器", "Headphones" to "ヘッドホン",
        "Bit-perfect formats:" to "ビットパーフェクト対応形式：",
        "This device plays through the system mixer (Bluetooth always does)." to "この機器は OS ミキサー経由で再生します（Bluetooth は常にこの経路です）。",
        "Couldn’t load the charts." to "ランキングを読み込めませんでした。",
    )
}

fun tr(s: String) = I18n.tr(s)

/** 文字表示（選んだ言語へ自動で置き換える）。material3 の Text と同じ使い方。 */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle = LocalTextStyle.current,
) = androidx.compose.material3.Text(
    I18n.tr(text), modifier = modifier, color = color, fontSize = fontSize, fontWeight = fontWeight,
    textAlign = textAlign, overflow = overflow, maxLines = maxLines, style = style,
)

/** "1 song" / "12 songs"（日本語は「12 曲」など）。 */
fun countLabel(n: Int, noun: String): String =
    if (I18n.lang == "ja") "$n " + when (noun) { "song" -> "曲"; "album" -> "枚"; "server" -> "台"; "item" -> "件"; "episode" -> "エピソード"; else -> noun }
    else if (n == 1) "1 $noun" else "$n ${noun}s"

/** 出力経路の表示（エンジンは英語で持ち、表示時に訳す）。 */
fun routeLabel(r: String): String {
    if (I18n.lang != "ja") return r
    return r.replace(Regex("^(DAC|BT) direct"), "$1 直結")
        .replace("Bluetooth (via system)", "Bluetooth（OS 経由）").replace("Phone speaker", "スマホのスピーカー")
        .replace("Via system mixer", "OS ミキサー経由").replace(" · original file", " · 元のファイル").replace(" · decoded WAV", " · WAV に変換")
        .replace("Loading", "読み込み中").replace("Cannot play on ", "再生できません：").replace("Cannot play", "再生できません")
        .replace("No output device", "出力機器なし").replace("Unsupported format", "非対応の形式")
}
