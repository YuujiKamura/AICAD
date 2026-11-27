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
    internal fun dns2(): File {
        val root = Dns2TableTest.tmp(); val db = File(root, "DB").also { it.mkdirs() }; File(root, "DOCS").mkdirs()
        val pk = { f: String -> listOf(Ix("", listOf(f), true)) }
        val bySort = { a: String, b: String -> Ix("SortIndex", listOf(a, b), false) }
        emptyTable(db, "Docs", listOf(F("DocID", 6), F("FldID", 6), F("InfoID", 6), F("DocType", 6), F("SortOrder", 6), F("HasError", 4),
            F("CreationDate", 11), F("UpdateDate", 11), F("Maker", 1, 30), F("Collect", 4)), pk("DocID") + bySort("FldID", "SortOrder"))
        emptyTable(db, "Files", listOf(F("FileID", 6), F("DocID", 6), F("InfoID", 6), F("ThumbID", 6), F("FileName", 1, 80), F("SourceFileName", 1, 255),
            F("SortOrder", 6), F("FileText", 3), F("UpdateDate", 11), F("HasError", 4)), pk("FileID") + bySort("DocID", "SortOrder"))
        emptyTable(db, "FileInfo", listOf(F("InfoID", 6), F("SoftVersion", 3), F("Contents", 3), F("FileNameJPN", 3)), pk("InfoID"))
        emptyTable(db, "Folders", listOf(F("FldID", 6), F("InfoID", 6), F("ParentID", 6), F("DocType", 6)), pk("FldID"))
        emptyTable(db, "Meet02", listOf(F("InfoID", 6), F("Kind", 1, 9), F("Name", 3), F("Section", 3), F("Maker", 3), F("Present", 3),
            F("IssueDate", 1, 11), F("AcceptDate", 1, 11), F("UpdateDate", 11)), pk("InfoID"))
        emptyTable(db, "Plan02", listOf(F("InfoID", 6), F("Name", 3), F("UpdateDate", 11)), pk("InfoID"))
        emptyTable(db, "Othrs02", listOf(F("InfoID", 6), F("Name", 3), F("UpdateDate", 11)), pk("InfoID"))
        emptyTable(db, "Thumb", listOf(F("ThumbID", 6), F("ThumbNail", 3), F("UpdateDate", 11)), pk("ThumbID"))
        emptyTable(db, "DrawF02", listOf(F("InfoID", 6), F("Name", 1, 127), F("LifeCycle", 1, 1), F("ReferenceNumber", 1, 1), F("DrawNumberF", 1, 3),
            F("RevisonHistory", 1, 1), F("Maker", 1, 127), F("Scale", 1, 15), F("DrawNumber", 1, 15), F("ContractorExplanation", 3), F("UpdateDate", 11),
            F("SurveyCode", 1, 2), F("DrawID", 6)), pk("InfoID"))
        val bySub = listOf(Ix("SortIndex", listOf("InfoID"), false))
        emptyTable(db, "DrawF02_CtrlPts", listOf(F("InfoID", 6), F("Latitude", 1, 7), F("Longitude", 1, 7)), bySub)
        emptyTable(db, "DrawF02_NewLayer", listOf(F("InfoID", 6), F("Name", 3), F("Comment", 3)), bySub)
        emptyTable(db, "DrawF02_PlnCrdnt", listOf(F("InfoID", 6), F("Number", 1, 2)), bySub)
        emptyTable(db, "DrawKindInfo", listOf(F("ID", 6), F("KshName", 3), F("DrawName", 3), F("DrawKind", 1, 2)), pk("ID"))
        emptyTable(db, "IndexTbl", listOf(F("TableName", 1, 20), F("MaxValue", 6)), listOf(Ix("Idx", listOf("TableName"), true)))

        fun put(t: String, vararg rows: Map<String, Any?>) = Dns2Table.open(db, t).apply { rows.forEach { insert(it) }; save() }
        put("DrawKindInfo", mapOf("ID" to 1, "KshName" to "道路\r\n", "DrawKind" to "PL"), mapOf("ID" to 2, "KshName" to "道路\r\n", "DrawKind" to "PF"))
        put("DrawF02", mapOf("InfoID" to 1, "DrawID" to -1), mapOf("InfoID" to 2, "Name" to "C0PL001Z", "LifeCycle" to "C", "ReferenceNumber" to "0",
            "DrawNumberF" to "001", "RevisonHistory" to "Z", "Maker" to "サンプル建設", "Scale" to "1:500", "DrawNumber" to "1",
            "ContractorExplanation" to "\r\n", "UpdateDate" to 1.0, "SurveyCode" to "01", "DrawID" to 1))
        put("DrawF02_CtrlPts", mapOf("InfoID" to 1), mapOf("InfoID" to 2, "Latitude" to "0324844", "Longitude" to "1304650"))
        put("DrawF02_NewLayer", mapOf("InfoID" to 1), mapOf("InfoID" to 2))
        put("DrawF02_PlnCrdnt", mapOf("InfoID" to 1), mapOf("InfoID" to 2))
        put("FileInfo", mapOf("InfoID" to 1))
        put("Thumb", mapOf("ThumbID" to 2, "ThumbNail" to ByteArray(600) { 1 }, "UpdateDate" to 1.0))
        put("Docs", mapOf("DocID" to 1, "FldID" to 145, "InfoID" to 2, "DocType" to 6, "SortOrder" to 1, "HasError" to 0, "Maker" to "PC1", "Collect" to 0),
            mapOf("DocID" to 9, "FldID" to 200, "InfoID" to 5, "DocType" to 4, "SortOrder" to 4))
        put("Files", mapOf("FileID" to 1, "DocID" to 1, "InfoID" to 1, "ThumbID" to 2, "FileName" to "C0PL001Z.SFC", "SourceFileName" to "G:\\x\\C0PL001Z.SFC", "SortOrder" to 1, "HasError" to 0))
        // フォルダ: 104 照査(打合せ簿, 既定の行に種類なし) 113 品質管理図表(打合せ簿, 既定に「提出」と区分) 123 施工計画書 147 週報(その他) 145 完成図 150 既定の行が無い
        put("Folders", *listOf(Triple(104, 1, 4), Triple(113, 10, 4), Triple(123, 1, 5), Triple(147, 1, 7), Triple(145, 1, 6), Triple(150, 99, 4))
            .map { (f, i, d) -> mapOf("FldID" to f, "InfoID" to i, "ParentID" to d, "DocType" to d) }.toTypedArray())
        put("Meet02", mapOf("InfoID" to 1, "Name" to "\r\n", "Section" to "\r\n", "Maker" to "請負者:現場代理人\r\n", "Present" to "発注者\r\n", "UpdateDate" to 1.0),
            mapOf("InfoID" to 10, "Kind" to "提出", "Name" to "\r\n", "Section" to "品質管理\r\n", "Maker" to "請負者:現場代理人\r\n", "Present" to "発注者\r\n", "UpdateDate" to 1.0))
        put("Plan02", mapOf("InfoID" to 1, "Name" to "\r\n", "UpdateDate" to 1.0))
        put("Othrs02", mapOf("InfoID" to 1, "Name" to "\r\n", "UpdateDate" to 1.0))
        put("IndexTbl", *listOf("Meet02" to 19, "Plan02" to 22, "Othrs02" to 1, "Folders" to 147, "DrawF02" to 2, "Docs" to 9, "Files" to 1, "FileInfo" to 1, "Thumb" to 2).map { mapOf("TableName" to it.first, "MaxValue" to it.second) }.toTypedArray())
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
            assertEquals(mapOf<Any?, Any?>("Meet02" to 19, "Plan02" to 22, "Othrs02" to 1, "Folders" to 147, "DrawF02" to 3, "Docs" to 10, "Files" to 2, "FileInfo" to 2, "Thumb" to 3), max)
            val doc = rows(root, "Docs").single { it.values["DocID"] == 10 }.values
            assertEquals(listOf(145, 3, 6, 2, "PC1"), listOf(doc["FldID"], doc["InfoID"], doc["DocType"], doc["SortOrder"], doc["Maker"]), "並びは同じフォルダの最大 + 1")
            assertEquals(Dns2Table.timestamp(now), doc["CreationDate"])
            val info = rows(root, "DrawF02").single { it.values["InfoID"] == 3 }.values
            assertEquals(listOf("実施舗装展開図", "C", "0", "004", "Z", "1/500", "4", "サンプル建設", "01", 1),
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

    /** dns2() に 発注・変更図面(種類 2: DrawS02 と副の表, フォルダ 160)と IndexDrawKindInfo を足す。DrawS02 は DrawF02 と同じ項目。[differ] なら 1 項目だけ違わせる */
    internal fun dns2WithDrawS(differ: Boolean = false): File {
        val root = dns2(); val db = File(root, "DB")
        val pk = { f: String -> listOf(Ix("", listOf(f), true)) }
        val bySub = listOf(Ix("SortIndex", listOf("InfoID"), false))
        emptyTable(db, "DrawS02", listOf(F("InfoID", 6), F("Name", 1, 127), F("LifeCycle", 1, 1), F("ReferenceNumber", 1, 1), F("DrawNumberF", 1, 3),
            F("RevisonHistory", 1, if (differ) 2 else 1), F("Maker", 1, 127), F("Scale", 1, 15), F("DrawNumber", 1, 15), F("ContractorExplanation", 3), F("UpdateDate", 11),
            F("SurveyCode", 1, 2), F("DrawID", 6)), pk("InfoID"))
        emptyTable(db, "DrawS02_CtrlPts", listOf(F("InfoID", 6), F("Latitude", 1, 7), F("Longitude", 1, 7)), bySub)
        emptyTable(db, "DrawS02_NewLayer", listOf(F("InfoID", 6), F("Name", 3), F("Comment", 3)), bySub)
        emptyTable(db, "DrawS02_PlnCrdnt", listOf(F("InfoID", 6), F("Number", 1, 2)), bySub)
        emptyTable(db, "IndexDrawKindInfo", listOf(F("TableName", 1, 20), F("MaxValue", 6)), listOf(Ix("Idx", listOf("TableName"), true)))
        fun put(t: String, vararg rows: Map<String, Any?>) = Dns2Table.open(db, t).apply { rows.forEach { insert(it) }; save() }
        put("DrawS02", mapOf("InfoID" to 1, "DrawID" to -1), mapOf("InfoID" to 2, "DrawID" to -1))
        put("DrawS02_CtrlPts", mapOf("InfoID" to 1)); put("DrawS02_NewLayer", mapOf("InfoID" to 1)); put("DrawS02_PlnCrdnt", mapOf("InfoID" to 1))
        put("IndexDrawKindInfo", mapOf("TableName" to "DrawKindInfo", "MaxValue" to 2))
        put("Folders", mapOf("FldID" to 160, "InfoID" to 1, "ParentID" to 2, "DocType" to 2))
        val idx = Dns2Table.open(db, "IndexTbl"); idx.insert(mapOf("TableName" to "DrawS02", "MaxValue" to 2)); idx.save()
        return root
    }

    @Test
    fun `発注・変更図面 同じ種類の手本が無くても 構造が同じ完成図の行を手本に DrawS02 へ登録する`() {
        val root = dns2WithDrawS(); val src = Dns2TableTest.tmp()
        try {
            val key = { l: List<Dns2Table.Row> -> l.map { r -> r.values.filterValues { it !is ByteArray } } }   // 長い値(ByteArray)は中身で比べられないので除く
            val beforeF = key(rows(root, "DrawF02"))
            val r = Dns2Register.register(root, null, sfc(src, "C0PL0011.SFC"), "（変更）平面図", "1/500", ByteArray(700) { 2 }, "G:\\z\\C0PL0011.SFC", now, fldId = 160)
            val doc = rows(root, "Docs").single { it.values["DocID"] == r.docId }.values
            assertEquals(listOf(160, 2, 1), listOf(doc["FldID"], doc["DocType"], doc["SortOrder"]), "種類は登録先のフォルダの 2。手本の 6 ではない")
            val info = rows(root, "DrawS02").single { it.values["InfoID"] == r.infoId }.values
            assertEquals(3, r.infoId)
            assertEquals(listOf("（変更）平面図", "C", "0", "001", "1", "1/500", "1", "サンプル建設", 1),   // 作成者は手本の行のまま(完成図と同じ)
                listOf(info["Name"], info["LifeCycle"], info["ReferenceNumber"], info["DrawNumberF"], info["RevisonHistory"], info["Scale"], info["DrawNumber"], info["Maker"], info["DrawID"]))
            assertEquals(beforeF, key(rows(root, "DrawF02")), "完成図の表は変えない")
            assertEquals(listOf("0324844"), rows(root, "DrawS02_CtrlPts").filter { it.values["InfoID"] == 3 }.map { it.values["Latitude"] })
            val max = rows(root, "IndexTbl").associate { it.values["TableName"] to it.values["MaxValue"] }
            assertEquals(listOf(3, 2), listOf(max["DrawS02"], max["DrawF02"]))
            assertTrue(File(root, "DOCS/C0PL0011.SFC").isFile)
        } finally { root.deleteRecursively(); src.deleteRecursively() }
    }

    @Test
    fun `DB に無い既知の図面種類は 既存の種類の行を写して足し 未知の種類は止める`() {
        val root = dns2WithDrawS(); val src = Dns2TableTest.tmp()
        try {
            val r = Dns2Register.register(root, null, sfc(src, "C0CS0021.SFC"), "（変更）横断図（1）", "1/100", ByteArray(700) { 2 }, now = now, fldId = 160)
            val kinds = rows(root, "DrawKindInfo").map { it.values["ID"] to it.values["DrawKind"] }
            assertEquals(listOf<Pair<Any?, Any?>>(1 to "PL", 2 to "PF", 3 to "CS"), kinds)
            assertTrue(String(rows(root, "DrawKindInfo").single { it.values["DrawKind"] == "CS" }.values["DrawName"] as ByteArray, charset("MS932")).startsWith("横断図"))
            assertEquals(3, rows(root, "IndexDrawKindInfo").single().values["MaxValue"])
            assertEquals(3, rows(root, "DrawS02").single { it.values["InfoID"] == r.infoId }.values["DrawID"])
            // 2 枚目の CS は種類を足さずに同じ ID を使う
            val r2 = Dns2Register.register(root, null, sfc(src, "C0CS0031.SFC"), "（変更）横断図（2）", "1/100", ByteArray(700) { 2 }, now = now, fldId = 160)
            assertEquals(3, rows(root, "DrawS02").single { it.values["InfoID"] == r2.infoId }.values["DrawID"])
            assertEquals(3, rows(root, "IndexDrawKindInfo").single().values["MaxValue"])
            assertFailsWith<Exception> { Dns2Register.register(root, null, sfc(src, "C0ZZ0041.SFC"), "x", "1/100", ByteArray(1), now = now, fldId = 160) }
        } finally { root.deleteRecursively(); src.deleteRecursively() }
    }

    @Test
    fun `構造が違う表は 手本にせず 何も書かない`() {
        val root = dns2WithDrawS(differ = true); val src = Dns2TableTest.tmp()
        try {
            val snapshot = { root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() } }
            val before = snapshot()
            assertFailsWith<Exception> { Dns2Register.register(root, null, sfc(src, "C0PL0011.SFC"), "x", "1/500", ByteArray(1), now = now, fldId = 160) }
            assertEquals(before, snapshot())
        } finally { root.deleteRecursively(); src.deleteRecursively() }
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

    private fun pdf(dir: File, name: String) = File(dir, name).also { it.writeBytes("%PDF-1.4\n".toByteArray()) }

    @Test
    fun `書類の名前は 全角英数を半角に ローマ数字を算用数字に ㎜を mm にする`() {
        assertEquals("1照査平面図、上古閑", Dns2Register.docName("１照査平面図、上古閑"))
        assertEquals("密粒ギャップ13mm(改質2型)", Dns2Register.docName("密粒ギャップ１３㎜（改質Ⅱ型）"))
        assertEquals("工事週報_0908-1005", Dns2Register.docName("工事週報_0908-1005"))
        assertEquals("ｶﾀｶﾅ、カタカナ", Dns2Register.docName("ｶﾀｶﾅ、カタカナ"), "半角カナ・全角カナには触らない")
    }

    /** 軸: フォルダ(打合せ簿・既定に種類なし / 打合せ簿・既定に「提出」と区分 / 施工計画書 / 週報) × 名前(そのまま / 全角とⅡを含む) × 登録順(1 件目 / 同じフォルダの 2 件目) */
    @Test
    fun `PDF を各フォルダへ フォルダの既定の行を写して登録する`() {
        data class Folder(val fld: Int, val docType: Int, val table: String, val section: String?)
        val folders = listOf(Folder(104, 4, "Meet02", ""), Folder(113, 4, "Meet02", "品質管理"), Folder(123, 5, "Plan02", null), Folder(147, 7, "Othrs02", null))
        val names = listOf("工事週報_1012" to "工事週報_1012", "配合設計報告書_密粒ギャップ１３（改質Ⅱ型）" to "配合設計報告書_密粒ギャップ13(改質2型)")
        for (fo in folders) for ((raw, expected) in names) {
            val label = "${fo.fld} $raw"
            val root = dns2(); val src = Dns2TableTest.tmp()
            try {
                val maxBefore = rows(root, "IndexTbl").associate { it.values["TableName"] to it.values["MaxValue"] as Int }
                val results = (1..2).map { n -> Dns2Register.registerDoc(root, fo.fld, pdf(src, "$raw-$n.pdf"), sourcePath = "G:\\p\\$raw-$n.pdf", now = now) }
                val max = rows(root, "IndexTbl").associate { it.values["TableName"] to it.values["MaxValue"] as Int }
                for (k in listOf("Docs", "Files", "FileInfo", fo.table)) assertEquals(maxBefore.getValue(k) + 2, max.getValue(k), "$label $k")
                for (k in maxBefore.keys - setOf("Docs", "Files", "FileInfo", fo.table)) assertEquals(maxBefore[k], max[k], "$label $k は動かない")
                results.forEachIndexed { i, r ->
                    val n = i + 1
                    val doc = rows(root, "Docs").single { it.values["DocID"] == r.docId }.values
                    assertEquals(listOf(fo.fld, r.infoId, fo.docType, n, "PC1", 0), listOf(doc["FldID"], doc["InfoID"], doc["DocType"], doc["SortOrder"], doc["Maker"], doc["HasError"]), label)
                    val f = rows(root, "Files").single { it.values["DocID"] == r.docId }.values
                    assertEquals(listOf(-1, "$raw-$n.PDF", "G:\\p\\$raw-$n.pdf", 1, null), listOf(f["ThumbID"], f["FileName"], f["SourceFileName"], f["SortOrder"], f["FileText"]), label)
                    val fi = rows(root, "FileInfo").single { it.values["InfoID"] == f["InfoID"] }.values
                    assertEquals(listOf("Adobe Acrobat 6.0\r\n", "$expected-$n\r\n", "$expected-$n.PDF\r\n"),
                        listOf("SoftVersion", "Contents", "FileNameJPN").map { String(fi[it] as ByteArray, charset("MS932")) }, label)
                    val info = rows(root, fo.table).single { it.values["InfoID"] == r.infoId }.values
                    assertEquals("$expected-$n\r\n", String(info["Name"] as ByteArray, charset("MS932")), label)
                    assertEquals(Dns2Table.timestamp(now), info["UpdateDate"], label)
                    if (fo.table == "Meet02") {
                        assertEquals(listOf("提出", "2026-11-03", "2026-11-03"), listOf(info["Kind"], info["IssueDate"], info["AcceptDate"]), label)
                        assertEquals(listOf("${fo.section}\r\n", "請負者:現場代理人\r\n", "発注者\r\n"),
                            listOf("Section", "Maker", "Present").map { String(info[it] as ByteArray, charset("MS932")) }, "$label 既定の行を写す")
                    }
                    assertTrue(File(root, "DOCS/$raw-$n.PDF").isFile, label)
                }
            } finally { root.deleteRecursively(); src.deleteRecursively() }
        }
    }

    @Test
    fun `PDF を登録できない時は 何も書かない`() {
        val root = dns2()
        val src = Dns2TableTest.tmp()
        try {
            val snapshot = { root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() } }
            val before = snapshot()
            File(root, "DOCS/既にある.PDF").writeText("x")
            val withDup = snapshot()
            val cases: List<Pair<String, () -> Any>> = listOf(
                "無いフォルダ" to { Dns2Register.registerDoc(root, 999, pdf(src, "a.pdf"), now = now) },
                "図面のフォルダ" to { Dns2Register.registerDoc(root, 145, pdf(src, "a.pdf"), now = now) },
                "既定の行が無いフォルダ" to { Dns2Register.registerDoc(root, 150, pdf(src, "a.pdf"), now = now) },
                "DOCS に同じ名前" to { Dns2Register.registerDoc(root, 104, pdf(src, "既にある.pdf"), now = now) },
                "登録済みと同じ名前" to { Dns2Register.registerDoc(root, 104, pdf(src, "C0PL001Z.sfc"), now = now) },
                "ファイル名が長すぎる" to { Dns2Register.registerDoc(root, 104, pdf(src, "長".repeat(60) + ".pdf"), now = now) },
                "ファイルが無い" to { Dns2Register.registerDoc(root, 104, File(src, "無い.pdf"), now = now) },
            )
            for ((label, run) in cases) {
                assertFailsWith<Exception>(label) { run() }
                assertTrue(withDup.all { (k, v) -> snapshot()[k] == v } && withDup.keys == snapshot().keys, label)
            }
            assertTrue(before.keys.all { it in withDup.keys })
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
