package com.jpaver.trianglelist.agent

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.imageio.ImageIO

/**
 * 電子納品支援(DNS2)への登録を、デキスパートを開かずに人が確かめるための台帳。
 *
 * 登録予定表(タブ区切り、案件フォルダに置く。人が読み書きする):
 *   フォルダ<TAB>ファイル(予定表のある場所からの相対パス)[<TAB>名前]
 *   フォルダは DSS の道筋(「施工計画書 / 主要資材」)か、ほかと重ならない最後の名前(「主要資材」)。# から後と空行は飛ばす。名前を省くとファイル名から作る。
 *
 * 予定表と DB を突き合わせ、1 件ずつ状態を出す(entries)。それを縮小画像付きの HTML にする(html)。
 * 登録(apply)は、予定表の「未登録」だけを入れる。予定表と DB が食い違う時(ファイルが無い・中身が変わった・フォルダ違い)は何も書かずに止める。
 */
object Dns2Review {

    /** @param confirmed 人が「確定」した日時(分まで)。null = 作業中(登録しない) */
    data class PlanItem(val line: Int, val folder: String, val path: String, val name: String?, val confirmed: LocalDateTime? = null, val scale: String? = null)

    private val CONFIRM_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun parseConfirmed(s: String?, line: Int): LocalDateTime? {
        val v = s?.trim()?.removePrefix("確定")?.trim()
        if (v.isNullOrEmpty()) return null
        return runCatching { LocalDateTime.parse(v, CONFIRM_FMT) }.getOrElse { throw IllegalArgumentException("予定表 $line 行目: 確定の欄が「確定 yyyy-MM-dd HH:mm」の形ではない: $s") }
    }
    data class Folder(val fldId: Int, val docType: Int, val path: String)

    enum class Kind { OK, DRAFT, ACTION, ERROR }

    /** 状態と、apply を掛けた時にすること(action)。ERROR が 1 件でもあれば apply は何も書かない */
    enum class State(val label: String, val kind: Kind, val action: String = "") {
        SAME("そろっている", Kind.OK),
        PENDING("確定フォルダにあるが、デキスパートにまだ無い", Kind.ACTION, "デキスパートに入る"),
        RENAME("デキスパートでの名前が違う", Kind.ACTION, "デキスパートの名前が直る"),
        CHANGED("確定フォルダの方が新しい版", Kind.ACTION, "デキスパートの中身が新しい版に入れ替わる"),
        WRONG_FOLDER("デキスパートでは別のフォルダに入っている", Kind.ACTION, "デキスパートで確定フォルダと同じフォルダへ移る"),
        UNPLANNED("確定フォルダに無い(デキスパートにだけある)", Kind.ACTION, "デキスパートから消える"),
        DRAFT("作業中(確定するまで入れない)", Kind.DRAFT),
        DRAFT_REGISTERED("作業中なのにデキスパートに入っている", Kind.ACTION, "デキスパートから消える"),
        EDITED_AFTER_CONFIRM("確定した後に元ファイルが直された", Kind.ERROR),
        SOURCE_GONE("元のファイルが見つからない", Kind.ERROR),
        NO_FILE("書いてあるファイルが無い", Kind.ERROR),
        NO_FOLDER("置き場所がデキスパートのフォルダと合わない", Kind.ERROR),
        DUPLICATE("同じファイル名が 2 か所にある", Kind.ERROR),
        NO_DRAWING_INFO("図面名・縮尺が分からない(同じフォルダの DRAWINGF.XML に載っていない)", Kind.ERROR);
        val ok get() = kind != Kind.ERROR
    }

    data class Entry(
        val folder: String, val fldId: Int?, val docType: Int?, val name: String, val docsName: String,
        val file: File?,            // 中身を見せるファイル(登録済みは DOCS の実物、未登録は予定のファイル)
        val source: File?,          // 元ファイル(手元のドライブで)
        val state: State, val planLine: Int?, val docId: Int?, val dbThumb: ByteArray?,
        val planFldId: Int? = null, // 予定表のフォルダ(移す先)
        val scale: String? = null,  // 図面の縮尺(未登録の図面を登録する時に使う)
    )

    private val MS932: Charset = Charset.forName("MS932")

