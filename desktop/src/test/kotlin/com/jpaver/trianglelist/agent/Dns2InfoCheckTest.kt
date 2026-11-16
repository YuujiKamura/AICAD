package com.jpaver.trianglelist.agent

import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 基準点の情報チェック(デキスパートの規則の写し)と、空の行の掃除・登録で空の行を写さないことを固定する。
 * 実データ: 2026-11-16 DSS017 の完成図 平面図 3 枚が「基準点の表に空の行 + 緯度経度の行」でデキスパートの情報チェックに掛かった。
 */
class Dns2InfoCheckTest {

    private fun db(root: File) = File(root, "DB")
    private fun put(root: File, t: String, v: Map<String, Any?>) = Dns2Table.open(db(root), t).apply { insert(v); save() }
    private fun ctrl(root: File, infoId: Int) = Dns2Table.open(db(root), "DrawF02_CtrlPts").rows().filter { it.values["InfoID"] == infoId }

    @Test
    fun `緯度経度の行だけなら問題なし`() {
        val root = Dns2RegisterTest().dns2()
        try { assertEquals(emptyList(), Dns2InfoCheck.check(db(root))) } finally { root.deleteRecursively() }
    }

    @Test
    fun `空の行が混ざると問題になり 消すと通り 雛形の行は残る`() {
        val root = Dns2RegisterTest().dns2()
        try {
            put(root, "DrawF02_CtrlPts", mapOf("InfoID" to 2))
            val p = Dns2InfoCheck.check(db(root))
            assertEquals(1, p.size); assertEquals(1, p[0].docId); assertTrue("空" in p[0].message || "無い行" in p[0].message, p[0].message)
            Dns2InfoCheck.dropEmptyPointRows(root)
            assertEquals(emptyList(), Dns2InfoCheck.check(db(root)))
            assertEquals(listOf("0324844"), ctrl(root, 2).map { it.values["Latitude"] })
            assertEquals(1, ctrl(root, 1).size, "どの書類も使っていない雛形(InfoID 1)の空の行は触らない")
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `基準点が無い 測地系が無い はそれぞれ問題`() {
        val root = Dns2RegisterTest().dns2()
        try {
            val t = Dns2Table.open(db(root), "DrawF02_CtrlPts"); ctrl(root, 2).forEach { t.delete(it.recId) }; t.save()
            assertTrue(Dns2InfoCheck.check(db(root)).single().message.startsWith("基準点"))
            put(root, "DrawF02_CtrlPts", mapOf("InfoID" to 2, "Latitude" to "0324844", "Longitude" to "1304650"))
            val f = Dns2Table.open(db(root), "DrawF02"); f.update(f.rows().single { it.values["InfoID"] == 2 }.recId, mapOf("SurveyCode" to "")); f.save()
            assertEquals("測地系が無い", Dns2InfoCheck.check(db(root)).single().message)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `平面図以外の図面種類は見ない`() {
        val root = Dns2RegisterTest().dns2()
        try {
            put(root, "DrawF02_CtrlPts", mapOf("InfoID" to 2))
            val f = Dns2Table.open(db(root), "DrawF02"); f.update(f.rows().single { it.values["InfoID"] == 2 }.recId, mapOf("DrawID" to 2)); f.save()   // 2 = PF
            assertEquals(emptyList(), Dns2InfoCheck.check(db(root)))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `手本に空の行があっても 登録した図面には写さない`() {
        val root = Dns2RegisterTest().dns2()
        try {
            put(root, "DrawF02_CtrlPts", mapOf("InfoID" to 2))
            val src = Dns2TableTest.tmp()
            val sfc = File(src, "C0PL004Z.SFC").also { it.writeText("ISO-10303-21;\n") }
            val r = Dns2Register.register(root, 1, sfc, "実施舗装展開図", "1/500", ByteArray(600) { 1 }, now = LocalDateTime.of(2026, 11, 16, 21, 0))
            assertEquals(listOf("0324844"), ctrl(root, r.infoId).map { it.values["Latitude"] })
            assertEquals(1, Dns2Table.open(db(root), "DrawF02_PlnCrdnt").rows().count { it.values["InfoID"] == r.infoId }, "平面直角座標の空の行は手本どおり写す")
            assertTrue(Dns2InfoCheck.check(db(root)).none { it.docId == r.docId })
            src.deleteRecursively()
        } finally { root.deleteRecursively() }
    }
}
