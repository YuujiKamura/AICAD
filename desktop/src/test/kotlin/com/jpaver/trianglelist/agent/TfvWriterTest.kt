package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfArc
import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ひな形 tfv をテスト内で組み(実ファイルの入れ物・用紙・図形の形に合わせる)、TfvWriter → TfvDecoder の往復で図形が保たれることを固定する。
 */
class TfvWriterTest {
    private val ms932 = Charset.forName("MS932")
    private val layers = listOf("D-BGD", "D-STR", "D-TTL", "D-TTL-FRAM", "MY-LAYER")
    /** ひな形の「次に使う図形番号」。見本の図形の番号(40..)より大きい */
    private val COUNTER = 300

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun dbl(vararg v: Double) = le(8 * v.size).apply { v.forEach { putDouble(it) } }.array()

    private fun layerTable(): ByteArray {
        val out = ByteArrayOutputStream()
        for (name in layers) {
            val nb = name.toByteArray(ms932)
            out.write(byteArrayOf(0x1E, 0x05, 0, 0, 0)); out.write(byteArrayOf(0x0F, nb.size.toByte(), 0, 0, 0)); out.write(nb)
            out.write(byteArrayOf(0x0A, 0x05, 0x14, 0x03))
        }
        return out.toByteArray()
    }

    /** ひな形の図形本体(付加属性なし)。旗 0x0e00、色 4、線種 1、線幅 7 */
    private fun sampleBody(type: Int, tail: ByteArray) = le(16 + tail.size).putInt(type).putShort(13).putShort(0x0E00.toShort()).putInt(4).putShort(1).putShort(7).put(tail).array()

    private fun textSample(): ByteArray {
        val head = le(16 + 40 + 16).putInt(112).putShort(13).putShort(0x0E00.toShort()).putInt(4).putShort(1).putShort(1)
            .putDouble(0.0).putDouble(0.0).putDouble(0.0).putDouble(100.0).putDouble(100.0).put(ByteArray(16)).array()
        return head + byteArrayOf(1) + "ＭＳ ゴシック".toByteArray(ms932) + byteArrayOf(0) + "OLD\n".toByteArray(ms932) + byteArrayOf(0) + ByteArray(13)
    }

    private fun entity(id: Int, type: Int, body: ByteArray): List<TfvContainer.Chunk> {
        val wrap = le(10 + body.size + 5).put(0x1E).putInt(body.size).put(0x0F).putInt(body.size).put(body).put(0x1E).putInt(0).array()
        return listOf(TfvContainer.Chunk(2, 5, le(8).putInt(id).putInt(type).array()), TfvContainer.Chunk(3, 5, wrap), TfvContainer.Chunk(5, 5, ByteArray(0)))
    }

    private fun template(): ByteArray {
        val header = ByteArray(TfvContainer.HEADER_SIZE).also { "TFAS".toByteArray().copyInto(it) }
        val samples = listOf(
            16 to sampleBody(16, dbl(1.0, 2.0, 3.0, 4.0)), 24 to sampleBody(24, dbl(1.0, 2.0, 3.0)), 32 to sampleBody(32, dbl(1.0, 2.0, 3.0)),
            64 to sampleBody(64, dbl(1.0, 2.0, 3.0)), 72 to sampleBody(72, dbl(0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 1.0)),
            56 to sampleBody(56, le(8 + 48).putInt(3).putInt(0).put(dbl(0.0, 0.0, 1.0, 0.0, 1.0, 1.0)).array()), 112 to textSample(),
        )
        val sheet = listOf(TfvContainer.Chunk(0x1001, 5, ByteArray(0)), TfvContainer.Chunk(0x1003, 5, ByteArray(0))) +
            samples.flatMapIndexed { i, (t, b) -> entity(40 + i, t, b) }
        val sections = (0 until TfvContainer.SECTION_COUNT).map { i ->
            when (i) {
                1 -> listOf(TfvContainer.Chunk(0x2001, 2, TfvContainer.deflate(layerTable())))
                0 -> listOf(TfvContainer.Chunk(0x000c, 1, le(24).putInt(COUNTER).array()))
                4 -> listOf(TfvContainer.Chunk(0x0001, 5, le(8).putInt(COUNTER).putInt(COUNTER + 21).array()), TfvContainer.Chunk(0x2001, 5, TfvContainer.deflate(TfvContainer.joinChunks(sheet))))
                else -> null
            }
        }
        return TfvContainer(header, sections).write()
    }

