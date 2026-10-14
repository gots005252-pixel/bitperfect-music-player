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
    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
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
    val Queue = icon("queue") { rect(3f, 6f, 15f, 8f); rect(3f, 10f, 15f, 12f); rect(3f, 14f, 11f, 16f); moveTo(17f, 10f); lineTo(17f, 18f); lineTo(22f, 14f); close() }
    val PlaylistAdd = icon("pladd") { rect(3f, 6f, 15f, 8f); rect(3f, 10f, 15f, 12f); rect(3f, 14f, 11f, 16f); rect(17f, 10f, 19f, 20f); rect(14f, 14f, 22f, 16f) }
}