    /** 種類の並び(デキスパートの画面の順) */
    private val TYPE_ORDER = listOf(6, 5, 4, 7, 2, 3)
    val TYPE_NAME = mapOf(2 to "発注・変更図面", 3 to "特記仕様書", 4 to "打合せ簿", 5 to "施工計画書", 6 to "完成図", 7 to "その他")

    fun folders(db: File): List<Folder> {
        val paths = Dns2Db.folderPaths(db)
        return Dns2Table.open(db, "Folders").rows().map { r ->
            val id = r.values["FldID"] as Int
            Folder(id, r.values["DocType"] as Int, paths[id] ?: "($id)")
        }
    }

    fun parsePlan(text: String): List<PlanItem> = text.lines().mapIndexedNotNull { i, raw ->
        val s = raw.substringBefore('#').trimEnd()
        if (s.isBlank()) return@mapIndexedNotNull null
        val c = s.split('\t').map { it.trim() }
        require(c.size >= 2 && c[0].isNotEmpty() && c[1].isNotEmpty()) { "予定表 ${i + 1} 行目: 「フォルダ<TAB>ファイル[<TAB>名前]」の形ではない: $raw" }
        PlanItem(i + 1, c[0], c[1], c.getOrNull(2)?.takeIf { it.isNotEmpty() }, parseConfirmed(c.getOrNull(3), i + 1))
    }

    /** 道筋が一致するフォルダ。無ければ最後の名前が一致するもの(1 つに決まる時だけ) */
    fun resolveFolder(folders: List<Folder>, key: String): Folder? {
        val norm = key.split('/').joinToString(" / ") { it.trim() }
        folders.singleOrNull { it.path == norm }?.let { return it }
        return folders.filter { it.path.substringAfterLast(" / ") == norm }.singleOrNull()
    }

    fun docsName(f: File) = f.nameWithoutExtension + "." + f.extension.uppercase()

    /** 記録された取り込み元(G:\…)を、このPCのドライブ(I: 等)に読み替える */
    fun localPath(recorded: String?, localDrive: String?): File? {
        if (recorded.isNullOrBlank()) return null
        val s = if (localDrive != null && recorded.length > 1 && recorded[1] == ':') localDrive + recorded.substring(2) else recorded
        return File(s.replace('\\', '/'))
    }

    private fun sameBytes(a: File, b: File) = a.isFile && b.isFile && a.length() == b.length() && a.readBytes().contentEquals(b.readBytes())