    /** tfv の色コードが分かっている色(白 赤 緑 シアン 青 明灰)。黄(2)・マゼンタ(6)は未確認で白に落ちる */
    private val aciColours = listOf(7, 1, 3, 4, 5, 9)
    private val lineTypes = listOf(1, 2, 7, 8)
    private val widths = listOf(1, 2, 3, 4, 5, 8)

    @Test
    fun `線の向き × 色 × 線種 × 線幅 の全組合せが 往復で保たれ ひな形の図形は消える`() {
        val dirs = listOf(Triple(0.0, 5.0, 10.0), Triple(5.0, 0.0, 10.0), Triple(1.0, 2.0, 3.0)) // 水平, 垂直, 斜め の元
        val lines = mutableListOf<DxfLine>()
        for ((k, d) in dirs.withIndex()) for (c in aciColours) for (lt in lineTypes) for (w in widths) {
            val y = 1000.0 + lines.size
            lines += when (k) {
                0 -> DxfLine(d.first, y, d.third, y, c, "MY-LAYER", lt, w)
                1 -> DxfLine(y, d.first, y, d.third, c, "MY-LAYER", lt, w)
                else -> DxfLine(d.first, y, d.third, y + 7.0, c, "MY-LAYER", lt, w)
            }
        }
        val r = TfvWriter.write(template(), DxfParseResult(lines = lines))
        val back = TfvDecoder().decode(r.bytes).parse
        assertEquals(lines.size, back.lines.size)
        // ひな形にあった見本の図形(円・円弧・折れ線・文字)は残らない
        assertTrue(back.circles.isEmpty() && back.arcs.isEmpty() && back.texts.isEmpty() && back.lwPolylines.isEmpty())
        val want = lines.map { it.copy(color = TfvCodes.sxfToAci(DxfToSfc.aciToSxf(it.color))) }.toSet()
        assertEquals(emptySet(), want - back.lines.toSet(), "missing"); assertEquals(emptySet(), back.lines.toSet() - want, "extra")
    }

    @Test
    fun `円 円弧 折れ線 文字 × 色 × レイヤ の全組合せが往復で保たれる`() {
        val srcLayers = listOf("MY-LAYER", "D-STR", "ROAD", "TITLE_BLOCK")
        val circles = mutableListOf<DxfCircle>(); val arcs = mutableListOf<DxfArc>(); val polys = mutableListOf<DxfLwPolyline>(); val texts = mutableListOf<DxfText>()
        var i = 0
        for (c in aciColours) for (l in srcLayers) {
            i++
            circles += DxfCircle(100.0 * i, 50.0, 10.0 + i, c, l, 1, 1)
            arcs += DxfArc(100.0 * i, 80.0, 20.0, 30.0, 150.0, c, l, 1, 1)
            polys += DxfLwPolyline(listOf(0.0 to i.toDouble(), 10.0 to i.toDouble(), 10.0 to i + 5.0), i % 2 == 0, c, l, 1, 1)
            texts += DxfText(10.0 * i, 20.0, "文字$i", 250.0, if (i % 2 == 0) 90.0 else 0.0, c, 0, 1, l)
        }
        val src = DxfParseResult(circles = circles, arcs = arcs, lwPolylines = polys, texts = texts)
        val r = TfvWriter.write(template(), src)
        val back = TfvDecoder().decode(r.bytes).parse
        val names = layers.toSet()
        fun lay(l: String, c: Int) = TfvWriter.layerFor(l, c, names)!!
        fun col(c: Int) = TfvCodes.sxfToAci(DxfToSfc.aciToSxf(c))
        val wc = circles.map { it.copy(color = col(it.color), layer = lay(it.layer, it.color)) }.toSet()
        assertEquals(emptySet(), wc - back.circles.toSet(), "missing"); assertEquals(emptySet(), back.circles.toSet() - wc, "extra")
        assertEquals(arcs.size, back.arcs.size)
        arcs.zip(back.arcs.sortedBy { it.centerX }.let { s -> arcs.map { a -> s.first { it.centerX == a.centerX } } }).forEach { (a, b) ->
            assertEquals(a.startAngle, b.startAngle, 1e-9); assertEquals(a.endAngle, b.endAngle, 1e-9); assertEquals(lay(a.layer, a.color), b.layer)
        }
        assertEquals(polys.map { p -> (if (p.isClosed) p.vertices + p.vertices.first() else p.vertices) }.toSet(), back.lwPolylines.map { it.vertices }.toSet())
        assertEquals(polys.map { it.vertices.first() to it.isClosed }.toSet(), back.lwPolylines.map { it.vertices.first() to it.isClosed }.toSet())
        assertEquals(texts.map { Triple(it.text, it.x to it.y, it.rotation) }.toSet(), back.texts.map { Triple(it.text, it.x to it.y, it.rotation) }.toSet())
        assertTrue(back.texts.all { it.height == 250.0 })
        assertEquals(mapOf("circle" to 24, "arc" to 24, "polyline" to 24, "text" to 24), r.written)
    }

