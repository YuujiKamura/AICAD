package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.agent.DenshiPipeline
import com.jpaver.trianglelist.agent.DxfToSfc
import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.DxfParseResult
import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2D
import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2DFontTextDrawer
import org.apache.fontbox.ttf.TrueTypeCollection
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.font.PDType0Font
import java.awt.Font
import java.io.Closeable
import java.io.File
import java.nio.charset.Charset

/**
 * tfv / SFC を紙(A1 横、1 紙 mm = 72/25.4 pt)の PDF にする。CADWe'll の PDF 出力の代わり。
 *
 * - 描画は AwtCadPanel(ビューワと同じ)を PdfBoxGraphics2D に向けたもの。紙の線幅・線種([com.jpaver.trianglelist.cadview.PaperStroke])で描く。
 * - 非表示レイヤは出さない(tfv は TfvDecoder、SFC は SfcParser が外す)。
 * - 文字はフォントを埋め込んだ文字(検索・選択できる)。MS ゴシック(Windows の msgothic.ttc、埋め込み可 fsType=8)。
 *   無い環境では同梱のさわらびゴシック(jp_font.ttf、SIL OFL)を埋め込む。
 * - 字の送り・縦書きは tfv / SFC の実際の値([TfvTextStyles] / [SfcTextStyles])。
 */
object DrawingPdfExporter {
    const val PAPER_W_MM = 841.0
    const val PAPER_H_MM = 594.0
    const val PT_PER_MM = 72.0 / 25.4
    /** CADWe'll の PDF と同じ線幅の丸め */
    const val LINE_DPI = 600

    data class Result(val ok: Boolean, val lines: List<String>) {
        fun oneLine(): String = (if (ok) "ok " else "ng ") + lines.joinToString(" | ")
    }

    /** PDF に描く図形(字の幅・縦書きを付けたもの)。tfv / sfc 以外は null */
    fun load(file: File): DxfParseResult? {
        val p = DenshiPipeline.load(file) ?: return null
        return when (file.extension.lowercase()) {
            "tfv" -> file.readBytes().let { b -> TfvTextStyles.applyFills(TfvTextStyles.apply(p, TfvTextStyles.read(b)), TfvTextStyles.readFills(b)) }
            "sfc" -> SfcTextStyles.apply(p, String(file.readBytes(), Charset.forName("MS932")))
            else -> p
        }
    }

