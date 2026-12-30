package jp.tokan.bitperfect

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** ジャケット。bitmap が無ければアルバム ID からサムネイルを読み、それも無ければ音符。 */
@Composable
fun AlbumArt(albumId: Long, modifier: Modifier, corner: Dp = 8.dp, bitmap: Bitmap? = null, artUrl: String? = null, track: android.net.Uri? = null) {
    val ctx = LocalContext.current
    // 読み込み済みならすぐ表示（スクロールで戻ったときに一瞬消えない）
    val thumb by produceState(bitmap ?: if (artUrl == null) Library.peekArt(albumId, track, 320) else null, albumId, bitmap, artUrl, Library.artGen) {
        if (value != null && bitmap == null && artUrl == null && Library.peekArt(albumId, track, 320) === value) return@produceState
        value = bitmap ?: withContext(Dispatchers.IO) {
            if (artUrl != null) Library.remoteArt(artUrl) else Library.albumArt(ctx, albumId, track, 320)
        }
    }
    Box(
        modifier.clip(RoundedCornerShape(corner)).background(
            Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.tertiaryContainer))
        ),
        contentAlignment = Alignment.Center,
    ) {
        val b = thumb
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Note, null, Modifier.fillMaxSize(0.4f), tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f))
    }
}

/** 曲メニューで使う操作。 */
class TrackActions(
    val playNext: (Track) -> Unit,
    val enqueue: (Track) -> Unit,
    val addToPlaylist: (Track) -> Unit,
    val editTags: ((Track) -> Unit)? = null,
    val saveLyrics: ((Track, String) -> Unit)? = null, // 歌詞をタグに書き込む（許可の確認つき）
)

/** 曲の複数選択（長押しで始める。画面を移っても選んだまま。版194）。 */
object Selection {
    val tracks = androidx.compose.runtime.mutableStateListOf<Track>()
    fun has(t: Track) = tracks.any { it.uri == t.uri }
    fun toggle(t: Track) { if (!tracks.removeAll { it.uri == t.uri }) tracks.add(t) }
}

/** 選んでいる間だけ下に出す帯：曲数と、まとめて行う操作。 */
@Composable
fun SelectionBar(playNext: (List<Track>) -> Unit, enqueue: (List<Track>) -> Unit, addToPlaylist: (List<Track>) -> Unit) {
    if (Selection.tracks.isEmpty()) return
    fun run(f: (List<Track>) -> Unit) { val l = Selection.tracks.toList(); Selection.tracks.clear(); f(l) }
    androidx.compose.material3.Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Selection.tracks.clear() }) { Icon(Icons.Close, "Clear selection") }
            FitText(I18n.f("{0} selected", Selection.tracks.size), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, translate = false)
            IconButton(onClick = { run(playNext) }) { Icon(Icons.Next, "Play next") }
            IconButton(onClick = { run(enqueue) }) { Icon(Icons.Queue, "Add to queue") }
            IconButton(onClick = { run(addToPlaylist) }) { Icon(Icons.Playlist, "Add to playlist…") }
        }
    }
}

/** 曲の1行（長押しで複数選択。selectable = false なら選べない）。leading は曲番号やジャケット。extraMenu で画面固有の項目（プレイリストから削除など）を足せる。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun TrackRow(
    t: Track,
    onClick: () -> Unit,
    actions: TrackActions,
    highlighted: Boolean = false,
    leading: @Composable (() -> Unit)? = { AlbumArt(t.albumId, Modifier.size(48.dp), 6.dp, artUrl = t.artUrl, track = if (t.isRemote) null else t.uri) },
    secondary: String = t.subtitle,
    extraMenu: List<Pair<String, () -> Unit>> = emptyList(),
    selectable: Boolean = true,
) {
    val canPick = selectable && !t.live && !t.podcast
    val picking = canPick && Selection.tracks.isNotEmpty()
    val picked = picking && Selection.has(t)
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = { if (picking) Selection.toggle(t) else onClick() }, onLongClickLabel = tr("Select"), onLongClick = if (canPick) ({ Selection.toggle(t) }) else null)
            .semantics { if (picking) selected = picked }
            .background(if (picked) MaterialTheme.colorScheme.primaryContainer else if (highlighted) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f) else Color.Transparent)
            .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (picked) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { androidx.compose.material3.Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge) }
        else leading?.invoke()
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (highlighted) MaterialTheme.colorScheme.primary else Color.Unspecified,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(secondary, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // 右端：形式・量子化ビット数（上）、ビットレート・長さ（下）
        if (!t.live && !t.podcast && (t.formatLabel.isNotEmpty() || t.durationMs > 0)) Column(horizontalAlignment = Alignment.End) {
            if (t.formatLabel.isNotEmpty()) androidx.compose.material3.Text(t.formatLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
            androidx.compose.material3.Text(listOf(t.bitrateLabel, if (t.durationMs > 0) fmtTime(t.durationMs) else "").filter { it.isNotEmpty() }.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        } else if (t.durationMs > 0) Text(fmtTime(t.durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.More, "Menu") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                val item = @Composable { label: String, f: () -> Unit -> DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; f() }) }
                item("Play next") { actions.playNext(t) }
                item("Add to queue") { actions.enqueue(t) }
                item("Add to playlist…") { actions.addToPlaylist(t) }
                if (!t.live && !t.podcast) {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    item(if (Taste.liked(ctx, t)) "Remove like" else "Like") { Taste.toggle(ctx, t, "liked") }
                    item(if (Taste.blocked(ctx, t)) "Allow in recommendations" else "Don’t recommend again") { Taste.toggle(ctx, t, "blocked") }
                }
                extraMenu.forEach { (label, f) -> item(label, f) }
                actions.editTags?.takeIf { TagEditor.editable(t) }?.let { e -> item("Edit tags…") { e(t) } }
            }
        }
    }
}

/** 「プレイリストに追加」ダイアログ。既存を選ぶか、新規作成。 */
@Composable
fun AddToPlaylistDialog(
    playlists: List<Playlist>,
    count: Int,
    onPick: (Long) -> Unit,
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var creating by remember { mutableStateOf(playlists.isEmpty()) }
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (count > 1) I18n.f("Add {0} songs to playlist", count) else "Add to playlist") },
        text = {
            if (creating) {
                OutlinedTextField(name, { name = it }, label = { FitText("New playlist name") }, singleLine = true)
            } else {
                LazyColumn {
                    item {
                        Row(Modifier.fillMaxWidth().clickable { creating = true }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Add, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Text("New playlist", color = MaterialTheme.colorScheme.primary)
                        }
                        HorizontalDivider()
                    }
                    items(playlists, key = { it.id }) { p ->
                        Text(
                            "${p.name} (${p.uris.size})",
                            Modifier.fillMaxWidth().clickable { onPick(p.id) }.padding(vertical = 12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (creating) TextButton(onClick = { onCreate(name.trim()) }, enabled = name.isNotBlank()) { Text("Create & add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun NameDialog(title: String, initial: String, confirm: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun Section(title: String, hint: String?, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
fun Item(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun totalTime(tracks: List<Track>): String {
    val min = tracks.sumOf { maxOf(0, it.durationMs) } / 60000
    return if (min >= 60) I18n.f("{0} h {1} min", min / 60, min % 60) else I18n.f("{0} min", min)
}
