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
