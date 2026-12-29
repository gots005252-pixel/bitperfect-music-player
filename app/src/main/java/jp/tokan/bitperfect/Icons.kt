package jp.tokan.bitperfect

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** アイコン（アイコンライブラリを入れずに必要な分だけ定義。Material Symbols の形を簡略化）。 */
object Icons {
    // 右から左の言語では「戻る」「＞」の向きを自動で反転する
    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = name == "back" || name == "chevron")
            .apply { path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd, pathBuilder = block) }
            .build()

    private fun PathBuilder.rect(l: Float, t: Float, r: Float, b: Float) { moveTo(l, t); lineTo(r, t); lineTo(r, b); lineTo(l, b); close() }

    // 音質設定（スライダー 3 本）。偶奇塗りなので重ならないように分割
    val Tune = icon("tune") {
        rect(3f, 6f, 7f, 8f); rect(7f, 4f, 10f, 10f); rect(10f, 6f, 21f, 8f)
        rect(3f, 11f, 14f, 13f); rect(14f, 9f, 17f, 15f); rect(17f, 11f, 21f, 13f)
        rect(3f, 16f, 9f, 18f); rect(9f, 14f, 12f, 20f); rect(12f, 16f, 21f, 18f)
    }
    val Close = icon("close") { moveTo(5.40f, 6.80f); lineTo(6.80f, 5.40f); lineTo(12.00f, 10.60f); lineTo(17.20f, 5.40f); lineTo(18.60f, 6.80f); lineTo(13.40f, 12.00f); lineTo(18.60f, 17.20f); lineTo(17.20f, 18.60f); lineTo(12.00f, 13.40f); lineTo(6.80f, 18.60f); lineTo(5.40f, 17.20f); lineTo(10.60f, 12.00f); close() }
    val Settings = icon("settings") { moveTo(18.83f, 10.47f); lineTo(21.52f, 10.76f); lineTo(21.52f, 13.24f); lineTo(18.83f, 13.53f); lineTo(17.91f, 15.75f); lineTo(19.61f, 17.85f); lineTo(17.85f, 19.61f); lineTo(15.75f, 17.91f); lineTo(13.53f, 18.83f); lineTo(13.24f, 21.52f); lineTo(10.76f, 21.52f); lineTo(10.47f, 18.83f); lineTo(8.25f, 17.91f); lineTo(6.15f, 19.61f); lineTo(4.39f, 17.85f); lineTo(6.09f, 15.75f); lineTo(5.17f, 13.53f); lineTo(2.48f, 13.24f); lineTo(2.48f, 10.76f); lineTo(5.17f, 10.47f); lineTo(6.09f, 8.25f); lineTo(4.39f, 6.15f); lineTo(6.15f, 4.39f); lineTo(8.25f, 6.09f); lineTo(10.47f, 5.17f); lineTo(10.76f, 2.48f); lineTo(13.24f, 2.48f); lineTo(13.53f, 5.17f); lineTo(15.75f, 6.09f); lineTo(17.85f, 4.39f); lineTo(19.61f, 6.15f); lineTo(17.91f, 8.25f); close(); moveTo(15.20f, 12.00f); lineTo(14.77f, 13.60f); lineTo(13.60f, 14.77f); lineTo(12.00f, 15.20f); lineTo(10.40f, 14.77f); lineTo(9.23f, 13.60f); lineTo(8.80f, 12.00f); lineTo(9.23f, 10.40f); lineTo(10.40f, 9.23f); lineTo(12.00f, 8.80f); lineTo(13.60f, 9.23f); lineTo(14.77f, 10.40f); close() }
    // マイク（ポッドキャスト）
    val Podcast = icon("podcast") { rect(9f, 3f, 15f, 13f); rect(6f, 10f, 8f, 14f); rect(16f, 10f, 18f, 14f); rect(6f, 14f, 18f, 16f); rect(11f, 16f, 13f, 19f); rect(8f, 19f, 16f, 21f) }
    // スピーカー（出力先の切り替え）
    val Speaker = icon("speaker") { moveTo(6f, 2f); lineTo(18f, 2f); lineTo(18f, 22f); lineTo(6f, 22f); close(); moveTo(12f, 11f); lineTo(14.6f, 13.5f); lineTo(14.6f, 16.5f); lineTo(12f, 19f); lineTo(9.4f, 16.5f); lineTo(9.4f, 13.5f); close(); rect(11f, 5f, 13f, 7f) }
    val Level = icon("level") { rect(4f, 9f, 7f, 20f); rect(10.5f, 9f, 13.5f, 20f); rect(17f, 9f, 20f, 20f); rect(3f, 4f, 21f, 6.5f) }
    val Band = icon("band") { moveTo(2.00f, 20.00f); lineTo(6.60f, 5.00f); lineTo(17.40f, 5.00f); lineTo(22.00f, 20.00f); lineTo(19.70f, 20.00f); lineTo(15.80f, 7.30f); lineTo(8.20f, 7.30f); lineTo(4.30f, 20.00f); close() }
    val Headphones = icon("headphones") { moveTo(3.00f, 13.00f); lineTo(3.17f, 11.24f); lineTo(3.69f, 9.56f); lineTo(4.52f, 8.00f); lineTo(5.64f, 6.64f); lineTo(7.00f, 5.52f); lineTo(8.56f, 4.69f); lineTo(10.24f, 4.17f); lineTo(12.00f, 4.00f); lineTo(13.76f, 4.17f); lineTo(15.44f, 4.69f); lineTo(17.00f, 5.52f); lineTo(18.36f, 6.64f); lineTo(19.48f, 8.00f); lineTo(20.31f, 9.56f); lineTo(20.83f, 11.24f); lineTo(21.00f, 13.00f); lineTo(19.00f, 13.00f); lineTo(18.87f, 11.63f); lineTo(18.47f, 10.32f); lineTo(17.82f, 9.11f); lineTo(16.95f, 8.05f); lineTo(15.89f, 7.18f); lineTo(14.68f, 6.53f); lineTo(13.37f, 6.13f); lineTo(12.00f, 6.00f); lineTo(10.63f, 6.13f); lineTo(9.32f, 6.53f); lineTo(8.11f, 7.18f); lineTo(7.05f, 8.05f); lineTo(6.18f, 9.11f); lineTo(5.53f, 10.32f); lineTo(5.13f, 11.63f); lineTo(5.00f, 13.00f); close(); rect(3f, 13f, 7.5f, 21f); rect(16.5f, 13f, 21f, 21f) }
    val Info2 = icon("info2") { moveTo(22.00f, 12.00f); lineTo(21.75f, 14.23f); lineTo(21.01f, 16.34f); lineTo(19.82f, 18.23f); lineTo(18.23f, 19.82f); lineTo(16.34f, 21.01f); lineTo(14.23f, 21.75f); lineTo(12.00f, 22.00f); lineTo(9.77f, 21.75f); lineTo(7.66f, 21.01f); lineTo(5.77f, 19.82f); lineTo(4.18f, 18.23f); lineTo(2.99f, 16.34f); lineTo(2.25f, 14.23f); lineTo(2.00f, 12.00f); lineTo(2.25f, 9.77f); lineTo(2.99f, 7.66f); lineTo(4.18f, 5.77f); lineTo(5.77f, 4.18f); lineTo(7.66f, 2.99f); lineTo(9.77f, 2.25f); lineTo(12.00f, 2.00f); lineTo(14.23f, 2.25f); lineTo(16.34f, 2.99f); lineTo(18.23f, 4.18f); lineTo(19.82f, 5.77f); lineTo(21.01f, 7.66f); lineTo(21.75f, 9.77f); close(); moveTo(20.20f, 12.00f); lineTo(19.99f, 13.82f); lineTo(19.39f, 15.56f); lineTo(18.41f, 17.11f); lineTo(17.11f, 18.41f); lineTo(15.56f, 19.39f); lineTo(13.82f, 19.99f); lineTo(12.00f, 20.20f); lineTo(10.18f, 19.99f); lineTo(8.44f, 19.39f); lineTo(6.89f, 18.41f); lineTo(5.59f, 17.11f); lineTo(4.61f, 15.56f); lineTo(4.01f, 13.82f); lineTo(3.80f, 12.00f); lineTo(4.01f, 10.18f); lineTo(4.61f, 8.44f); lineTo(5.59f, 6.89f); lineTo(6.89f, 5.59f); lineTo(8.44f, 4.61f); lineTo(10.18f, 4.01f); lineTo(12.00f, 3.80f); lineTo(13.82f, 4.01f); lineTo(15.56f, 4.61f); lineTo(17.11f, 5.59f); lineTo(18.41f, 6.89f); lineTo(19.39f, 8.44f); lineTo(19.99f, 10.18f); close(); rect(11f, 10.5f, 13f, 17f); rect(11f, 7f, 13f, 9f) }
    val Server = icon("server") { rect(4f, 4f, 20f, 10.5f); rect(6.5f, 6.3f, 9f, 8.3f); rect(4f, 13.5f, 20f, 20f); rect(6.5f, 15.8f, 9f, 17.8f) }
    val Phone = icon("phone") { rect(7f, 2f, 17f, 22f); rect(8.6f, 4f, 15.4f, 18f); rect(11f, 19.2f, 13f, 20.6f) }
    val Chevron = icon("chevron") { moveTo(9.00f, 6.00f); lineTo(10.40f, 4.60f); lineTo(17.80f, 12.00f); lineTo(10.40f, 19.40f); lineTo(9.00f, 18.00f); lineTo(15.00f, 12.00f); close() }
    val Loud = icon("loud") { moveTo(3.00f, 9.00f); lineTo(7.00f, 9.00f); lineTo(12.00f, 4.50f); lineTo(12.00f, 19.50f); lineTo(7.00f, 15.00f); lineTo(3.00f, 15.00f); close(); rect(15f, 9f, 16.8f, 15f); rect(18.8f, 6.5f, 20.6f, 17.5f) }
    val Bluetooth = icon("bluetooth") { rect(11.1f, 2f, 12.9f, 22f)
        moveTo(12.9f, 2.2f); lineTo(17.6f, 7f); lineTo(12.9f, 11.8f); lineTo(12.9f, 9.4f); lineTo(15.2f, 7f); lineTo(12.9f, 4.6f); close()
        moveTo(12.9f, 12.2f); lineTo(17.6f, 17f); lineTo(12.9f, 21.8f); lineTo(12.9f, 19.4f); lineTo(15.2f, 17f); lineTo(12.9f, 14.6f); close()
        moveTo(7.4f, 5.2f); lineTo(11.1f, 9f); lineTo(11.1f, 15f); lineTo(7.4f, 18.8f); lineTo(6.2f, 17.6f); lineTo(10f, 12f); lineTo(6.2f, 6.4f); close() }
    val Wifi = icon("wifi") { moveTo(1.25f, 8.25f); lineTo(2.75f, 6.94f); lineTo(4.40f, 5.84f); lineTo(6.18f, 4.96f); lineTo(8.07f, 4.32f); lineTo(10.02f, 3.93f); lineTo(12.00f, 3.80f); lineTo(13.98f, 3.93f); lineTo(15.93f, 4.32f); lineTo(17.82f, 4.96f); lineTo(19.60f, 5.84f); lineTo(21.25f, 6.94f); lineTo(22.75f, 8.25f); lineTo(21.19f, 9.81f); lineTo(19.91f, 8.69f); lineTo(18.50f, 7.74f); lineTo(16.97f, 6.99f); lineTo(15.36f, 6.44f); lineTo(13.70f, 6.11f); lineTo(12.00f, 6.00f); lineTo(10.30f, 6.11f); lineTo(8.64f, 6.44f); lineTo(7.03f, 6.99f); lineTo(5.50f, 7.74f); lineTo(4.09f, 8.69f); lineTo(2.81f, 9.81f); close(); moveTo(4.50f, 11.50f); lineTo(5.55f, 10.59f); lineTo(6.70f, 9.82f); lineTo(7.94f, 9.21f); lineTo(9.26f, 8.76f); lineTo(10.62f, 8.49f); lineTo(12.00f, 8.40f); lineTo(13.38f, 8.49f); lineTo(14.74f, 8.76f); lineTo(16.06f, 9.21f); lineTo(17.30f, 9.82f); lineTo(18.45f, 10.59f); lineTo(19.50f, 11.50f); lineTo(17.94f, 13.06f); lineTo(17.11f, 12.34f); lineTo(16.20f, 11.73f); lineTo(15.21f, 11.24f); lineTo(14.17f, 10.89f); lineTo(13.10f, 10.67f); lineTo(12.00f, 10.60f); lineTo(10.90f, 10.67f); lineTo(9.83f, 10.89f); lineTo(8.79f, 11.24f); lineTo(7.80f, 11.73f); lineTo(6.89f, 12.34f); lineTo(6.06f, 13.06f); close(); moveTo(14.20f, 18.20f); lineTo(13.91f, 19.30f); lineTo(13.10f, 20.11f); lineTo(12.00f, 20.40f); lineTo(10.90f, 20.11f); lineTo(10.09f, 19.30f); lineTo(9.80f, 18.20f); lineTo(10.09f, 17.10f); lineTo(10.90f, 16.29f); lineTo(12.00f, 16.00f); lineTo(13.10f, 16.29f); lineTo(13.91f, 17.10f); close() }
    val Globe = icon("globe") { moveTo(22.00f, 12.00f); lineTo(21.75f, 14.23f); lineTo(21.01f, 16.34f); lineTo(19.82f, 18.23f); lineTo(18.23f, 19.82f); lineTo(16.34f, 21.01f); lineTo(14.23f, 21.75f); lineTo(12.00f, 22.00f); lineTo(9.77f, 21.75f); lineTo(7.66f, 21.01f); lineTo(5.77f, 19.82f); lineTo(4.18f, 18.23f); lineTo(2.99f, 16.34f); lineTo(2.25f, 14.23f); lineTo(2.00f, 12.00f); lineTo(2.25f, 9.77f); lineTo(2.99f, 7.66f); lineTo(4.18f, 5.77f); lineTo(5.77f, 4.18f); lineTo(7.66f, 2.99f); lineTo(9.77f, 2.25f); lineTo(12.00f, 2.00f); lineTo(14.23f, 2.25f); lineTo(16.34f, 2.99f); lineTo(18.23f, 4.18f); lineTo(19.82f, 5.77f); lineTo(21.01f, 7.66f); lineTo(21.75f, 9.77f); close(); moveTo(20.40f, 12.00f); lineTo(20.19f, 13.87f); lineTo(19.57f, 15.64f); lineTo(18.57f, 17.24f); lineTo(17.24f, 18.57f); lineTo(15.64f, 19.57f); lineTo(13.87f, 20.19f); lineTo(12.00f, 20.40f); lineTo(10.13f, 20.19f); lineTo(8.36f, 19.57f); lineTo(6.76f, 18.57f); lineTo(5.43f, 17.24f); lineTo(4.43f, 15.64f); lineTo(3.81f, 13.87f); lineTo(3.60f, 12.00f); lineTo(3.81f, 10.13f); lineTo(4.43f, 8.36f); lineTo(5.43f, 6.76f); lineTo(6.76f, 5.43f); lineTo(8.36f, 4.43f); lineTo(10.13f, 3.81f); lineTo(12.00f, 3.60f); lineTo(13.87f, 3.81f); lineTo(15.64f, 4.43f); lineTo(17.24f, 5.43f); lineTo(18.57f, 6.76f); lineTo(19.57f, 8.36f); lineTo(20.19f, 10.13f); close(); rect(4.2f, 11.2f, 19.8f, 12.8f); rect(11.2f, 4.2f, 12.8f, 11.2f); rect(11.2f, 12.8f, 12.8f, 19.8f) }
    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        val k = 0.5523f * r
        moveTo(cx + r, cy)
        curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r); curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy)
        curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r); curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy); close()
    }
    // ラジオ（本体・スピーカー・アンテナ）
    val Radio = icon("radio") {
        moveTo(3f, 9f); lineTo(21f, 9f); lineTo(21f, 20f); lineTo(3f, 20f); close()
        circle(8.5f, 14.5f, 3f); rect(13.5f, 12f, 19f, 13.5f); rect(13.5f, 15.5f, 19f, 17f)
        moveTo(6f, 8f); lineTo(17.5f, 3.2f); lineTo(18.1f, 4.6f); lineTo(9.2f, 8.3f); close()
    }
    // アルバム（ジャケットと円盤）
    val Album = icon("album") {
        moveTo(3f, 4f); lineTo(15f, 4f); lineTo(15f, 20f); lineTo(3f, 20f); close()
        moveTo(5f, 6f); lineTo(13f, 6f); lineTo(13f, 18f); lineTo(5f, 18f); close()
        circle(9f, 12f, 2.6f)
        moveTo(16.5f, 5.2f); curveTo(19.6f, 6.4f, 21.5f, 9f, 21.5f, 12f); curveTo(21.5f, 15f, 19.6f, 17.6f, 16.5f, 18.8f); lineTo(16.5f, 16.6f)
        curveTo(18.4f, 15.6f, 19.5f, 13.9f, 19.5f, 12f); curveTo(19.5f, 10.1f, 18.4f, 8.4f, 16.5f, 7.4f); close()
    }
    // アーティスト（人）
    val Person = icon("person") {
        circle(12f, 7.5f, 4f)
        moveTo(4f, 20f); curveTo(4f, 15.6f, 7.6f, 13f, 12f, 13f); curveTo(16.4f, 13f, 20f, 15.6f, 20f, 20f); close()
    }
    // プレイリスト（並んだ線と音符）
    val Playlist = icon("playlist") {
        rect(3f, 5f, 15f, 7f); rect(3f, 10f, 15f, 12f); rect(3f, 15f, 11f, 17f)
        moveTo(17f, 9f); lineTo(21f, 9f); lineTo(21f, 11f); lineTo(19f, 11f); lineTo(19f, 17.5f)
        curveTo(19f, 18.9f, 17.9f, 20f, 16.5f, 20f); curveTo(15.1f, 20f, 14f, 18.9f, 14f, 17.5f); curveTo(14f, 16.1f, 15.1f, 15f, 16.5f, 15f)
        curveTo(16.7f, 15f, 16.85f, 15.02f, 17f, 15.05f); close()
    }
    // CD（円盤・中心の穴）
    val Disc = icon("disc") { circle(12f, 12f, 10f); circle(12f, 12f, 3.2f); circle(12f, 12f, 1.3f) }
    // 取り出し
    val Eject = icon("eject") { moveTo(12f, 5f); lineTo(19f, 14f); lineTo(5f, 14f); close(); rect(5f, 16f, 19f, 19f) }
    // 確認（チェック）
    val Check = icon("check") { moveTo(9f, 16.2f); lineTo(4.8f, 12f); lineTo(3.4f, 13.4f); lineTo(9f, 19f); lineTo(21f, 7f); lineTo(19.6f, 5.6f); close() }
    // 注意
    val Warn = icon("warn") { moveTo(12f, 2.5f); lineTo(22.5f, 21f); lineTo(1.5f, 21f); close(); rect(11f, 9f, 13f, 15f); rect(11f, 16.5f, 13f, 18.5f) }
    val Play = icon("play") { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }
    val Pause = icon("pause") { rect(6f, 5f, 10f, 19f); rect(14f, 5f, 18f, 19f) }
    val Next = icon("next") { moveTo(6f, 6f); lineTo(14.5f, 12f); lineTo(6f, 18f); close(); rect(16f, 6f, 18f, 18f) }
    val Prev = icon("prev") { rect(6f, 6f, 8f, 18f); moveTo(9.5f, 12f); lineTo(18f, 6f); lineTo(18f, 18f); close() }
    val Note = icon("note") {
        moveTo(12f, 3f); lineTo(12f, 13.55f); curveTo(11.41f, 13.21f, 10.73f, 13f, 10f, 13f)
        curveTo(7.79f, 13f, 6f, 14.79f, 6f, 17f); curveTo(6f, 19.21f, 7.79f, 21f, 10f, 21f)
        curveTo(12.21f, 21f, 14f, 19.21f, 14f, 17f); lineTo(14f, 7f); lineTo(18f, 7f); lineTo(18f, 3f); close()
    }
    val Folder = icon("folder") {
        moveTo(10f, 4f); lineTo(4f, 4f); curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f); lineTo(2f, 18f)
        curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f); lineTo(20f, 20f); curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
        lineTo(22f, 8f); curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f); lineTo(12f, 6f); close()
    }
    val Add = icon("add") { rect(11f, 5f, 13f, 19f); moveTo(5f, 11f); lineTo(11f, 11f); lineTo(11f, 13f); lineTo(5f, 13f); close(); rect(13f, 11f, 19f, 13f) }
    val Info = icon("info") {
        moveTo(12f, 2f); curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f); curveTo(2f, 17.52f, 6.48f, 22f, 12f, 22f)
        curveTo(17.52f, 22f, 22f, 17.52f, 22f, 12f); curveTo(22f, 6.48f, 17.52f, 2f, 12f, 2f); close()
        rect(11f, 11f, 13f, 17f); rect(11f, 7f, 13f, 9f)
    }
    val Back = icon("back") { moveTo(20f, 11f); lineTo(7.83f, 11f); lineTo(13.42f, 5.41f); lineTo(12f, 4f); lineTo(4f, 12f); lineTo(12f, 20f); lineTo(13.41f, 18.59f); lineTo(7.83f, 13f); lineTo(20f, 13f); close() }
    val Down = icon("down") { moveTo(7.41f, 8.59f); lineTo(12f, 13.17f); lineTo(16.59f, 8.59f); lineTo(18f, 10f); lineTo(12f, 16f); lineTo(6f, 10f); close() }
    val Search = icon("search") {
        moveTo(15.5f, 14f); lineTo(14.71f, 14f); lineTo(14.43f, 13.73f)
        curveTo(15.41f, 12.59f, 16f, 11.11f, 16f, 9.5f); curveTo(16f, 5.91f, 13.09f, 3f, 9.5f, 3f)
        curveTo(5.91f, 3f, 3f, 5.91f, 3f, 9.5f); curveTo(3f, 13.09f, 5.91f, 16f, 9.5f, 16f)
        curveTo(11.11f, 16f, 12.59f, 15.41f, 13.73f, 14.43f); lineTo(14f, 14.71f); lineTo(14f, 15.5f)
        lineTo(19f, 20.49f); lineTo(20.49f, 19f); close()
        moveTo(9.5f, 14f); curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f); curveTo(5f, 7.01f, 7.01f, 5f, 9.5f, 5f)
        curveTo(11.99f, 5f, 14f, 7.01f, 14f, 9.5f); curveTo(14f, 11.99f, 11.99f, 14f, 9.5f, 14f); close()
    }
    val Heart = icon("heart") { moveTo(12f, 21f); curveTo(5f, 15f, 2f, 12f, 2f, 8.2f); curveTo(2f, 5.2f, 4.3f, 3f, 7.2f, 3f); curveTo(9.1f, 3f, 10.9f, 3.9f, 12f, 5.4f); curveTo(13.1f, 3.9f, 14.9f, 3f, 16.8f, 3f); curveTo(19.7f, 3f, 22f, 5.2f, 22f, 8.2f); curveTo(22f, 12f, 19f, 15f, 12f, 21f); close() }
    val HeartLine = icon("heartline") { moveTo(12f, 21f); curveTo(5f, 15f, 2f, 12f, 2f, 8.2f); curveTo(2f, 5.2f, 4.3f, 3f, 7.2f, 3f); curveTo(9.1f, 3f, 10.9f, 3.9f, 12f, 5.4f); curveTo(13.1f, 3.9f, 14.9f, 3f, 16.8f, 3f); curveTo(19.7f, 3f, 22f, 5.2f, 22f, 8.2f); curveTo(22f, 12f, 19f, 15f, 12f, 21f); close(); moveTo(12f, 18.4f); curveTo(6.5f, 13.6f, 4f, 11.2f, 4f, 8.2f); curveTo(4f, 6.3f, 5.4f, 5f, 7.2f, 5f); curveTo(9.2f, 5f, 10.6f, 6.4f, 11.2f, 7.8f); lineTo(12.8f, 7.8f); curveTo(13.4f, 6.4f, 14.8f, 5f, 16.8f, 5f); curveTo(18.6f, 5f, 20f, 6.3f, 20f, 8.2f); curveTo(20f, 11.2f, 17.5f, 13.6f, 12f, 18.4f); close() }
    val Block = icon("block") { circle(12f, 12f, 10f); circle(12f, 12f, 8f); moveTo(5.8f, 7.2f); lineTo(7.2f, 5.8f); lineTo(18.2f, 16.8f); lineTo(16.8f, 18.2f); close() }
    val Moon = icon("moon") { moveTo(10f, 3f); curveTo(5.5f, 4f, 3f, 7.8f, 3f, 12f); curveTo(3f, 17f, 7f, 21f, 12f, 21f); curveTo(16.2f, 21f, 20f, 18.5f, 21f, 14f); curveTo(14.5f, 16.5f, 7.5f, 10f, 10f, 3f); close() }
    val More = icon("more") {
        for (y in listOf(6f, 12f, 18f)) {
            moveTo(12f, y - 2f); curveTo(13.1f, y - 2f, 14f, y - 1.1f, 14f, y); curveTo(14f, y + 1.1f, 13.1f, y + 2f, 12f, y + 2f)
            curveTo(10.9f, y + 2f, 10f, y + 1.1f, 10f, y); curveTo(10f, y - 1.1f, 10.9f, y - 2f, 12f, y - 2f); close()
        }
    }
    val Shuffle = icon("shuffle") {
        moveTo(10.59f, 9.17f); lineTo(5.41f, 4f); lineTo(4f, 5.41f); lineTo(9.17f, 10.58f); close()
        moveTo(14.5f, 4f); lineTo(16.54f, 6.04f); lineTo(4f, 18.59f); lineTo(5.41f, 20f); lineTo(17.96f, 7.46f)
        lineTo(20f, 9.5f); lineTo(20f, 4f); close()
        moveTo(14.83f, 13.41f); lineTo(13.42f, 14.82f); lineTo(16.55f, 17.95f); lineTo(14.5f, 20f); lineTo(20f, 20f)
        lineTo(20f, 14.5f); lineTo(17.96f, 16.54f); close()
    }
    val Repeat = icon("repeat") {
        moveTo(7f, 7f); lineTo(17f, 7f); lineTo(17f, 10f); lineTo(21f, 6f); lineTo(17f, 2f); lineTo(17f, 5f)
        lineTo(5f, 5f); lineTo(5f, 11f); lineTo(7f, 11f); close()
        moveTo(17f, 17f); lineTo(7f, 17f); lineTo(7f, 14f); lineTo(3f, 18f); lineTo(7f, 22f); lineTo(7f, 19f)
        lineTo(19f, 19f); lineTo(19f, 13f); lineTo(17f, 13f); close()
    }
    val RepeatOne = icon("repeat1") {
        moveTo(7f, 7f); lineTo(17f, 7f); lineTo(17f, 10f); lineTo(21f, 6f); lineTo(17f, 2f); lineTo(17f, 5f)
        lineTo(5f, 5f); lineTo(5f, 11f); lineTo(7f, 11f); close()
        moveTo(17f, 17f); lineTo(7f, 17f); lineTo(7f, 14f); lineTo(3f, 18f); lineTo(7f, 22f); lineTo(7f, 19f)
        lineTo(19f, 19f); lineTo(19f, 13f); lineTo(17f, 13f); close()
        moveTo(13f, 15f); lineTo(13f, 9f); lineTo(12f, 9f); lineTo(10f, 10f); lineTo(10f, 11f); lineTo(11.5f, 11f); lineTo(11.5f, 15f); close()
    }
    val Volume = icon("volume") {
        moveTo(3f, 9f); lineTo(3f, 15f); lineTo(7f, 15f); lineTo(12f, 20f); lineTo(12f, 4f); lineTo(7f, 9f); close()
        moveTo(16.5f, 12f); curveTo(16.5f, 10.23f, 15.48f, 8.71f, 14f, 7.97f); lineTo(14f, 16.02f)
        curveTo(15.48f, 15.29f, 16.5f, 13.77f, 16.5f, 12f); close()
    }
    // ---- 音色ボタン（再生画面）----
    // カセットテープ：本体・窓・2 つのリール・下のヘッド用の切り欠き
    val Cassette = icon("cassette") {
        rect(2f, 5f, 22f, 19f)
        rect(5.5f, 7.5f, 18.5f, 13.5f)
        circle(9f, 10.5f, 1.9f); circle(9f, 10.5f, 0.7f)
        circle(15f, 10.5f, 1.9f); circle(15f, 10.5f, 0.7f)
        moveTo(7.5f, 19f); lineTo(8.7f, 15.8f); lineTo(15.3f, 15.8f); lineTo(16.5f, 19f); close()
    }
    // レコード盤：盤・溝 3 本・ラベル・中心の軸
    val Vinyl = icon("vinyl") {
        circle(12f, 12f, 10f)
        circle(12f, 12f, 8.7f); circle(12f, 12f, 8.2f)
        circle(12f, 12f, 7.3f); circle(12f, 12f, 6.8f)
        circle(12f, 12f, 5.9f); circle(12f, 12f, 5.4f)
        circle(12f, 12f, 4f); circle(12f, 12f, 0.9f)
    }
    // 真空管：ガラスの丸い頭・中の電極・口金・3 本のピン
    val Tube = icon("tube") {
        moveTo(7f, 17f); lineTo(7f, 9f); curveTo(7f, 4.5f, 9.5f, 2.5f, 12f, 2.5f); curveTo(14.5f, 2.5f, 17f, 4.5f, 17f, 9f); lineTo(17f, 17f); close()
        moveTo(8.8f, 16f); lineTo(8.8f, 9.3f); curveTo(8.8f, 5.6f, 10.3f, 4.3f, 12f, 4.3f); curveTo(13.7f, 4.3f, 15.2f, 5.6f, 15.2f, 9.3f); lineTo(15.2f, 16f); close()
        rect(10.3f, 7.5f, 13.7f, 12.5f); rect(11.6f, 12.5f, 12.4f, 15.2f)
        rect(7.5f, 17.6f, 16.5f, 20f)
        rect(9f, 20f, 10f, 22.5f); rect(11.5f, 20f, 12.5f, 22.5f); rect(14f, 20f, 15f, 22.5f)
    }
    // ステレオ：左右 2 台のスピーカー（箱・ウーファー・中心・ツイーター）
    val Stereo = icon("stereo") {
        for (x0 in listOf(1.5f, 13f)) {
            rect(x0, 3f, x0 + 9.5f, 21f)
            circle(x0 + 4.75f, 15f, 3.3f); circle(x0 + 4.75f, 15f, 1.2f)
            circle(x0 + 4.75f, 7.5f, 1.6f)
        }
    }
    // モノラル：中央に 1 台のスピーカー
    val Mono = icon("mono") {
        rect(6.5f, 2f, 17.5f, 22f)
        circle(12f, 15f, 3.9f); circle(12f, 15f, 1.4f)
        circle(12f, 7f, 1.9f)
    }
    // 声（マイク）
    val Mic = icon("mic") {
        moveTo(12f, 14f); curveTo(13.66f, 14f, 14.99f, 12.66f, 14.99f, 11f); lineTo(15f, 5f)
        curveTo(15f, 3.34f, 13.66f, 2f, 12f, 2f); curveTo(10.34f, 2f, 9f, 3.34f, 9f, 5f); lineTo(9f, 11f)
        curveTo(9f, 12.66f, 10.34f, 14f, 12f, 14f); close()
        moveTo(17.3f, 11f); curveTo(17.3f, 14f, 14.76f, 16.1f, 12f, 16.1f); curveTo(9.24f, 16.1f, 6.7f, 14f, 6.7f, 11f); lineTo(5f, 11f)
        curveTo(5f, 14.41f, 7.72f, 17.23f, 11f, 17.72f); lineTo(11f, 21f); lineTo(13f, 21f); lineTo(13f, 17.72f)
        curveTo(16.28f, 17.24f, 19f, 14.42f, 19f, 11f); close()
    }
    // 原音：音符（何も加えない、そのままの音）
    val Original = icon("original") {
        circle(8.5f, 17f, 3.2f); rect(11.7f, 4f, 13.4f, 17f)
        moveTo(13.4f, 4f); curveTo(15.2f, 6.5f, 19f, 7.5f, 18f, 12.5f); curveTo(17.4f, 9.8f, 15.5f, 8.8f, 13.4f, 8.6f); close()
    }
    // ラジカセ：取っ手・本体・左右のスピーカー・中央のカセット窓・上の操作ボタン
    val Boombox = icon("boombox") {
        rect(6f, 3.5f, 18f, 5f); rect(6f, 5f, 7.5f, 8f); rect(16.5f, 5f, 18f, 8f)
        rect(1.5f, 8f, 22.5f, 20f)
        circle(6.3f, 14.3f, 3.3f); circle(6.3f, 14.3f, 1.3f)
        circle(17.7f, 14.3f, 3.3f); circle(17.7f, 14.3f, 1.3f)
        rect(10.4f, 12f, 13.6f, 16.5f); rect(9.6f, 9.3f, 14.4f, 10.5f)
    }
    // カーオーディオ：車の横から見た形（窓 2 つ・車輪）
    val Car = icon("car") {
        moveTo(1.5f, 15f); lineTo(1.5f, 12.3f); lineTo(5f, 11.3f); lineTo(8f, 7f); lineTo(16f, 7f); lineTo(19.2f, 11.3f); lineTo(22.5f, 12.3f); lineTo(22.5f, 15f); close()
        moveTo(8.8f, 8.6f); lineTo(11.5f, 8.6f); lineTo(11.5f, 11f); lineTo(7.1f, 11f); close()
        moveTo(12.5f, 8.6f); lineTo(15.2f, 8.6f); lineTo(17f, 11f); lineTo(12.5f, 11f); close()
        circle(6.5f, 17.4f, 2.3f); circle(6.5f, 17.4f, 0.9f)
        circle(17.5f, 17.4f, 2.3f); circle(17.5f, 17.4f, 0.9f)
    }
    // イヤホン：左右 2 つの本体とつながったコード
    val Earphones = icon("earphones") {
        circle(6f, 6.5f, 3.6f); rect(4.6f, 10.1f, 7.4f, 14.5f)
        circle(18f, 6.5f, 3.6f); rect(16.6f, 10.1f, 19.4f, 14.5f)
        moveTo(5.2f, 14.5f); lineTo(6.8f, 14.5f); lineTo(12f, 19f); lineTo(12f, 20.8f); close()
        moveTo(17.2f, 14.5f); lineTo(18.8f, 14.5f); lineTo(12f, 20.8f); lineTo(12f, 19f); close()
        rect(11.2f, 20.8f, 12.8f, 23f)
    }
    // 歌詞：文字の行と音符
    val Lyrics = icon("lyrics") {
        rect(2.5f, 5f, 14f, 7f); rect(2.5f, 10f, 14f, 12f); rect(2.5f, 15f, 10f, 17f)
        circle(16.5f, 18.5f, 2.6f); rect(18f, 4.5f, 19.6f, 17.8f)
        moveTo(19.6f, 4.5f); curveTo(21.2f, 5.8f, 22.4f, 7.5f, 21.6f, 9.8f); curveTo(21.3f, 8.3f, 20.6f, 7.5f, 19.6f, 7.2f); close()
    }
    // カラオケ：手持ちのマイクと音符（歌声を消して自分で歌う）
    val Karaoke = icon("karaoke") {
        circle(8.5f, 6.5f, 4.2f); rect(5.6f, 6f, 11.4f, 6.9f)
        moveTo(6.3f, 10.9f); lineTo(10.7f, 10.9f); lineTo(9.6f, 21.5f); lineTo(7.4f, 21.5f); close()
        circle(17f, 16.5f, 2.4f); rect(19.4f, 5f, 20.8f, 16f); moveTo(20.8f, 5f); curveTo(22.5f, 6.5f, 23f, 8.5f, 22f, 10.5f); curveTo(22f, 8.8f, 21.5f, 8f, 20.8f, 7.6f); close()
    }
    // ノイズ（ヒス・針音）：細かい点
    val Noise = icon("noise") {
        listOf(3f to 5f, 8f to 3.5f, 14f to 6f, 19f to 3f, 5f to 10f, 11f to 9.5f, 17f to 11f, 2.5f to 15f, 8.5f to 14.5f,
            13.5f to 14f, 19.5f to 16f, 5f to 19.5f, 11f to 19f, 16f to 20f).forEach { (x, y) -> rect(x, y, x + 2f, y + 2f) }
    }
    val Queue = icon("queue") { rect(3f, 6f, 15f, 8f); rect(3f, 10f, 15f, 12f); rect(3f, 14f, 11f, 16f); moveTo(17f, 10f); lineTo(17f, 18f); lineTo(22f, 14f); close() }
    val PlaylistAdd = icon("pladd") { rect(3f, 6f, 15f, 8f); rect(3f, 10f, 15f, 12f); rect(3f, 14f, 11f, 16f); rect(17f, 10f, 19f, 20f); rect(14f, 14f, 22f, 16f) }

    // 貼り付け（クリップボード）
    val Paste = icon("paste") { rect(5f, 4f, 19f, 22f); rect(7f, 6.5f, 17f, 20f); rect(9f, 2f, 15f, 5.5f); rect(9f, 10f, 15f, 11.5f); rect(9f, 14f, 15f, 15.5f) }
    // 写真
    val Photo = icon("photo") { rect(3f, 5f, 21f, 19f); rect(5f, 7f, 19f, 17f); moveTo(6f, 16f); lineTo(10f, 10.5f); lineTo(13f, 14f); lineTo(15f, 12f); lineTo(18f, 16f); close(); rect(15f, 8f, 17f, 10f) }
    // タグに保存（下向きの矢印と受け皿）
    val Save = icon("save") { rect(11f, 3f, 13f, 11f); moveTo(7f, 11f); lineTo(17f, 11f); lineTo(12f, 16.5f); close(); rect(4f, 18.5f, 20f, 20.5f); rect(4f, 15f, 6f, 18.5f); rect(18f, 15f, 20f, 18.5f) }
    // 元に戻す
    val Undo = icon("undo") { moveTo(6.50f, 13.50f); lineTo(6.66f, 12.05f); lineTo(7.14f, 10.68f); lineTo(7.92f, 9.45f); lineTo(8.95f, 8.42f); lineTo(10.18f, 7.64f); lineTo(11.55f, 7.16f); lineTo(13.00f, 7.00f); lineTo(14.45f, 7.16f); lineTo(15.82f, 7.64f); lineTo(17.05f, 8.42f); lineTo(18.08f, 9.45f); lineTo(18.86f, 10.68f); lineTo(19.34f, 12.05f); lineTo(19.50f, 13.50f); lineTo(17.50f, 13.50f); lineTo(17.39f, 12.50f); lineTo(17.05f, 11.55f); lineTo(16.52f, 10.69f); lineTo(15.81f, 9.98f); lineTo(14.95f, 9.45f); lineTo(14.00f, 9.11f); lineTo(13.00f, 9.00f); lineTo(12.00f, 9.11f); lineTo(11.05f, 9.45f); lineTo(10.19f, 9.98f); lineTo(9.48f, 10.69f); lineTo(8.95f, 11.55f); lineTo(8.61f, 12.50f); lineTo(8.50f, 13.50f); close(); moveTo(4.5f, 13.5f); lineTo(10.5f, 13.5f); lineTo(7.5f, 18f); close() }

    // クロスフィード：左右の耳（縦棒）と、左右を行き来する線
    val Crossfeed = icon("crossfeed") { rect(2.5f, 7f, 5.5f, 17f); rect(18.5f, 7f, 21.5f, 17f); moveTo(7f, 8.2f); lineTo(8.2f, 7f); lineTo(17f, 15.8f); lineTo(15.8f, 17f); close(); moveTo(7f, 15.8f); lineTo(10.6f, 12.2f); lineTo(11.8f, 13.4f); lineTo(8.2f, 17f); close(); moveTo(12.2f, 10.6f); lineTo(15.8f, 7f); lineTo(17f, 8.2f); lineTo(13.4f, 11.8f); close() }
    // 音量を連続でそろえる：そろった棒と、上に波
    val LevelWave = icon("levelwave") { rect(4f, 11f, 7f, 20f); rect(10.5f, 11f, 13.5f, 20f); rect(17f, 11f, 20f, 20f); moveTo(3f, 7f); lineTo(7.5f, 4f); lineTo(12f, 7f); lineTo(16.5f, 4f); lineTo(21f, 7f); lineTo(21f, 9.2f); lineTo(16.5f, 6.2f); lineTo(12f, 9.2f); lineTo(7.5f, 6.2f); lineTo(3f, 9.2f); close() }
}
