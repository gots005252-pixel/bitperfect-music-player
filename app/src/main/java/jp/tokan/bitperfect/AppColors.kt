package jp.tokan.bitperfect

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 文字と背景の色（利用者が選ぶ）。0 は「標準（壁紙に合わせた配色）」。
 * 背景・文字の色から、カード・区切り線・薄い文字などの色も自動で作り、読みやすさ（明るさの差）が足りないときは知らせる。
 */
object AppColors {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)
    var bg by mutableIntStateOf(0); private set
    var fg by mutableIntStateOf(0); private set
    /** 明るい・暗いの選択（端末に合わせる／明るい／暗い）。 */
    const val LIGHT = 1; const val DARK = 2
    var theme by mutableIntStateOf(0); private set
    private var loaded = false

    /** 起動したら前回の続きを自動で流すか（初期値はオン）。 */
    fun resumeOnLaunch(ctx: Context) = prefs(ctx).getBoolean("resumeOnLaunch", true)
    fun setResumeOnLaunch(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("resumeOnLaunch", on).apply()

    fun load(ctx: Context) { if (loaded) return; loaded = true; val p = prefs(ctx); bg = p.getInt("colorBg", 0); fg = p.getInt("colorFg", 0); theme = p.getInt("theme", 0) }

    fun setTheme(ctx: Context, v: Int) { theme = v; prefs(ctx).edit().putInt("theme", v).apply() }

    fun set(ctx: Context, background: Int, text: Int) { bg = background; fg = text; prefs(ctx).edit().putInt("colorBg", background).putInt("colorFg", text).apply() }

    /** 決まった組み合わせ（名前, 背景, 文字）。 */
    val presets: List<Triple<String, Long, Long>> = listOf(
        Triple("Black / white", 0xFF000000, 0xFFFFFFFF),
        Triple("White / black", 0xFFFFFFFF, 0xFF111111),
        Triple("Navy / white", 0xFF0F1B33, 0xFFF2F4F8),
        Triple("Sepia", 0xFFF3EAD7, 0xFF3B2F22),
        Triple("Dark green / cream", 0xFF0F2A22, 0xFFF1EBD8),
        Triple("Black / yellow (high contrast)", 0xFF000000, 0xFFFFE600),
        Triple("Gray / white", 0xFF2B2D31, 0xFFEDEDED),
        Triple("Cream / navy", 0xFFFFF8E7, 0xFF14254A),
    )

    val backgrounds = listOf(0xFF000000, 0xFF121212, 0xFF1E1E1E, 0xFF2B2D31, 0xFF0F1B33, 0xFF0F2A22, 0xFF2A0F1F, 0xFF3A2A12,
        0xFFFFFFFF, 0xFFF5F5F5, 0xFFF3EAD7, 0xFFFFF8E7, 0xFFE8F1FB, 0xFFE9F5EC, 0xFFFBE9EF, 0xFFEDE7F6)
    val texts = listOf(0xFFFFFFFF, 0xFFEDEDED, 0xFFF1EBD8, 0xFFFFE600, 0xFFB8F5C8, 0xFFBFE3FF, 0xFFFFC9D6,
        0xFF000000, 0xFF111111, 0xFF3B2F22, 0xFF14254A, 0xFF0B4D2A, 0xFF5A1030, 0xFF333333)

    /** 明るさの差（WCAG のコントラスト比）。4.5 以上が読みやすい目安。 */
    fun contrast(a: Color, b: Color): Double {
        val la = a.luminance() + 0.05; val lb = b.luminance() + 0.05
        return (maxOf(la, lb) / minOf(la, lb)).toDouble()
    }

    /** 選んだ色を配色に当てはめる（選んでいなければそのまま）。 */
    fun apply(base: ColorScheme): ColorScheme {
        if (bg == 0 && fg == 0) return base
        val b = if (bg != 0) Color(bg) else base.background
        val f = if (fg != 0) Color(fg) else base.onBackground
        val darkBg = b.luminance() < 0.5
        // 強調色は背景で読める明るさのものに
        val primary = if (contrast(base.primary, b) >= 3.0) base.primary else lerp(base.primary, f, 0.6f)
        return base.copy(
            primary = primary,
            background = b, onBackground = f,
            surface = b, onSurface = f,
            surfaceVariant = lerp(b, f, 0.10f), onSurfaceVariant = lerp(f, b, 0.30f),
            surfaceContainerLowest = lerp(b, f, 0.02f), surfaceContainerLow = lerp(b, f, 0.04f), surfaceContainer = lerp(b, f, 0.06f),
            surfaceContainerHigh = lerp(b, f, 0.09f), surfaceContainerHighest = lerp(b, f, 0.12f),
            surfaceBright = lerp(b, f, if (darkBg) 0.12f else 0.0f), surfaceDim = lerp(b, f, if (darkBg) 0.0f else 0.08f),
            inverseSurface = f, inverseOnSurface = b,
            outline = lerp(f, b, 0.55f), outlineVariant = lerp(f, b, 0.80f),
            secondaryContainer = lerp(b, primary, 0.25f), onSecondaryContainer = f,
            primaryContainer = lerp(b, primary, 0.35f), onPrimaryContainer = f,
        )
    }
}

