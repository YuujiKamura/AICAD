package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.cadview.PaperStroke
import com.jpaver.trianglelist.dxf.DxfArc
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Deflater

/** PDF 出力の部品(線幅・線種・文字の幅/縦書きの読み取り・用紙矩形・円弧の向き・縦書きの描画)を、軸の全組合せで確かめる */
class DrawingPdfUnitTest {

    // ---- PaperStroke ------------------------------------------------------------------------------

    @Test
    fun widthMmAllCodesTimesDpi() {
        val table = listOf(0.13, 0.18, 0.25, 0.35, 0.5, 0.7, 1.0, 1.4, 2.0)
        for (code in -1..10) for (dpi in listOf<Int?>(null, 300, 600)) {
            val mm = table[(if (code in 1..9) code else 1) - 1]
            val expected = if (dpi == null) mm else Math.max(1, Math.round(mm / 25.4 * dpi).toInt()) * 25.4 / dpi
            assertEquals("code=$code dpi=$dpi", expected, PaperStroke.widthMm(code, dpi), 1e-12)
        }
        // CADWe'll の PDF の実測値(pt)と一致
        val pt = { c: Int -> Math.round(PaperStroke.widthMm(c, 600) * 72 / 25.4 * 100) / 100.0 }
        assertEquals(0.36, pt(1), 0.0); assertEquals(0.48, pt(2), 0.0); assertEquals(0.72, pt(3), 0.0); assertEquals(3.96, pt(8), 0.0)
    }

    @Test
    fun strokeDashAllLineTypesTimesLengths() {
        val k = 500.0
        for (lt in 0..12) for (len in listOf<Double?>(null, 0.1, 5.0, 10.0, 20.0, 100.0)) {
            val s = PaperStroke.stroke(lt, 1, k, null, len)
            val pattern = PaperStroke.SXF_DASH_MM[lt]
            assertEquals("lt=$lt len=$len width", (0.13 * k).toFloat(), s.lineWidth, 1e-3f)
            assertEquals("lt=$lt len=$len cap (CADWe'll の PDF は角端)", java.awt.BasicStroke.CAP_SQUARE, s.endCap)
            assertEquals("lt=$lt len=$len join", java.awt.BasicStroke.JOIN_MITER, s.lineJoin)
            if (pattern == null || (len != null && len < pattern.sum())) {
                assertNull("lt=$lt len=$len solid", s.dashArray)
            } else {
                assertArrayEquals("lt=$lt len=$len dash", pattern.map { (it * k).toFloat() }.toFloatArray(), s.dashArray, 1e-3f)
            }
        }
    }

    // ---- tfv の文字(幅・間隔・縦書き)と塗りつぶし ----------------------------------------------------

