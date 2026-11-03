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

    private fun open(f: File?) { f?.let { runCatching { java.awt.Desktop.getDesktop().open(it) } } }

    /** 1 行ぶんの結果を、短いことばと色で */
    private fun say(s: Dns2Review.State): Pair<String, Color> = when (s) {
        Dns2Review.State.SAME -> "データベース登録確定" to Color(0xFF2E7D32)
        Dns2Review.State.PENDING -> "データベース未登録" to Color(0xFF1565C0)
        Dns2Review.State.RENAME -> "データベースの名前が違う" to Color(0xFF1565C0)
        Dns2Review.State.CHANGED -> "データベースの版が古い" to Color(0xFF1565C0)
        Dns2Review.State.WRONG_FOLDER -> "データベースのフォルダが違う" to Color(0xFF1565C0)
        Dns2Review.State.UNPLANNED, Dns2Review.State.DRAFT_REGISTERED -> "データベース登録未確定" to Color(0xFFE65100)
        Dns2Review.State.DRAFT -> "作業中" to Color.Gray
        Dns2Review.State.NO_FOLDER -> "✕ 置き場所不明" to Color(0xFFC62828)
        Dns2Review.State.DUPLICATE -> "✕ 名前が重複" to Color(0xFFC62828)
        Dns2Review.State.NO_DRAWING_INFO -> "✕ 図面名・縮尺が不明" to Color(0xFFC62828)
        Dns2Review.State.EDITED_AFTER_CONFIRM -> "✕ 確定後に変更" to Color(0xFFC62828)
        Dns2Review.State.SOURCE_GONE, Dns2Review.State.NO_FILE -> "✕ ファイルが不在" to Color(0xFFC62828)
    }

    /** 確定フォルダと DB の中身の目印(変わったら読み直す) */
    private fun signature(cfg: Config): Long =
        cfg.root.walkTopDown().filter { it.isFile }.sumOf { it.lastModified() xor it.length() xor it.path.hashCode().toLong() } +
            File(cfg.dns2, "DB/Docs.DAT").lastModified()

    @Composable
    fun Screen(cfg: Config) {
        var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
        var msg by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        suspend fun load() {
            try {
                entries = withContext(Dispatchers.IO) {
                    val fs = Dns2Review.folders(File(cfg.dns2, "DB"))
                    Dns2Review.makeFolderTree(cfg.root, fs)
                    val (plan, base) = Dns2Review.loadPlan(cfg.root, cfg.dns2)
                    Dns2Review.entries(cfg.dns2, plan, base, cfg.localDrive)
                }
            } catch (ex: Exception) { msg = "エラー: ${ex.message}" }
        }
        // 確定フォルダにファイルを入れたり出したりしたら、自分で読み直す
        LaunchedEffect(Unit) {
            var last = -1L
            while (true) {
                val sig = withContext(Dispatchers.IO) { runCatching { signature(cfg) }.getOrDefault(0L) }
                if (sig != last && !busy) { last = sig; load() }
                kotlinx.coroutines.delay(2000)
            }
        }
        fun fileOp(f: () -> Any) { try { f() } catch (ex: Exception) { msg = "エラー: ${ex.message}" } }

        val changes = entries.count { it.state.kind == Kind.ACTION }
        val errors = entries.count { it.state.kind == Kind.ERROR }

        Column(Modifier.fillMaxSize().padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("確定フォルダとデータベースの比較", fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Button(onClick = { open(cfg.root) }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF546E7A), contentColor = Color.White)) { Text("確定フォルダを開く") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = !busy && changes > 0 && errors == 0, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFE65100), contentColor = Color.White), onClick = {
                    scope.launch {
                        busy = true
                        msg = try {
                            withContext(Dispatchers.IO) {
                                Dns2Review.backup(cfg.dns2, cfg.backupDir)
                                val r = Dns2Review.apply(cfg.dns2, cfg.root, cfg.localDrive, cfg.sourceDrive, thumbnail = ::thumbnailJpeg)
                                "結果：追加 ${r.count { it.startsWith("登録") }}・削除 ${r.count { it.startsWith("削除") }}・変更 ${r.count { !it.startsWith("登録") && !it.startsWith("削除") && !it.startsWith("揃") }}"
                            }
                        } catch (ex: Exception) { "エラー: ${ex.message}" }
                        load(); busy = false
                    }
                }) { Text("登録を更新（${changes}件）") }
            }
            if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            LazyColumn(Modifier.fillMaxSize()) {
                for ((head, list) in entries.groupBy { it.folder }) {
                    item(key = "h:$head") { Text(head, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.DarkGray, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)) }
                    items(list, key = { "${it.docsName}:${it.planLine}:${it.docId}" }) { e ->
                        Line(e,
                            onKeep = { fileOp { Dns2Review.folderKeep(cfg.root, e.file!!, Dns2Review.Folder(e.fldId!!, e.docType!!, e.folder)) } }
                                .takeIf { e.planLine == null && e.file?.isFile == true && e.fldId != null },
                            onDrop = { fileOp { Dns2Review.folderRemove(cfg.root, e.source!!) } }.takeIf { e.planLine != null })
                    }
                }
            }
        }
    }

    @Composable
    private fun Line(e: Entry, onKeep: (() -> Unit)?, onDrop: (() -> Unit)?) {
        var thumb by remember(e.file?.path, e.docId) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(e.file?.path, e.file?.lastModified(), e.docId) { thumb = withContext(Dispatchers.IO) { thumbOf(e).first } }
        val (word, c) = say(e.state)
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).border(1.dp, Color(0xFFDDDDDD)).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(120.dp, 85.dp).border(1.dp, Color.LightGray).background(Color.White), contentAlignment = Alignment.Center) {
                thumb?.let { Image(it, contentDescription = e.name, modifier = Modifier.fillMaxSize()) }
            }
            Spacer(Modifier.width(12.dp))
            Text(e.name, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(word, color = c, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.width(260.dp))
            Button(onClick = { open(e.file ?: e.source) }, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF546E7A), contentColor = Color.White)) { Text("プレビュー") }
            Spacer(Modifier.width(8.dp))
            Box(Modifier.width(120.dp)) {
                when {
                    onKeep != null -> Button(onClick = onKeep, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF2E7D32), contentColor = Color.White)) { Text("登録確定") }
                    onDrop != null -> Button(onClick = onDrop, colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF9E9E9E), contentColor = Color.White)) { Text("登録解除") }
                }
            }
        }
    }

    @Composable
    private fun Mark(label: String, has: Boolean) {
        Text((if (has) "● " else "○ ") + label, color = if (has) Color(0xFF2E7D32) else Color(0xFFBBBBBB), fontSize = 14.sp, modifier = Modifier.width(130.dp))
    }
}
