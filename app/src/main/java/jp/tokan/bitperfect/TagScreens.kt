package jp.tokan.bitperfect

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------- 書き込み（許可の確認 → 書き込み → 一覧の読み直し）

/** 許可を求めてから書き込む仕組み。run(jobs) で開始。 */
internal class TagSaver(val startLazy: (List<Track>, suspend (Track) -> TagChange?) -> Unit, val busy: Boolean, val done: Int, val total: Int) {
    fun start(jobs: List<Pair<Track, TagChange>>) { val m = jobs.toMap(); startLazy(jobs.map { it.first }) { m[it] } }
}

@Composable
internal fun rememberTagSaver(lvm: LibraryViewModel, onFinished: (TagEditor.Result) -> Unit): TagSaver {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<Pair<List<Track>, suspend (Track) -> TagChange?>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var fails by remember { mutableStateOf<List<Pair<Track, String>>?>(null) }
    lateinit var proceed: () -> Unit
    val intentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) proceed() else { busy = false; pending = null }
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) proceed() else { busy = false; pending = null }
    }
    proceed = {
        val jobs = pending
        if (jobs != null) scope.launch {
            when (val g = TagEditor.needsGrant(ctx, jobs.first.map { it.uri })) {
                is TagEditor.Grant.Intent -> intentLauncher.launch(IntentSenderRequest.Builder(g.sender).build())
                is TagEditor.Grant.Permission -> permLauncher.launch(g.name)
                null -> {
                    total = jobs.first.size; done = 0
                    val r = TagEditor.apply(ctx, jobs.first, jobs.second) { n -> done = n }
                    pending = null; busy = false
                    lvm.refresh()
                    onFinished(r)
                    if (r.failed.isNotEmpty()) fails = r.failed
                }
            }
        }
    }
    // 失敗した曲と理由（何が起きたか分かるように）
    fails?.let { f -> WriteFailures(f) { fails = null } }
    return TagSaver({ list, change -> if (!busy) { pending = list to change; busy = true; proceed() } }, busy, done, total)
}

/**
 * 書き換えられなかった曲と理由。許可がないことが原因なら、「すべてのファイルへのアクセス」を
 * 許可する設定画面へ案内する（許可すると、ほかのアプリで保存した曲も確認なしで書き換えられる）。
 */
