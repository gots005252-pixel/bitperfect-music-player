package jp.tokan.bitperfect

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** アイコンライブラリ（数 MB）を入れずに、必要なアイコンだけパスで定義する。 */
object AppIcons {
    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .apply { path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd, pathBuilder = block) }
            .build()

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, true, true, cx + r, cy)
        arcTo(r, r, 0f, true, true, cx - r, cy)
        close()
    }

    private fun PathBuilder.poly(vararg p: Float) {
        moveTo(p[0], p[1])
        for (i in 2 until p.size step 2) lineTo(p[i], p[i + 1])
        close()
    }

    val Play = icon("play") { poly(8f, 5f, 19f, 12f, 8f, 19f) }
    val Pause = icon("pause") { poly(6f, 5f, 10f, 5f, 10f, 19f, 6f, 19f); poly(14f, 5f, 18f, 5f, 18f, 19f, 14f, 19f) }
    val Stop = icon("stop") { poly(6f, 6f, 18f, 6f, 18f, 18f, 6f, 18f) }
    val Next = icon("next") { poly(6f, 6f, 14.5f, 12f, 6f, 18f); poly(16f, 6f, 18f, 6f, 18f, 18f, 16f, 18f) }
    val Prev = icon("prev") { poly(6f, 6f, 8f, 6f, 8f, 18f, 6f, 18f); poly(9.5f, 12f, 18f, 6f, 18f, 18f) }
    val Note = icon("note") {
        moveTo(12f, 3f); lineTo(12f, 13.55f)
        curveTo(11.41f, 13.21f, 10.73f, 13f, 10f, 13f)
        curveTo(7.79f, 13f, 6f, 14.79f, 6f, 17f); curveTo(6f, 19.21f, 7.79f, 21f, 10f, 21f)
        curveTo(12.21f, 21f, 14f, 19.21f, 14f, 17f); lineTo(14f, 7f); lineTo(18f, 7f); lineTo(18f, 3f); close()
    }
    val Folder = icon("folder") {
        moveTo(10f, 4f); lineTo(4f, 4f); curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f); lineTo(2f, 18f)
        curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f); lineTo(20f, 20f); curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
        lineTo(22f, 8f); curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f); lineTo(12f, 6f); close()
    }
    val Add = icon("add") { poly(11f, 5f, 13f, 5f, 13f, 11f, 19f, 11f, 19f, 13f, 13f, 13f, 13f, 19f, 11f, 19f, 11f, 13f, 5f, 13f, 5f, 11f, 11f, 11f) }
    val Info = icon("info") { circle(12f, 12f, 10f); poly(11f, 11f, 13f, 11f, 13f, 17f, 11f, 17f); poly(11f, 7f, 13f, 7f, 13f, 9f, 11f, 9f) }
    val Person = icon("person") {
        circle(12f, 8f, 4f)
        moveTo(4f, 20f); curveTo(4f, 16f, 8f, 14f, 12f, 14f); curveTo(16f, 14f, 20f, 16f, 20f, 20f); close()
    }
    val Album = icon("album") { circle(12f, 12f, 10f); circle(12f, 12f, 2.5f) }
    val Playlist = icon("playlist") {
        poly(3f, 6f, 15f, 6f, 15f, 8f, 3f, 8f); poly(3f, 11f, 15f, 11f, 15f, 13f, 3f, 13f); poly(3f, 16f, 11f, 16f, 11f, 18f, 3f, 18f)
        poly(14f, 15f, 14f, 21f, 20f, 18f)
    }
    val More = icon("more") { circle(12f, 5f, 2f); circle(12f, 12f, 2f); circle(12f, 19f, 2f) }
    val Search = icon("search") { circle(10f, 10f, 6.5f); circle(10f, 10f, 4.5f); poly(15.6f, 14.2f, 21f, 19.5f, 19.5f, 21f, 14.2f, 15.6f) }
    val Back = icon("back") { poly(20f, 11f, 7.83f, 11f, 13.42f, 5.41f, 12f, 4f, 4f, 12f, 12f, 20f, 13.41f, 18.59f, 7.83f, 13f, 20f, 13f) }
    val Close = icon("close") {
        poly(19f, 6.41f, 17.59f, 5f, 12f, 10.59f, 6.41f, 5f, 5f, 6.41f, 10.59f, 12f, 5f, 17.59f, 6.41f, 19f, 12f, 13.41f, 17.59f, 19f, 19f, 17.59f, 13.41f, 12f)
    }
}
