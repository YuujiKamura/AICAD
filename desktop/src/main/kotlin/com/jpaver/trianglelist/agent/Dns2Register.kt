package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 電子納品支援(DNS2)に図面を登録する(=デキスパートで取り込んだのと同じ行を書く)。
 *
 * やり方: 人がデキスパートで正規に取り込んだ図面 1 件を「手本」にし、その書類の行をすべて写して番号と図面の項目だけ差し替える。
 * 手本の取り込みで増えた行(2026-11-03, DSS017 の C0PL001Z。前後の差分は `--dns2-diff` で確認):
 *   Docs 1, Files 1, FileInfo 1, Thumb 1(縮小画像 JPEG), DrawF02 1(長い値 3), DrawF02_CtrlPts / _NewLayer / _PlnCrdnt(手本と同じ数),
 *   IndexTbl の MaxValue(表ごとの番号の最大値)の更新、DOCS へのファイルの複製。
 * 図面種類(DrawKindInfo)は既にあるものを使う(無ければ止める。新しい種類は手本の取り込みをもう 1 回人がやる)。
 *
 * 全部をメモリ上で組み立ててから書き出す。途中で形式の読み違いが見つかれば、何も書かずに止める。
 * 工事設定 `KojSet.tin`(読めない形式)には触らない。
 */
object Dns2Register {

    data class Result(val docId: Int, val infoId: Int, val lines: List<String>)

    private val FILE_NAME = Regex("^([SDCM])([0-9])([A-Z]{2})([0-9]{3})([0-9A-Z])\\.SFC$", RegexOption.IGNORE_CASE)

    /** 情報の表(DocType → 表名)。完成図 6 = DrawF02 は 2026-11-03 の取り込みで確認 */
    private val INFO_TABLE = mapOf(2 to "DrawS02", 6 to "DrawF02")
    private val SUB_TABLES = listOf("_CtrlPts", "_NewLayer", "_PlnCrdnt")

    /** DB に無い時に足してよい図面種類(DrawKindInfo.DrawKind → DrawName)。CAD製図基準の図面種類 */
    private val KIND_NAMES = mapOf("PL" to "平面図", "PF" to "縦断図", "CS" to "横断図", "LC" to "位置図")

    /** 2 つの情報の表(と副の表)の項目(名前・型・大きさ)が全部同じか */
    private fun sameSchema(a: String, b: String, open: (String) -> Dns2Table): Boolean {
        if (a == b) return true
        return (listOf("") + SUB_TABLES).all { s ->
            val x = open(a + s).fields.map { listOf(it.name, it.type, it.chars, it.size, it.off) }; val y = open(b + s).fields.map { listOf(it.name, it.type, it.chars, it.size, it.off) }
            x == y
        }
    }