    /**
     * 予定表(plan、null なら DB だけ)と DB を突き合わせる。
     * @param base 予定表のファイルの相対パスの起点 @param localDrive 取り込み元のパスを読み替えるドライブ(例 "I:")
     */
    fun entries(dns2: File, plan: List<PlanItem>?, base: File, localDrive: String?): List<Entry> {
        val db = File(dns2, "DB"); val docsDir = File(dns2, "DOCS")
        val folders = folders(db)
        val folderById = folders.associateBy { it.fldId }
        val docRows = Dns2Table.open(db, "Docs").rows().map { it.values }
        val fileRows = Dns2Table.open(db, "Files").rows().map { it.values }.groupBy { it["DocID"] as Int }
        val thumbs = Dns2Table.open(db, "Thumb").rows().associate { it.values["ThumbID"] as Int to it.values["ThumbNail"] as ByteArray? }
        val infoNames = Dns2Db.documents(db).associate { it.docId to ((it.info?.get("Name") as String?)?.trim() ?: "") }

        data class Reg(val docId: Int, val fld: Int, val type: Int, val fileName: String, val source: String?, val thumbId: Int?)
        val regs = docRows.flatMap { d ->
            val id = d["DocID"] as Int
            fileRows[id].orEmpty().map { f -> Reg(id, d["FldID"] as Int, d["DocType"] as Int, f["FileName"] as String, f["SourceFileName"] as String?, f["ThumbID"] as Int?) }
        }
        val regByName = regs.groupBy { it.fileName.uppercase() }
        val out = mutableListOf<Entry>()
        val planned = HashSet<String>()

        if (plan != null) {
            val dupNames = plan.groupBy { docsName(File(it.path)).uppercase() }.filterValues { it.size > 1 }.keys
            for (p in plan) {
                val file = File(base, p.path)
                val key = docsName(file).uppercase()
                planned += key
                val folder = resolveFolder(folders, p.folder)
                val reg = regByName[key]?.firstOrNull()
                // 確定した後に元ファイルが直されたか(確定は分単位で記録するので、同じ分のうちの更新は確定前とみなす)
                val editedAfter = p.confirmed != null && file.isFile &&
                    LocalDateTime.ofInstant(Instant.ofEpochMilli(file.lastModified()), ZoneId.systemDefault()).withSecond(0).withNano(0).isAfter(p.confirmed)
                val state = when {
                    key in dupNames -> State.DUPLICATE
                    p.confirmed == null && reg != null -> State.DRAFT_REGISTERED
                    p.confirmed == null -> State.DRAFT
                    folder == null -> State.NO_FOLDER
                    reg != null && reg.fld != folder.fldId -> State.WRONG_FOLDER
                    reg != null && !file.isFile -> State.SOURCE_GONE
                    reg != null && !sameBytes(File(docsDir, reg.fileName), file) -> if (editedAfter) State.EDITED_AFTER_CONFIRM else State.CHANGED
                    reg == null && editedAfter -> State.EDITED_AFTER_CONFIRM
                    reg == null && file.isFile && folder.docType in setOf(2, 6) && (p.name == null || p.scale == null) -> State.NO_DRAWING_INFO
                    reg != null && p.name != null && p.name != infoNames[reg.docId] -> State.RENAME
                    reg != null -> State.SAME
                    !file.isFile -> State.NO_FILE
                    else -> State.PENDING
                }
                val f = reg?.let { folderById[it.fld] } ?: folder
                out += Entry(f?.path ?: p.folder, f?.fldId, f?.docType,
                    p.name ?: reg?.let { infoNames[it.docId] }?.takeIf { it.isNotEmpty() } ?: Dns2Register.docName(file.nameWithoutExtension),
                    docsName(file), reg?.let { File(docsDir, it.fileName) } ?: file.takeIf { it.isFile }, file,
                    state, p.line, reg?.docId, reg?.thumbId?.let { thumbs[it] }, folder?.fldId, p.scale)
            }
        }
        for (r in regs) {
            if (r.fileName.uppercase() in planned) continue
            val src = localPath(r.source, localDrive)
            val docsFile = File(docsDir, r.fileName)
            val state = when {
                plan != null -> State.UNPLANNED
                src == null || !src.isFile -> State.SOURCE_GONE
                sameBytes(docsFile, src) -> State.SAME
                else -> State.CHANGED
            }
            val f = folderById[r.fld]
            out += Entry(f?.path ?: "(${r.fld})", r.fld, r.type, infoNames[r.docId] ?: "", r.fileName, docsFile, src, state, null, r.docId, r.thumbId?.let { thumbs[it] })
        }
        val order = folders.sortedWith(compareBy({ TYPE_ORDER.indexOf(it.docType).let { i -> if (i < 0) 99 else i } }, { it.fldId })).map { it.fldId }
        return out.sortedWith(compareBy({ e -> e.fldId?.let { order.indexOf(it) } ?: 999 }, { it.planLine ?: Int.MAX_VALUE }, { it.docId ?: 0 }))
    }

