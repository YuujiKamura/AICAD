package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.Dns2TableTest.Companion.emptyTable
import com.jpaver.trianglelist.agent.Dns2TableTest.F
import com.jpaver.trianglelist.agent.Dns2TableTest.Ix
import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 手本の書類を写して図面を登録する流れを、組み立てた DNS2(2026-11-03 の正規の取り込み直後と同じ形)で固定する。
 * 実データでの確認は `--dns2-register` を DSS の複製に掛け、`--dns2-diff` で正規の取り込みと同じ行の増え方になるのを見た。
 */
class Dns2RegisterTest {

    private val now = LocalDateTime.of(2026, 11, 3, 18, 0, 0)

    /** 正規の取り込み 1 件(C0PL001Z, 完成図)を終えた状態の DNS2 */
    private fun dns2(): File {
        val root = Dns2TableTest.tmp(); val db = File(root, "DB").also { it.mkdirs() }; File(root, "DOCS").mkdirs()
        val pk = { f: String -> listOf(Ix("", listOf(f), true)) }
        val bySort = { a: String, b: String -> Ix("SortIndex", listOf(a, b), false) }
        emptyTable(db, "Docs", listOf(F("DocID", 6), F("FldID", 6), F("InfoID", 6), F("DocType", 6), F("SortOrder", 6), F("HasError", 4),
            F("CreationDate", 11), F("UpdateDate", 11), F("Maker", 1, 30), F("Collect", 4)), pk("DocID") + bySort("FldID", "SortOrder"))
        emptyTable(db, "Files", listOf(F("FileID", 6), F("DocID", 6), F("InfoID", 6), F("ThumbID", 6), F("FileName", 1, 80), F("SourceFileName", 1, 255),
            F("SortOrder", 6), F("FileText", 3), F("UpdateDate", 11), F("HasError", 4)), pk("FileID") + bySort("DocID", "SortOrder"))
        emptyTable(db, "FileInfo", listOf(F("InfoID", 6), F("SoftVersion", 3)), pk("InfoID"))
        emptyTable(db, "Thumb", listOf(F("ThumbID", 6), F("ThumbNail", 3), F("UpdateDate", 11)), pk("ThumbID"))
        emptyTable(db, "DrawF02", listOf(F("InfoID", 6), F("Name", 1, 127), F("LifeCycle", 1, 1), F("ReferenceNumber", 1, 1), F("DrawNumberF", 1, 3),
            F("RevisonHistory", 1, 1), F("Maker", 1, 127), F("Scale", 1, 15), F("DrawNumber", 1, 15), F("ContractorExplanation", 3), F("UpdateDate", 11),
            F("SurveyCode", 1, 2), F("DrawID", 6)), pk("InfoID"))
        val bySub = listOf(Ix("SortIndex", listOf("InfoID"), false))
        emptyTable(db, "DrawF02_CtrlPts", listOf(F("InfoID", 6), F("Latitude", 1, 7), F("Longitude", 1, 7)), bySub)
        emptyTable(db, "DrawF02_NewLayer", listOf(F("InfoID", 6), F("Name", 3), F("Comment", 3)), bySub)
        emptyTable(db, "DrawF02_PlnCrdnt", listOf(F("InfoID", 6), F("Number", 1, 2)), bySub)
        emptyTable(db, "DrawKindInfo", listOf(F("ID", 6), F("KshName", 3), F("DrawKind", 1, 2)), pk("ID"))
        emptyTable(db, "IndexTbl", listOf(F("TableName", 1, 20), F("MaxValue", 6)), listOf(Ix("Idx", listOf("TableName"), true)))

        fun put(t: String, vararg rows: Map<String, Any?>) = Dns2Table.open(db, t).apply { rows.forEach { insert(it) }; save() }
        put("DrawKindInfo", mapOf("ID" to 1, "KshName" to "道路\r\n", "DrawKind" to "PL"), mapOf("ID" to 2, "KshName" to "道路\r\n", "DrawKind" to "PF"))
        put("DrawF02", mapOf("InfoID" to 1, "DrawID" to -1), mapOf("InfoID" to 2, "Name" to "C0PL001Z", "LifeCycle" to "C", "ReferenceNumber" to "0",
            "DrawNumberF" to "001", "RevisonHistory" to "Z", "Maker" to "三雄建設", "Scale" to "1:500", "DrawNumber" to "1",
            "ContractorExplanation" to "\r\n", "UpdateDate" to 1.0, "SurveyCode" to "01", "DrawID" to 1))
        put("DrawF02_CtrlPts", mapOf("InfoID" to 1), mapOf("InfoID" to 2, "Latitude" to "0324844", "Longitude" to "1304650"))
        put("DrawF02_NewLayer", mapOf("InfoID" to 1), mapOf("InfoID" to 2))
        put("DrawF02_PlnCrdnt", mapOf("InfoID" to 1), mapOf("InfoID" to 2))
        put("FileInfo", mapOf("InfoID" to 1))
        put("Thumb", mapOf("ThumbID" to 2, "ThumbNail" to ByteArray(600) { 1 }, "UpdateDate" to 1.0))
        put("Docs", mapOf("DocID" to 1, "FldID" to 145, "InfoID" to 2, "DocType" to 6, "SortOrder" to 1, "HasError" to 0, "Maker" to "PC1", "Collect" to 0),
            mapOf("DocID" to 9, "FldID" to 200, "InfoID" to 5, "DocType" to 4, "SortOrder" to 4))
        put("Files", mapOf("FileID" to 1, "DocID" to 1, "InfoID" to 1, "ThumbID" to 2, "FileName" to "C0PL001Z.SFC", "SourceFileName" to "G:\\x\\C0PL001Z.SFC", "SortOrder" to 1, "HasError" to 0))
        put("IndexTbl", *listOf("Folders" to 147, "DrawF02" to 2, "Docs" to 9, "Files" to 1, "FileInfo" to 1, "Thumb" to 2).map { mapOf("TableName" to it.first, "MaxValue" to it.second) }.toTypedArray())
        return root
    }