    @Test
    fun `コードの逆引きは TfvCodes と往復する`() {
        for ((code, sxf) in TfvCodes.COLOUR_TO_SXF) assertEquals(sxf, TfvCodes.COLOUR_TO_SXF[TfvWriter.colourCode(sxf)], "colour $code")
        for ((code, sxf) in TfvCodes.LINETYPE_TO_SXF) assertEquals(sxf, TfvCodes.LINETYPE_TO_SXF[TfvWriter.lineTypeCode(sxf)], "lt $code")
        for (sxf in TfvCodes.WIDTH_TO_SXF.values.toSet()) assertEquals(sxf, TfvCodes.WIDTH_TO_SXF[TfvWriter.widthCode(sxf)], "w $sxf")
        for ((code, hv) in TfvCodes.ALIGN) assertEquals(hv, TfvCodes.ALIGN[TfvWriter.alignCode(hv.first, hv.second)], "align $code")
    }

    @Test
    fun `レイヤの振り先 元レイヤ × 色`() {
        val names = layers.toSet()
        assertEquals("MY-LAYER", TfvWriter.layerFor("MY-LAYER", 7, names))
        assertEquals("D-STR", TfvWriter.layerFor("ROAD", 1, names)) // 赤 → C-STR → D-STR
        assertEquals("D-BGD", TfvWriter.layerFor("ROAD", 7, names))
        assertEquals("D-TTL", TfvWriter.layerFor("TITLE_BLOCK", 7, names))
    }

    @Test
    fun `次に使う図形番号は 書いた件数だけ進み 図形の番号はその手前で重ならない`() {
        for (n in listOf(0, 1, 7)) {
            val src = DxfParseResult(lines = (0 until n).map { DxfLine(0.0, it.toDouble(), 5.0, it + 3.0, 7, "MY-LAYER") })
            val c = TfvContainer.read(TfvWriter.write(template(), src).bytes)!!
            val next = ByteBuffer.wrap(c.sections[4]!!.first().data).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(COUNTER + n, next.getInt(0), "n=$n")
            assertEquals(COUNTER + 21 + n, next.getInt(4), "n=$n")
            assertEquals(COUNTER + n, ByteBuffer.wrap(c.sections[0]!!.first().data).order(ByteOrder.LITTLE_ENDIAN).getInt(0), "n=$n 区画0")
            val ids = TfvContainer.innerChunks(c.sections[4]!![1].payload())!!.filter { it.tag == 2 }.map { ByteBuffer.wrap(it.data).order(ByteOrder.LITTLE_ENDIAN).getInt(0) }
            assertEquals((COUNTER until COUNTER + n).toList(), ids, "n=$n")
        }
    }

    @Test
    fun `tfv の色コードが分からない色は白で書き fallbacks に必ず返す`() {
        for ((aci, sxf) in listOf(2 to 5, 6 to 6)) for (kind in listOf("line", "text")) {
            val src = if (kind == "line") DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 5.0, 7.0, aci, "MY-LAYER")))
            else DxfParseResult(texts = listOf(DxfText(1.0, 1.0, "a", 100.0, 0.0, aci, 0, 1, "MY-LAYER")))
            val r = TfvWriter.write(template(), src)
            assertEquals(mapOf("colour" to setOf(sxf)), r.fallbacks, "$aci $kind")
            val back = TfvDecoder().decode(r.bytes).parse
            assertEquals(7, (back.lines.map { it.color } + back.texts.map { it.color }).single(), "$aci $kind")
        }
    }
}