    /**
     * 予定表どおりに DB を揃える: 未登録は登録、名前違いは名前を変え、元が変わったものは差し替え、フォルダ違いは移し、予定表に無い登録は消す。
     * ERROR が 1 件でもあれば何も書かない。1 回で揃わない組み合わせ(移して差し替え 等)があるので、揃うまで最大 4 回回す。戻り値 = 報告の行
     */
    fun apply(dns2: File, source: File, localDrive: String?, sourceDrive: String?, now: LocalDateTime = LocalDateTime.now(),
              thumbnail: ((File) -> ByteArray)? = null): List<String> {
        val (plan, base) = loadPlan(source, dns2)
        val out = mutableListOf<String>()
        repeat(4) {
            val es = entries(dns2, plan, base, localDrive)
            val bad = es.filter { !it.state.ok }
            require(bad.isEmpty()) { "予定表と DB が食い違うので書かない:\n" + bad.joinToString("\n") { "  ${it.planLine?.let { l -> "${l} 行目 " } ?: ""}${it.docsName}: ${it.state.label}" } }
            val todo = es.filter { it.state.kind == Kind.ACTION }
            if (todo.isEmpty()) { if (out.isEmpty()) out += "揃っている(予定表 ${plan.size} 件)"; return out }
            if (thumbnail == null) todo.firstOrNull { (it.state == State.PENDING || it.state == State.CHANGED) && (it.docType == 6 || it.docType == 2) }?.let { error("${it.docsName}: 図面の登録には縮小画像を作る手段が要る(アプリか --dns2-register から)") }
            fun src(f: File) = f.absoluteFile.path.replace('/', '\\').let { s -> if (sourceDrive != null && s.length > 1 && s[1] == ':') sourceDrive + s.substring(2) else s }
            for (e in todo) out += when (e.state) {
                State.PENDING -> if (e.docType == 6 || e.docType == 2)
                    Dns2Register.register(dns2, null, e.source!!.absoluteFile, e.name, e.scale!!, thumbnail!!(e.source.absoluteFile), src(e.source), now, e.fldId).lines
                    else Dns2Register.registerDoc(dns2, e.fldId!!, e.source!!.absoluteFile, e.name, src(e.source), now).lines
                State.RENAME -> Dns2Register.renameDoc(dns2, e.docId!!, e.name, now)
                State.CHANGED -> if (e.docType == 6 || e.docType == 2) Dns2Register.deleteDoc(dns2, e.docId!!)
                    else Dns2Register.replaceFile(dns2, e.docId!!, e.source!!.absoluteFile, src(e.source), now)
                State.WRONG_FOLDER -> Dns2Register.moveDoc(dns2, e.docId!!, e.planFldId!!, now)
                State.UNPLANNED, State.DRAFT_REGISTERED -> Dns2Register.deleteDoc(dns2, e.docId!!)
                else -> emptyList()
            }
        }
        error("4 回回しても揃わない(形式の読み違いの疑い)")
    }

    // ---- 確定フォルダ(人が確定した資料を置くフォルダ。置いてあるものだけを DB に入れる) ----
    //   <確定フォルダ>/<種類>/<DSS のフォルダの道筋>/<ファイル>。例 3_打合せ簿/設計図書の照査確認資料/照査報告書.pdf
    //   図面(SFC)の図面名・縮尺は、同じフォルダの DRAWINGF.XML から読む。

    val TYPE_DIR = mapOf(6 to "1_完成図", 5 to "2_施工計画書", 4 to "3_打合せ簿", 7 to "4_その他", 2 to "5_発注・変更図面", 3 to "6_特記仕様書")

    /** Windows のフォルダ名に使えない文字を全角に */
    fun dirName(s: String) = s.map { c -> "\\/:*?\"<>|".indexOf(c).let { i -> if (i < 0) c else "＼／：＊？＂＜＞｜"[i] } }.joinToString("")

    fun folderDir(root: File, f: Folder) = File(root, (listOf(TYPE_DIR[f.docType] ?: "${f.docType}_?") + f.path.split(" / ").map { dirName(it.trim()) }).joinToString("/"))

    /** DSS のフォルダと同じ形のフォルダを確定フォルダの下に作る(あるものはそのまま) */
    fun makeFolderTree(root: File, folders: List<Folder>) = folders.forEach { folderDir(root, it).mkdirs() }

    private val SKIP = Regex("^(DRAWINGF\\.XML|desktop\\.ini|~\\$.*|\\..*|Thumbs\\.db)$", RegexOption.IGNORE_CASE)

    /** DRAWINGF.XML の 図面ファイル名 → (図面名, 縮尺) */
    fun drawingInfo(xml: File): Map<String, Pair<String, String>> {
        if (!xml.isFile) return emptyMap()
        val bytes = xml.readBytes()
        val text = String(bytes, if (String(bytes, 0, minOf(200, bytes.size), Charsets.US_ASCII).contains("UTF-8", true)) Charsets.UTF_8 else MS932)
        fun tag(block: String, t: String) = Regex("<$t>([^<]*)</$t>").find(block)?.groupValues?.get(1)?.trim()
        return Regex("<図面情報>(.*?)</図面情報>", RegexOption.DOT_MATCHES_ALL).findAll(text).mapNotNull { m ->
            val b = m.groupValues[1]
            val f = tag(b, "図面ファイル名") ?: return@mapNotNull null
            f.uppercase() to ((tag(b, "図面名") ?: "") to (tag(b, "縮尺") ?: ""))
        }.toMap()
    }

