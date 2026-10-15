package jp.tokan.bitperfect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Round tinted pictogram used at the start of setting rows. */
@Composable
fun Pictogram(icon: ImageVector, active: Boolean = true, tint: Color? = null) {
    Box(
        Modifier.size(40.dp).clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint ?: if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** ⓘ button that opens a short explanation (keeps long text off the screen). */
@Composable
fun InfoButton(title: String, text: String) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, Modifier.size(36.dp)) {
        Icon(Icons.Info2, "About $title", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = { open = false }) { Text("OK") } },
    )
}

/** One settings row: pictogram · title (+ one short line) · trailing control. */
@Composable
fun SettingRow(
    icon: ImageVector,
    title: String,
    sub: String? = null,
    active: Boolean = true,
    info: Pair<String, String>? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Pictogram(icon, active)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FitText(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge)
                if (info != null) InfoButton(info.first, info.second)
            }
            if (sub != null) FitText(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

@Composable
fun SwitchRow(icon: ImageVector, title: String, sub: String?, checked: Boolean, info: Pair<String, String>? = null, onChange: (Boolean) -> Unit) =
    SettingRow(icon, title, sub, active = checked, info = info, onClick = { onChange(!checked) }) {
        Switch(checked = checked, onCheckedChange = onChange)
    }

@Composable
fun Chevron() = Icon(Icons.Chevron, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)

/**
 * 1 行に収める文字表示：はみ出すときは文字を少しずつ小さくし（最小 70%）、それでも入らなければ「…」で省略する。
 * 改行でレイアウトが崩れるのを防ぐため、ボタン・タブ・チップ・見出しなどに使う。
 */
@Composable
fun FitText(
    text: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = androidx.compose.material3.LocalTextStyle.current,
    color: Color = Color.Unspecified,
    fontWeight: androidx.compose.ui.text.font.FontWeight? = null,
    textAlign: androidx.compose.ui.text.style.TextAlign? = null,
    translate: Boolean = true,
) {
    val shown = if (translate) tr(text) else text
    var scale by remember(shown, style) { mutableStateOf(1f) }
    var ready by remember(shown, style) { mutableStateOf(false) }
    val size = if (style.fontSize.isSpecified) style.fontSize else androidx.compose.ui.unit.TextUnit.Unspecified
    androidx.compose.material3.Text(
        shown,
        modifier.drawWithContent { if (ready) drawContent() },
        color = color, fontWeight = fontWeight, textAlign = textAlign, maxLines = 1, softWrap = false,
        overflow = if (scale <= 0.7f) TextOverflow.Ellipsis else TextOverflow.Clip,
        style = if (size.isSpecified) style.copy(fontSize = size * scale) else style,
        onTextLayout = { r ->
            if (r.hasVisualOverflow && scale > 0.7f && size.isSpecified) scale = (scale - 0.06f).coerceAtLeast(0.7f) else ready = true
        },
    )
}

/**
 * 区切りボタン（横一列・等分・折り返さない）。選択肢の文字は 1 行に収まるよう自動で縮める。
 */
@Composable
fun Segmented(options: List<Pair<String, String>>, selected: String, modifier: Modifier = Modifier, enabled: Boolean = true, onSelect: (String) -> Unit) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp)
    Row(
        modifier.fillMaxWidth().height(36.dp).clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape),
    ) {
        options.forEachIndexed { i, (id, label) ->
            val on = id == selected
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable(enabled = enabled) { onSelect(id) }.padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                FitText(label, style = MaterialTheme.typography.labelLarge, translate = false,
                    fontWeight = if (on) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                    color = when {
                        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        on -> MaterialTheme.colorScheme.onSecondaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    })
            }
            if (i < options.lastIndex) Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outline))
        }
    }
}
