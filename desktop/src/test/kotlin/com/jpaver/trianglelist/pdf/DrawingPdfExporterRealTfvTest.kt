package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.cadview.PaperStroke
import com.jpaver.trianglelist.dxf.TfvDecoder
import org.apache.pdfbox.Loader
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.graphics.image.PDImage
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.awt.geom.Point2D
import java.io.File

/**
 * 実 tfv(熊本空港線 実施 完成図面)を PDF にして、機械で確かめられる不変条件を 入力 × 検査項目 の全組合せで確かめる。
 * 入力が無い環境では skip(Assume)。案件フォルダは読むだけ、PDF は一時フォルダに書く。
 * 入力フォルダは環境変数 AICAD_JISSHI_DIR で差し替えられる。
 */
@RunWith(Parameterized::class)
class DrawingPdfExporterRealTfvTest(private val input: String, private val check: Check) {

    enum class Check { PAGE_A1, ONE_PAGE, NO_GH, TOKENS_MATCH_SOURCE, WIDTHS_FROM_CODES, FRAME_WIDTH_1_4MM, FONTS_EMBEDDED, VERTICAL_TEXT_STACKED }

    companion object {
        private val DIR = File(System.getenv("AICAD_JISSHI_DIR")
            ?: """I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１９実施数量\作成中""")

        /** GH 分離後の 5 図面(PDF に GH= が出てはいけない) */
        val INPUTS = listOf(
            "完成図面_横断図（1）.tfv", "完成図面_横断図（2）.tfv", "完成図面_第1号_平面図.tfv",
            "完成図面_第4号_舗装展開図.tfv", "完成図面_第5号_区画線平面図.tfv",
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0} {1}")
        fun cases(): List<Array<Any>> = INPUTS.flatMap { i -> Check.values().map { c -> arrayOf<Any>(i, c) } }

        private val cache = HashMap<String, File>()

        /** 1 入力 1 回だけ PDF にする */
        @Synchronized
        fun pdfOf(name: String): File = cache.getOrPut(name) {
            val out = File.createTempFile("aicad_pdf_", ".pdf").also { it.delete(); it.deleteOnExit() }
            val r = DrawingPdfExporter.export(File(DIR, name), out)
            assertTrue(r.oneLine(), r.ok)
            out
        }

        /** 文字と位置(PDF 座標、上が 0) */
        fun positions(doc: PDDocument): List<TextPosition> {
            val out = mutableListOf<TextPosition>()
            object : PDFTextStripper() {
                override fun writeString(text: String?, textPositions: MutableList<TextPosition>) { out += textPositions }
            }.getText(doc)
            return out
        }

        /** 描かれた線の太さ(pt、小数 2 桁) */
        fun strokeWidths(doc: PDDocument): Set<Double> {
            val page = doc.getPage(0)
            val widths = mutableSetOf<Double>()
            val engine = object : PDFGraphicsStreamEngine(page) {
                override fun strokePath() {
                    val w = graphicsState.lineWidth.toDouble()
                    // CTM の倍率を掛けた紙の上の太さ
                    val m = graphicsState.currentTransformationMatrix
                    widths += Math.round(w * Math.sqrt(Math.abs(m.scaleX.toDouble() * m.scaleY - m.shearX.toDouble() * m.shearY)) * 100) / 100.0
                }
                override fun appendRectangle(p0: Point2D?, p1: Point2D?, p2: Point2D?, p3: Point2D?) {}
                override fun drawImage(pdImage: PDImage?) {}
                override fun clip(windingRule: Int) {}
                override fun moveTo(x: Float, y: Float) {}
                override fun lineTo(x: Float, y: Float) {}
                override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {}
                override fun getCurrentPoint(): Point2D = Point2D.Float(0f, 0f)
                override fun closePath() {}
                override fun endPath() {}
                override fun fillPath(windingRule: Int) {}
                override fun fillAndStrokePath(windingRule: Int) { strokePath() }
                override fun shadingFill(shadingName: COSName?) {}
            }
            engine.processPage(page)
            return widths
        }
    }

    private val src get() = File(DIR, input)