    /**
     * @param dns2 `DSSnnn/DNS2`(中に DB と DOCS)
     * @param likeDocId 手本の書類番号(Docs.DocID)
     * @param name 図面名, @param scale 縮尺(例 1/500)
     * @param thumbnail 縮小画像(JPEG)
     * @param sourcePath 取り込み元として記録するパス(Files.SourceFileName)
     */
    fun register(dns2: File, likeDocId: Int?, sfc: File, name: String, scale: String, thumbnail: ByteArray,
                 sourcePath: String = sfc.absolutePath, now: LocalDateTime = LocalDateTime.now(), fldId: Int? = null): Result {
        val db = File(dns2, "DB"); val docsDir = File(dns2, "DOCS")
        require(db.isDirectory && docsDir.isDirectory) { "DNS2 フォルダではない: $dns2" }
        require(sfc.isFile) { "ファイルが無い: $sfc" }
        val fileName = sfc.name.uppercase()
        val m = FILE_NAME.matchEntire(fileName) ?: error("ファイル名が電子納品の形(例 C0PL001Z.SFC)ではない: ${sfc.name}")
        val (life, ref, kind, num, rev) = m.destructured
        require(!File(docsDir, fileName).exists()) { "DOCS に同じ名前がある: $fileName" }

        val t = HashMap<String, Dns2Table>()
        fun tbl(n: String) = t.getOrPut(n) { Dns2Table.open(db, n) }

        // 手本: 指定の書類、無ければ同じ種類の図面(有効な行を先に、無ければ削除済みの行。削除済みは長い値が空なので空行 CRLF で埋める)
        val targetType = fldId?.let { f -> tbl("Folders").rows().firstOrNull { it.values["FldID"] == f }?.values?.get("DocType") as Int? ?: error("フォルダ $f が無い") }
        val docRows = tbl("Docs").rows(includeDeleted = true).filter { it.values["DocType"] in INFO_TABLE.keys }
        val like = if (likeDocId != null) tbl("Docs").rows().firstOrNull { it.values["DocID"] == likeDocId } ?: error("手本の書類 $likeDocId が無い")
            else docRows.filter { targetType == null || it.values["DocType"] == targetType }.sortedBy { it.deleted }.firstOrNull()
                // 同じ種類の手本が無い時だけ、情報の表の構造が(副の表も含めて)一字一句同じ別の図面種類の行を手本にする
                // (完成図 DrawF02 と 発注・変更図面 DrawS02 は 49 項目とも同じ。実データで確認: DSS017, 2026-11-06)
                ?: docRows.filter { r -> targetType != null && sameSchema(INFO_TABLE[r.values["DocType"] as Int]!!, INFO_TABLE[targetType] ?: "") { tbl(it) } }
                    .sortedBy { it.deleted }.firstOrNull()
                ?: error("手本にする図面が DB に 1 件も無い(最初の 1 件は人がデキスパートで取り込む)")
        val likeType = like.values["DocType"] as Int
        val docType = targetType ?: likeType
        if (targetType != null && targetType != likeType)
            require(sameSchema(INFO_TABLE[likeType] ?: error("手本の書類の種類 $likeType は図面ではない"), INFO_TABLE[targetType] ?: error("フォルダ $fldId の種類 $targetType は図面ではない")) { tbl(it) }) {
                "フォルダ $fldId の種類 $targetType は手本の図面の種類 $likeType と違う"
            }
        val infoName = INFO_TABLE[docType] ?: error("書類の種類 $docType は図面ではない")
        val likeInfoName = INFO_TABLE[likeType] ?: error("手本の書類の種類 $likeType は図面ではない")
        val likeDocKey = like.values["DocID"] as Int
        val likeInfoId = like.values["InfoID"] as Int
        fun fillBlobs(table: String, v: Map<String, Any?>) = v + tbl(table).fields.filter { it.type == 3 && v[it.name] == null }.associate { it.name to "\r\n" }
        val likeInfo = tbl(likeInfoName).rows(includeDeleted = true).sortedBy { it.deleted }.first { it.values["InfoID"] == likeInfoId }
            .let { if (it.deleted) fillBlobs(likeInfoName, it.values) else it.values }
        val likeFile = tbl("Files").rows(includeDeleted = true).sortedBy { it.deleted }.first { it.values["DocID"] == likeDocKey }
        val likeFileInfo = tbl("FileInfo").rows(includeDeleted = true).sortedBy { it.deleted }.first { it.values["InfoID"] == likeFile.values["InfoID"] }
        require(tbl("Files").rows().none { (it.values["FileName"] as String?).equals(fileName, true) }) { "同じファイル名の書類がもうある: $fileName" }

        var kinds = tbl("DrawKindInfo").rows().filter { it.values["DrawKind"] == kind }
        // 既知の図面種類(KIND_NAMES)が DB に無い時は、既存の種類の行を写して 1 行足す(IndexDrawKindInfo の番号を進める)。未知の種類は従来どおり止める
        if (kinds.isEmpty() && kind.uppercase() in KIND_NAMES) {
            val base = tbl("DrawKindInfo").rows().firstOrNull() ?: error("図面種類の手本になる行が DrawKindInfo に無い")
            val idxRow = tbl("IndexDrawKindInfo").rows().firstOrNull { it.values["TableName"] == "DrawKindInfo" } ?: error("IndexDrawKindInfo に DrawKindInfo が無い")
            val newId = (idxRow.values["MaxValue"] as Int) + 1
            tbl("IndexDrawKindInfo").update(idxRow.recId, mapOf("MaxValue" to newId))
            val oldName = when (val v = base.values["DrawName"]) { is ByteArray -> String(v, Charset.forName("MS932")); is String -> v; else -> "" }   // 長い値は読むと ByteArray
            val tail = oldName.takeLastWhile { it == '\r' || it == '\n' }
            tbl("DrawKindInfo").insert(base.values + mapOf("ID" to newId, "DrawKind" to kind.uppercase(), "DrawName" to KIND_NAMES.getValue(kind.uppercase()) + tail))
            kinds = tbl("DrawKindInfo").rows().filter { it.values["DrawKind"] == kind }
        }
        require(kinds.size == 1) { "図面種類 $kind が DrawKindInfo に ${kinds.size} 件(1 件のときだけ使う。新しい種類は手本の取り込みを人がやる)" }
        val drawId = kinds.single().values["ID"] as Int

        // 番号: IndexTbl の MaxValue + 1
        val indexTbl = tbl("IndexTbl")
        fun nextId(table: String): Int {
            val row = indexTbl.rows().firstOrNull { it.values["TableName"] == table } ?: error("IndexTbl に $table が無い")
            val v = (row.values["MaxValue"] as Int) + 1
            indexTbl.update(row.recId, mapOf("MaxValue" to v))
            return v
        }
        val thumbId = nextId("Thumb"); val fileInfoId = nextId("FileInfo"); val infoId = nextId(infoName)
        val docId = nextId("Docs"); val fileId = nextId("Files")

        val mtime = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(sfc.lastModified() / 1000 * 1000), ZoneId.systemDefault())
        val nowTs = Dns2Table.timestamp(now)
        val out = mutableListOf<String>()