    /** 確定フォルダの中身を予定の形にする(置いてある = 確定)。DSS に無いフォルダに置いたものは、フォルダ欄にその場所を入れる(→ 赤) */
    fun planFromFolder(root: File, folders: List<Folder>): List<PlanItem> {
        val byDir = folders.associateBy { folderDir(root, it).absoluteFile.normalize() }
        val files = root.walkTopDown().onEnter { !it.name.startsWith("_") || it == root }.filter { it.isFile && !SKIP.matches(it.name) }
            .sortedBy { it.absolutePath }.toList()
        val draw = HashMap<File, Map<String, Pair<String, String>>>()
        return files.mapIndexed { i, f ->
            val dir = f.parentFile.absoluteFile.normalize()
            val folder = byDir[dir]
            val info = if (f.extension.equals("sfc", true)) draw.getOrPut(dir) { drawingInfo(File(dir, "DRAWINGF.XML")) }[f.name.uppercase()] else null
            PlanItem(i + 1, folder?.path ?: "(DSS に無いフォルダ) " + dir.relativeTo(root.absoluteFile.normalize()).path, f.relativeTo(root).path.replace('\\', '/'),
                info?.first?.takeIf { it.isNotEmpty() }, LocalDateTime.MAX, info?.second?.takeIf { it.isNotEmpty() })
        }
    }

    /** 予定の元: フォルダなら確定フォルダ、ファイルなら予定表(TSV)。戻り値 = (予定, 相対パスの起点) */
    fun loadPlan(source: File, dns2: File): Pair<List<PlanItem>, File> =
        if (source.isDirectory) planFromFolder(source, folders(File(dns2, "DB"))) to source
        else parsePlan(source.readText()) to source.absoluteFile.parentFile

    // ---- 仮登録と本登録(2 つの群。デキスパートと同期するのは本登録だけ) ----
    //   <登録フォルダ>/仮登録/<種類>/<DSS のフォルダ>/… と <登録フォルダ>/本登録/<種類>/<DSS のフォルダ>/…

    fun provisional(root: File) = File(root, "仮登録")
    fun official(root: File) = File(root, "本登録")

    /** 群から群へ移す(仮登録 ⇄ 本登録)。同じフォルダの場所を保つ */
    fun moveBetween(from: File, to: File, file: File): File {
        val dest = File(to, file.relativeTo(from).path)
        require(!dest.exists()) { "移す先に同じ名前がある: $dest" }
        dest.parentFile.mkdirs()
        require(file.renameTo(dest)) { "移せない: $file" }
        // 図面は図面名・縮尺の DRAWINGF.XML も一緒に要るので、移す先に無ければ写す
        if (file.extension.equals("sfc", true)) File(file.parentFile, "DRAWINGF.XML").takeIf { it.isFile && !File(dest.parentFile, "DRAWINGF.XML").exists() }?.copyTo(File(dest.parentFile, "DRAWINGF.XML"))
        return dest
    }

    /** 仮登録の中身(一覧に出すだけ。デキスパートとは比べない) */
    fun provisionalItems(root: File, folders: List<Folder>): List<PlanItem> = planFromFolder(provisional(root), folders)

    /** 確定フォルダから外す(消さずに <確定フォルダ>/_外した/日付/ へ移す) */
    fun folderRemove(root: File, file: File, now: LocalDateTime = LocalDateTime.now()): File {
        val dest = File(root, "_外した/" + now.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + "/" + file.relativeTo(root).path)
        dest.parentFile.mkdirs()
        require(file.renameTo(dest)) { "移せない: $file" }
        return dest
    }

    /** 確定フォルダの中で、別の DSS フォルダへ移す */
    fun folderMove(root: File, file: File, to: Folder): File {
        val dest = File(folderDir(root, to), file.name)
        require(!dest.exists()) { "移す先に同じ名前がある: $dest" }
        dest.parentFile.mkdirs()
        require(file.renameTo(dest)) { "移せない: $file" }
        return dest
    }

    /** DB にだけある書類を、確定フォルダに写して残す(DOCS の実物を写す) */
    fun folderKeep(root: File, docsFile: File, to: Folder): File {
        val dest = File(folderDir(root, to), docsFile.name)
        require(!dest.exists()) { "同じ名前がある: $dest" }
        dest.parentFile.mkdirs()
        docsFile.copyTo(dest)
        return dest
    }

