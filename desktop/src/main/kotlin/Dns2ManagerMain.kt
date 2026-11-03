import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.jpaver.trianglelist.agent.Dns2Review
import com.jpaver.trianglelist.agent.Dns2Review.Entry
import com.jpaver.trianglelist.agent.Dns2Review.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 電子納品支援(デキスパート DNS2)の登録を、人が見て・直して・反映するアプリ。
 *   Dns2ManagerMainKt <DSSnnn/DNS2> <確定フォルダ> [--drive G:] [--local-drive I:] [--backup <dir>]
 * 確定フォルダに置いたものだけを DB に入れる(置いてない登録は反映で外す)。確定フォルダには DSS と同じ形のフォルダを作る。
 * 図面(SFC)の図面名・縮尺は同じフォルダの DRAWINGF.XML から読む。「反映」はバックアップを取ってから揃える(赤があれば押せない)。
 */
fun main(args: Array<String>) {
    fun opt(n: String) = args.indexOf(n).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
    val pos = args.filterIndexed { i, a -> !a.startsWith("--") && (i == 0 || !args[i - 1].startsWith("--")) }
    require(pos.size >= 2) { "usage: Dns2ManagerMainKt <DSSnnn/DNS2> <確定フォルダ> [--drive G:] [--local-drive I:] [--backup <dir>]" }
    val cfg = Dns2App.Config(File(pos[0]), File(pos[1]), opt("--drive") ?: "G:", opt("--local-drive"),
        File(opt("--backup") ?: File(System.getProperty("user.home"), ".agents/scratch/aicad-denshi/backup").path))
    application {
        Window(onCloseRequest = ::exitApplication, title = "電子納品 登録台帳 — ${cfg.dns2.absoluteFile.parentFile.name}",
            state = rememberWindowState(size = DpSize(1400.dp, 950.dp))) {
            MaterialTheme { Dns2App.Screen(cfg) }
        }
    }
}

object Dns2App {
    data class Config(val dns2: File, val root: File, val sourceDrive: String, val localDrive: String?, val backupDir: File)

    private val thumbCache = ConcurrentHashMap<String, Pair<ImageBitmap?, Int>>()

    private fun thumbOf(e: Entry): Pair<ImageBitmap?, Int> {
        val f = e.file
        val key = (f?.absolutePath ?: "db:${e.docId}") + ":" + (f?.lastModified() ?: 0)
        return thumbCache.getOrPut(key) {
            val (bytes, pages) = when {
                f != null && f.extension.equals("pdf", true) -> Dns2Review.pdfThumb(f, 240)
                e.dbThumb != null -> e.dbThumb to 1
                f != null && f.extension.equals("sfc", true) -> runCatching { thumbnailJpeg(f) }.getOrNull() to 1
                else -> null to 0
            }
            (bytes?.let { runCatching { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }.getOrNull() }) to pages
        }
    }

    private fun color(k: Kind) = when (k) { Kind.OK -> Color(0xFFE7F5E7); Kind.DRAFT -> Color(0xFFEEEEEE); Kind.ACTION -> Color(0xFFFFF6D6); Kind.ERROR -> Color(0xFFFDE8E8) }

    private fun open(f: File?) { f?.let { runCatching { java.awt.Desktop.getDesktop().open(it) } } }