/** 色を選ぶ画面（設定のシートの中身）：組み合わせ・背景・文字。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorPicker(ctx: Context, onDone: () -> Unit) {
    val b = AppColors.bg; val f = AppColors.fg
    val curBg = MaterialTheme.colorScheme.background.toArgb()
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Text and background colors", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Segmented(listOf("0" to tr("System default"), "1" to tr("Light"), "2" to tr("Dark")), AppColors.theme.toString()) { AppColors.setTheme(ctx, it.toInt()) }
        // 見本
        val sb = if (b != 0) Color(b) else MaterialTheme.colorScheme.background
        val sf = if (f != 0) Color(f) else MaterialTheme.colorScheme.onBackground
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(sb).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)).padding(14.dp)) {
            Column {
                androidx.compose.material3.Text(tr("Sample: Song title"), color = sf, fontWeight = FontWeight.SemiBold)
                androidx.compose.material3.Text(tr("Artist · Album"), color = lerp(sf, sb, 0.3f), style = MaterialTheme.typography.bodySmall)
            }
        }
        val c = AppColors.contrast(sb, sf)
        if (c < 4.5) androidx.compose.material3.Text(tr("Text may be hard to read with these colors (low contrast).") + " (" + "%.1f".format(c) + ")",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

        Text("Combinations", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                .clickable { AppColors.set(ctx, 0, 0) }.padding(horizontal = 12.dp, vertical = 8.dp)) { Text("Standard (wallpaper colors)") }
            AppColors.presets.forEach { (name, pb, pf) ->
                Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Color(pb)).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                    .clickable { AppColors.set(ctx, pb.toInt(), pf.toInt()) }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    androidx.compose.material3.Text(tr(name), color = Color(pf))
                }
            }
        }
        @Composable fun Swatches(colors: List<Long>, selected: Int, pick: (Int) -> Unit) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                colors.forEach { v ->
                    val on = selected == v.toInt()
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Color(v))
                        .border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape)
                        .clickable { pick(v.toInt()) }, contentAlignment = Alignment.Center) {
                        if (on) androidx.compose.material3.Text("✓", color = if (Color(v).luminance() > 0.5f) Color.Black else Color.White)
                    }
                }
            }
        }
        Text("Background", fontWeight = FontWeight.SemiBold)
        Swatches(AppColors.backgrounds, b) { v ->
            // 文字の色がまだなら、背景に合う文字の色（白か黒）を一緒に選ぶ
            val text = if (f != 0) f else (if (Color(v).luminance() < 0.5f) Color.White else Color(0xFF111111)).toArgb()
            AppColors.set(ctx, v, text)
        }
        Text("Text", fontWeight = FontWeight.SemiBold)
        Swatches(AppColors.texts, f) { v -> AppColors.set(ctx, if (b != 0) b else curBg, v) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            androidx.compose.material3.TextButton(onClick = { AppColors.set(ctx, 0, 0) }) { Text("Reset") }
            androidx.compose.material3.TextButton(onClick = onDone) { Text("Done") }
        }
    }
}