    // ---- 予定表の書き換え(画面から使う。行番号は変えない: 外す行は # を付けて残し、足す行は最後に) ----

    private fun editLine(text: String, line: Int, f: (List<String>) -> String): String {
        val lines = text.split("\n").toMutableList()
        require(line in 1..lines.size) { "予定表に $line 行目が無い" }
        val raw = lines[line - 1].trimEnd('\r')
        val cols = raw.substringBefore('#').trimEnd().split('\t').map { it.trim() }
        require(cols.size >= 2) { "$line 行目は予定の行ではない" }
        lines[line - 1] = f(cols) + if (lines[line - 1].endsWith("\r")) "\r" else ""
        return lines.joinToString("\n")
    }

    /** 予定表の 1 行: フォルダ / ファイル / 名前(空可) / 確定(空可)。後ろの空の欄は書かない */
    private fun row(folder: String, path: String, name: String?, confirmed: String?): String {
        val cols = mutableListOf(folder, path, name?.trim().orEmpty(), confirmed?.trim().orEmpty())
        while (cols.size > 2 && cols.last().isEmpty()) cols.removeAt(cols.size - 1)
        return cols.joinToString("\t")
    }
    private fun List<String>.col(i: Int) = getOrNull(i)?.takeIf { it.isNotEmpty() }

    /** 名前を変える(空にするとファイル名から作る) */
    fun planSetName(text: String, line: Int, name: String?) = editLine(text, line) { c -> row(c[0], c[1], name, c.col(3)) }

    /** フォルダを変える */
    fun planSetFolder(text: String, line: Int, folder: String) = editLine(text, line) { c -> row(folder, c[1], c.col(2), c.col(3)) }

    /** 確定する(この日時より後に元ファイルが直されたら、確定し直すまで反映しない) */
    fun planConfirm(text: String, line: Int, at: LocalDateTime) = editLine(text, line) { c -> row(c[0], c[1], c.col(2), "確定 " + at.format(CONFIRM_FMT)) }

    /** 作業中に戻す(反映すると登録から外れる) */
    fun planUnconfirm(text: String, line: Int) = editLine(text, line) { c -> row(c[0], c[1], c.col(2), null) }

    /** 予定から外す(# を付けて理由と一緒に残す) */
    fun planRemove(text: String, line: Int, reason: String) = editLine(text, line) { c -> "# 外す: $reason\t" + row(c[0], c[1], c.col(2), c.col(3)) }

    /** 予定に足す(最後の行に)。足した行は作業中(確定は別に押す) */
    fun planAdd(text: String, folder: String, path: String, name: String?): String {
        val sep = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
        return text + sep + row(folder, path, name, null) + "\n"
    }

    /** 予定表に書くファイルの場所: 予定表のある場所の下なら相対パス、それ以外は絶対パス */
    fun planPath(base: File, f: File): String {
        val b = base.absoluteFile.toPath().normalize(); val p = f.absoluteFile.toPath().normalize()
        return (if (p.startsWith(b)) b.relativize(p).toString() else p.toString()).replace('\\', '/')
    }