    @Composable
    fun Screen(cfg: Config) {
        var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
        var folders by remember { mutableStateOf<List<Dns2Review.Folder>>(emptyList()) }
        var log by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var filter by remember { mutableStateOf<Kind?>(null) }
        val scope = rememberCoroutineScope()

        fun reload() {
            scope.launch {
                busy = true
                try {
                    val (es, fs) = withContext(Dispatchers.IO) {
                        val fs = Dns2Review.folders(File(cfg.dns2, "DB"))
                        Dns2Review.makeFolderTree(cfg.root, fs)
                        val (plan, base) = Dns2Review.loadPlan(cfg.root, cfg.dns2)
                        Dns2Review.entries(cfg.dns2, plan, base, cfg.localDrive) to fs
                    }
                    entries = es; folders = fs
                } catch (ex: Exception) { log = "読めない: ${ex.message}" }
                busy = false
            }
        }
        fun fileOp(what: String, f: () -> Any) {
            try { f(); log = what; reload() } catch (ex: Exception) { log = "できない: ${ex.message}" }
        }
        LaunchedEffect(Unit) { reload() }

        val counts = entries.groupingBy { it.state.kind }.eachCount()
        val canApply = !busy && entries.isNotEmpty() && (counts[Kind.ERROR] ?: 0) == 0 && (counts[Kind.ACTION] ?: 0) > 0

        Column(Modifier.fillMaxSize().padding(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("DB: ${cfg.dns2.path}", fontSize = 12.sp)
                    Text("確定フォルダ: ${cfg.root.path}　（ここに置いたものだけが DB に入る）", fontSize = 12.sp)
                }
                Button(onClick = { reload() }, enabled = !busy) { Text("読み直す") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = { open(cfg.root) }) { Text("確定フォルダを開く") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = canApply, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFE0A800)), onClick = {
                    scope.launch {
                        busy = true
                        log = try {
                            withContext(Dispatchers.IO) {
                                val bk = Dns2Review.backup(cfg.dns2, cfg.backupDir)
                                (listOf("バックアップ: $bk") + Dns2Review.apply(cfg.dns2, cfg.root, cfg.localDrive, cfg.sourceDrive, thumbnail = ::thumbnailJpeg)).joinToString("\n")
                            }
                        } catch (ex: Exception) { "反映できない: ${ex.message}" }
                        busy = false; reload()
                    }
                }) { Text("反映（黄を揃える）") }
            }
            Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip("全部 ${entries.size}", filter == null, Color.White) { filter = null }
                Chip("確定・登録済み ${counts[Kind.OK] ?: 0}", filter == Kind.OK, color(Kind.OK)) { filter = Kind.OK }
                Chip("反映で直る ${counts[Kind.ACTION] ?: 0}", filter == Kind.ACTION, color(Kind.ACTION)) { filter = Kind.ACTION }
                Chip("要修正 ${counts[Kind.ERROR] ?: 0}", filter == Kind.ERROR, color(Kind.ERROR)) { filter = Kind.ERROR }
                if (busy) { Spacer(Modifier.width(12.dp)); CircularProgressIndicator(Modifier.size(20.dp)) }
            }
            if (log.isNotEmpty()) SelectionContainer { Text(log, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().background(Color(0xFFF2F2F2)).padding(6.dp)) }
            if (entries.isEmpty() && !busy) Text("確定フォルダにも DB にも書類が無い。確定した資料を確定フォルダの該当する場所に置いて「読み直す」。", modifier = Modifier.padding(12.dp))

            val shown = entries.filter { filter == null || it.state.kind == filter }
            val groups = shown.groupBy { (Dns2Review.TYPE_NAME[it.docType] ?: "?") + " ／ " + it.folder }
            LazyColumn(Modifier.fillMaxSize()) {
                for ((head, list) in groups) {
                    item(key = "h:$head") { Text(head, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) }
                    items(list, key = { "${it.docsName}:${it.planLine}:${it.docId}" }) { e ->
                        val inRoot = e.planLine != null
                        EntryRow(e, folders.filter { it.docType == e.docType && it.fldId != e.fldId },
                            onMove = { f -> fileOp("${e.docsName} を「${f.path}」へ移した") { Dns2Review.folderMove(cfg.root, e.source!!, f) } },
                            onRemove = { fileOp("${e.docsName} を確定フォルダから外した(_外した へ移動)") { Dns2Review.folderRemove(cfg.root, e.source!!) } }.takeIf { inRoot },
                            onKeep = { fileOp("${e.docsName} を確定フォルダに写した") { Dns2Review.folderKeep(cfg.root, e.file!!, folders.first { it.fldId == e.fldId }) } }
                                .takeIf { !inRoot && e.file?.isFile == true && e.fldId != null })
                    }
                }
            }
        }
    }

    @Composable
    private fun Chip(label: String, selected: Boolean, bg: Color, onClick: () -> Unit) {
        Box(Modifier.padding(end = 8.dp).background(bg).border(if (selected) 2.dp else 1.dp, if (selected) Color.Black else Color.Gray)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 4.dp)) { Text(label, fontSize = 13.sp) }
    }

    @Composable
    private fun EntryRow(e: Entry, otherFolders: List<Dns2Review.Folder>, onMove: (Dns2Review.Folder) -> Unit, onRemove: (() -> Unit)?, onKeep: (() -> Unit)?) {
        var thumb by remember(e.file?.path, e.docId) { mutableStateOf<Pair<ImageBitmap?, Int>?>(null) }
        LaunchedEffect(e.file?.path, e.file?.lastModified(), e.docId) { thumb = withContext(Dispatchers.IO) { thumbOf(e) } }
        var menu by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).background(color(e.state.kind)).border(1.dp, Color(0xFFCCCCCC)).padding(6.dp)) {
            Box(Modifier.size(170.dp, 120.dp).border(1.dp, Color.Gray).background(Color.White).clickable { open(e.file ?: e.source) }, contentAlignment = Alignment.Center) {
                val t = thumb
                when {
                    t == null -> CircularProgressIndicator(Modifier.size(20.dp))
                    t.first != null -> Image(t.first!!, contentDescription = e.docsName, modifier = Modifier.fillMaxSize())
                    else -> Text("画像なし", fontSize = 11.sp)
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(e.name, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    e.scale?.let { Text("   縮尺 $it", fontSize = 13.sp) }
                    (thumb?.second ?: 0).takeIf { it > 1 }?.let { Text("   $it ページ", fontSize = 12.sp) }
                }
                Text(e.state.label + if (e.state.action.isNotEmpty()) "  → 反映すると: ${e.state.action}" else "",
                    fontWeight = if (e.state.kind == Kind.OK) FontWeight.Normal else FontWeight.Bold, fontSize = 13.sp)
                SelectionContainer {
                    Column {
                        Text(e.docsName + (e.docId?.let { "   書類番号 $it" } ?: ""), fontSize = 12.sp)
                        e.source?.let { Text((if (e.planLine != null) "確定フォルダ: " else "元: ") + it.path, fontSize = 11.sp, color = Color.DarkGray) }
                    }
                }
                Row {
                    TextButton(onClick = { open(e.file ?: e.source) }) { Text("開く") }
                    if (onRemove != null) {
                        if (otherFolders.isNotEmpty()) Box {
                            TextButton(onClick = { menu = true }) { Text("別のフォルダへ移す") }
                            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                otherFolders.forEach { f -> DropdownMenuItem(onClick = { menu = false; onMove(f) }) { Text(f.path) } }
                            }
                        }
                        TextButton(onClick = onRemove) { Text("確定から外す") }
                    }
                    if (onKeep != null) TextButton(onClick = onKeep) { Text("確定フォルダに残す（DB の実物を写す）") }
                }
            }
        }
    }
}