        tbl("Thumb").insert(mapOf("ThumbID" to thumbId, "ThumbNail" to thumbnail, "UpdateDate" to Dns2Table.timestamp(mtime)))
        tbl("FileInfo").insert(likeFileInfo.values + mapOf("InfoID" to fileInfoId))
        tbl(infoName).insert(likeInfo + mapOf(
            "InfoID" to infoId, "Name" to name, "LifeCycle" to life, "ReferenceNumber" to ref, "DrawNumberF" to num,
            "RevisonHistory" to rev, "Scale" to scale, "DrawNumber" to num.toInt().toString(), "DrawID" to drawId, "UpdateDate" to nowTs))
        for (sub in SUB_TABLES) {
            val src = tbl(likeInfoName + sub); val dst = tbl(infoName + sub)
            // 基準点・平面直角座標は値の無い行を写さない(空の行が 1 つでもあるとデキスパートの情報チェックが
            // 「基準点情報…を入力しなければなりません」で止める。2026-11-16 DSS017 の完成図 3 枚で実際に出た)
            src.rows(includeDeleted = like.deleted).filter { it.values["InfoID"] == likeInfoId }
                .filter { sub !in Dns2InfoCheck.POINT_TABLES || !Dns2InfoCheck.isEmptyRow(it.values) }
                .forEach { dst.insert(it.values + mapOf("InfoID" to infoId)) }
        }
        val fld = fldId ?: like.values["FldID"] as Int
        val sort = (tbl("Docs").rows().filter { it.values["FldID"] == fld }.maxOfOrNull { it.values["SortOrder"] as Int? ?: 0 } ?: 0) + 1
        tbl("Docs").insert(like.values + mapOf("DocID" to docId, "FldID" to fld, "InfoID" to infoId, "DocType" to docType, "SortOrder" to sort, "CreationDate" to nowTs, "UpdateDate" to nowTs))
        tbl("Files").insert(likeFile.values + mapOf("FileID" to fileId, "DocID" to docId, "InfoID" to fileInfoId, "ThumbID" to thumbId,
            "FileName" to fileName, "SourceFileName" to sourcePath, "SortOrder" to 1, "UpdateDate" to Dns2Table.timestamp(mtime)))

