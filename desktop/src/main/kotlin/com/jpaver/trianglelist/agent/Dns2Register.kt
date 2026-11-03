package com.jpaver.trianglelist.agent

import java.io.File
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

    /**
     * @param dns2 `DSSnnn/DNS2`(中に DB と DOCS)
     * @param likeDocId 手本の書類番号(Docs.DocID)
     * @param name 図面名, @param scale 縮尺(例 1/500)
     * @param thumbnail 縮小画像(JPEG)
     * @param sourcePath 取り込み元として記録するパス(Files.SourceFileName)
     */
    fun register(dns2: File, likeDocId: Int, sfc: File, name: String, scale: String, thumbnail: ByteArray,
                 sourcePath: String = sfc.absolutePath, now: LocalDateTime = LocalDateTime.now()): Result {
        val db = File(dns2, "DB"); val docsDir = File(dns2, "DOCS")
        require(db.isDirectory && docsDir.isDirectory) { "DNS2 フォルダではない: $dns2" }
        require(sfc.isFile) { "ファイルが無い: $sfc" }
        val fileName = sfc.name.uppercase()
        val m = FILE_NAME.matchEntire(fileName) ?: error("ファイル名が電子納品の形(例 C0PL001Z.SFC)ではない: ${sfc.name}")
        val (life, ref, kind, num, rev) = m.destructured
        require(!File(docsDir, fileName).exists()) { "DOCS に同じ名前がある: $fileName" }

        val t = HashMap<String, Dns2Table>()
        fun tbl(n: String) = t.getOrPut(n) { Dns2Table.open(db, n) }

        val like = tbl("Docs").rows().firstOrNull { it.values["DocID"] == likeDocId } ?: error("手本の書類 $likeDocId が無い")
        val docType = like.values["DocType"] as Int
        val infoName = INFO_TABLE[docType] ?: error("手本の書類の種類 $docType は図面ではない")
        val likeInfoId = like.values["InfoID"] as Int
        val likeInfo = tbl(infoName).rows().single { it.values["InfoID"] == likeInfoId }
        val likeFile = tbl("Files").rows().single { it.values["DocID"] == likeDocId }
        val likeFileInfo = tbl("FileInfo").rows().single { it.values["InfoID"] == likeFile.values["InfoID"] }
        require(tbl("Files").rows().none { (it.values["FileName"] as String?).equals(fileName, true) }) { "同じファイル名の書類がもうある: $fileName" }

        val kinds = tbl("DrawKindInfo").rows().filter { it.values["DrawKind"] == kind }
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
        tbl(infoName).insert(likeInfo.values + mapOf(
            "InfoID" to infoId, "Name" to name, "LifeCycle" to life, "ReferenceNumber" to ref, "DrawNumberF" to num,
            "RevisonHistory" to rev, "Scale" to scale, "DrawNumber" to num.toInt().toString(), "DrawID" to drawId, "UpdateDate" to nowTs))
        for (sub in listOf("_CtrlPts", "_NewLayer", "_PlnCrdnt")) {
            val st = tbl(infoName + sub)
            st.rows().filter { it.values["InfoID"] == likeInfoId }.forEach { st.insert(it.values + mapOf("InfoID" to infoId)) }
        }
        val fld = like.values["FldID"] as Int
        val sort = (tbl("Docs").rows().filter { it.values["FldID"] == fld }.maxOfOrNull { it.values["SortOrder"] as Int? ?: 0 } ?: 0) + 1
        tbl("Docs").insert(like.values + mapOf("DocID" to docId, "InfoID" to infoId, "SortOrder" to sort, "CreationDate" to nowTs, "UpdateDate" to nowTs))
        tbl("Files").insert(likeFile.values + mapOf("FileID" to fileId, "DocID" to docId, "InfoID" to fileInfoId, "ThumbID" to thumbId,
            "FileName" to fileName, "SourceFileName" to sourcePath, "SortOrder" to 1, "UpdateDate" to Dns2Table.timestamp(mtime)))

        t.values.forEach { it.save() }
        sfc.copyTo(File(docsDir, fileName))
        out += "登録: $fileName 書類 $docId($infoName $infoId, 図面種類 $kind=$drawId) 図面名=$name 縮尺=$scale フォルダ $fld 並び $sort"
        return Result(docId, infoId, out)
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
