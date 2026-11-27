package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.pdf.TfvTextStyles
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import testsupport.LocalData

/**
 * tfv の縦書きの文字を SFC の縦書き(text_string_feature の direct=2)で書く(2026-11-14 の欠陥: 縦書きが direct=1 の横書きで書かれ、
 * 「白線(実線）」が横に寝て「切削オーバーレイ」と重なっていた)。
 *
 * SXF の文字(SXF 技術者リファレンスブック 2016 年度版 3.3(8)): 文字範囲高・文字範囲幅 = 文字列全体の矩形、配置基点はその矩形の 9 点、
 * 文字書出し方向 横 1 / 縦 2。縦書きは 高さ = 列の長さ、幅 = 字の幅。
 */
class SfcVerticalTextTest {
    private val ms932 = Charset.forName("MS932")
    private val textLine = Regex("""#(\d+) = text_string_feature\((.*)\)""")

    // ---- tfv のバイト列(DrawingPdfUnitTest と同じ文字レコードの作り方) ----------------------------------

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun record(body: ByteArray): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)); b.write(le(4).putInt(body.size).array())
        b.write(0x0F); b.write(le(4).putInt(body.size).array()); b.write(body)
        return b.toByteArray()
    }
    /** 配置コードは +14 から 78 バイト目([TfvTextStyles.ALIGN_OFFSET])。縦書きはその後に縦書きフォントの印 0x40(CADWe'll の横断図の形) */
    private fun textBody(x: Double, y: Double, h: Double, w: Double, sp: Double, verticalFlag: Int, align: Int, text: String): ByteArray {
        val head = le(78).putInt(112).putShort(13).putShort(0).putInt(8).putShort(1).putShort(1)
            .putDouble(x).putDouble(y).putDouble(0.0).putDouble(h).putDouble(w).putDouble(sp).putDouble(0.0)
            .put(0x09).put(0x00).put(verticalFlag.toByte()).put(0x00).put(0x64).put(0x40).array()
        val b = ByteArrayOutputStream()
        b.write(head); b.write(align); if ((verticalFlag and 1) != 0) b.write(TfvTextStyles.VERTICAL_FONT_MARK); b.write("ＭＳ ゴシック".toByteArray(ms932)); b.write(0); b.write(text.toByteArray(ms932)); b.write(0); b.write(ByteArray(8))
        return b.toByteArray()
    }
    private fun tfv(vararg bodies: ByteArray): ByteArray {
        val raw = ByteArrayOutputStream().also { o -> bodies.forEach { o.write(record(it)) } }.toByteArray()
        val d = Deflater(); d.setInput(raw); d.finish()
        val z = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
        while (!d.finished()) z.write(buf, 0, d.deflate(buf))
        return "TFAS".toByteArray() + ByteArray(4) + z.toByteArray()
    }

    private fun textArgs(sfc: String): List<List<String>> =
        textLine.findAll(sfc).map { SfcFidelity.args(it.groupValues[2]).map(SfcFidelity::unquote) }.toList()

    private fun weight(c: Char) = if (c.code in 0x20..0x7E || c.code in 0xFF61..0xFF9F) 0.5 else 1.0

    // ---- 軸の全組合せ ------------------------------------------------------------------------------------

    /** 配置コード: TfvCodes の表にあるもの全部(実ファイル 5 枚に出るコード 1,2,4,5,8,9,0x40 を含む。下の実ファイルの試験で確かめる) */
    private val alignCodes = (TfvCodes.ALIGN.keys + TfvTextStyles.VERTICAL_ALIGN.keys).sorted()
    private val texts = mapOf("半角のみ" to "NO.23", "全角含む" to "白線(実線）")

    /**
     * 軸: 文字の向き {横 0x20, 縦 0x21} × 配置コード {表の全部} × 文字種 {半角のみ, 全角含む}。
     * tfv(文字高 1750、字の幅 1500、間隔 70) → DenshiPipeline.load → DxfToSfc → SFC の行 → SfcParser で読み戻し。
     * 期待: 縦は direct=2・高さ = Σ送り + 間隔 ×(字数−1)・幅 = 字の幅・間隔 = 70、横は direct=1・高さ = 文字高(従来どおり)。
     * 配置基点 = テンキー(縦は VERTICAL_ALIGN、無ければ横の表)。読み戻すと縦書き・字の幅/間隔の比・配置が同じ。
     */
    @Test
    fun `向き 配置 文字種の全組合せで SFC の direct と文字範囲と配置基点が合い 読み戻しても縦書き`() {
        val tmp = Files.createTempDirectory("vtext").toFile()
        val h = 1750.0; val w = 1500.0; val sp = 70.0
        var n = 0
        for (flag in listOf(0x20, 0x21)) for (code in alignCodes) for ((kind, s) in texts) {
            val tag = "flag=$flag code=$code kind=$kind"
            val vertical = flag == 0x21
            val f = File(tmp, "c$n.tfv").also { it.writeBytes(tfv(textBody(5000.0, 5000.0, h, w, sp, flag, code, s))) }
            val loaded = DenshiPipeline.load(f)!!
            val t = loaded.texts.single()
            assertEquals(vertical, t.vertical, tag)
            val p = loaded.copy(lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0, 7, "C-BGD")))
            val sfc = DxfToSfc.convert(p, "t", "t.sfc").sfc
            val a = textArgs(sfc).single()
            assertEquals(s, a[3], tag)
            val al = (if (vertical) TfvTextStyles.VERTICAL_ALIGN[code] else null) ?: TfvCodes.ALIGN.getValue(code)
            assertEquals(DxfToSfc.tenkey(al.first, al.second).toString(), a[11], "$tag b_pnt")
            if (vertical) {
                assertEquals("2", a[12], tag)
                assertEquals(s.sumOf { weight(it) * w } + sp * (s.length - 1), a[6].toDouble(), 1e-6, "$tag 文字範囲高 = 列の長さ")
                assertEquals(w, a[7].toDouble(), 1e-6, "$tag 文字範囲幅 = 字の幅")
                assertEquals(sp, a[8].toDouble(), 1e-6, "$tag 文字間隔")
            } else {
                assertEquals("1", a[12], tag)
                assertEquals(h, a[6].toDouble(), 1e-6, "$tag 文字範囲高 = 文字高")
                // 横書きも tfv の字の幅と間隔から書く(2026-11-14。それまでは文字高からの推定値で、表題欄の行が枠から出た)
                assertEquals(s.sumOf { weight(it) * w } + sp * (s.length - 1), a[7].toDouble(), 1e-6, "$tag 文字範囲幅 = 送りの和と間隔")
                assertEquals(sp, a[8].toDouble(), 1e-6, "$tag 文字間隔")
            }
            val back = SfcParser().parse(sfc).texts.single { it.text == s }
            assertEquals(vertical, back.vertical, "$tag 読み戻し")
            assertEquals(al, back.alignH to back.alignV, "$tag 読み戻しの配置")
            if (vertical) {
                assertEquals(back.height, back.charWidth!!, 1e-9, "$tag 縦書きの文字高 = 字の幅")
                assertEquals(sp / w, back.charSpacing / back.charWidth!!, 1e-9, "$tag 間隔/字の幅")
            } else {
                // 横書きも文字範囲幅と間隔から字の幅を戻す(2026-11-14)
                assertEquals(w / h, back.charWidth!! / back.height, 1e-6, "$tag 字の幅/文字高")
                assertEquals(sp / w, back.charSpacing / back.charWidth!!, 1e-6, "$tag 間隔/字の幅")
            }
            n++
        }
        assertEquals(2 * alignCodes.size * texts.size, n)
        tmp.deleteRecursively()
    }

    /** 縦書きの文字範囲: 文字種(半角のみ・全角のみ・混在・1 字) × 間隔 {0, 70} × 字の幅 {無し(文字高), 1500} */
    @Test
    fun `縦書きの文字範囲は送りの和と間隔 字の幅が無ければ文字高`() {
        for (s in listOf("NO.23", "白線", "白線(実線）", "白", "A")) for (sp in listOf(0.0, 70.0)) for (cw in listOf<Double?>(null, 1500.0)) {
            val t = DxfText(0.0, 0.0, s, 1750.0, charWidth = cw, charSpacing = sp, vertical = true)
            val b = DxfToSfc.textBox(t, null)
            val c = cw ?: 1750.0
            assertEquals(2, b.direct)
            assertEquals(c, b.width, 1e-9)
            assertEquals(s.sumOf { weight(it) * c } + sp * (s.length - 1), b.height, 1e-9, "$s sp=$sp cw=$cw")
        }
        // CADWe'll の SFC の値(完成図面_横断図（1）.SFC #8030): height 1995 width 350 spacing 14
        val b = DxfToSfc.textBox(DxfText(0.0, 0.0, "白線(実線）", 350.0, charWidth = 350.0, charSpacing = 14.0, vertical = true), null)
        assertEquals(1995.0, b.height, 1e-9); assertEquals(350.0, b.width, 1e-9)
    }

    /** 検査 E8(文字高): A納図と同じく縦書きは(列の長さ−字間)/文字数で見る */
    @Test
    fun `検査の文字高は縦書きなら一文字あたりの列の高さで見る`() {
        for (vertical in listOf(false, true)) for (paperMm in listOf(3.5, 4.0)) {
            // 用紙 841mm 幅 = モデル 841000(1/1000)
            val k = 1000.0
            val p = DxfParseResult(
                lines = listOf(DxfLine(0.0, 0.0, 841.0 * k, 0.0, 7, "C-BGD"), DxfLine(0.0, 594.0 * k, 841.0 * k, 594.0 * k, 7, "C-BGD")),
                texts = listOf(DxfText(100.0 * k, 100.0 * k, "白線(実線）", paperMm * k, charWidth = paperMm * k, charSpacing = 0.14 * k, vertical = vertical, layer = "C-BGD")),
            )
            val f = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(p, "t", "t.sfc").sfc).filter { it.ruleId == "E8-TEXT-HEIGHT" }
            assertEquals(vertical || paperMm != 3.5, f.isNotEmpty(), "vertical=$vertical paper=$paperMm $f")
        }
    }

    // ---- 実ファイル ------------------------------------------------------------------------------------

    private val dir = File(System.getenv("AICAD_FIDELITY_DIR")
        ?: LocalData.file("site-a", "１９実施数量/作成中").path)

    /** 横断図(1)(2) の縦書き件数(2026-11-14 時点の tfv。全部 配置 2(+78)・縦書きフォント 0x40・字の幅 1750・間隔 70)。tfv を直したら数え直す */
    private val pinned = mapOf("完成図面_横断図（1）.tfv" to 15, "完成図面_横断図（2）.tfv" to 23)

    @Test
    fun `実ファイル 横断図の縦書きは全件 direct=2 で件数が tfv と一致し 検査 error 0`() {
        val present = pinned.keys.map { File(dir, it) }.filter { it.isFile }
        assumeTrue("実ファイルが無い環境ではスキップ: $dir", present.isNotEmpty())
        val tmp = Files.createTempDirectory("vtext-real").toFile()
        for (f in present) for (fixFrame in listOf(false, true)) {
            val tag = "${f.name} fixFrame=$fixFrame"
            val styles = TfvTextStyles.read(f.readBytes())
            val tfvVertical = DenshiPipeline.load(f)!!.texts.filter { it.vertical }
            assertEquals(pinned.getValue(f.name), tfvVertical.size, "$tag tfv の縦書き(表示レイヤ)")
            assertEquals(pinned.getValue(f.name), styles.count { it.vertical }, "$tag tfv の縦書き(全レコード)")
            val out = File(tmp, "${f.nameWithoutExtension}_$fixFrame.sfc")
            val r = DenshiPipeline.convert(f.path, out.path, fixFrame)
            assertTrue(r.ok, "$tag ${r.lines}")
            val sfc = String(out.readBytes(), ms932)
            val v = textArgs(sfc).filter { it[12] == "2" }
            assertEquals(pinned.getValue(f.name), v.size, "$tag SFC の direct=2")
            assertEquals(tfvVertical.map { it.text }.sorted(), v.map { it[3] }.sorted(), tag)
            for (a in v) {
                assertEquals("2", a[11], "$tag 下中央")
                val width = a[7].toDouble(); val spacing = a[8].toDouble()
                assertEquals(70.0 / 1750.0, spacing / width, 1e-6, "$tag 間隔と幅の比")
                assertEquals(a[3].sumOf { weight(it) * width } + spacing * (a[3].length - 1), a[6].toDouble(), 1e-5, "$tag 列の長さ")
                assertEquals(2.5, (a[6].toDouble() - spacing * (a[3].length - 1)) / a[3].length / 500.0, 1e-5, "$tag 一文字の高さ")
            }
            // 横書きの文字は direct=1 のまま
            assertTrue(textArgs(sfc).filter { it[12] != "2" }.all { it[12] == "1" }, tag)
            assertEquals(pinned.getValue(f.name), SfcParser().parse(sfc).texts.count { it.vertical }, "$tag 読み戻し")
        }
        tmp.deleteRecursively()
    }

    /** 実ファイル 5 枚の文字の配置コードが、上の全組合せの軸(表)に全部入っている */
    @Test
    fun `実ファイルの配置コードは軸に全部入っている`() {
        val files = dir.listFiles { f -> f.name.startsWith("完成図面_") && f.name.endsWith(".tfv") }?.toList().orEmpty()
        if (files.isEmpty()) { println("SKIP: 実ファイルが無い $dir"); return }
        for (f in files) {
            val codes = TfvTextStyles.read(f.readBytes()).map { it.align }.toSet()
            assertTrue(alignCodes.containsAll(codes), "${f.name} codes=$codes axis=$alignCodes")
        }
    }
}