    private fun sfc(dir: File, name: String) = File(dir, name).also { it.writeText("ISO-10303-21;\n") }

    private fun rows(root: File, t: String) = Dns2Table.open(File(root, "DB"), t).rows()

    @Test
    fun `手本を写して 番号を進め 図面の項目と縮小画像を差し替え DOCS に複製する`() {
        val root = dns2()
        try {
            val src = Dns2TableTest.tmp()
            val thumb = ByteArray(1200) { (it % 251).toByte() }
            val r = Dns2Register.register(root, 1, sfc(src, "c0pl004z.sfc"), "実施舗装展開図", "1/500", thumb, "G:\\y\\C0PL004Z.SFC", now)
            assertEquals(10, r.docId); assertEquals(3, r.infoId)
            val max = rows(root, "IndexTbl").associate { it.values["TableName"] to it.values["MaxValue"] }
            assertEquals(mapOf<Any?, Any?>("Folders" to 147, "DrawF02" to 3, "Docs" to 10, "Files" to 2, "FileInfo" to 2, "Thumb" to 3), max)
            val doc = rows(root, "Docs").single { it.values["DocID"] == 10 }.values
            assertEquals(listOf(145, 3, 6, 2, "PC1"), listOf(doc["FldID"], doc["InfoID"], doc["DocType"], doc["SortOrder"], doc["Maker"]), "並びは同じフォルダの最大 + 1")
            assertEquals(Dns2Table.timestamp(now), doc["CreationDate"])
            val info = rows(root, "DrawF02").single { it.values["InfoID"] == 3 }.values
            assertEquals(listOf("実施舗装展開図", "C", "0", "004", "Z", "1/500", "4", "三雄建設", "01", 1),
                listOf(info["Name"], info["LifeCycle"], info["ReferenceNumber"], info["DrawNumberF"], info["RevisonHistory"], info["Scale"], info["DrawNumber"], info["Maker"], info["SurveyCode"], info["DrawID"]))
            assertContentEquals("\r\n".toByteArray(), info["ContractorExplanation"] as ByteArray)
            val f = rows(root, "Files").single { it.values["FileID"] == 2 }.values
            assertEquals(listOf(10, 2, 3, "C0PL004Z.SFC", "G:\\y\\C0PL004Z.SFC", 1), listOf(f["DocID"], f["InfoID"], f["ThumbID"], f["FileName"], f["SourceFileName"], f["SortOrder"]))
            assertContentEquals(thumb, rows(root, "Thumb").single { it.values["ThumbID"] == 3 }.values["ThumbNail"] as ByteArray)
            assertEquals(listOf(null to null), rows(root, "DrawF02_NewLayer").filter { it.values["InfoID"] == 3 }.map { it.values["Name"] to it.values["Comment"] })
            assertEquals(listOf("0324844"), rows(root, "DrawF02_CtrlPts").filter { it.values["InfoID"] == 3 }.map { it.values["Latitude"] })
            assertTrue(File(root, "DOCS/C0PL004Z.SFC").isFile)
            // 2 枚目も続けて登録できる(番号・並びが進む)
            val r2 = Dns2Register.register(root, 1, sfc(src, "C0PL005Z.SFC"), "実施区画線平面図", "1/500", thumb, now = now)
            assertEquals(11, r2.docId); assertEquals(4, r2.infoId)
            assertEquals(3, rows(root, "Docs").single { it.values["DocID"] == 11 }.values["SortOrder"])
            src.deleteRecursively()
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `登録できない時は 何も書かない`() {
        val root = dns2()
        val src = Dns2TableTest.tmp()
        try {
            val snapshot = { root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() } }
            val before = snapshot()
            val cases: List<Pair<String, () -> Any>> = listOf(
                "同じファイル名" to { Dns2Register.register(root, 1, sfc(src, "C0PL001Z.SFC"), "x", "1/500", ByteArray(1), now = now) },
                "名前の形が違う" to { Dns2Register.register(root, 1, sfc(src, "plan.sfc"), "x", "1/500", ByteArray(1), now = now) },
                "無い図面種類" to { Dns2Register.register(root, 1, sfc(src, "C0ZZ002Z.SFC"), "x", "1/500", ByteArray(1), now = now) },
                "手本が無い" to { Dns2Register.register(root, 77, sfc(src, "C0PL002Z.SFC"), "x", "1/500", ByteArray(1), now = now) },
                "手本が図面でない" to { Dns2Register.register(root, 9, sfc(src, "C0PL002Z.SFC"), "x", "1/500", ByteArray(1), now = now) },
                "図面名が長すぎる" to { Dns2Register.register(root, 1, sfc(src, "C0PL002Z.SFC"), "長".repeat(100), "1/500", ByteArray(1), now = now) },
                "ファイルが無い" to { Dns2Register.register(root, 1, File(src, "C0PL003Z.SFC"), "x", "1/500", ByteArray(1), now = now) },
            )
            for ((label, run) in cases) {
                assertFailsWith<Exception>(label) { run() }
                assertEquals(before.keys, snapshot().keys, label)
                assertTrue(before.all { (k, v) -> snapshot()[k] == v }, label)
            }
        } finally { root.deleteRecursively(); src.deleteRecursively() }
    }

    @Test
    fun `登録済みの図面名と縮尺を書き換える`() {
        val root = dns2()
        try {
            val lines = Dns2Register.setInfo(root, 1, mapOf("Name" to "実施平面図", "Scale" to "1/500"), now)
            assertEquals(2, lines.size)
            val info = rows(root, "DrawF02").single { it.values["InfoID"] == 2 }.values
            assertEquals(listOf("実施平面図", "1/500", "C0PL001Z".let { "001" }), listOf(info["Name"], info["Scale"], info["DrawNumberF"]))
            assertEquals(Dns2Table.timestamp(now), info["UpdateDate"])
            assertEquals(Dns2Table.timestamp(now), rows(root, "Docs").single { it.values["DocID"] == 1 }.values["UpdateDate"])
            assertFailsWith<Exception> { Dns2Register.setInfo(root, 1, mapOf("InfoID" to "9"), now) }
            assertFailsWith<Exception> { Dns2Register.setInfo(root, 9, mapOf("Name" to "x"), now) }
        } finally { root.deleteRecursively() }
    }
}
