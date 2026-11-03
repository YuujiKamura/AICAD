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
import com.jpaver.trianglelist.agent.Dns2Register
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
 *   Dns2ManagerMainKt <DSSnnn/DNS2> <登録フォルダ> [--drive G:] [--local-drive I:] [--backup <dir>]
 * 登録フォルダの下に「仮登録」と「本登録」の 2 つの群(どちらも DSS と同じフォルダ分け)。デキスパートと同期するのは本登録だけ。
 * 仮登録 → 本登録、本登録 → 仮登録 はファイルを移すだけ。「デキスパートに同期」でバックアップを取ってから DB を本登録と同じにする(✕ があれば押せない)。
 * 図面(SFC)の図面名・縮尺は同じフォルダの DRAWINGF.XML から読む。
 */
fun main(args: Array<String>) {
    fun opt(n: String) = args.indexOf(n).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
    val pos = args.filterIndexed { i, a -> !a.startsWith("--") && (i == 0 || !args[i - 1].startsWith("--")) }
    require(pos.size >= 2) { "usage: Dns2ManagerMainKt <DSSnnn/DNS2> <登録フォルダ> [--drive G:] [--local-drive I:] [--backup <dir>]" }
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

    private fun open(f: File?) { f?.let { runCatching { java.awt.Desktop.getDesktop().open(it) } } }

    private val RED = Color(0xFFC62828)

    /** 本登録の 1 件の状態(デキスパートとの同期) */
    private fun say(s: Dns2Review.State): Pair<String, Color> = when (s) {
        Dns2Review.State.SAME -> "同期済み" to Color(0xFF2E7D32)
        Dns2Review.State.PENDING, Dns2Review.State.RENAME, Dns2Review.State.CHANGED, Dns2Review.State.WRONG_FOLDER -> "未同期" to Color(0xFF1565C0)
        Dns2Review.State.UNPLANNED, Dns2Review.State.DRAFT_REGISTERED, Dns2Review.State.DRAFT -> "デキスパートにだけある" to Color(0xFFE65100)
        Dns2Review.State.NO_FOLDER -> "✕ 置き場所不明" to RED
        Dns2Review.State.DUPLICATE -> "✕ 名前が重複" to RED
        Dns2Review.State.NO_DRAWING_INFO -> "✕ 図面名・縮尺が不明" to RED
        Dns2Review.State.EDITED_AFTER_CONFIRM -> "✕ 本登録後に変更" to RED
        Dns2Review.State.SOURCE_GONE, Dns2Review.State.NO_FILE -> "✕ ファイルが不在" to RED
    }

    private fun signature(cfg: Config): Long =
        cfg.root.walkTopDown().filter { it.isFile }.sumOf { it.lastModified() xor it.length() xor it.path.hashCode().toLong() } +
            File(cfg.dns2, "DB/Docs.DAT").lastModified()

    /** 仮登録の 1 件 */
    data class Draft(val file: File, val name: String, val folder: String)

    @Composable
    fun Screen(cfg: Config) {
        val prov = Dns2Review.provisional(cfg.root); val offi = Dns2Review.official(cfg.root)
        var official by remember { mutableStateOf<List<Entry>>(emptyList()) }
        var drafts by remember { mutableStateOf<List<Draft>>(emptyList()) }
        var msg by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        suspend fun load() {
            try {
                withContext(Dispatchers.IO) {
                    val fs = Dns2Review.folders(File(cfg.dns2, "DB"))
                    Dns2Review.makeFolderTree(prov, fs); Dns2Review.makeFolderTree(offi, fs)
                    val (plan, base) = Dns2Review.loadPlan(offi, cfg.dns2)
                    Dns2Review.entries(cfg.dns2, plan, base, cfg.localDrive) to
                        Dns2Review.provisionalItems(cfg.root, fs).map { p ->
                            Draft(File(prov, p.path), p.name ?: Dns2Register.docName(File(p.path).nameWithoutExtension), p.folder)
                        }
                }.let { (o, d) -> official = o; drafts = d }
            } catch (ex: Exception) { msg = "エラー: ${ex.message}" }
        }
        LaunchedEffect(Unit) {
            var last = -1L
            while (true) {
                val sig = withContext(Dispatchers.IO) { runCatching { signature(cfg) }.getOrDefault(0L) }
                if (sig != last && !busy) { last = sig; load() }
                kotlinx.coroutines.delay(2000)
            }
        }
        fun fileOp(f: () -> Any) { try { f(); msg = "" } catch (ex: Exception) { msg = "エラー: ${ex.message}" } }

        val inOfficial = official.filter { it.planLine != null }
        val extras = official.filter { it.planLine == null }          // デキスパートにだけある(本登録に無い)
        val extraNames = extras.map { it.docsName.uppercase() }.toSet()
        val notStaged = extras.filter { e -> drafts.none { it.file.name.equals(e.docsName, true) } && e.file?.isFile == true && e.fldId != null }
        val changes = official.count { it.state.kind == Kind.ACTION }
        val errors = official.count { it.state.kind == Kind.ERROR }

        Column(Modifier.fillMaxSize().padding(10.dp)) {
            if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "h:official") {
                    Row(Modifier.padding(top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("本登録（デキスパートと同期）", fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Button(enabled = !busy && changes > 0 && errors == 0, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFE65100), contentColor = Color.White), onClick = {
                            scope.launch {
                                busy = true
                                msg = try {
                                    withContext(Dispatchers.IO) {
                                        Dns2Review.backup(cfg.dns2, cfg.backupDir)
                                        val r = Dns2Review.apply(cfg.dns2, offi, cfg.localDrive, cfg.sourceDrive, thumbnail = ::thumbnailJpeg)
                                        "同期の結果：追加 ${r.count { it.startsWith("登録") }}・削除 ${r.count { it.startsWith("削除") }}・変更 ${r.count { !it.startsWith("登録") && !it.startsWith("削除") && !it.startsWith("揃") }}"
                                    }
                                } catch (ex: Exception) { "エラー: ${ex.message}" }
                                load(); busy = false
                            }
                        }) { Text("デキスパートに同期（${changes}件）") }
                    }
                }
                item(key = "n:official") { Text("本登録したものだけがデキスパートに同期されます。", fontSize = 13.sp, color = Color.DarkGray, modifier = Modifier.padding(bottom = 4.dp)) }
                if (inOfficial.isEmpty()) item(key = "e:official") { Text("なし", color = Color.Gray, modifier = Modifier.padding(8.dp)) }
                items(inOfficial, key = { "o:${it.docsName}:${it.planLine}:${it.docId}" }) { e ->
                    val (word, c) = say(e.state)
                    Line(e.file ?: e.source, e.name, e.folder, word, c, "仮登録に戻す" to { fileOp { Dns2Review.moveBetween(offi, prov, e.source!!) } }, Color(0xFF9E9E9E))
                }
                if (extras.isNotEmpty()) item(key = "x:official") {
                    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("本登録に無く、デキスパートにだけある書類 ${extras.size}件（同期すると削除）", color = Color(0xFFE65100), fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (notStaged.isNotEmpty()) Button(onClick = { fileOp { notStaged.forEach { e -> Dns2Review.folderKeep(prov, e.file!!, Dns2Review.Folder(e.fldId!!, e.docType!!, e.folder)) } } },
                            colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF9E9E9E), contentColor = Color.White)) { Text("仮登録に写す（${notStaged.size}件）") }
                    }
                }
                item(key = "h:prov") {
                    Row(Modifier.padding(top = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("仮登録", fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Button(onClick = { open(prov) }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF546E7A), contentColor = Color.White)) { Text("仮登録フォルダを開く") }
                    }
                }
                item(key = "n:prov") { Text("仮登録したものはデキスパートに入りません。「本登録」を押すと本登録に移ります。", fontSize = 13.sp, color = Color.DarkGray, modifier = Modifier.padding(bottom = 4.dp)) }
                if (drafts.isEmpty()) item(key = "e:prov") { Text("なし", color = Color.Gray, modifier = Modifier.padding(8.dp)) }
                items(drafts, key = { "p:${it.file.path}" }) { d ->
                    Line(d.file, d.name, d.folder, if (d.file.name.uppercase() in extraNames) "デキスパートにある（同期で削除）" else "", Color(0xFFE65100), "本登録" to { fileOp { Dns2Review.moveBetween(prov, offi, d.file) } }, Color(0xFF2E7D32))
                }
            }
        }
    }

    private val fileThumbs = ConcurrentHashMap<String, ImageBitmap?>()
    private fun thumbOfFile(f: File?): ImageBitmap? {
        if (f == null || !f.isFile) return null
        return fileThumbs.getOrPut(f.absolutePath + ":" + f.lastModified()) {
            val bytes = when {
                f.extension.equals("pdf", true) -> Dns2Review.pdfThumb(f, 240).first
                f.extension.equals("sfc", true) -> runCatching { thumbnailJpeg(f) }.getOrNull()
                else -> null
            }
            bytes?.let { runCatching { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }.getOrNull() }
        }
    }

    @Composable
    private fun Line(file: File?, name: String, folder: String, word: String, c: Color, action: Pair<String, () -> Unit>?, actionColor: Color) {
        var thumb by remember(file?.path) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(file?.path, file?.lastModified()) { thumb = withContext(Dispatchers.IO) { thumbOfFile(file) } }
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).border(1.dp, Color(0xFFDDDDDD)).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(120.dp, 85.dp).border(1.dp, Color.LightGray).background(Color.White), contentAlignment = Alignment.Center) {
                thumb?.let { Image(it, contentDescription = name, modifier = Modifier.fillMaxSize()) }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 15.sp)
                Text(folder, fontSize = 12.sp, color = Color.Gray)
            }
            Text(word, color = c, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.width(280.dp))
            Button(onClick = { open(file) }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF546E7A), contentColor = Color.White)) { Text("プレビュー") }
            Spacer(Modifier.width(8.dp))
            Box(Modifier.width(150.dp)) {
                action?.let { (label, f) -> Button(onClick = f, colors = ButtonDefaults.buttonColors(backgroundColor = actionColor, contentColor = Color.White)) { Text(label) } }
            }
        }
    }
}