        t.values.forEach { it.save() }
        sfc.copyTo(File(docsDir, fileName))
        out += "登録: $fileName 書類 $docId($infoName $infoId, 図面種類 $kind=$drawId) 図面名=$name 縮尺=$scale フォルダ $fld 並び $sort"
        return Result(docId, infoId, out)
    }

    /** 図面以外の情報の表(DocType → 表名)。2026-11-03 に DSS014 の行数と過去の納品 MEET.XML / PLAN.XML / OTHRS.XML で確認 */
    private val DOC_TABLE = mapOf(4 to "Meet02", 5 to "Plan02", 7 to "Othrs02")

    /**
     * 書類の名前の書き方(デキスパートの取り込みと同じ): 全角英数記号は半角に、丸付きでないローマ数字(Ⅱ)は算用数字に、
     * その他の機種依存の合成文字(㎜ 等)は NFKC で分解する。DSS014/DSS005 の取り込み(「１照査」→「1照査」、「改質Ⅱ型」→「改質2型」)で確認。
     */
    fun docName(s: String): String {
        val roman = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ"
        val sb = StringBuilder()
        for (c in s) {
            val r = roman.indexOf(c)
            sb.append(when {
                r >= 0 -> (r + 1).toString()
                c in '！'..'～' -> (c - 0xFEE0).toString()
                c in "㎜㎝㎞㎡㎥" -> java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFKC)
                else -> c.toString()
            })
        }
        return sb.toString()
    }

    /**
     * PDF などの書類を、フォルダ(Folders.FldID)に取り込んだのと同じ行を書く。
     * 増える行: Docs 1, Files 1(縮小画像なし ThumbID=-1), FileInfo 1, 種類の情報の表 1(フォルダの既定の行を写して名前・日付を入れる)、
     * IndexTbl の MaxValue、DOCS へのファイルの複製(名前は元のまま、拡張子だけ大文字)。
     * 形は DSS014(2025 上古閑)の取り込み済みの行で確認。
     * @param sourcePath 取り込み元として記録するパス
     */
    fun registerDoc(dns2: File, fldId: Int, file: File, name: String = docName(file.nameWithoutExtension),
                    sourcePath: String = file.absolutePath, now: LocalDateTime = LocalDateTime.now()): Result {
        val db = File(dns2, "DB"); val docsDir = File(dns2, "DOCS")
        require(db.isDirectory && docsDir.isDirectory) { "DNS2 フォルダではない: $dns2" }
        require(file.isFile) { "ファイルが無い: $file" }
        val fileName = file.nameWithoutExtension + "." + file.extension.uppercase()
        require(!File(docsDir, fileName).exists()) { "DOCS に同じ名前がある: $fileName" }

        val t = HashMap<String, Dns2Table>()
        fun tbl(n: String) = t.getOrPut(n) { Dns2Table.open(db, n) }

        val folder = tbl("Folders").rows().firstOrNull { it.values["FldID"] == fldId } ?: error("フォルダ $fldId が無い")
        val docType = folder.values["DocType"] as Int
        val infoName = DOC_TABLE[docType] ?: error("フォルダ $fldId の種類 $docType は PDF の書類ではない(図面は register)")
        val folderInfo = tbl(infoName).rows().singleOrNull { it.values["InfoID"] == folder.values["InfoID"] }
            ?: error("フォルダ $fldId の既定の行($infoName ${folder.values["InfoID"]})が無い")
        // 手本は有効な書類を先に、全部消えていれば削除済みの行(Docs・Files は長い値を持たないので削除済みでも全部の項目が残る)
        val allFiles = tbl("Files").rows(includeDeleted = true).sortedBy { it.deleted }
        val likeDoc = tbl("Docs").rows(includeDeleted = true).sortedBy { it.deleted }.firstOrNull { d -> allFiles.any { it.values["DocID"] == d.values["DocID"] } }
            ?: error("手本にする書類が 1 件も無い(最初の 1 件は人が取り込む)")
        val likeFile = allFiles.first { it.values["DocID"] == likeDoc.values["DocID"] }
        require(tbl("Files").rows().none { (it.values["FileName"] as String?).equals(fileName, true) }) { "同じファイル名の書類がもうある: $fileName" }

        val indexTbl = tbl("IndexTbl")
        fun nextId(table: String): Int {
            val row = indexTbl.rows().firstOrNull { it.values["TableName"] == table } ?: error("IndexTbl に $table が無い")
            val v = (row.values["MaxValue"] as Int) + 1
            indexTbl.update(row.recId, mapOf("MaxValue" to v))
            return v
        }
        val fileInfoId = nextId("FileInfo"); val infoId = nextId(infoName); val docId = nextId("Docs"); val fileId = nextId("Files")

        val mtime = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(file.lastModified() / 1000 * 1000), ZoneId.systemDefault())
        val nowTs = Dns2Table.timestamp(now)
        val today = now.toLocalDate().toString()
        fun crlf(s: String) = "$s\r\n"

        tbl("FileInfo").insert(mapOf("InfoID" to fileInfoId, "SoftVersion" to crlf("Adobe Acrobat 6.0"), "Contents" to crlf(name),
            "FileNameJPN" to crlf(docName(file.nameWithoutExtension) + "." + file.extension.uppercase())))
        val info = folderInfo.values + mapOf("InfoID" to infoId, "Name" to crlf(name), "UpdateDate" to nowTs) +
            (if (infoName == "Meet02") mapOf("Kind" to (folderInfo.values["Kind"] ?: "提出"), "IssueDate" to today, "AcceptDate" to today) else emptyMap())
        tbl(infoName).insert(info)
        val sort = (tbl("Docs").rows().filter { it.values["FldID"] == fldId }.maxOfOrNull { it.values["SortOrder"] as Int? ?: 0 } ?: 0) + 1
        tbl("Docs").insert(likeDoc.values + mapOf("DocID" to docId, "FldID" to fldId, "InfoID" to infoId, "DocType" to docType,
            "SortOrder" to sort, "HasError" to 0, "CreationDate" to nowTs, "UpdateDate" to nowTs))
        tbl("Files").insert(likeFile.values + mapOf("FileID" to fileId, "DocID" to docId, "InfoID" to fileInfoId, "ThumbID" to -1,
            "FileName" to fileName, "SourceFileName" to sourcePath, "SortOrder" to 1, "FileText" to null,
            "UpdateDate" to Dns2Table.timestamp(mtime), "HasError" to 0))

        t.values.forEach { it.save() }
        file.copyTo(File(docsDir, fileName))
        return Result(docId, infoId, listOf("登録: $fileName 書類 $docId($infoName $infoId) 名前=$name フォルダ $fldId 並び $sort"))
    }

    // ---- 登録済みの書類の編集(削除・名前・フォルダ・中身の差し替え) ----

    private fun infoTable(docType: Int) = INFO_TABLE[docType] ?: DOC_TABLE[docType] ?: error("種類 $docType の情報の表が分からない")

    private class Edit(dns2: File, docId: Int) {
        val db = File(dns2, "DB"); val docsDir = File(dns2, "DOCS")
        val t = HashMap<String, Dns2Table>()
        fun tbl(n: String) = t.getOrPut(n) { Dns2Table.open(db, n) }
        val doc = tbl("Docs").rows().firstOrNull { it.values["DocID"] == docId } ?: error("書類 $docId が無い")
        val docType = doc.values["DocType"] as Int
        val infoName = infoTable(docType)
        val info = tbl(infoName).rows().single { it.values["InfoID"] == doc.values["InfoID"] }
        val files = tbl("Files").rows().filter { it.values["DocID"] == docId }
        fun save() = t.values.forEach { it.save() }
    }

    /** 書類を消す: Docs・Files・FileInfo・縮小画像・情報の表(図面は付属の表も)の行を削除済みにし、DOCS のファイルを消す。番号の最大値(IndexTbl)は戻さない(デキスパートと同じ) */
    fun deleteDoc(dns2: File, docId: Int): List<String> {
        val e = Edit(dns2, docId)
        val infoId = e.info.values["InfoID"] as Int
        for (f in e.files) {
            e.tbl("FileInfo").rows().filter { it.values["InfoID"] == f.values["InfoID"] }.forEach { e.tbl("FileInfo").delete(it.recId) }
            (f.values["ThumbID"] as Int?)?.takeIf { it > 0 }?.let { th -> e.tbl("Thumb").rows().filter { it.values["ThumbID"] == th }.forEach { e.tbl("Thumb").delete(it.recId) } }
            e.tbl("Files").delete(f.recId)
        }
        if (e.infoName.startsWith("Draw")) for (sub in listOf("_CtrlPts", "_NewLayer", "_PlnCrdnt")) {
            val st = e.tbl(e.infoName + sub); st.rows().filter { it.values["InfoID"] == infoId }.forEach { st.delete(it.recId) }
        }
        e.tbl(e.infoName).delete(e.info.recId)
        e.tbl("Docs").delete(e.doc.recId)
        e.save()
        val names = e.files.map { it.values["FileName"] as String }
        names.forEach { File(e.docsDir, it).delete() }
        return listOf("削除: 書類 $docId ${names.joinToString()}")
    }

    /** 書類の名前を変える(情報の表の Name と FileInfo.Contents) */
    fun renameDoc(dns2: File, docId: Int, name: String, now: LocalDateTime = LocalDateTime.now()): List<String> {
        val e = Edit(dns2, docId)
        val ts = Dns2Table.timestamp(now)
        val blob = e.tbl(e.infoName).fields.first { it.name == "Name" }.type == 3
        e.tbl(e.infoName).update(e.info.recId, mapOf("Name" to (if (blob) "$name\r\n" else name), "UpdateDate" to ts))
        for (f in e.files) e.tbl("FileInfo").rows().filter { it.values["InfoID"] == f.values["InfoID"] }.forEach { e.tbl("FileInfo").update(it.recId, mapOf("Contents" to "$name\r\n")) }
        e.tbl("Docs").update(e.doc.recId, mapOf("UpdateDate" to ts))
        e.save()
        return listOf("名前: 書類 $docId → $name")
    }

    /** 書類を同じ種類の別のフォルダへ移す(並びは移った先の最後) */
    fun moveDoc(dns2: File, docId: Int, fldId: Int, now: LocalDateTime = LocalDateTime.now()): List<String> {
        val e = Edit(dns2, docId)
        val folder = e.tbl("Folders").rows().firstOrNull { it.values["FldID"] == fldId } ?: error("フォルダ $fldId が無い")
        require(folder.values["DocType"] == e.docType) { "フォルダ $fldId は種類が違う(${folder.values["DocType"]} ≠ ${e.docType})" }
        val sort = (e.tbl("Docs").rows().filter { it.values["FldID"] == fldId }.maxOfOrNull { it.values["SortOrder"] as Int? ?: 0 } ?: 0) + 1
        e.tbl("Docs").update(e.doc.recId, mapOf("FldID" to fldId, "SortOrder" to sort, "UpdateDate" to Dns2Table.timestamp(now)))
        e.save()
        return listOf("移動: 書類 $docId → フォルダ $fldId 並び $sort")
    }

    /** 書類の中身を新しいファイルに差し替える(DOCS の名前はそのまま) */
    fun replaceFile(dns2: File, docId: Int, file: File, sourcePath: String = file.absolutePath, now: LocalDateTime = LocalDateTime.now()): List<String> {
        require(file.isFile) { "ファイルが無い: $file" }
        val e = Edit(dns2, docId)
        require(!e.infoName.startsWith("Draw")) { "図面は縮小画像も変わるので replaceDrawing(--dns2-replace)で差し替える" }
        val f = e.files.singleOrNull() ?: error("書類 $docId のファイルが 1 つではない")
        val mtime = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(file.lastModified() / 1000 * 1000), ZoneId.systemDefault())
        e.tbl("Files").update(f.recId, mapOf("SourceFileName" to sourcePath, "UpdateDate" to Dns2Table.timestamp(mtime)))
        e.tbl("Docs").update(e.doc.recId, mapOf("UpdateDate" to Dns2Table.timestamp(now)))
        e.save()
        file.copyTo(File(e.docsDir, f.values["FileName"] as String), overwrite = true)
        return listOf("差し替え: 書類 $docId ${f.values["FileName"]}")
    }

    /** 登録済みの図面 1 件の要点(差し替えの前に、渡されたファイルと DocID が合っているかを確かめる用) */
    data class DrawingTarget(val docId: Int, val infoName: String, val fileName: String, val thumbId: Int?, val sourceFileName: String?)

    /** 図面の書類 [docId] の要点。図面でない・ファイルが 1 つでない・DOCS にファイルが無い時は止める */
    fun drawingTarget(dns2: File, docId: Int): DrawingTarget {
        val e = Edit(dns2, docId)
        require(e.infoName.startsWith("Draw")) { "書類 $docId は図面ではない(${e.infoName})。図面以外は replaceFile" }
        val f = e.files.singleOrNull() ?: error("書類 $docId のファイルが 1 つではない(${e.files.size})")
        val name = f.values["FileName"] as String
        require(File(e.docsDir, name).isFile) { "DOCS に $name が無い" }
        return DrawingTarget(docId, e.infoName, name, (f.values["ThumbID"] as Int?)?.takeIf { it > 0 }, f.values["SourceFileName"] as String?)
    }

    /**
     * 図面の書類の中身を差し替える(書類番号・図面名・縮尺・付属の表 _CtrlPts/_NewLayer/_PlnCrdnt はそのまま)。
     * 変わるもの: Thumb の該当行(ThumbNail・UpdateDate。縮小画像が無い書類は Thumb を 1 行足して Files.ThumbID を張る)、
     * Files 1 行(SourceFileName・UpdateDate)、Docs 1 行(UpdateDate)、DOCS の同名ファイル。
     * ファイル名は登録と同じ名前に限る(SFC の中にもファイル名が書かれているので、別の図面を取り違えない)。
     * DB を書いてから DOCS を置き換える(DOCS は一時ファイルに書いてから入れ替える)。
     */
    fun replaceDrawing(dns2: File, docId: Int, sfc: File, thumbnail: ByteArray, sourcePath: String = sfc.absolutePath,
                       now: LocalDateTime = LocalDateTime.now()): List<String> {
        require(sfc.isFile) { "ファイルが無い: $sfc" }
        require(thumbnail.isNotEmpty()) { "縮小画像が空" }
        val target = drawingTarget(dns2, docId)
        require(sfc.name.equals(target.fileName, true)) { "ファイル名 ${sfc.name} が書類 $docId の ${target.fileName} と違う" }
        val e = Edit(dns2, docId)
        val f = e.files.single()
        val mtime = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(sfc.lastModified() / 1000 * 1000), ZoneId.systemDefault())
        val mts = Dns2Table.timestamp(mtime)
        val out = mutableListOf<String>()
        val thumbRow = target.thumbId?.let { th -> e.tbl("Thumb").rows().singleOrNull { it.values["ThumbID"] == th } }
        val thumbId = if (thumbRow != null) {
            e.tbl("Thumb").update(thumbRow.recId, mapOf("ThumbNail" to thumbnail, "UpdateDate" to mts))
            out += "縮小画像: Thumb ${target.thumbId} を書き換え(${thumbnail.size} バイト)"
            target.thumbId
        } else {
            val idx = e.tbl("IndexTbl")
            val row = idx.rows().firstOrNull { it.values["TableName"] == "Thumb" } ?: error("IndexTbl に Thumb が無い")
            val id = (row.values["MaxValue"] as Int) + 1
            idx.update(row.recId, mapOf("MaxValue" to id))
            e.tbl("Thumb").insert(mapOf("ThumbID" to id, "ThumbNail" to thumbnail, "UpdateDate" to mts))
            out += "縮小画像: 無かったので Thumb $id を足した(${thumbnail.size} バイト)"
            id
        }
        e.tbl("Files").update(f.recId, mapOf("SourceFileName" to sourcePath, "UpdateDate" to mts) + (if (thumbId != target.thumbId) mapOf("ThumbID" to thumbId) else emptyMap()))
        e.tbl("Docs").update(e.doc.recId, mapOf("UpdateDate" to Dns2Table.timestamp(now)))
        val dest = File(e.docsDir, target.fileName)
        val tmp = File(e.docsDir, target.fileName + ".republish.tmp")
        sfc.copyTo(tmp, overwrite = true)
        try {
            e.save()
            java.nio.file.Files.move(tmp.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
        out += "差し替え: 書類 $docId ${target.fileName}(${e.infoName}) 取り込み元=$sourcePath"
        return out
    }

    /** 登録済みの図面の項目(図面名・縮尺など、索引に入っていないもの)を書き換える */
    fun setInfo(dns2: File, docId: Int, changes: Map<String, String>, now: LocalDateTime = LocalDateTime.now()): List<String> {
        val db = File(dns2, "DB")
        val docs = Dns2Table.open(db, "Docs")
        val d = docs.rows().firstOrNull { it.values["DocID"] == docId } ?: error("書類 $docId が無い")
        val infoName = INFO_TABLE[d.values["DocType"] as Int] ?: error("図面の書類ではない")
        val info = Dns2Table.open(db, infoName)
        val row = info.rows().single { it.values["InfoID"] == d.values["InfoID"] }
        val ts = Dns2Table.timestamp(now)
        info.update(row.recId, changes + mapOf("UpdateDate" to ts))
        docs.update(d.recId, mapOf("UpdateDate" to ts))
        info.save(); docs.save()
        return changes.map { (k, v) -> "書き換え: 書類 $docId $infoName.$k ${row.values[k]} → $v" }
    }
}
