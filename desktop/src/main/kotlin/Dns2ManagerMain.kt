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
 *   Dns2ManagerMainKt <DSSnnn/DNS2> <登録予定表.tsv> [--drive G:] [--local-drive I:] [--backup <dir>]
 * 予定表が正本。画面での名前・フォルダの変更、外す・足すは予定表に書き戻す。「反映」はバックアップを取ってから予定表どおりに揃える(赤があれば押せない)。
 */
fun main(args: Array<String>) {
    fun opt(n: String) = args.indexOf(n).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
    val pos = args.filterIndexed { i, a -> !a.startsWith("--") && (i == 0 || !args[i - 1].startsWith("--")) }
    require(pos.size >= 2) { "usage: Dns2ManagerMainKt <DSSnnn/DNS2> <登録予定表.tsv> [--drive G:] [--local-drive I:] [--backup <dir>]" }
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
    data class Config(val dns2: File, val plan: File, val sourceDrive: String, val localDrive: String?, val backupDir: File)

    private val thumbCache = ConcurrentHashMap<String, Pair<ImageBitmap?, Int>>()

    private fun thumbOf(e: Entry): Pair<ImageBitmap?, Int> {
        val f = e.file
        val key = (f?.absolutePath ?: "db:${e.docId}") + ":" + (f?.lastModified() ?: 0)
        return thumbCache.getOrPut(key) {
            val (bytes, pages) = if (f != null && f.extension.equals("pdf", true)) Dns2Review.pdfThumb(f, 240) else e.dbThumb to 1
            (bytes?.let { runCatching { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }.getOrNull() }) to pages
        }
    }

    private fun color(k: Kind) = when (k) { Kind.OK -> Color(0xFFE7F5E7); Kind.DRAFT -> Color(0xFFEEEEEE); Kind.ACTION -> Color(0xFFFFF6D6); Kind.ERROR -> Color(0xFFFDE8E8) }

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
                        val plan = Dns2Review.parsePlan(cfg.plan.readText())
                        Dns2Review.entries(cfg.dns2, plan, cfg.plan.absoluteFile.parentFile, cfg.localDrive) to Dns2Review.folders(File(cfg.dns2, "DB"))
                    }
                    entries = es; folders = fs
                } catch (ex: Exception) { log = "読めない: ${ex.message}" }
                busy = false
            }
        }
        fun editPlan(what: String, f: (String) -> String) {
            try { cfg.plan.writeText(f(cfg.plan.readText())); log = "予定表を直した: $what"; reload() } catch (ex: Exception) { log = "直せない: ${ex.message}" }
        }
        LaunchedEffect(Unit) { reload() }

        val counts = entries.groupingBy { it.state.kind }.eachCount()
        val canApply = !busy && entries.isNotEmpty() && (counts[Kind.ERROR] ?: 0) == 0 && (counts[Kind.ACTION] ?: 0) > 0

        Column(Modifier.fillMaxSize().padding(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("DB: ${cfg.dns2.path}", fontSize = 12.sp)
                    Text("予定表: ${cfg.plan.path}", fontSize = 12.sp)
                }
                Button(onClick = { reload() }, enabled = !busy) { Text("読み直す") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = { runCatching { java.awt.Desktop.getDesktop().open(cfg.plan) } }) { Text("予定表を開く") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = canApply, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFE0A800)), onClick = {
                    scope.launch {
                        busy = true
                        log = try {
                            withContext(Dispatchers.IO) {
                                val bk = Dns2Review.backup(cfg.dns2, cfg.backupDir)
                                (listOf("バックアップ: $bk") + Dns2Review.apply(cfg.dns2, cfg.plan, cfg.localDrive, cfg.sourceDrive)).joinToString("\n")
                            }
                        } catch (ex: Exception) { "反映できない: ${ex.message}" }
                        busy = false; reload()
                    }
                }) { Text("反映（黄を揃える）") }
            }
            Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip("全部 ${entries.size}", filter == null, Color.White) { filter = null }
                FilterChip("予定どおり ${counts[Kind.OK] ?: 0}", filter == Kind.OK, color(Kind.OK)) { filter = Kind.OK }
                FilterChip("作業中 ${counts[Kind.DRAFT] ?: 0}", filter == Kind.DRAFT, color(Kind.DRAFT)) { filter = Kind.DRAFT }
                FilterChip("反映で直る ${counts[Kind.ACTION] ?: 0}", filter == Kind.ACTION, color(Kind.ACTION)) { filter = Kind.ACTION }
                FilterChip("要修正 ${counts[Kind.ERROR] ?: 0}", filter == Kind.ERROR, color(Kind.ERROR)) { filter = Kind.ERROR }
                if (busy) { Spacer(Modifier.width(12.dp)); CircularProgressIndicator(Modifier.size(20.dp)) }
            }
            if (log.isNotEmpty()) SelectionContainer { Text(log, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().background(Color(0xFFF2F2F2)).padding(6.dp)) }

            val shown = entries.filter { filter == null || it.state.kind == filter }
            val groups = shown.groupBy { (Dns2Review.TYPE_NAME[it.docType] ?: "?") + " ／ " + it.folder }
            LazyColumn(Modifier.fillMaxSize()) {
                for ((head, list) in groups) {
                    item(key = "h:$head") { Text(head, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) }
                    items(list, key = { "${it.docsName}:${it.planLine}:${it.docId}" }) { e ->
                        EntryRow(e, folders.filter { it.docType == e.docType }, cfg,
                            onName = { n -> editPlan("${e.planLine} 行目の名前") { Dns2Review.planSetName(it, e.planLine!!, n) } },
                            onFolder = { f -> editPlan("${e.planLine} 行目のフォルダ") { Dns2Review.planSetFolder(it, e.planLine!!, f) } },
                            onConfirm = { yes -> editPlan("${e.planLine} 行目を${if (yes) "確定" else "作業中に"}") {
                                if (yes) Dns2Review.planConfirm(it, e.planLine!!, java.time.LocalDateTime.now()) else Dns2Review.planUnconfirm(it, e.planLine!!) } },
                            onRemove = { editPlan("${e.planLine} 行目を外した") { Dns2Review.planRemove(it, e.planLine!!, "画面で外した ${java.time.LocalDate.now()}") } },
                            onAdd = { editPlan("${e.docsName} を予定に足した") { t -> Dns2Review.planAdd(t, e.folder, e.source?.let { Dns2Review.planPath(cfg.plan.absoluteFile.parentFile, it) } ?: e.docsName, e.name) } })
                    }
                }
            }
        }
    }

    @Composable
    private fun FilterChip(label: String, selected: Boolean, bg: Color, onClick: () -> Unit) {
        Box(Modifier.padding(end = 8.dp).background(bg).border(if (selected) 2.dp else 1.dp, if (selected) Color.Black else Color.Gray)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 4.dp)) { Text(label, fontSize = 13.sp) }
    }

    @Composable
    private fun EntryRow(e: Entry, sameType: List<Dns2Review.Folder>, cfg: Config, onName: (String?) -> Unit, onFolder: (String) -> Unit, onConfirm: (Boolean) -> Unit, onRemove: () -> Unit, onAdd: () -> Unit) {
        var thumb by remember(e.file?.path, e.docId) { mutableStateOf<Pair<ImageBitmap?, Int>?>(null) }
        LaunchedEffect(e.file?.path, e.file?.lastModified(), e.docId) { thumb = withContext(Dispatchers.IO) { thumbOf(e) } }
        var name by remember(e.name) { mutableStateOf(e.name) }
        var menu by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).background(color(e.state.kind)).border(1.dp, Color(0xFFCCCCCC)).padding(6.dp)) {
            Box(Modifier.size(170.dp, 120.dp).border(1.dp, Color.Gray).background(Color.White)
                .clickable { (e.file ?: e.source)?.let { runCatching { java.awt.Desktop.getDesktop().open(it) } } }, contentAlignment = Alignment.Center) {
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
                    if (e.planLine != null) {
                        OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("名前") }, modifier = Modifier.width(420.dp))
                        Spacer(Modifier.width(6.dp))
                        TextButton(enabled = name.trim() != e.name, onClick = { onName(name.trim()) }) { Text("名前を予定表へ") }
                    } else Text(e.name, fontWeight = FontWeight.Bold)
                    (thumb?.second ?: 0).takeIf { it > 1 }?.let { Text("  $it ページ", fontSize = 12.sp) }
                }
                Text(e.state.label + if (e.state.action.isNotEmpty()) "  → 反映すると: ${e.state.action}" else "",
                    fontWeight = if (e.state.kind == Kind.OK) FontWeight.Normal else FontWeight.Bold, fontSize = 13.sp)
                SelectionContainer {
                    Column {
                        Text(e.docsName + (e.planLine?.let { "   予定表 $it 行目" } ?: "") + (e.docId?.let { "   書類番号 $it" } ?: ""), fontSize = 12.sp)
                        e.source?.let { Text("元: ${it.path}", fontSize = 11.sp, color = Color.DarkGray) }
                    }
                }
                Row {
                    TextButton(onClick = { (e.file ?: e.source)?.let { runCatching { java.awt.Desktop.getDesktop().open(it) } } }) { Text("開く") }
                    if (e.planLine != null) {
                        val draft = e.state == Dns2Review.State.DRAFT || e.state == Dns2Review.State.DRAFT_REGISTERED
                        if (draft || e.state == Dns2Review.State.EDITED_AFTER_CONFIRM)
                            Button(onClick = { onConfirm(true) }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF2E7D32), contentColor = Color.White)) {
                                Text(if (draft) "中身を見た・確定する" else "直した版で確定し直す")
                            }
                        else TextButton(onClick = { onConfirm(false) }) { Text("作業中に戻す") }
                        Box {
                            TextButton(onClick = { menu = true }) { Text("フォルダを変える") }
                            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                                sameType.forEach { f -> DropdownMenuItem(onClick = { menu = false; onFolder(f.path) }) { Text(f.path) } }
                            }
                        }
                        TextButton(onClick = onRemove) { Text("予定から外す") }
                    } else if (e.docId != null) {
                        TextButton(onClick = onAdd) { Text("予定に足す（残す）") }
                    }
                }
            }
        }
    }
}