    @Test
    fun invariant() {
        assumeTrue("input not found (skip): ${src.path}", src.isFile)
        Loader.loadPDF(pdfOf(input)).use { doc ->
            when (check) {
                Check.PAGE_A1 -> {
                    val box = doc.getPage(0).mediaBox
                    assertEquals(841.0 * 72 / 25.4, box.width.toDouble(), 0.5)
                    assertEquals(594.0 * 72 / 25.4, box.height.toDouble(), 0.5)
                }
                Check.ONE_PAGE -> assertEquals(1, doc.numberOfPages)
                Check.NO_GH -> {
                    // GH 分離済みの図面(テスト用/ に 分離前 がある 横断図)は GH= が 0 件。分離していない図面(第1号の標準断面図の GH=48.76 等)は
                    // 見えるレイヤの GH= と同じ数(非表示レイヤの GH= が出ていない)
                    val separated = File(DIR, "テスト用/" + input.removeSuffix(".tfv") + "_GH分離前.tfv").isFile
                    val visible = TfvDecoder().decode(src).parse.texts.sumOf { Regex("GH=").findAll(it.text).count() }
                    val got = Regex("GH=").findAll(PDFTextStripper().getText(doc)).count()
                    assertEquals(if (separated) 0 else visible, got)
                    if (separated) assertEquals("source visible GH= after separation", 0, visible)
                }
                Check.TOKENS_MATCH_SOURCE -> {
                    // 見えるレイヤの文字に含まれる NO. / DL= の数 == PDF から抜き出した数(文字が輪郭化されず、落ちず、増えない)
                    val visible = TfvDecoder().decode(src).parse.texts.filter { it.text.isNotEmpty() }
                    val pdfText = PDFTextStripper().getText(doc).replace(Regex("\\s"), "")
                    for (token in listOf("NO.", "DL=")) {
                        val expected = visible.sumOf { t -> Regex(Regex.escape(token)).findAll(t.text.replace(Regex("\\s"), "")).count() }
                        assertEquals("$token count", expected, Regex(Regex.escape(token)).findAll(pdfText).count())
                    }
                    if (input.contains("横断図")) assertTrue("横断図 has NO. and DL=", pdfText.contains("NO.") && pdfText.contains("DL="))
                }
                Check.WIDTHS_FROM_CODES -> {
                    // PDF の線幅の集合 == tfv の線幅コード(SXF 番号、0 は 1)を 600dpi に丸めた紙の幅の集合
                    val p = TfvDecoder().decode(src).parse
                    val codes = (p.lines.map { it.lineWidth } + p.circles.map { it.lineWidth } + p.arcs.map { it.lineWidth } + p.lwPolylines.map { it.lineWidth })
                        .map { if (it in 1..9) it else 1 }.toSet()
                    val expected = codes.map { Math.round(PaperStroke.widthMm(it, DrawingPdfExporter.LINE_DPI) * 72 / 25.4 * 100) / 100.0 }.toSet()
                    val got = strokeWidths(doc)
                    assertEquals(expected.sorted(), got.sorted())
                }
                Check.FRAME_WIDTH_1_4MM -> assertTrue("frame 3.96pt (1.4mm)", 3.96 in strokeWidths(doc))
                Check.FONTS_EMBEDDED -> {
                    val fonts = mutableListOf<PDFont>()
                    val res = doc.getPage(0).resources
                    fun walk(r: org.apache.pdfbox.pdmodel.PDResources) {
                        r.fontNames.forEach { fonts += r.getFont(it) }
                        r.xObjectNames.forEach { n -> (r.getXObject(n) as? org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject)?.resources?.let(::walk) }
                    }
                    walk(res)
                    assertTrue("has font", fonts.isNotEmpty())
                    fonts.forEach { assertTrue("${it.name} embedded", it.isEmbedded) }
                }
                Check.VERTICAL_TEXT_STACKED -> {
                    // 縦書きの文字(tfv の縦フラグ)ごとに、1 字目のすぐ下(同じ x、下へ 2 字分以内)に 2 字目がある
                    val vertical = DrawingPdfExporter.load(src)!!.texts.filter { it.vertical }
                    val pos = positions(doc)
                    for (t in vertical) {
                        val cs = t.text.filter { !it.isWhitespace() }
                        if (cs.length < 2) continue
                        val ok = pos.filter { it.unicode == cs[0].toString() }.any { a ->
                            val step = 0.1..(2.0 * a.heightDir.coerceAtLeast(a.fontSizeInPt) + 1.0)
                            if (t.verticalSideways) {
                                // 縦書きフォントの印が無い縦書きは字を横倒し(CADWe'll の PDF も dir=(0,1)、完成図面_第1号_平面図の 3 件):
                                // 字は 90° 回り、次の字は回った基線の上(向きを直した座標で同じ y、x が先)
                                (a.dir == 90f || a.dir == 270f) && pos.any { b -> b.unicode == cs[1].toString() && b.dir == a.dir && Math.abs(b.yDirAdj - a.yDirAdj) < 0.5 && b.xDirAdj - a.xDirAdj in step }
                            } else {
                                pos.any { b -> b.unicode == cs[1].toString() && Math.abs(b.xDirAdj - a.xDirAdj) < 0.5 && b.yDirAdj - a.yDirAdj in step }
                            }
                        }
                        assertTrue("vertical '${t.text}' stacked", ok)
                    }
                }
            }
        }
    }
}

/** 陰性対照: GH 分離前の tfv は GH= が PDF に出る(GH= が 0 件の検査が「何も出ない」で通っているのではないことの確認) */
class DrawingPdfExporterNegativeControlTest {
    @Test
    fun ghBeforeSeparationShowsGh() {
        val dir = File(System.getenv("AICAD_JISSHI_DIR")
            ?: """I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１９実施数量\作成中""")
        val src = File(dir, "テスト用/完成図面_横断図（1）_GH分離前.tfv")
        assumeTrue("input not found (skip): ${src.path}", src.isFile)
        val out = File.createTempFile("aicad_pdf_neg_", ".pdf").also { it.delete(); it.deleteOnExit() }
        assertTrue(DrawingPdfExporter.export(src, out).ok)
        Loader.loadPDF(out).use { doc -> assertTrue(Regex("GH=").findAll(PDFTextStripper().getText(doc)).count() > 0) }
    }
}
