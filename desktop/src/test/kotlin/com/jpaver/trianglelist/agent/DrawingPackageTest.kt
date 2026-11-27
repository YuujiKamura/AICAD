package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.File
import java.io.StringReader
import java.nio.charset.Charset
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DrawingPackageTest {

    private val ms932 = Charset.forName("MS932")
    private val meta = DrawingPackage.Meta(author = "株式会社サンプル建設")

    /** 検査に通る SFC(A1・輪郭 20mm・赤い図形あり) を作って書く */
    private fun validSfc(dir: File, name: String): File {
        val k = 500.0; val sw = 841.0 * k; val sh = 594.0 * k; val m = 20.0 * k
        val src = DxfParseResult(
            lines = listOf(
                DxfLine(m, m, sw - m, m, 7, "FRAME"), DxfLine(sw - m, m, sw - m, sh - m, 7, "FRAME"),
                DxfLine(sw - m, sh - m, m, sh - m, 7, "FRAME"), DxfLine(m, sh - m, m, m, 7, "FRAME"),
                DxfLine(30000.0, 30000.0, 90000.0, 60000.0, 7, "ROAD"), DxfLine(40000.0, 40000.0, 80000.0, 50000.0, 1, "REDLINE"),
            ),
            lwPolylines = listOf(DxfLwPolyline(listOf(0.0 to 0.0, sw to 0.0, sw to sh, 0.0 to sh), true, 7, "0")),
            texts = listOf(DxfText(50000.0, 50000.0, "平面図", 3000.0, 0.0, 7, 0, 1, "TEXT")),
        )
        val r = DxfToSfc.convert(src, name, "$name.sfc")
        return File(dir, "$name.sfc").also { it.writeBytes(r.sfc.toByteArray(ms932)) }
    }

    private fun tmp(): File = File(System.getProperty("java.io.tmpdir"), "drawpkg_${System.nanoTime()}").also { it.mkdirs() }

    /** DTD(同梱の DRAW03.DTD)で検証して、エラーを集める */
    private fun dtdErrors(dir: File, xmlName: String): List<String> {
        val errs = mutableListOf<String>()
        val f = DocumentBuilderFactory.newInstance().apply { isValidating = true }
        val b = f.newDocumentBuilder()
        b.setErrorHandler(object : ErrorHandler {
            override fun warning(e: SAXParseException) {}
            override fun error(e: SAXParseException) { errs += "error: ${e.message}" }
            override fun fatalError(e: SAXParseException) { errs += "fatal: ${e.message}" }
        })
        val text = String(File(dir, xmlName).readBytes(), ms932)
        b.parse(InputSource(StringReader(text)).also { it.systemId = File(dir, xmlName).toURI().toString() })
        return errs
    }

    // ---- ファイル名 --------------------------------------------------------------------------------------

    @Test
    fun `ファイル名は ライフサイクル 整理番号 図面種類 番号3桁 改訂 の全組合せで決まる`() {
        val kinds = listOf("PL", "PF", "CS", "LC", "ZZ")
        val numbers = listOf(1, 9, 10, 99, 100, 999)
        for (lc in "SDCM") for (org in listOf('0', '1', '9', 'A', 'Z')) for (rev in listOf('0', '5', 'A', 'Y', 'Z')) for (k in kinds) for (n in numbers) {
            val m = meta.copy(lifecycle = lc, organize = org, revision = rev)
            val d = DrawingPackage.Drawing(File("x.sfc"), "図", k, n)
            val name = DrawingPackage.fileName(d, m)
            assertEquals("$lc$org$k${"%03d".format(n)}$rev.SFC", name)
            assertTrue(Regex("^[SDCM][0-9A-Z][A-Z]{2}\\d{3}[0-9A-Z]\\.SFC$").matches(name), name)
        }
        assertEquals("C0PL001Z.SFC", DrawingPackage.fileName(DrawingPackage.Drawing(File("x.sfc"), "図", "PL", 1), meta)) // 過去の納品の実例
        assertEquals("C0PF001Z.SFC", DrawingPackage.fileName(DrawingPackage.Drawing(File("x.sfc"), "図", "PF", 1), meta))
    }

    // ---- 生成物: DTD で検証 ----------------------------------------------------------------------------------

    @Test
    fun `図面一式を作ると SFC XML DTD が出来て XML は DRAW03 DTD の検証に通る`() {
        val dir = tmp()
        try {
            val a = validSfc(dir, "a"); val b = validSfc(dir, "b"); val c = validSfc(dir, "c")
            val ds = listOf(
                DrawingPackage.Drawing(a, "実施平面図", "PL", 1, "1/500", "0324844", "1304650"),
                DrawingPackage.Drawing(b, "実施舗装展開図", "PL", 4, "1/500", "0324844", "1304650"),
                DrawingPackage.Drawing(c, "実施区画線平面図", "PL", 5, "1/500"), // 基準点なし(任意)
            )
            val out = File(dir, "Disk1")
            val r = DrawingPackage.build(out, ds, meta)
            assertTrue(r.ok, r.lines.toString())
            val f = File(out, "DRAWINGF")
            assertEquals(setOf("C0PL001Z.SFC", "C0PL004Z.SFC", "C0PL005Z.SFC", "DRAWINGF.XML", "DRAW03.DTD"), f.list()!!.toSet())
            assertEquals(emptyList(), dtdErrors(f, "DRAWINGF.XML"))
            // 中身: 図面情報が3つ、順に 図面名・ファイル名・番号
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().also { it.setEntityResolver { _, _ -> InputSource(StringReader("")) } }
                .parse(InputSource(StringReader(String(File(f, "DRAWINGF.XML").readBytes(), ms932))))
            val infos = doc.getElementsByTagName("図面情報")
            assertEquals(3, infos.length)
            fun text(e: Element, tag: String) = e.getElementsByTagName(tag).item(0).textContent
            assertEquals(listOf("実施平面図", "実施舗装展開図", "実施区画線平面図"), (0 until 3).map { text(infos.item(it) as Element, "図面名") })
            assertEquals(listOf("C0PL001Z.SFC", "C0PL004Z.SFC", "C0PL005Z.SFC"), (0 until 3).map { text(infos.item(it) as Element, "図面ファイル名") })
            assertEquals(listOf("1", "4", "5"), (0 until 3).map { text(infos.item(it) as Element, "図面番号") })
            assertEquals(2, doc.getElementsByTagName("基準点情報").length)
            // SFC はそのまま(中身を変えない)
            assertTrue(a.readBytes().contentEquals(File(f, "C0PL001Z.SFC").readBytes()))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `フォルダ名 × 基準点の有無 × 図面数 の全組合せで DTD の検証に通る`() {
        for (folder in listOf("DRAWINGF", "DRAWINGS")) for (withPoint in listOf(true, false)) for (count in 1..3) {
            val dir = tmp()
            try {
                val ds = (1..count).map { i ->
                    DrawingPackage.Drawing(validSfc(dir, "s$i"), "図面$i", if (i == 2) "PF" else "PL", i, "1/500", if (withPoint) "0324844" else null, if (withPoint) "1304650" else null)
                }
                val r = DrawingPackage.build(File(dir, "out"), ds, meta.copy(folder = folder))
                assertTrue(r.ok, "folder=$folder point=$withPoint n=$count ${r.lines}")
                assertEquals(emptyList(), dtdErrors(File(dir, "out/$folder"), "$folder.XML"), "folder=$folder point=$withPoint n=$count")
            } finally { dir.deleteRecursively() }
        }
    }

    // ---- 拒否 ------------------------------------------------------------------------------------------------

    @Test
    fun `出力先が既にあれば上書きせず 検査に通らない SFC があれば何も書かない`() {
        val dir = tmp()
        try {
            val good = validSfc(dir, "good")
            val d = DrawingPackage.Drawing(good, "図", "PL", 1)
            val out = File(dir, "o")
            assertTrue(DrawingPackage.build(out, listOf(d), meta).ok)
            val again = DrawingPackage.build(out, listOf(d), meta)
            assertFalse(again.ok); assertTrue(again.lines.single().contains("上書きしない"))
            // 壊れた SFC(レイヤも用紙も無い)
            val broken = File(dir, "broken.sfc").also { it.writeText("ISO-10303-21;\nHEADER;\nENDSEC;\nDATA;\nENDSEC;\nEND-ISO-10303-21;\n") }
            val out2 = File(dir, "o2")
            val r = DrawingPackage.build(out2, listOf(d, DrawingPackage.Drawing(broken, "壊れ", "PL", 2)), meta)
            assertFalse(r.ok); assertTrue(r.lines.any { it.contains("検査に通らない") }, r.lines.toString())
            assertFalse(File(out2, "DRAWINGF").exists(), "何も書かない")
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `入力の不備は全て理由つきで拒否される`() {
        val dir = tmp()
        try {
            val s = validSfc(dir, "s")
            fun d(name: String = "図", kind: String = "PL", n: Int = 1, scale: String = "1/500", lat: String? = null, lon: String? = null, f: File = s) =
                DrawingPackage.Drawing(f, name, kind, n, scale, lat, lon)
            val bad = mapOf(
                "種類が小文字" to listOf(d(kind = "pl")), "種類が1字" to listOf(d(kind = "P")), "種類が3字" to listOf(d(kind = "PLA")),
                "番号0" to listOf(d(n = 0)), "番号1000" to listOf(d(n = 1000)), "図面名が空" to listOf(d(name = " ")),
                "Shift_JISで書けない図面名" to listOf(d(name = "図😀")), "縮尺の形" to listOf(d(scale = "500")),
                "緯度だけ" to listOf(d(lat = "0324844")), "緯度が6桁" to listOf(d(lat = "032484", lon = "1304650")),
                "番号重複" to listOf(d(n = 1), d(n = 1)), "SFCが無い" to listOf(d(f = File(dir, "none.sfc"))), "図面なし" to emptyList(),
            )
            for ((why, ds) in bad) {
                val r = DrawingPackage.build(File(dir, "o_${why.hashCode()}"), ds, meta)
                assertFalse(r.ok, why); assertTrue(r.lines.isNotEmpty(), why)
            }
            assertFalse(DrawingPackage.build(File(dir, "x1"), listOf(d()), meta.copy(folder = "DRAWING")).ok)
            assertFalse(DrawingPackage.build(File(dir, "x2"), listOf(d()), meta.copy(author = "")).ok)
            assertFalse(DrawingPackage.build(File(dir, "x3"), listOf(d()), meta.copy(lifecycle = 'X')).ok)
            assertFalse(DrawingPackage.build(File(dir, "x4"), listOf(d()), meta.copy(revision = 'z')).ok)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `設定ファイルから作れる`() {
        val dir = tmp()
        try {
            val a = validSfc(dir, "a"); val b = validSfc(dir, "b")
            val mf = File(dir, "m.txt").also {
                it.writeText("# 注釈\nauthor=株式会社サンプル建設\nlatitude=0324844\nlongitude=1304650\n" +
                    "drawing=${a.path}\t実施平面図\tPL\t1\t1/500\ndrawing=${b.path}\t実施舗装展開図\tPL\t4\n", Charsets.UTF_8)
            }
            val r = DrawingPackage.fromManifest(mf, File(dir, "Disk1"))
            assertTrue(r.ok, r.lines.toString())
            assertEquals(emptyList(), dtdErrors(File(dir, "Disk1/DRAWINGF"), "DRAWINGF.XML"))
            assertFalse(DrawingPackage.fromManifest(File(dir, "none.txt"), File(dir, "z")).ok)
            assertFalse(DrawingPackage.fromManifest(File(dir, "m.txt").also { it.writeText("software=x\n") }, File(dir, "z2")).ok)
        } finally { dir.deleteRecursively() }
    }
}