    fun export(input: File, output: File): Result {
        if (!input.isFile) return Result(false, listOf("input not found: ${input.path}"))
        if (!output.name.lowercase().endsWith(".pdf")) return Result(false, listOf("output must be .pdf: ${output.path}"))
        val ext = input.extension.lowercase()
        if (ext != "tfv" && ext != "sfc") return Result(false, listOf("unsupported input (tfv/sfc only): ${input.extension}"))
        val p = load(input) ?: return Result(false, listOf("cannot read: ${input.path}"))
        val notes = mutableListOf<String>()
        val sheet = DxfToSfc.findSheetRect(p) ?: innerFrameSheet(p)?.also { notes += "sheet from inner frame (A1 margin ${FRAME_MARGIN_MM}mm)" }
        if (sheet == null) notes += "sheet frame not found: drawn at 1 unit = 1 paper mm"
        val k = sheet?.let { (it[2] - it[0]) / PAPER_W_MM } ?: 1.0 // ワールド単位 / 紙 mm
        val ox = sheet?.get(0) ?: 0.0; val oy = sheet?.get(1) ?: 0.0
        System.setProperty("java.awt.headless", "true")
        val w = (PAPER_W_MM * PT_PER_MM).toFloat(); val h = (PAPER_H_MM * PT_PER_MM).toFloat()
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(w, h))
            doc.addPage(page)
            val font = embeddedFont(doc)
            notes += "font=${font.name}"
            try {
                val g = PdfBoxGraphics2D(doc, w, h)
                val drawer = PdfBoxGraphics2DFontTextDrawer()
                for (n in font.awtNames) drawer.registerFont(n, font.pdf)
                g.setFontTextDrawer(drawer)
                val panel = AwtCadPanel()
                panel.setBounds(0, 0, w.toInt() + 1, h.toInt() + 1)
                panel.showGuides = false
                panel.paperUnitsPerMm = k
                panel.lineWidthDpi = LINE_DPI
                panel.textFont = font.awt
                panel.setParseResult(p.copy(texts = p.texts.filter { it.text.isNotEmpty() }))
                val scale = PT_PER_MM / k
                panel.setView(scale, -ox * scale, (oy + PAPER_H_MM * k) * scale)
                panel.paint(g)
                g.dispose()
                PDPageContentStream(doc, page).use { cs -> cs.drawForm(g.xFormObject) }
                output.absoluteFile.parentFile?.mkdirs()
                doc.save(output)
            } finally {
                font.close()
            }
        }
        notes += "wrote ${output.path} A1 ${"%.1f".format(w)}x${"%.1f".format(h)}pt scale=1/${Math.round(k)} texts=${p.texts.size} vertical=${p.texts.count { it.vertical }}"
        return Result(true, notes)
    }

    /** 土木 CAD 製図基準の A1 の輪郭線(図面枠)の余白 */
    const val FRAME_MARGIN_MM = 20.0

    /**
     * 用紙の外形線が無い図面(tfv の 第1号・第4号・第5号 は輪郭線 1.4mm の矩形だけ)の用紙矩形を、輪郭線から求める。
     * 輪郭線 = 軸に平行な矩形(4 本の線、または頂点 4〜6 の折れ線)で、縦横比が A1 の輪郭 (841-40):(594-40) の ±0.5%。
     * 最大のものを取り、余白 20mm を外へ足す。完成図面_第1号_平面図.tfv: 輪郭 400500×277000 → 1/500(CADWe'll の SFC の sfig 尺度 0.002 と一致)。
     */
    internal fun innerFrameSheet(p: DxfParseResult): DoubleArray? {
        val iw = PAPER_W_MM - 2 * FRAME_MARGIN_MM; val ih = PAPER_H_MM - 2 * FRAME_MARGIN_MM
        val rects = mutableListOf<DoubleArray>()
        for (pl in p.lwPolylines) {
            if (pl.vertices.size !in 4..6) continue
            val x0 = pl.vertices.minOf { it.first }; val x1 = pl.vertices.maxOf { it.first }
            val y0 = pl.vertices.minOf { it.second }; val y1 = pl.vertices.maxOf { it.second }
            val eps = maxOf(x1 - x0, y1 - y0) * 1e-6
            if (pl.vertices.all { (x, y) -> (Math.abs(x - x0) < eps || Math.abs(x - x1) < eps) && (Math.abs(y - y0) < eps || Math.abs(y - y1) < eps) }) rects += doubleArrayOf(x0, y0, x1, y1)
        }
        val hs = p.lines.filter { it.y1 == it.y2 && it.x1 != it.x2 }.map { doubleArrayOf(minOf(it.x1, it.x2), maxOf(it.x1, it.x2), it.y1) }
        val vs = p.lines.filter { it.x1 == it.x2 && it.y1 != it.y2 }.map { doubleArrayOf(minOf(it.y1, it.y2), maxOf(it.y1, it.y2), it.x1) }
        fun near(a: Double, b: Double, eps: Double) = Math.abs(a - b) < eps
        for ((x0, x1, ya) in hs) for ((bx0, bx1, yb) in hs) {
            if (yb <= ya) continue
            val eps = (x1 - x0) * 1e-6
            if (!near(x0, bx0, eps) || !near(x1, bx1, eps)) continue
            fun side(x: Double) = vs.any { (v0, v1, vx) -> near(vx, x, eps) && near(v0, ya, eps) && near(v1, yb, eps) }
            if (side(x0) && side(x1)) rects += doubleArrayOf(x0, ya, x1, yb)
        }
        val best = rects.filter { r -> val w = r[2] - r[0]; val h = r[3] - r[1]; h > 0 && Math.abs(w / h - iw / ih) / (iw / ih) < 0.005 }
            .maxByOrNull { (it[2] - it[0]) * (it[3] - it[1]) } ?: return null
        val k = (best[2] - best[0]) / iw
        val m = FRAME_MARGIN_MM * k
        return doubleArrayOf(best[0] - m, best[1] - m, best[2] + m, best[3] + m)
    }

    private class EmbeddedFont(val name: String, val pdf: PDFont, val awt: Font, val awtNames: List<String>, private val res: Closeable?) : Closeable {
        override fun close() { res?.close() }
    }

    /** Windows の MS ゴシック。無ければ同梱のさわらびゴシック */
    private fun embeddedFont(doc: PDDocument): EmbeddedFont {
        val ttc = File(System.getenv("WINDIR") ?: "C:/Windows", "Fonts/msgothic.ttc")
        val awt = Font("MS Gothic", Font.PLAIN, 1)
        if (ttc.isFile && awt.getFamily(java.util.Locale.ENGLISH).equals("MS Gothic", ignoreCase = true)) {
            runCatching {
                val coll = TrueTypeCollection(ttc)
                val ttf = coll.getFontByName("MS-Gothic") ?: run { coll.close(); null }
                if (ttf != null) {
                    val pd = PDType0Font.load(doc, ttf, true)
                    return EmbeddedFont("MS Gothic", pd, awt, namesOf(awt), coll)
                }
            }
        }
        val base = AwtCadPanel.baseFont()
        val pd = AwtCadPanel::class.java.classLoader.getResourceAsStream("jp_font.ttf")!!.use { PDType0Font.load(doc, it, true) }
        return EmbeddedFont("Sawarabi Gothic (MS Gothic not found)", pd, base, namesOf(base), null)
    }

    private fun namesOf(f: Font): List<String> =
        listOf(f.fontName, f.family, f.getFontName(java.util.Locale.ROOT), f.getFamily(java.util.Locale.ROOT), f.psName, f.name, f.getFamily(java.util.Locale.ENGLISH), f.getFontName(java.util.Locale.ENGLISH)).distinct()
}
