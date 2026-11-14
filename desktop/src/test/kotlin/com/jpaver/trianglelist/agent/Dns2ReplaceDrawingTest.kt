package com.jpaver.trianglelist.agent

import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 図面の差し替え([Dns2Register.replaceDrawing])。差し替え前後の DB を `--dns2-diff`([Dns2Diff])で比べ、
 * 変わるのが Thumb 1 行・Files 1 行・Docs 1 行・DOCS の 1 ファイルだけ(縮小画像が無かった書類は Thumb が 1 行増え IndexTbl の Thumb が進む)なのを固定する。
 *
 * 軸: 書類の種類 {完成図 DrawF02, 発注・変更図面 DrawS02} × 縮小画像 {ある, ThumbID=-1, 番号はあるが行が無い} × 渡すファイル名 {同じ大文字, 小文字}
 * = 2 × 3 × 2 = 12 件を生成して全件。
 */
class Dns2ReplaceDrawingTest {

    private val now = LocalDateTime.of(2026, 11, 14, 10, 0, 0)
    private val reg = Dns2RegisterTest()

    private enum class Kind { F02, S02 }
    private enum class Thumb { PRESENT, MINUS_ONE, DANGLING }

    private fun snapshot(root: File) = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path.replace('\\', '/') to it.readBytes().toList() }

    /** 種類ごとの DNS2 と、差し替える書類(DocID, ファイル名, 情報の表) */
    private fun setup(kind: Kind): Triple<File, Int, Pair<String, String>> = when (kind) {
        Kind.F02 -> {
            val root = reg.dns2()
            File(root, "DOCS/C0PL001Z.SFC").writeText("ISO-10303-21;OLD\n")
            Triple(root, 1, "C0PL001Z.SFC" to "DrawF02")
        }
        Kind.S02 -> {
            val root = reg.dns2WithDrawS(); val src = Dns2TableTest.tmp()
            val f = File(src, "C0PL0011.SFC").also { it.writeText("ISO-10303-21;OLD\n") }
            val r = Dns2Register.register(root, null, f, "（変更）平面図", "1/500", ByteArray(500) { 3 }, "G:\\a\\C0PL0011.SFC", now.minusDays(1), fldId = 160)
            src.deleteRecursively()
            Triple(root, r.docId, "C0PL0011.SFC" to "DrawS02")
        }
    }

    private fun setThumb(root: File, docId: Int, t: Thumb) {
        if (t == Thumb.PRESENT) return
        val files = Dns2Table.open(File(root, "DB"), "Files")
        val row = files.rows().single { it.values["DocID"] == docId }
        files.update(row.recId, mapOf("ThumbID" to if (t == Thumb.MINUS_ONE) -1 else 999)); files.save()
    }

    @Test
    fun `全組 変わるのは Thumb Files Docs の 1 行ずつと DOCS の 1 ファイルだけ`() {
        var n = 0
        for (kind in Kind.entries) for (thumb in Thumb.entries) for (lower in listOf(false, true)) {
            val label = "$kind $thumb lower=$lower"
            val (root, docId, nameInfo) = setup(kind)
            val (fileName, infoName) = nameInfo
            val src = Dns2TableTest.tmp(); val before = Dns2TableTest.tmp()
            try {
                setThumb(root, docId, thumb)
                root.copyRecursively(before, overwrite = true)
                val oldThumbId = Dns2Table.open(File(root, "DB"), "Files").rows().single { it.values["DocID"] == docId }.values["ThumbID"] as Int
                val maxThumb = Dns2Table.open(File(root, "DB"), "IndexTbl").rows().single { it.values["TableName"] == "Thumb" }.values["MaxValue"] as Int
                val newSfc = File(src, if (lower) fileName.lowercase() else fileName).also { it.writeText("ISO-10303-21;NEW $label\n") }
                val jpg = ByteArray(900) { (it % 13).toByte() }
                val lines = Dns2Register.replaceDrawing(root, docId, newSfc, jpg, "G:\\new\\$fileName", now)
                assertTrue(lines.any { it.startsWith("差し替え") }, label)

                val diff = Dns2Diff.diff(File(before, "DB"), File(root, "DB"))
                val tables = diff.filter { it.startsWith("## ") }.map { it.removePrefix("## ") }.toSet()
                val newThumb = thumb != Thumb.PRESENT
                assertEquals(if (newThumb) setOf("Docs", "Files", "Thumb", "IndexTbl") else setOf("Docs", "Files", "Thumb"), tables, "$label 変わる表\n${diff.joinToString("\n")}")
                fun rowLines(t: String, sign: String): List<String> {
                    val i = diff.indexOf("## $t"); val end = diff.drop(i + 1).indexOfFirst { it.startsWith("## ") }.let { if (it < 0) diff.size else i + 1 + it }
                    return diff.subList(i + 1, end).filter { it.startsWith("$sign 行 ") }
                }
                for (t in listOf("Docs", "Files")) {
                    assertEquals(1, rowLines(t, "-").size, "$label $t 消えた行"); assertEquals(1, rowLines(t, "+").size, "$label $t 増えた行")
                }
                assertEquals(if (newThumb) 0 else 1, rowLines("Thumb", "-").size, "$label Thumb 消えた行")
                assertEquals(1, rowLines("Thumb", "+").size, "$label Thumb 増えた行")
                if (newThumb) {
                    assertEquals(1, rowLines("IndexTbl", "+").size, label)
                    assertEquals(maxThumb + 1, Dns2Table.open(File(root, "DB"), "IndexTbl").rows().single { it.values["TableName"] == "Thumb" }.values["MaxValue"], label)
                }

                val db = File(root, "DB")
                val f = Dns2Table.open(db, "Files").rows().single { it.values["DocID"] == docId }.values
                val thumbId = if (newThumb) maxThumb + 1 else oldThumbId
                assertEquals(listOf(thumbId, fileName, "G:\\new\\$fileName"), listOf(f["ThumbID"], f["FileName"], f["SourceFileName"]), label)
                assertContentEquals(jpg, Dns2Table.open(db, "Thumb").rows().single { it.values["ThumbID"] == thumbId }.values["ThumbNail"] as ByteArray, label)
                assertEquals(Dns2Table.timestamp(now), Dns2Table.open(db, "Docs").rows().single { it.values["DocID"] == docId }.values["UpdateDate"], label)
                // 図面の情報の表と付属の表(図面名・縮尺)は変わらない(上の表の集合に含まれないこと = バイト一致)
                assertTrue(infoName !in tables && SUBS.none { "$infoName$it" in tables }, label)

                val a = snapshot(before); val b = snapshot(root)
                val changedDocs = (a.keys + b.keys).filter { it.startsWith("DOCS/") && a[it] != b[it] }
                assertEquals(listOf("DOCS/$fileName"), changedDocs, label)
                assertEquals("ISO-10303-21;NEW $label\n", File(root, "DOCS/$fileName").readText(), label)
                assertTrue(File(root, "DOCS").list()!!.none { it.endsWith(".tmp") }, "$label 一時ファイルが残らない")
                n++
            } finally { root.deleteRecursively(); src.deleteRecursively(); before.deleteRecursively() }
        }
        assertEquals(12, n)
    }

    @Test
    fun `差し替えられない時は 何も書かない`() {
        val root = reg.dns2(); val src = Dns2TableTest.tmp()
        try {
            File(root, "DOCS/C0PL001Z.SFC").writeText("OLD")
            val good = File(src, "C0PL001Z.SFC").also { it.writeText("NEW") }
            val before = snapshot(root)
            val cases: List<Pair<String, () -> Any>> = listOf(
                "名前が違う" to { Dns2Register.replaceDrawing(root, 1, File(src, "C0PL002Z.SFC").also { it.writeText("x") }, ByteArray(10), now = now) },
                "書類が無い" to { Dns2Register.replaceDrawing(root, 77, good, ByteArray(10), now = now) },
                "図面ではない" to { Dns2Register.replaceDrawing(root, 9, good, ByteArray(10), now = now) },
                "ファイルが無い" to { Dns2Register.replaceDrawing(root, 1, File(src, "nothing/C0PL001Z.SFC"), ByteArray(10), now = now) },
                "縮小画像が空" to { Dns2Register.replaceDrawing(root, 1, good, ByteArray(0), now = now) },
                "DOCS に無い" to { File(root, "DOCS/C0PL001Z.SFC").renameTo(File(src, "moved")); try { Dns2Register.replaceDrawing(root, 1, good, ByteArray(10), now = now) } finally { File(src, "moved").renameTo(File(root, "DOCS/C0PL001Z.SFC")) } },
            )
            for ((label, run) in cases) {
                assertFailsWith<Exception>(label) { run() }
                assertEquals(before, snapshot(root), label)
            }
        } finally { root.deleteRecursively(); src.deleteRecursively() }
    }

    @Test
    fun `replaceFile は図面を断り replaceDrawing へ案内する`() {
        val root = reg.dns2(); val src = Dns2TableTest.tmp()
        try {
            File(root, "DOCS/C0PL001Z.SFC").writeText("OLD")
            val e = assertFailsWith<IllegalArgumentException> { Dns2Register.replaceFile(root, 1, File(src, "C0PL001Z.SFC").also { it.writeText("x") }, now = now) }
            assertTrue(e.message!!.contains("replaceDrawing"))
        } finally { root.deleteRecursively(); src.deleteRecursively() }
    }

    @Test
    fun `drawingTarget は図面の要点を返す`() {
        val root = reg.dns2()
        try {
            File(root, "DOCS/C0PL001Z.SFC").writeText("OLD")
            assertEquals(Dns2Register.DrawingTarget(1, "DrawF02", "C0PL001Z.SFC", 2, "G:\\x\\C0PL001Z.SFC"), Dns2Register.drawingTarget(root, 1))
        } finally { root.deleteRecursively() }
    }

    companion object { val SUBS = listOf("_CtrlPts", "_NewLayer", "_PlnCrdnt") }
}
