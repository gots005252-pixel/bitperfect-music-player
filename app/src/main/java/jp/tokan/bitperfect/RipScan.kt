package jp.tokan.bitperfect

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「写真から読む」ボタン：ジャケットの裏（曲目）や歌詞カードを撮る・選ぶ → 文字を読み取る →
 * 番号付きの行を曲名に、ほかの行はタップでアルバム名・アーティスト名に入れる。何枚でも続けて読める。
 */
@Composable
fun ScanFromPhoto(trackNumbers: List<Int>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var titles by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var others by remember { mutableStateOf<List<String>>(emptyList()) }
    var show by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var shot by remember { mutableStateOf<Uri?>(null) }

    fun readImage(uri: Uri, temp: File?) {
        reading = true; error = null
        scope.launch {
            val r = runCatching { withContext(Dispatchers.Default) { TextScan.parse(TextScan.read(ctx, uri), trackNumbers.size) } }
            temp?.delete()
            reading = false
            r.onSuccess { p ->
                // 何枚目かの写真なら足し合わせる（まだ無い番号だけ）
                titles = titles + p.titles.filterKeys { it !in titles }
                others = (others + p.others).distinct().take(30)
                show = true
            }.onFailure { error = it.message ?: it.javaClass.simpleName; show = true }
        }
    }

    var tempFile by remember { mutableStateOf<File?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = shot
        if (ok && u != null) readImage(u, tempFile) else tempFile?.delete()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) readImage(u, null) }

    Box {
        OutlinedButton(onClick = { menu = true }, enabled = !reading) {
            if (reading) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp)) }
            FitText(if (reading) "Reading…" else "Read from a photo")
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text("Take a photo") }, onClick = {
                menu = false
                val f = File(File(ctx.cacheDir, "scan").apply { mkdirs() }, "scan_${System.currentTimeMillis()}.jpg")
                tempFile = f
                val u = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                shot = u
                runCatching { camera.launch(u) }
            })
            DropdownMenuItem(text = { Text("Choose a picture") }, onClick = {
                menu = false
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            })
        }
    }

    if (show) AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("Text from the photo") },
        text = {
            LazyColumn(Modifier.heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                error?.let { e -> item { Text(tr("Couldn’t read the text:") + " " + e, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } }
                item {
                    Text(I18n.f("Track names: {0} of {1}", titles.size, trackNumbers.size), fontWeight = FontWeight.SemiBold)
                    if (titles.isEmpty()) Text("No numbered track list was found. Photograph the side with “1. title 2. title …”.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(titles.toSortedMap().entries.toList().size) { i ->
                    val (n, t) = titles.toSortedMap().entries.toList()[i]
                    androidx.compose.material3.Text("$n. $t", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (others.isNotEmpty()) item {
                    Spacer(Modifier.padding(top = 8.dp))
                    Text("Other text — tap to use as", fontWeight = FontWeight.SemiBold)
                }
                items(others.size) { i ->
                    val o = others[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Text(o, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { Ripper.edit(album = o) }) { FitText("Album") }
                        TextButton(onClick = { Ripper.edit(artist = o) }) { FitText("Artist") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = titles.isNotEmpty(), onClick = {
                val order = trackNumbers
                titles.forEach { (n, t) -> order.getOrNull(n - 1)?.let { Ripper.editTitle(it, t) } }
                show = false
            }) { Text("Use track names") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { show = false; menu = true }) { Text("Another photo") }
                TextButton(onClick = { show = false }) { Text("Close") }
            }
        },
    )
}
