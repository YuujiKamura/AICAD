package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.*
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 発注者から届いた SFC(変更図面など)を、基準のレイヤの SFC に直す入口(DenshiPipeline.convert の SFC 入力)。 */
class DenshiPipelineSfcInputTest {
    private val fixed = LocalDateTime.of(2026, 11, 6, 12, 0, 0)

    private fun source(layer: String) = DxfParseResult(
        lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0, 7, layer)),
        circles = emptyList(), arcs = emptyList(), lwPolylines = emptyList(),
        texts = listOf(DxfText(50.0, 50.0, "測点 NO.1", 1000.0, 0.0, 7, 1, 2, layer)),
        hatches = emptyList(),
    )

    private fun writeSfc(dir: File, name: String, layer: String): File {
        val r = DxfToSfc.convert(source(layer), "元図", name, now = fixed)
        return File(dir, name).also { it.writeBytes(r.sfc.toByteArray(Charset.forName("MS932"))) }
    }

    /** 元の SFC のレイヤ名 × 出力 → 変換後は基準のレイヤ(C-BGD 等)に収まり、レイヤ名の形式エラーが無いこと */
    @Test
    fun `SFC 入力を変換すると レイヤ名の形式エラーが出ない`() {
        val dir = Files.createTempDirectory("sfcin").toFile()
        for ((i, src) in DenshiLayerMap.DEFAULT.keys.withIndex()) {
            val inp = writeSfc(dir, "in$i.sfc", src)
            val out = File(dir, "out$i.sfc")
            val o = DenshiPipeline.convert(inp.path, out.path)
            assertTrue(out.exists(), "src=$src ${o.lines}")
            val layerErrors = DenshiNohinSfcChecker.checkFile(out).filter { it.ruleId == "E1-LAYER-FORM" && it.severity == Severity.ERROR }
            assertEquals(emptyList(), layerErrors, "src=$src")
        }
    }

    /** 発注者の SFC のレイヤ名(責任主体 S/D/C/M × 図面オブジェクト)× 出力 → 基準レイヤ(TTL は C-TTL のまま残る) */
    @Test
    fun `SFC のレイヤ名は 責任主体が違っても 基準のレイヤに対応づく`() {
        val dir = Files.createTempDirectory("sfcin4").toFile()
        val expect = mapOf(
            "D-TTL" to "C-TTL", "S-TTL" to "C-TTL", "C-TTL" to "C-TTL", "M-TTL" to "C-TTL",
            "D-TTL-FRAM" to "C-TTL-FRAM", "C-TTL-FRAM" to "C-TTL-FRAM",
            "D-BGD" to "C-BGD", "S-BGD" to "C-BGD", "V-nasSTD" to "C-BGD",
            "D-STR" to "C-STR", "C-STR" to "C-STR",
        )
        for ((i, e) in expect.entries.withIndex()) {
            val inp = File(dir, "in$i.sfc")
            // 手書きの最小 SFC: レイヤ表 1 本 + 線 1 本(レイヤ番号 1)
            val sfc = DxfToSfc.convert(source("TITLE_BLOCK"), "元図", "in$i.sfc", now = fixed).sfc
                .replace(Regex("""(layer_feature\(\s*\\*')[^'\\]*"""), "$1${e.key}")
            inp.writeBytes(sfc.toByteArray(Charset.forName("MS932")))
            val names = DenshiPipeline.sfcLayerNames(sfc)
            assertTrue(e.key in names, "key=${e.key} names=$names")
            val r = DenshiPipeline.load(inp)!!
            assertTrue(r.lines.all { it.layer == names[r.lines.first().layer.let { _ -> 0 }] || it.layer in names }, "key=${e.key} ${r.lines.map { it.layer }}")
            val std = DenshiLayerMap.standardLayer(e.key)
            assertEquals(e.value, std, "key=${e.key}")
        }
    }

    @Test
    fun `レイヤ番号を レイヤ表の名前に置き換える`() {
        val p = DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 1.0, 1.0, 7, "2"), DxfLine(0.0, 0.0, 2.0, 2.0, 7, "9"), DxfLine(0.0, 0.0, 3.0, 3.0, 7, "ABC")))
        val q = DenshiPipeline.withLayerNames(p, listOf("D-TTL", "D-BGD"))
        assertEquals(listOf("D-BGD", "9", "ABC"), q.lines.map { it.layer })   // 表に無い番号と、名前のままのレイヤはそのまま
    }

    /** SfcParser が返す紙の mm を、縮尺の分母を掛けてモデルの mm に戻す(掛けないと縮尺を二重に掛けて図面が 1/分母 に縮む) */
    @Test
    fun `紙の寸法を 縮尺の分母倍のモデル寸法に戻す`() {
        val p = DxfParseResult(
            lines = listOf(DxfLine(1.0, 2.0, 3.0, 4.0, 7, "L")),
            circles = listOf(DxfCircle(1.0, 1.0, 2.0, 7, "L")),
            arcs = listOf(DxfArc(1.0, 1.0, 2.0, 0.0, 90.0, 7, "L")),
            lwPolylines = listOf(DxfLwPolyline(listOf(1.0 to 1.0, 2.0 to 3.0), false, 7, "L")),
            texts = listOf(DxfText(10.0, 20.0, "t", 2.5, 15.0, 7, 1, 2, "L")),
            hatches = listOf(DxfHatch(listOf(1.0 to 1.0, 2.0 to 2.0), 3, "L")),
            drawingScaleDenominator = 500f,
        )
        val q = DenshiPipeline.toModelSpace(p)
        assertEquals(listOf(500.0, 1000.0, 1500.0, 2000.0), q.lines.single().let { listOf(it.x1, it.y1, it.x2, it.y2) })
        assertEquals(listOf(500.0, 500.0, 1000.0), q.circles.single().let { listOf(it.centerX, it.centerY, it.radius) })
        assertEquals(listOf(500.0, 500.0, 1000.0, 0.0, 90.0), q.arcs.single().let { listOf(it.centerX, it.centerY, it.radius, it.startAngle, it.endAngle) }, "角度は変えない")
        assertEquals(listOf(500.0 to 500.0, 1000.0 to 1500.0), q.lwPolylines.single().vertices)
        assertEquals(listOf(5000.0, 10000.0, 1250.0, 15.0), q.texts.single().let { listOf(it.x, it.y, it.height, it.rotation) }, "文字高は x500、回転は変えない")
        assertEquals(listOf(500.0 to 500.0, 1000.0 to 1000.0), q.hatches.single().vertices)
        assertEquals(p, DenshiPipeline.toModelSpace(p.copy(drawingScaleDenominator = null)).copy(drawingScaleDenominator = 500f), "分母が無ければ変えない")
        assertEquals(p, DenshiPipeline.toModelSpace(p.copy(drawingScaleDenominator = 1f)).copy(drawingScaleDenominator = 500f), "分母 1 なら変えない")
    }

    /**
     * 縮尺つきの SFC(複合図形に縮尺 1/分母 を掛けて置く、CAD の普通の形)を読むと、モデルの寸法(紙 × 分母)に戻ること。
     * 戻さないと、書き出す時に縮尺をもう一度掛けて図面全体が 1/分母 に縮む(デキスパートで見た小ささ)。
     */
    @Test
    fun `縮尺つきの SFC を読むと モデルの寸法に戻る`() {
        val dir = Files.createTempDirectory("sfcin5").toFile()
        for (den in listOf(500f, 100f)) {
            val k = den.toDouble()
            val m = DxfParseResult(
                lines = listOf(DxfLine(0.0, 0.0, 200.0 * k, 0.0, 7, "C-BGD")),
                circles = emptyList(), arcs = emptyList(), lwPolylines = emptyList(), hatches = emptyList(),
                texts = listOf(DxfText(50.0 * k, 50.0 * k, "測点", 2.5 * k, 0.0, 7, 0, 0, "C-BGD"), DxfText(100.0 * k, 100.0 * k, "1/${den.toInt()}", 2.5 * k, 0.0, 7, 0, 0, "C-BGD")),
                drawingScaleDenominator = den,
            )
            val r = DxfToSfc.convert(m, "元図", "in.sfc", now = fixed)
            assertEquals(1.0 / k, r.scale, 1e-12, "前提: 書き出しは縮尺 1/$den の複合図形")
            val inp = File(dir, "in${den.toInt()}.sfc").also { it.writeBytes(r.sfc.toByteArray(Charset.forName("MS932"))) }
            val p = DenshiPipeline.load(inp)!!
            assertEquals(den, p.drawingScaleDenominator ?: -1f, "den=$den SFC から縮尺の分母を読めている(文字: ${p.texts.map { it.text }})")
            assertEquals(200.0 * k, p.lines.maxOf { Math.hypot(it.x2 - it.x1, it.y2 - it.y1) }, 200.0 * k * 1e-6, "den=$den 線の長さ(モデル mm)")
            assertEquals(2.5 * k, p.texts.first { it.text == "測点" }.height, 2.5 * k * 1e-6, "den=$den 文字高(モデル mm)")
        }
    }

    @Test
    fun `SFC 入力 出力先が既にあれば上書きしない`() {
        val dir = Files.createTempDirectory("sfcin2").toFile()
        val inp = writeSfc(dir, "in.sfc", DenshiLayerMap.DEFAULT.keys.first())
        val out = File(dir, "out.sfc").also { it.writeText("x") }
        val o = DenshiPipeline.convert(inp.path, out.path)
        assertTrue(!o.ok)
        assertEquals("x", out.readText())
    }

    @Test
    fun `未対応の拡張子は 今も変換しない`() {
        val dir = Files.createTempDirectory("sfcin3").toFile()
        val inp = File(dir, "a.png").also { it.writeText("x") }
        val o = DenshiPipeline.convert(inp.path, File(dir, "o.sfc").path)
        assertTrue(!o.ok)
        assertTrue(o.lines.first().startsWith("unsupported input"))
    }
}