    private val ms932 = Charset.forName("MS932")

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    private fun record(body: ByteArray): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)); b.write(le(4).putInt(body.size).array())
        b.write(0x0F); b.write(le(4).putInt(body.size).array()); b.write(body)
        return b.toByteArray()
    }

    /**
     * 文字レコード。配置コードはレコード +14 から 78 バイト目。[extra] があればそこからフォント名までに 1 バイト挟む
     * (CADWe'll の横断図の縦書きの形: 0x02 の後に 0x40、フォント名が +80)。
     */
    private fun textBody(x: Double, y: Double, h: Double, w: Double, sp: Double, verticalFlag: Int, align: Int, text: String, extra: Int? = null): ByteArray {
        val head = le(78).putInt(112).putShort(13).putShort(0).putInt(8).putShort(1).putShort(1) // 種別 層 ? 色 線種 線幅
            .putDouble(x).putDouble(y).putDouble(0.0).putDouble(h).putDouble(w).putDouble(sp).putDouble(0.0)
            .put(0x09).put(0x00).put(verticalFlag.toByte()).put(0x00).put(0x64).put(0x40).array()
        val b = ByteArrayOutputStream()
        b.write(head); b.write(align); extra?.let { b.write(it) }
        b.write("ＭＳ ゴシック".toByteArray(ms932)); b.write(0); b.write(text.toByteArray(ms932)); b.write(0); b.write(ByteArray(8))
        return b.toByteArray()
    }

    private fun polyBody(tval: Int, pts: List<Pair<Double, Double>>): ByteArray {
        val bb = le(24 + pts.size * 16).putInt(tval).putShort(13).putShort(0).putInt(8).putShort(1).putShort(1).putInt(pts.size).putInt(0)
        pts.forEach { (x, y) -> bb.putDouble(x).putDouble(y) }
        return bb.array()
    }

    private fun tfv(vararg bodies: ByteArray): ByteArray {
        val raw = ByteArrayOutputStream().also { o -> bodies.forEach { o.write(record(it)) } }.toByteArray()
        val d = Deflater(); d.setInput(raw); d.finish()
        val z = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
        while (!d.finished()) z.write(buf, 0, d.deflate(buf))
        return "TFAS".toByteArray() + ByteArray(4) + z.toByteArray()
    }

    @Test
    fun tfvTextStylesAllFlagsTimesAligns() {
        // 軸: 縦フラグ {0x20 横, 0x21 縦, 0x22 その他} × 配置コード {1, 2, 0x40} × 間隔 {0, 70} × フォント名前の挟み字 {無し, 0x40, 0x02}
        for (flag in listOf(0x20, 0x21, 0x22)) for (align in listOf(1, 2, 0x40)) for (sp in listOf(0.0, 70.0)) for (extra in listOf(null, 0x40, 0x02)) {
            val bytes = tfv(textBody(1000.0, 2000.0, 1750.0, 1500.0, sp, flag, align, "白線(実線）", extra))
            val case = "flag=$flag align=$align sp=$sp extra=$extra"
            val decoded = TfvDecoder().decode(bytes).parse
            assertEquals("decoder reads the text $case", 1, decoded.texts.size)
            assertEquals("decoder align $case", TfvCodes.ALIGN.getValue(align), decoded.texts.single().alignH to decoded.texts.single().alignV)
            val styles = TfvTextStyles.read(bytes)
            assertEquals(1, styles.size)
            assertEquals("style align $case", align, styles.single().align)
            val t = TfvTextStyles.apply(decoded, styles).texts.single()
            val vertical = (flag and 1) != 0
            assertEquals("$case vertical", vertical, t.vertical)
            assertEquals(1500.0, t.charWidth!!, 0.0)
            assertEquals(sp, t.charSpacing, 0.0)
            val expectAlign = when {
                vertical && align == 2 -> 1 to 1    // 下中央(横断図)
                vertical && align == 0x40 -> 0 to 1 // 下左(平面図)
                else -> TfvCodes.ALIGN.getValue(align)
            }
            assertEquals(case, expectAlign, t.alignH to t.alignV)
            // 縦書きフォントの印(配置コードの次の 0x40)が無い縦書きは字を横倒し(平面図の 3 件)
            assertEquals("$case sideways", vertical && extra != TfvTextStyles.VERTICAL_FONT_MARK, t.verticalSideways)
        }
    }

    @Test
    fun tfvTextStylesUnmatchedTextIsUnchanged() {
        val styles = listOf(TfvTextStyles.Style(1.0, 2.0, "A", 9.0, 1.0, true, 0x40))
        val t = DxfText(1.0, 2.0, "B", 5.0)
        assertEquals(t, TfvTextStyles.apply(DxfParseResult(texts = listOf(t)), styles).texts.single())
    }

    @Test
    fun tfvFillsAllTvalTimesCopies() {
        // 軸: 種別 {0x38 輪郭, 0x40000038 塗り} × 同じ頂点の輪郭の本数 {0, 1, 2}
        val tri = listOf(0.0 to 0.0, 100.0 to 0.0, 50.0 to 80.0)
        for (tval in listOf(0x38, 0x40000038)) for (outlines in 0..2) {
            val bodies = (List(outlines) { polyBody(0x38, tri) } + listOf(polyBody(tval, tri))).toTypedArray()
            val bytes = tfv(*bodies)
            val decoded = TfvDecoder().decode(bytes).parse
            val filled = tval == 0x40000038
            // TfvDecoder は塗りを DxfHatch(solid) で返す。applyFills は二重にしない
            assertEquals(if (filled) outlines else outlines + 1, decoded.lwPolylines.size)
            assertEquals(if (filled) 1 else 0, decoded.hatches.count { it.solid })
            val fills = TfvTextStyles.readFills(bytes)
            assertEquals(if (filled) 1 else 0, fills.size)
            val r = TfvTextStyles.applyFills(decoded, fills)
            assertEquals("tval=$tval outlines=$outlines hatches", if (filled) 1 else 0, r.hatches.size)
            assertEquals("tval=$tval outlines=$outlines polys", if (filled) outlines else outlines + 1, r.lwPolylines.size)
            if (filled) assertEquals(tri, r.hatches.single().vertices)
        }
    }

    // ---- SFC の文字 ---------------------------------------------------------------------------------

    @Test
    fun sfcTextStylesHorizontalAndVertical() {
        // 完成図面_横断図（1）.SFC の実際の行(CADWe'll の出力)
        val sfc = """
            #2950 = text_string_feature('6','8','2',\'NO.23\','15509.116337','49605.528613','500.000000','1250.000000','0.000000','0.00000000000000','0.00000000000000','2','1')
            #8030 = text_string_feature('11','8','1',\'白線(実線）\','11955.181388','41337.216411','1995.000000','350.000000','14.000000','0.00000000000000','0.00000000000000','2','2')
        """.trimIndent()
        for (s in listOf(1.0, 0.01, 5.0)) { // SfcParser が掛けた倍率
            val p = DxfParseResult(texts = listOf(
                DxfText(0.0, 0.0, "NO.23", 500.0 * s, sourceId = 2950),
                DxfText(0.0, 0.0, "白線(実線）", 350.0 * s, sourceId = 8030), // SfcParser は縦書きの文字高 = 字の幅(文字範囲幅)
                DxfText(0.0, 0.0, "x", 1.0, sourceId = 99),
            ))
            val r = SfcTextStyles.apply(p, sfc).texts
            assertFalse(r[0].vertical); assertEquals(500.0 * s, r[0].charWidth!!, 1e-9) // 半角 5 字で幅 1250 → 全角 1 字 500
            assertTrue(r[1].vertical); assertEquals(350.0 * s, r[1].height, 1e-9); assertEquals(350.0 * s, r[1].charWidth!!, 1e-9); assertEquals(14.0 * s, r[1].charSpacing, 1e-9)
            assertNull(r[2].charWidth)
        }
    }

    // ---- 用紙矩形(輪郭線から) --------------------------------------------------------------------

    @Test
    fun sfcStrokeWidthsReachPaperPdfPath() {
        val source = File.createTempFile("paper-strokes-", ".sfc")
        try {
            source.writeText("""
                #1 = line_feature('1','8','1','8','20','20','821','20')
                #2 = line_feature('2','2','1','5','100','100','300','100')
            """.trimIndent(), Charset.forName("MS932"))
            val lines = DrawingPdfExporter.load(source)!!.lines
            assertEquals(8, lines[0].lineWidth)
            assertEquals(5, lines[1].lineWidth)
            assertEquals(1.4, PaperStroke.widthMm(lines[0].lineWidth), 1e-12)
            assertEquals(0.5, PaperStroke.widthMm(lines[1].lineWidth), 1e-12)
        } finally {
            source.delete()
        }
    }

    @Test
    fun innerFrameSheetAllShapesTimesRatios() {
        for (shape in listOf("lines", "polyline")) for (ratioOk in listOf(true, false)) for (k in listOf(1.0, 100.0, 500.0)) {
            val x0 = 20.0 * k; val y0 = 20.0 * k
            val x1 = x0 + 801.0 * k; val y1 = y0 + (if (ratioOk) 554.0 else 500.0) * k
            val p = if (shape == "lines") DxfParseResult(lines = listOf(
                DxfLine(x0, y0, x1, y0), DxfLine(x1, y0, x1, y1), DxfLine(x1, y1, x0, y1), DxfLine(x0, y1, x0, y0)))
            else DxfParseResult(lwPolylines = listOf(DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1))))
            val r = DrawingPdfExporter.innerFrameSheet(p)
            if (!ratioOk) { assertNull("$shape k=$k", r); continue }
            assertNotNull("$shape k=$k", r)
            assertArrayEquals("$shape k=$k", doubleArrayOf(0.0, 0.0, 841.0 * k, 594.0 * k), r, 1e-6 * k)
        }
    }

    // ---- AwtCadPanel: 円弧の向き・縦書き・字形の無い字 -----------------------------------------------

    private fun render(p: DxfParseResult, size: Int = 200, setup: (AwtCadPanel) -> Unit = {}): BufferedImage {
        System.setProperty("java.awt.headless", "true")
        val panel = AwtCadPanel(); panel.setBounds(0, 0, size, size); panel.showGuides = false
        setup(panel)
        panel.setParseResult(p)
        panel.setView(1.0, 0.0, size.toDouble()) // ワールド (0,0) = 画面左下、Y 上向き
        return BufferedImage(size, size, BufferedImage.TYPE_INT_RGB).also { img -> img.createGraphics().also { g -> panel.paint(g); g.dispose() } }
    }

    private fun dark(img: BufferedImage, x: Int, y: Int, r: Int = 2): Boolean {
        for (dy in -r..r) for (dx in -r..r) {
            val xx = x + dx; val yy = y + dy
            if (xx !in 0 until img.width || yy !in 0 until img.height) continue
            val c = img.getRGB(xx, yy)
            if (((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3 < 160) return true
        }
        return false
    }

    @Test
    fun arcOrientationAllQuadrantsTimesModes() {
        // 軸: 象限(始角 0/90/180/270、90° 反時計回り) × 筆(画面 1px / 紙の線幅)
        for (q in 0..3) for (paper in listOf(false, true)) {
            val sa = q * 90.0
            val img = render(DxfParseResult(arcs = listOf(DxfArc(100.0, 100.0, 60.0, sa, sa + 90.0, lineWidth = 3))), setup = { if (paper) it.paperUnitsPerMm = 8.0 })
            fun screen(deg: Double) = Pair((100 + 60 * Math.cos(Math.toRadians(deg))).toInt(), (200 - (100 + 60 * Math.sin(Math.toRadians(deg)))).toInt())
            val (mx, my) = screen(sa + 45.0)
            val (ox, oy) = screen(sa + 45.0 + 180.0)
            assertTrue("q=$q paper=$paper arc drawn at its own quadrant", dark(img, mx, my))
            assertFalse("q=$q paper=$paper not mirrored", dark(img, ox, oy))
        }
    }

    @Test
    fun verticalTextAllOrientationsTimesFonts() {
        // 軸: 縦書き {横, 縦} × 文字列 {全角だけ, 括弧と半角を含む} × フォント {同梱, MS ゴシック}
        for (vertical in listOf(false, true)) for (text in listOf("白線実線", "白線(実線）")) for (font in listOf<java.awt.Font?>(null, java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 1))) {
            val t = DxfText(40.0, if (vertical) 20.0 else 160.0, text, 20.0, alignH = 0, alignV = if (vertical) 1 else 0, charWidth = 20.0, charSpacing = 1.0, vertical = vertical)
            val img = render(DxfParseResult(texts = listOf(t)), setup = { it.textFont = font })
            var minX = 999; var maxX = -1; var minY = 999; var maxY = -1
            for (y in 0 until img.height) for (x in 0 until img.width) if (dark(img, x, y, 0)) { minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y) }
            assertTrue("drawn", maxX >= 0)
            val w = maxX - minX; val h = maxY - minY
            if (vertical) assertTrue("vertical '$text' font=$font: h=$h > w=$w", h > 2 * w) else assertTrue("horizontal '$text' font=$font: w=$w > h=$h", w > 2 * h)
        }
    }

    /** ink の外接矩形 (幅, 高さ) */
    private fun inkSize(img: BufferedImage): Pair<Int, Int> {
        var minX = 9999; var maxX = -1; var minY = 9999; var maxY = -1
        for (y in 0 until img.height) for (x in 0 until img.width) if (dark(img, x, y, 0)) { minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y) }
        assertTrue("drawn", maxX >= 0)
        return (maxX - minX) to (maxY - minY)
    }

    @Test
    fun verticalSidewaysAllGlyphKindsTimesFontsTimesAligns() {
        // 軸: 横倒し {無し, 有り} × 字 {縦長の全角「日」, 半角「(」, 全角「（」} × フォント {同梱, MS ゴシック} × 水平の配置 {左, 中}
        // 正しい縦書き: 「日」は縦長、括弧は 90° 回って横長。横倒し(CADWe'll の平面図): 括弧も含め全部の字を横書きの字形から 90° 回す = 全部横長
        for (sideways in listOf(false, true)) for (c in listOf("日", "(", "（")) for (font in listOf<java.awt.Font?>(null, java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 1))) for (ah in listOf(0, 1)) {
            val t = DxfText(100.0, 60.0, c, 80.0, alignH = ah, alignV = 1, charWidth = 80.0, vertical = true, verticalSideways = sideways)
            val (w, h) = inkSize(render(DxfParseResult(texts = listOf(t)), setup = { it.textFont = font }))
            val tall = c == "日" && !sideways
            val case = "sideways=$sideways '$c' font=$font alignH=$ah w=$w h=$h"
            if (tall) assertTrue(case, h > w) else assertTrue(case, w > h)
        }
    }

    @Test
    fun verticalSidewaysKeepsGlyphCentre() {
        // 横倒しは字の箱の中心で回す: 「日」の ink の中心は横倒しの有無で変わらない(CADWe'll の PDF で 0.2pt 以内)
        for (font in listOf<java.awt.Font?>(null, java.awt.Font("MS Gothic", java.awt.Font.PLAIN, 1))) {
            val centre = { sideways: Boolean ->
                val img = render(DxfParseResult(texts = listOf(DxfText(60.0, 40.0, "日", 80.0, alignV = 1, charWidth = 80.0, vertical = true, verticalSideways = sideways))), setup = { it.textFont = font })
                var sx = 0.0; var sy = 0.0; var n = 0
                for (y in 0 until img.height) for (x in 0 until img.width) if (dark(img, x, y, 0)) { sx += x; sy += y; n++ }
                (sx / n) to (sy / n)
            }
            val (ax, ay) = centre(false); val (bx, by) = centre(true)
            assertEquals("font=$font x", ax, bx, 3.0); assertEquals("font=$font y", ay, by, 3.0)
        }
    }

    @Test
    fun paperFontSizeAllHeightsTimesDpi() {
        // CADWe'll の PDF の実測(1200dpi): 文字高 mm → 字の大きさ pt。2.5mm(7.14pt)は丸めでは出ない(残る差)ので軸から外す
        val cadwell = mapOf(1.8 to 5.10, 3.5 to 9.90, 5.0 to 14.16, 7.0 to 19.86, 10.0 to 28.32, 14.0 to 39.66)
        for ((mm, pt) in cadwell) assertEquals("h=${mm}mm", pt, AwtCadPanel.paperFontSizePt(mm * 72 / 25.4, 1200), 1e-9)
        // 軸: 大きさ {0.001..100pt} × dpi {300, 600, 1200}: 丸めた値は 1/dpi インチの整数倍、誤差は半点以内、最低 1 点
        for (dpi in listOf(300, 600, 1200)) for (pt in listOf(0.001, 0.05, 1.0, 5.1, 9.92, 14.17, 39.68, 100.0)) {
            val r = AwtCadPanel.paperFontSizePt(pt, dpi)
            val dots = r / 72.0 * dpi
            assertEquals("pt=$pt dpi=$dpi integer dots", Math.round(dots).toDouble(), dots, 1e-9)
            assertTrue("pt=$pt dpi=$dpi >= 1 dot", dots >= 1.0 - 1e-9)
            if (pt / 72.0 * dpi >= 1.0) assertEquals("pt=$pt dpi=$dpi", pt, r, 36.0 / dpi + 1e-9)
        }
    }

    @Test
    fun paperTextSizeIsWrittenInPaperUnits() {
        // ワールド単位のまま描くと PdfBoxGraphics2D が変換行列を小数 4 桁で書き、字が 0.5% 大きくなる。
        // 軸: 縮尺 {1/100, 1/500, 1/1000} × 文字高 {1.8, 3.5, 5.0 mm} → PDF の字の大きさ(Tf × 行列)= 丸めた紙の pt
        System.setProperty("java.awt.headless", "true")
        for (k in listOf(100.0, 500.0, 1000.0)) for (mm in listOf(1.8, 3.5, 5.0)) {
            val tmp = File.createTempFile("pdfsize", ".pdf")
            org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
                val page = org.apache.pdfbox.pdmodel.PDPage(org.apache.pdfbox.pdmodel.common.PDRectangle(600f, 600f)); doc.addPage(page)
                val g = de.rototor.pdfbox.graphics2d.PdfBoxGraphics2D(doc, 600f, 600f)
                g.setFontTextDrawer(de.rototor.pdfbox.graphics2d.PdfBoxGraphics2DFontTextDrawerDefaultFonts())
                val panel = AwtCadPanel(); panel.setBounds(0, 0, 601, 601); panel.showGuides = false
                panel.paperUnitsPerMm = k; panel.textSizeDpi = 1200
                panel.setParseResult(DxfParseResult(texts = listOf(DxfText(10.0 * k, 10.0 * k, "A", mm * k, charWidth = mm * k))))
                val scale = 72.0 / 25.4 / k
                panel.setView(scale, 0.0, 600.0)
                panel.paint(g); g.dispose()
                org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page).use { it.drawForm(g.xFormObject) }
                doc.save(tmp)
            }
            val sizes = mutableListOf<Double>()
            org.apache.pdfbox.Loader.loadPDF(tmp).use { doc ->
                object : org.apache.pdfbox.text.PDFTextStripper() {
                    override fun processTextPosition(text: org.apache.pdfbox.text.TextPosition) { sizes += Math.abs(text.textMatrix.scalingFactorY.toDouble()) /* Tf × 行列(textMatrix は Tf 込み) */ }
                }.also { it.getText(doc) }
            }
            tmp.delete()
            val want = AwtCadPanel.paperFontSizePt(mm * 72 / 25.4, 1200)
            assertEquals("k=$k h=${mm}mm", 1, sizes.size)
            assertEquals("k=$k h=${mm}mm size", want, sizes.single(), 1e-3)
        }
    }

    @Test
    fun glyphMissingInBaseFontIsStillDrawn() {
        // さわらびゴシックに φ が無い(上水道φ600 の φ が落ちていた)。代わりのフォントで描く
        if (AwtCadPanel.baseFont().canDisplay('φ')) return
        val img = render(DxfParseResult(texts = listOf(DxfText(80.0, 80.0, "φ", 40.0, charWidth = 40.0))))
        var n = 0
        for (y in 0 until img.height) for (x in 0 until img.width) if (dark(img, x, y, 0)) n++
        assertTrue("φ drawn ($n px)", n > 20)
    }
}