    /** DNS2 フォルダを丸ごと backupDir/DNS2_日時 に写し、中身が一致するのを確かめる。戻り値 = 写した先 */
    fun backup(dns2: File, backupDir: File, now: LocalDateTime = LocalDateTime.now()): File {
        val dest = File(backupDir, "DNS2_" + now.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")))
        require(!dest.exists()) { "バックアップ先がもうある: $dest" }
        dns2.copyRecursively(dest)
        val bad = dns2.walkTopDown().filter { it.isFile }.count { f -> !File(dest, f.relativeTo(dns2).path).readBytes().contentEquals(f.readBytes()) }
        require(bad == 0) { "バックアップが一致しない($bad 件)。書かずに止める" }
        return dest
    }

    // ---- HTML ----

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** PDF の 1 ページ目を縮小画像に(JPEG)。ページ数も返す */
    fun pdfThumb(f: File, width: Int = 180): Pair<ByteArray?, Int> = try {
        org.apache.pdfbox.Loader.loadPDF(f).use { doc ->
            val img = org.apache.pdfbox.rendering.PDFRenderer(doc).renderImageWithDPI(0, 40f)
            val h = img.height * width / img.width
            val small = java.awt.image.BufferedImage(width, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            small.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                drawImage(img, 0, 0, width, h, null); dispose()
            }
            ByteArrayOutputStream().also { ImageIO.write(small, "jpg", it) }.toByteArray() to doc.numberOfPages
        }
    } catch (e: Exception) { null to -1 }

    fun html(entries: List<Entry>, title: String, generatedAt: LocalDateTime = LocalDateTime.now()): String {
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        fun mtime(f: File?) = f?.takeIf { it.isFile }?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it.lastModified()), ZoneId.systemDefault()).format(fmt) } ?: ""
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html lang=\"ja\"><head><meta charset=\"utf-8\"><title>").append(esc(title)).append("</title><style>")
        sb.append("body{font-family:'Yu Gothic UI','Meiryo',sans-serif;margin:16px;color:#222}h1{font-size:20px}h2{font-size:16px;margin:20px 0 6px;border-bottom:2px solid #888}")
        sb.append("table{border-collapse:collapse;width:100%}td,th{border:1px solid #ccc;padding:4px 6px;vertical-align:top;font-size:13px}th{background:#eee;text-align:left}")
        sb.append(".ok{background:#e7f5e7}.pend{background:#fff6d6}.draft{background:#eeeeee;color:#555}.ng{background:#fde8e8;font-weight:bold}img{border:1px solid #999;max-width:180px;max-height:130px}.path{color:#666;font-size:11px;word-break:break-all}")
        sb.append(".sum span{display:inline-block;margin-right:14px}</style></head><body>")
        sb.append("<h1>").append(esc(title)).append("</h1><p>作成 ").append(generatedAt.format(fmt)).append("。縮小画像を押すと実物が開く。登録済みの縮小画像は DNS2/DOCS の実物から作っている。緑=予定表どおり、黄=反映(--dns2-apply)で直る、赤=予定表か元ファイルを直すまで反映できない。</p>")
        sb.append("<p class=\"sum\">")
        entries.groupingBy { it.state }.eachCount().toSortedMap().forEach { (s, n) -> sb.append("<span class=\"").append(cls(s)).append("\">").append(esc(s.label)).append(" ").append(n).append(" 件</span>") }
        sb.append("</p>")
        var current: String? = null
        for (e in entries) {
            val head = "${TYPE_NAME[e.docType] ?: "?"} ／ ${e.folder}"
            if (head != current) {
                if (current != null) sb.append("</table>")
                sb.append("<h2>").append(esc(head)).append("</h2><table><tr><th>中身</th><th>名前</th><th>状態</th><th>ファイル</th></tr>")
                current = head
            }
            val (thumb, pages) = when {
                e.file != null && e.file.extension.equals("pdf", true) -> pdfThumb(e.file)
                else -> e.dbThumb to 1
            }
            sb.append("<tr class=\"").append(cls(e.state)).append("\"><td>")
            if (thumb != null) {
                val link = (e.file ?: e.source)?.toURI()?.toString() ?: "#"
                sb.append("<a href=\"").append(esc(link)).append("\" target=\"_blank\"><img src=\"data:image/jpeg;base64,").append(Base64.getEncoder().encodeToString(thumb)).append("\"></a>")
            } else sb.append("(画像なし)")
            sb.append("</td><td>").append(esc(e.name))
            if (pages > 1) sb.append("<br><span class=\"path\">").append(pages).append(" ページ</span>")
            sb.append("</td><td>").append(esc(e.state.label))
            if (e.state.action.isNotEmpty()) sb.append("<br><b>→ 反映すると").append(esc(e.state.action)).append("</b>")
            e.planLine?.let { sb.append("<br><span class=\"path\">予定表 ").append(it).append(" 行目</span>") }
            e.docId?.let { sb.append("<br><span class=\"path\">書類番号 ").append(it).append("</span>") }
            sb.append("</td><td>").append(esc(e.docsName))
            e.source?.let { sb.append("<div class=\"path\">元: ").append(esc(it.path)).append(" (").append(mtime(it)).append(")</div>") }
            sb.append("</td></tr>")
        }
        if (current != null) sb.append("</table>")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun cls(s: State) = when (s.kind) { Kind.ERROR -> "ng"; Kind.ACTION -> "pend"; Kind.OK -> "ok"; Kind.DRAFT -> "draft" }
}