/** 音楽フォルダを選ぶ（Android のフォルダ選択画面。最初は「Music」を開く）。 */
@Composable
fun rememberMusicFolderPicker(onPicked: () -> Unit = {}): () -> Unit {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val l = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) { MusicFolder.set(ctx, uri); onPicked() }
    }
    return { runCatching { l.launch(android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMusic")) } }
}

@Composable
fun WriteFailures(f: List<Pair<Track, String>>, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val pick = rememberMusicFolderPicker()
    val perm = android.os.Build.VERSION.SDK_INT >= 29 && f.any { TagEditor.isPermissionError(it.second) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(I18n.f("{0} could not be changed", countLabel(f.size, "song"))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (perm) Text("The app is not allowed to change these files. Choose your music folder: the app can then change songs inside that folder only (nothing outside it), without asking each time. Then try again.",
                    Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodyMedium)
                f.take(50).forEach { (t, why) ->
                    androidx.compose.material3.Text(t.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    androidx.compose.material3.Text(why, Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (f.size > 50) Text(I18n.f("…and {0} more", f.size - 50), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (perm) TextButton(onClick = { onDismiss(); pick() }) { Text("Choose music folder") }
            else TextButton(onClick = onDismiss) { Text("OK") }
        },
        dismissButton = { if (perm) TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
internal fun SaveProgress(s: TagSaver) {
    if (!s.busy) return
    Column(Modifier.fillMaxWidth().padding(16.dp, 8.dp)) {
        Text(if (s.total > 0) I18n.f("Saving tags… {0} / {1}", s.done, s.total) else tr("Asking for permission to edit…"), style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(4.dp))
        if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

internal fun resultMessage(r: TagEditor.Result, done: String = "Updated {0}"): String =
    if (r.failed.isEmpty()) I18n.f(done, countLabel(r.ok, "song"))
    else I18n.f("Updated {0}; {1} failed: {2}", countLabel(r.ok, "song"), r.failed.size, r.failed.first().let { "${it.first.displayTitle} (${it.second})" })

// ---------------------------------------------------------------- 曲を選ぶ

/** 編集する曲を選ぶ。絞り込み・全選択ができる。preselect なら最初は全部選んだ状態。 */
@Composable
fun TagSelectScreen(title: String, tracks: List<Track>, preselect: Boolean, nav: LibNav) {
    val list = remember(tracks) { tracks.filter(TagEditor::editable) }
    var q by rememberSaveable { mutableStateOf("") }
    val sel = remember(list) { mutableStateMapOf<String, Boolean>().apply { if (preselect) list.forEach { put(it.uri.toString(), true) } } }
    val shown = remember(list, q) {
        val k = q.trim()
        if (k.isEmpty()) list else list.filter { t -> listOfNotNull(t.title, t.artist, t.albumArtist, t.album, t.fileName).any { it.contains(k, true) } }
    }
    val count = list.count { sel[it.uri.toString()] == true }
    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text(title, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text("Choose the songs to edit", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(16.dp, 8.dp), placeholder = { Text("Filter by title, artist, album") }, singleLine = true)
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val allOn = shown.isNotEmpty() && shown.all { sel[it.uri.toString()] == true }
            Checkbox(allOn, { on -> shown.forEach { sel[it.uri.toString()] = on } })
            Text(if (q.isBlank()) "Select all" else "Select all shown", Modifier.weight(1f))
            Text(I18n.f("{0} selected", count), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
        }
        HorizontalDivider()
        if (list.isEmpty()) Text("No editable songs here (FLAC, MP3, M4A and WAV on this device can be edited).", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.uri.toString() }) { t ->
                val k = t.uri.toString()
                Row(Modifier.fillMaxWidth().clickable { sel[k] = sel[k] != true }.padding(start = 8.dp, end = 16.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(sel[k] == true, { sel[k] = it })
                    Column(Modifier.weight(1f)) {
                        androidx.compose.material3.Text(t.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.material3.Text(
                            listOf(t.displayArtist, t.displayAlbum, if (t.trackNo > 0) "#${t.trackNo}" else "", t.ext).filter { it.isNotEmpty() }.joinToString(" · "),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Surface(tonalElevation = 3.dp) {
            Button(
                onClick = { TagSession.tracks = list.filter { sel[it.uri.toString()] == true }; nav.go(Route.TagEditR) },
                enabled = count > 0, modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp),
            ) { Text(I18n.f("Edit tags of {0}", countLabel(count, "song"))) }
        }
    }
}

// ---------------------------------------------------------------- タグの編集

private enum class Field(val label: String) { TITLE("Title"), ARTIST("Artist"), ALBUM_ARTIST("Album artist"), ALBUM("Album"), YEAR("Year"), TRACK("Track no."), DISC("Disc no.") }

private fun Track.value(f: Field): String = when (f) {
    Field.TITLE -> title.orEmpty(); Field.ARTIST -> artist.orEmpty(); Field.ALBUM_ARTIST -> albumArtist.orEmpty(); Field.ALBUM -> album.orEmpty()
    Field.YEAR -> if (year > 0) "$year" else ""; Field.TRACK -> if (trackNo > 0) "$trackNo" else ""; Field.DISC -> if (discNo > 0) "$discNo" else ""
}

/**
 * 選んだ曲のタグを編集。全曲で同じ値の項目はその値を、違う項目は空欄（「複数の値」）で出し、
 * 書き換えた項目だけを全曲に書き込む。曲名・曲番号は 1 曲のときだけ（複数なら番号を並び順で振り直せる）。
 */
@Composable
fun TagEditScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val tracks = remember { TagSession.tracks }
    val single = tracks.size == 1
    val fields = if (single) Field.entries else Field.entries - Field.TITLE - Field.TRACK
    val common = remember(tracks) { Field.entries.associateWith { f -> tracks.map { it.value(f) }.distinct().singleOrNull() } }
    val values = remember { mutableStateMapOf<Field, String>().apply { Field.entries.forEach { put(it, common[it].orEmpty()) } } }
    val dirty = remember { mutableStateListOf<Field>() }
    var renumber by rememberSaveable { mutableStateOf(false) }
    val saver = rememberTagSaver(lvm) { r -> notify(resultMessage(r)); if (r.failed.isEmpty()) nav.back() }
    // 候補：ライブラリにある名前（入力中の文字を含むもの）
    val artistNames = remember(lib.tracks) { lib.tracks.flatMap { listOfNotNull(it.artist, it.albumArtist) }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key } }
    val albumNames = remember(lib.tracks) { lib.tracks.mapNotNull { it.album }.distinct() }
    var focused by remember { mutableStateOf<Field?>(null) }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (single) tracks.first().fileName else I18n.f("Editing {0}", countLabel(tracks.size, "song")),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!single) Text("Fields left as “multiple values” are not changed. Only the fields you edit are written to every selected song.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            fields.forEach { f ->
                val numeric = f == Field.YEAR || f == Field.TRACK || f == Field.DISC
                OutlinedTextField(
                    values[f].orEmpty(), { v -> values[f] = if (numeric) v.filter(Char::isDigit).take(4) else v; if (f !in dirty) dirty += f },
                    Modifier.fillMaxWidth().onFocus { if (it) focused = f },
                    label = { Text(f.label + if (f in dirty) " ✎" else "") },
                    placeholder = { if (common[f] == null) Text("(multiple values — unchanged)") },
                    singleLine = true,
                    keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
                    trailingIcon = if (f in dirty) ({ IconButton(onClick = { values[f] = common[f].orEmpty(); dirty -= f }) { Icon(Icons.Close, "Undo") } }) else null,
                )
                // 名前の候補（ライブラリ内の表記にそろえやすく）
                if (focused == f && (f == Field.ARTIST || f == Field.ALBUM_ARTIST || f == Field.ALBUM)) {
                    val v = values[f].orEmpty().trim()
                    val pool = if (f == Field.ALBUM) albumNames else artistNames
                    val sug = if (v.length < 1) emptyList() else pool.filter { it.contains(v, true) && it != v }.take(5)
                    sug.forEach { s ->
                        androidx.compose.material3.Text(s, Modifier.fillMaxWidth().clickable { values[f] = s; if (f !in dirty) dirty += f }.padding(12.dp, 6.dp),
                            color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            // 複数曲：「アーティスト」を「アルバムアーティスト」にもコピー／ジャケット画像をネットから
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { TagSession.tracks = tracks; TagSession.coverItem = null; nav.go(Route.CoverR) }) { Text("Get cover art…") }
                // 歌詞：LRCLIB で探してタグに入れる（すでに歌詞の入っている曲はそのまま）
                TextButton(enabled = !saver.busy && dirty.isEmpty(), onClick = { // 編集中は押せない（終わると画面を閉じるため、入力が消えていた）
                    saver.startLazy(tracks) { t ->
                        if (LyricsTags.read(ctx, t.uri) != null) TagChange()
                        else LyricsFetch.find(t)?.let { TagChange(lyrics = it) } ?: throw java.io.IOException("Lyrics not found")
                    }
                }) { Text("Get lyrics") }
                // 日本語で登録された欧米の歌手名・曲名を英語名・原題に
                if (tracks.any { OriginalNames.japanese(it.title) || OriginalNames.japanese(it.artist) })
                    TextButton(onClick = { TagSession.tracks = tracks; nav.go(Route.OriginalNamesR) }) { Text("English names / original titles…") }
                TextButton(onClick = { values[Field.ALBUM_ARTIST] = values[Field.ARTIST].orEmpty(); if (Field.ALBUM_ARTIST !in dirty) dirty += Field.ALBUM_ARTIST },
                    enabled = values[Field.ARTIST].orEmpty().isNotBlank()) { Text("Use artist as album artist") }
            }
            if (!single) Row(Modifier.fillMaxWidth().clickable { renumber = !renumber }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(renumber, { renumber = it })
                Column {
                    Text("Number tracks 1, 2, 3… in the order shown")
                    Text("Order: " + tracks.take(3).joinToString(", ") { it.displayTitle } + if (tracks.size > 3) ", …" else "",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        SaveProgress(saver)
        Surface(tonalElevation = 3.dp) {
            Button(
                enabled = !saver.busy && (dirty.isNotEmpty() || renumber),
                modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp),
                onClick = {
                    fun txt(f: Field) = if (f in dirty) values[f].orEmpty().trim() else null
                    fun num(f: Field) = if (f in dirty) values[f].orEmpty().toIntOrNull() ?: 0 else null
                    val jobs = tracks.mapIndexed { i, t ->
                        t to TagChange(
                            title = txt(Field.TITLE), artist = txt(Field.ARTIST), albumArtist = txt(Field.ALBUM_ARTIST), album = txt(Field.ALBUM),
                            year = txt(Field.YEAR), track = if (renumber) i + 1 else num(Field.TRACK), disc = num(Field.DISC),
                        )
                    }
                    saver.start(jobs)
                },
            ) { Text("Save") }
        }
    }
}

private fun Modifier.onFocus(f: (Boolean) -> Unit) = this.onFocusChanged { f(it.isFocused) }

// ---------------------------------------------------------------- アーティスト名の統一

/**
 * 表記の揺れたアーティスト名（ローマ字と漢字など）を選び、1 つの名前にそろえる。
 * 曲の「アーティスト」「アルバムアーティスト」のどちらかが選んだ名前なら、その項目を書き換える。
 * そろえた組み合わせはルールとして覚え、これからの CD 取り込みにも当てはめる。
 */
@Composable
fun ArtistUnifyScreen(lib: LibState, lvm: LibraryViewModel, nav: LibNav, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val names = remember(lib.tracks) {
        lib.tracks.flatMap { t -> listOfNotNull(t.artist, t.albumArtist).distinct() }.groupingBy { it }.eachCount()
            .entries.map { it.key to it.value }.let { l -> with(Library) { l.sortedByName { it.first } } }
    }
    var q by rememberSaveable { mutableStateOf("") }
    val sel = remember { mutableStateListOf<String>() }
    var dialog by remember { mutableStateOf(false) }
    var rules by remember { mutableStateOf(NameRules.load(ctx)) }
    val saver = rememberTagSaver(lvm) { r -> notify(resultMessage(r)); sel.clear() }
    val shown = remember(names, q) { val k = q.trim(); if (k.isEmpty()) names else names.filter { it.first.contains(k, true) } }

    Column(Modifier.fillMaxSize()) {
        DetailTop(nav)
        Text("Unify artist names", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("Pick the spellings of the same artist (e.g. romaji and kanji), then choose the name to keep.",
            Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(16.dp, 8.dp), placeholder = { Text("Filter artists") }, singleLine = true)
        if (sel.isNotEmpty()) Text(sel.joinToString("  /  "), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp)) {
            items(shown, key = { "n" + it.first }) { (name, n) ->
                Row(Modifier.fillMaxWidth().clickable { if (name in sel) sel -= name else sel += name }.padding(start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(name in sel, { if (it) sel += name else sel -= name })
                    androidx.compose.material3.Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(countLabel(n, "song"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (rules.isNotEmpty()) {
                item {
                    Text("Rules for future CD imports", Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp), style = MaterialTheme.typography.titleSmall)
                    Text("Names from the internet are replaced like this when ripping.", Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(rules.entries.sortedBy { it.value }, key = { "r" + it.key }) { (from, to) ->
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Text("$from → $to", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        IconButton(onClick = { NameRules.remove(ctx, from); rules = NameRules.load(ctx) }) { Icon(Icons.Close, "Delete") }
                    }
                }
            }
        }
        SaveProgress(saver)
        Surface(tonalElevation = 3.dp) {
            Button(onClick = { dialog = true }, enabled = sel.isNotEmpty() && !saver.busy, modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp)) {
                Text(if (sel.size >= 2) I18n.f("Unify {0} names…", sel.size) else tr("Rename…"))
            }
        }
    }

    if (dialog) {
        var pick by remember { mutableStateOf(sel.firstOrNull { MusicBrainzNames.isJapanese(it) } ?: sel.first()) }
        var custom by remember { mutableStateOf("") }
        var learn by remember { mutableStateOf(true) }
        var looking by remember { mutableStateOf(false) }
        val found = remember { mutableStateListOf<String>() }
        val choice = custom.trim().ifEmpty { pick }
        AlertDialog(
            onDismissRequest = { dialog = false },
            title = { Text("Name to keep") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    (sel + found.filter { it !in sel }).forEach { n ->
                        Row(Modifier.fillMaxWidth().clickable { pick = n; custom = "" }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(custom.isBlank() && pick == n, { pick = n; custom = "" })
                            androidx.compose.material3.Text(n + if (n in found && n !in sel) "  (MusicBrainz)" else "", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedTextField(custom, { custom = it }, Modifier.fillMaxWidth(), label = { Text("Or type a name") }, singleLine = true)
                    TextButton(enabled = !looking, onClick = {
                        looking = true
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { sel.flatMap { runCatching { MusicBrainzNames.japanese(it) }.getOrDefault(emptyList()) }.distinct() }
                            found.clear(); found += r; looking = false
                            if (r.isEmpty()) notify(tr("No other spelling found on MusicBrainz"))
                        }
                    }) { Text(if (looking) "Searching…" else "Look up the Japanese name on MusicBrainz") }
                    Row(Modifier.fillMaxWidth().clickable { learn = !learn }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(learn, { learn = it })
                        Text("Also use this name for future CD imports", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = choice.isNotBlank(), onClick = {
                    dialog = false
                    val from = sel.toSet()
                    if (learn) { NameRules.add(ctx, from, choice); rules = NameRules.load(ctx) }
                    val jobs = lib.tracks.filter(TagEditor::editable).mapNotNull { t ->
                        val a = t.artist?.takeIf { it in from && it != choice }?.let { choice }
                        val aa = t.albumArtist?.takeIf { it in from && it != choice }?.let { choice }
                        if (a == null && aa == null) null else t to TagChange(artist = a, albumArtist = aa)
                    }
                    if (jobs.isEmpty()) notify(tr("Nothing to change")) else saver.start(jobs)
                }) { Text(I18n.f("Change {0}", countLabel(lib.tracks.count { t -> t.artist in sel || t.albumArtist in sel }, "song"))) }
            },
            dismissButton = { TextButton(onClick = { dialog = false }) { Text("Cancel") } },
        )
    }
}

/** MusicBrainz でアーティストの日本語表記を探す（名前・別名の検索）。 */
object MusicBrainzNames {
    private val jp = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}]")
    fun isJapanese(s: String) = jp.containsMatchIn(s)

    fun japanese(name: String): List<String> {
        if (isJapanese(name)) return emptyList()
        val q = java.net.URLEncoder.encode("artist:\"$name\" OR alias:\"$name\"", "UTF-8")
        val url = "https://musicbrainz.org/ws/2/artist?query=$q&limit=5&fmt=json"
        Lan.require(url)
        val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 15000
            setRequestProperty("User-Agent", "Tuneingam/1.1 ( https://github.com/gots005252-pixel/bitperfect-music-player )")
            setRequestProperty("Accept", "application/json")
        }
        val json = try { if (c.responseCode == 200) org.json.JSONObject(c.inputStream.bufferedReader().readText()) else return emptyList() } finally { c.disconnect() }
        val arr = json.optJSONArray("artists") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            if (a.optInt("score") < 90) continue
            // その名前（または別名）が検索した表記と一致するアーティストだけ
            val aliases = a.optJSONArray("aliases")?.let { al -> (0 until al.length()).map { al.getJSONObject(it) } } ?: emptyList()
            val matches = a.optString("name").equals(name, true) || a.optString("sort-name").lowercase().replace(",", "").split(' ').filter { it.isNotBlank() }.sorted() == name.lowercase().split(' ').filter { it.isNotBlank() }.sorted() ||
                aliases.any { it.optString("name").equals(name, true) }
            if (!matches) continue
            if (isJapanese(a.optString("name"))) out += a.optString("name")
            aliases.filter { it.optString("locale").startsWith("ja") && isJapanese(it.optString("name")) }.sortedByDescending { it.optBoolean("primary") }.firstOrNull()?.let { out += it.optString("name") }
        }
        return out.distinct()
    }
}
