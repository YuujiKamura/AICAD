package com.jpaver.trianglelist.dxf

import com.jpaver.trianglelist.agent.DenshiLayerMap
import com.jpaver.trianglelist.agent.DenshiPipeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** tfv の構造をテスト内で組み立てて、TfvDecoder の読み取りを全組合せで固定する。 */
class TfvDecoderTest {

    // ---- tfv の組み立て(実ファイルの構造に合わせる) ------------------------------------------------

    private val ms932 = Charset.forName("MS932")

    private fun le(n: Int, size: Int): ByteArray = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).also {
        when (size) { 2 -> it.putShort(n.toShort()); 4 -> it.putInt(n); else -> error("size") }
    }.array()

    private fun dbl(vararg v: Double): ByteArray = ByteBuffer.allocate(8 * v.size).order(ByteOrder.LITTLE_ENDIAN).also { b -> v.forEach { b.putDouble(it) } }.array()

    /** 図形レコード: 印(5) 長さ(4) 0f 長さ(4) | 種別(4) 層(2) 空(2) 色(4) 線種(2) 線幅(2) | 本体 */
    private fun record(tval: Int, layerId: Int, colour: Int, lineType: Int, width: Int, data: ByteArray): ByteArray {
        val body = le(tval, 4) + le(layerId, 2) + le(0, 2) + le(colour, 4) + le(lineType, 2) + le(width, 2) + data
        return byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E) + le(body.size, 4) + byteArrayOf(0x0F) + le(body.size, 4) + body
    }

    /** レイヤ表: `0f LL 00 00 00 名前 0a 05 14 旗` の並び(間に別の欄が入る) */
    private fun layerTable(layers: List<Pair<String, Int>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, flag) in layers) {
            val nb = name.toByteArray(ms932)
            out.write(byteArrayOf(0x1E, 0x05, 0x00, 0x00, 0x00))
            out.write(byteArrayOf(0x0F, nb.size.toByte(), 0x00, 0x00, 0x00)); out.write(nb)
            out.write(byteArrayOf(0x0A, 0x05, 0x14, flag.toByte()))
            out.write(byteArrayOf(0x0F, 0x04, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00))
        }
        return out.toByteArray()
    }

    private fun tfv(vararg streams: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("TFAS".toByteArray()); out.write(ByteArray(12))
        for (s in streams) {
            val d = Deflater(); d.setInput(s); d.finish()
            val buf = ByteArray(s.size + 64)
            val n = d.deflate(buf); d.end()
            out.write(buf, 0, n)
            out.write(ByteArray(8))
        }
        return out.toByteArray()
    }

    private fun hLine(layer: Int, col: Int, lt: Int, w: Int, y: Double = 1000.0, x1: Double = 0.0, x2: Double = 5000.0) = record(24, layer, col, lt, w, dbl(y, x1, x2))
    private fun vLine(layer: Int, col: Int, lt: Int, w: Int, x: Double = 1000.0, y1: Double = 0.0, y2: Double = 5000.0) = record(32, layer, col, lt, w, dbl(x, y1, y2))
    private fun freeLine(layer: Int, col: Int, lt: Int, w: Int) = record(16, layer, col, lt, w, dbl(0.0, 0.0, 3000.0, 4000.0))
    private fun circle(layer: Int, col: Int, lt: Int, w: Int) = record(64, layer, col, lt, w, dbl(2000.0, 2000.0, 500.0))
    /** 円弧の種別欄は実ファイルでは 0x10000048(下位 72)。2026-11-13 まで 48 で組んでいたが、デコーダが種別を見ていなかったので通っていた */
    private fun arc(layer: Int, col: Int, lt: Int, w: Int) = record(0x10000048, layer, col, lt, w, dbl(0.0, 0.0, 1000.0, 1000.0, 0.0, 0.0, 1000.0))
    private fun poly3(layer: Int, col: Int, lt: Int, w: Int, openFlag: Int = 0) =
        record(56, layer, col, lt, w, le(3, 4) + le(openFlag, 4) + dbl(0.0, 0.0, 100.0, 0.0, 100.0, 100.0))
    private fun polyN(layer: Int, col: Int, lt: Int, w: Int, n: Int, openFlag: Int = 0) =
        record(80, layer, col, lt, w, le(n, 4) + le(openFlag, 4) + dbl(*DoubleArray(2 * n) { (it * 10).toDouble() }))
    private fun text(layer: Int, col: Int, lt: Int, w: Int, txt: String, align: Int, h: Double = 350.0) =
        record(112, layer, col, lt, w, dbl(100.0, 200.0, 0.0, h, 1000.0, 0.0, 0.0) + ByteArray(6) + byteArrayOf(align.toByte()) +
            "ＭＳ ゴシック".toByteArray(ms932) + byteArrayOf(0) + txt.toByteArray(ms932) + byteArrayOf(0))

    private fun dimensionText(layer: Int, x: Double, y: Double, h: Double = 1750.0) =
        record(0x03000070, layer, 1, 1, 9, dbl(x, y, 0.0, h, h, 0.0, 0.0) + ByteArray(6) + byteArrayOf(2) +
            "ＭＳ ゴシック".toByteArray(ms932) + byteArrayOf(0) + "7.05".toByteArray(ms932) + byteArrayOf(0))

    @Test
    fun `複合寸法の局所座標と寸法線から両端の矢印を復元する`() {
        val l = id("D-BGD")
        val frame = record(0x40000039, l, 1, 1, 9, dbl(0.0, 10000.0, 20000.0, 10001.0, 20000.0, 10000.0, 20001.0))
        val r = decode(
            frame, dimensionText(l, 20000.0, 20175.0),
            vLine(l, 1, 1, 9, 30000.0, 18000.0, 20375.0),
            vLine(l, 1, 1, 9, 10000.0, 18000.0, 20375.0),
            hLine(l, 1, 1, 9, 20000.0, 10000.0, 30000.0),
        )
        assertEquals(7, r.parse.lines.size)
        val tips = r.parse.lines.drop(3)
        assertEquals(2, tips.count { it.x1 == 10000.0 && it.y1 == 20000.0 })
        assertEquals(2, tips.count { it.x1 == 30000.0 && it.y1 == 20000.0 })
    }

    @Test
    fun `独立線分の矢印が既にある複合寸法には重複して追加しない`() {
        val l = id("D-BGD")
        val frame = record(0x40000039, l, 1, 1, 9, dbl(0.0, 10000.0, 20000.0, 10001.0, 20000.0, 10000.0, 20001.0))
        val arrows = listOf(
            dbl(10000.0, 20000.0, 10500.0, 19875.0), dbl(10000.0, 20000.0, 10500.0, 20125.0),
            dbl(30000.0, 20000.0, 29500.0, 19875.0), dbl(30000.0, 20000.0, 29500.0, 20125.0),
        ).map { record(16, l, 1, 1, 9, it) }
        val r = decode(
            frame, dimensionText(l, 20000.0, 20175.0),
            vLine(l, 1, 1, 9, 30000.0, 18000.0, 20375.0),
            vLine(l, 1, 1, 9, 10000.0, 18000.0, 20375.0),
            hLine(l, 1, 1, 9, 20000.0, 10000.0, 30000.0), *arrows.toTypedArray(),
        )
        assertEquals(7, r.parse.lines.size)
    }

    private val baseLayers = listOf(
        "通常" to 3, "ラスタ" to 3, "補助線" to 1, "通常" to 3, // 組み込みの3つ + 図面の「通常」(層番号 16)
        "V-nasSTD" to 3, "D-TTL" to 3, "D-TTL-FRAM" to 3, "D-BGD" to 3, "D-BMK-SRVR" to 0, "D-STR-SLN1" to 3,
    )
    private fun id(name: String, nth: Int = 0) = 13 + baseLayers.withIndex().filter { it.value.first == name }[nth].index

    private fun decode(vararg recs: ByteArray) = TfvDecoder().decode(tfv(layerTable(baseLayers), recs.fold(ByteArray(0)) { a, b -> a + b }))

    // ---- レイヤ表 -------------------------------------------------------------------------------------

    @Test
    fun `レイヤ表は名前と旗を表の順に読み 層番号は13から振る`() {
        val r = decode(hLine(id("D-BGD"), 1, 1, 7))
        assertEquals(baseLayers.map { it.first }, r.layers.map { it.name })
        assertEquals(baseLayers.indices.map { 13 + it }, r.layers.map { it.id })
        assertEquals(baseLayers.map { it.second != 0 }, r.layers.map { it.visible })
        assertEquals(16, r.layers.first { it.name == "通常" && it.id != 13 }.id) // 図面の「通常」は 16
        assertEquals(id("D-BGD"), r.layers.first { it.name == "D-BGD" }.id)
    }

    @Test
    fun `図形の層番号から実際のレイヤ名が付き 非表示レイヤの図形は外れて件数が返る`() {
        val hidden = id("D-BMK-SRVR")
        val recs = listOf(
            hLine(id("D-BGD"), 1, 1, 7), vLine(id("D-TTL"), 1, 1, 7), freeLine(id("D-STR-SLN1"), 3, 1, 10),
            hLine(hidden, 4, 1, 7), circle(hidden, 4, 1, 7), text(hidden, 4, 1, 7, "NO.1", 1),
        )
        val r = decode(*recs.toTypedArray())
        assertEquals(setOf("D-BGD", "D-TTL", "D-STR-SLN1"), r.parse.lines.map { it.layer }.toSet())
        assertEquals(3, r.parse.lines.size)
        assertEquals(0, r.parse.circles.size)
        assertEquals(0, r.parse.texts.size)
        assertEquals(mapOf("D-BMK-SRVR" to 3), r.hidden)
    }

    // ---- 色・線種・線幅: 既知コードの全組合せ ------------------------------------------------------------

    @Test
    fun `線の色 線種 線幅は既知コードの全組合せで SXF の番号になる`() {
        val colours = TfvCodes.COLOUR_TO_SXF
        val lts = TfvCodes.LINETYPE_TO_SXF
        val widths = TfvCodes.WIDTH_TO_SXF
        val layer = id("D-BGD")
        for (c in colours.keys) for (t in lts.keys) for (w in widths.keys) {
            val kinds = mapOf<String, (Int, Int, Int, Int) -> ByteArray>("h" to ::hLine0, "v" to ::vLine0, "free" to ::freeLine, "circle" to ::circle, "arc" to ::arc)
            for ((kind, mk) in kinds) {
                val r = decode(mk(layer, c, t, w))
                val tag = "kind=$kind colour=$c lt=$t width=$w"
                val (aci, lt, wd) = when (kind) {
                    "h", "v", "free" -> r.parse.lines.single().let { Triple(it.color, it.lineType, it.lineWidth) }
                    "circle" -> r.parse.circles.single().let { Triple(it.color, it.lineType, it.lineWidth) }
                    else -> r.parse.arcs.single().let { Triple(it.color, it.lineType, it.lineWidth) }
                }
                assertEquals(TfvCodes.sxfToAci(colours.getValue(c)), aci, tag)
                assertEquals(lts.getValue(t), lt, tag)
                assertEquals(widths.getValue(w), wd, tag)
                assertTrue(r.unknownCodes.isEmpty(), tag)
            }
        }
    }

    private fun hLine0(l: Int, c: Int, t: Int, w: Int) = hLine(l, c, t, w)
    private fun vLine0(l: Int, c: Int, t: Int, w: Int) = vLine(l, c, t, w)

    @Test
    fun `表に無いコードは既定に落ち 未知コードとして必ず返る`() {
        val r = decode(hLine(id("D-BGD"), 0x63, 0x55, 0x77), text(id("D-BGD"), 1, 1, 7, "あ", 0x7F))
        val l = r.parse.lines.single()
        assertEquals(TfvCodes.sxfToAci(8), l.color)
        assertEquals(1, l.lineType)
        assertEquals(0, l.lineWidth) // 0 = 指定なし(レイヤの既定)
        assertEquals(setOf(0x63), r.unknownCodes["colour"])
        assertEquals(setOf(0x55), r.unknownCodes["linetype"])
        assertEquals(setOf(0x77), r.unknownCodes["width"])
        assertEquals(setOf(0x7F), r.unknownCodes["align"])
    }

    // ---- 図形の種類 ------------------------------------------------------------------------------------

    @Test
    fun `水平線 垂直線 独立線分 円 円弧 ポリライン 文字の座標が読める`() {
        val L = id("D-BGD")
        val r = decode(
            hLine(L, 1, 1, 7, y = 1000.0, x1 = 10.0, x2 = 50.0), vLine(L, 1, 1, 7, x = 2000.0, y1 = 20.0, y2 = 60.0), freeLine(L, 1, 1, 7),
            circle(L, 1, 1, 7), arc(L, 1, 1, 7), poly3(L, 1, 1, 7), polyN(L, 1, 1, 7, 5), text(L, 1, 1, 7, "測点", 2),
        )
        val p = r.parse
        assertEquals(listOf(DxfLine(10.0, 1000.0, 50.0, 1000.0, 7, "D-BGD", 1, 1), DxfLine(2000.0, 20.0, 2000.0, 60.0, 7, "D-BGD", 1, 1)), p.lines.take(2))
        assertEquals(3, p.lines.size)
        assertEquals(1, p.circles.size); assertEquals(2000.0, p.circles[0].centerX); assertEquals(500.0, p.circles[0].radius)
        assertEquals(1, p.arcs.size)
        assertEquals(0.0, p.arcs[0].startAngle, 1e-9) // 始点(1000,0)→0度
        assertEquals(90.0, p.arcs[0].endAngle, 1e-9)  // 終点(0,1000)→90度。始点→終点は反時計回り
        assertEquals(listOf(3, 5), p.lwPolylines.map { it.vertices.size })
        val t = p.texts.single()
        assertEquals("測点", t.text); assertEquals(350.0, t.height); assertEquals(100.0, t.x); assertEquals(200.0, t.y)
    }

    @Test
    fun `文字の配置フラグは既知の全値で配置になる`() {
        for ((flag, ha) in TfvCodes.ALIGN) {
            val t = decode(text(id("D-BGD"), 1, 1, 7, "字", flag)).parse.texts.single()
            assertEquals(ha, t.alignH to t.alignV, "flag=$flag")
        }
    }

    @Test
    fun `tfv でないバイト列や空は空の結果`() {
        assertTrue(TfvDecoder().decode(ByteArray(0)).parse.lines.isEmpty())
        assertTrue(TfvDecoder().decode("PK\u0003\u0004zzzz".toByteArray()).parse.lines.isEmpty())
    }

    // ---- レイヤ名の対応(設計者提供の名前 → 基準) --------------------------------------------------------

    @Test
    fun `実図面のレイヤ名は基準のレイヤ名に整う`() {
        val expect = mapOf(
            "D-TTL" to "C-TTL", "D-TTL-FRAM" to "C-TTL-FRAM", "D-BGD" to "C-BGD", "S-BGD" to "C-BGD", "D-BMK-SRVR" to "C-BMK", "S-BMK" to "C-BMK",
            "D-STR" to "C-STR", "D-STR-SLN1" to "C-STR", "C-COL-COL1-OL－上り線" to "C-STR", "C-COL-COL-下り線" to "C-STR", "舗装施工範囲" to "C-STR",
            "C-COL-TXT1-測点等" to "C-BMK", "C-COL-TXT1-数量等－上り線" to "C-DOC", "C--COL-TXT1-下り線" to "C-DOC", "C-COL-TXT1－上り数量" to "C-DOC",
            "V-nasSTD" to "C-BGD", "新規旗揚げ" to "C-DCR", "通常" to "C-DOC",
        )
        for ((src, std) in expect) assertEquals(std, DenshiLayerMap.standardLayer(src), src)
        assertEquals(null, DenshiLayerMap.standardLayer("まったく知らない名前"))
        // 変換が出す名前は全て半角英数・基準の形
        val form = Regex("^[SDCM]-[A-Z]{3}(-[A-Z0-9]+)?$")
        for (std in expect.values) assertTrue(form.matches(std), std)
    }

    // ---- 変換の通し(tfv → SFC → 検査) ---------------------------------------------------------------------

    @Test
    fun `tfv から変換した SFC は検査に通り 非表示レイヤは含まれない`() {
        val L = id("D-BGD")
        // 用紙枠(A判比率の矩形ポリライン) + 内枠(20mm = 10000 モデルmm) + 本体 + 非表示レイヤ
        val sheet = record(80, id("通常", 1), 1, 1, 7, le(5, 4) + le(0, 4) + dbl(0.0, 0.0, 420500.0, 0.0, 420500.0, 297000.0, 0.0, 297000.0, 0.0, 0.0))
        val frame = listOf(
            hLine(id("D-TTL-FRAM"), 1, 1, 12, y = 10000.0, x1 = 10000.0, x2 = 410500.0), hLine(id("D-TTL-FRAM"), 1, 1, 12, y = 287000.0, x1 = 10000.0, x2 = 410500.0),
            vLine(id("D-TTL-FRAM"), 1, 1, 12, x = 10000.0, y1 = 10000.0, y2 = 287000.0), vLine(id("D-TTL-FRAM"), 1, 1, 12, x = 410500.0, y1 = 10000.0, y2 = 287000.0),
        )
        // 本体は内枠の内側に置く(輪郭の外にはみ出すと E6-FRAME-OUTSIDE)
        val body = listOf(record(16, id("D-STR-SLN1"), 3, 1, 10, dbl(20000.0, 20000.0, 23000.0, 24000.0)), circle(L, 15, 1, 7), text(L, 1, 1, 7, "平面図", 2), hLine(id("D-BMK-SRVR"), 4, 1, 7))
        val bytes = tfv(layerTable(baseLayers), (listOf(sheet) + frame + body).fold(ByteArray(0)) { a, b -> a + b })
        val dir = File(System.getProperty("java.io.tmpdir"), "tfvdec_${System.nanoTime()}").also { it.mkdirs() }
        try {
            val inp = File(dir, "t.tfv").also { it.writeBytes(bytes) }
            val out = File(dir, "t.sfc")
            val o = DenshiPipeline.convert(inp.path, out.path)
            assertTrue(o.ok, o.lines.toString())
            assertTrue(o.lines.any { it.startsWith("hidden layers dropped") && "D-BMK-SRVR=1" in it }, o.lines.toString())
            val sfc = String(out.readBytes(), ms932)
            val layers = Regex("layer_feature\\(\\\\+'([^']*?)\\\\+'").findAll(sfc).map { it.groupValues[1] }.toList()
            assertTrue(layers.isNotEmpty() && layers.all { Regex("^[SDCM]-[A-Z]{3}(-[A-Z0-9]+)?$").matches(it) }, layers.toString())
            assertTrue(layers.all { it in DenshiLayerMap.DELIVERED_LAYERS }, "納品済みの4種に収まる: $layers")
            assertTrue("C-BMK" !in layers, "非表示の D-BMK-SRVR は出力に入らない: $layers")
            assertTrue(o.lines.last().contains("error=0 warn=0"), o.lines.toString())
        } finally { dir.deleteRecursively() }
    }

    // ---- 長さ 72 のレコードの種別・印 / N頂点の折れ線の印(塗り・幻の円弧・線幅 0x08 の修正 2026-11-13) ------------

    /**
     * 軸: 形 {長さ 72(3 頂点の折れ線・円弧・局所座標), N頂点(n=5)} × 種別の下位 {56, 57, 72, 未知 99} × 種別の上位 {0, 0x10000000, 0x40000000(塗り), 0x03000000}
     * × 線幅 {表の全コード, 未知 0x02}。長さ 72 で 種別 57 は局所座標(図形でない)、72 は円弧、56 は折れ線(印 0x40000000 なら塗り)。
     * N頂点(長さで決まる)は種別の下位を見ず、印 0x40000000 なら塗り。
     */
    @Test
    fun `長さ72とN頂点のレコードは種別の下位と塗りの印で形が決まり 幻の円弧を出さない`() {
        val L = id("D-BGD")
        val p3 = le(3, 4) + le(0, 4) + dbl(0.0, 0.0, 100.0, 0.0, 100.0, 100.0)
        val arcData = dbl(0.0, 0.0, 1000.0, 1000.0, 0.0, 0.0, 1000.0)
        // 実ファイルの種別 57: 原点と単位ベクトル(0,0,1,0,0,1)、寸法の局所座標(69218.758, 192659.342 …)
        val frame57 = listOf(dbl(0.0, 0.0, 0.0, 1.0, 0.0, 1.0, 0.0), dbl(0.0, 69218.758, 192659.342, 69219.758, 192659.342, 69218.758, 192660.342))
        val widths = TfvCodes.WIDTH_TO_SXF.keys + 0x02
        var n = 0
        for (shape in listOf("72", "N5")) for (low in listOf(56, 57, 72, 99)) for (high in listOf(0, 0x10000000, TfvCodes.FILL_FLAG, 0x03000000)) for (w in widths) {
            val tval = high or low
            val datas: List<ByteArray> = when (shape) {
                "72" -> if (low == 57) frame57 else listOf(if (low == 72) arcData else p3)
                else -> listOf(le(5, 4) + le(0, 4) + dbl(*DoubleArray(10) { (it * 10).toDouble() }))
            }
            for (data in datas) {
                val r = decode(record(tval, L, 1, 1, w, data))
                val p = r.parse
                val tag = "shape=$shape tval=0x${tval.toString(16)} w=$w"
                val len72 = shape != "N5"
                val fill = high == TfvCodes.FILL_FLAG
                val expectArc = len72 && low == 72
                val expectFill = (len72 && low == 56 && fill) || (!len72 && fill)
                val expectPoly = (len72 && low == 56 && !fill) || (!len72 && !fill)
                assertEquals(if (expectArc) 1 else 0, p.arcs.size, tag)
                assertEquals(if (expectFill) 1 else 0, p.hatches.size, tag)
                assertEquals(if (expectPoly) 1 else 0, p.lwPolylines.size, tag)
                assertEquals(0, p.lines.size + p.circles.size + p.texts.size, tag)
                if (expectFill) p.hatches.single().let { h ->
                    assertTrue(h.solid && !h.displayOnly, tag)
                    assertEquals(if (len72) 3 else 5, h.vertices.size, tag)
                    assertEquals(TfvCodes.WIDTH_TO_SXF[w] ?: 0, h.lineWidth, tag)
                }
                // 未知の種別(長さ 72 の 99)だけ type72 に返る。57 は既知(図形でない)
                assertEquals(if (len72 && low == 99) setOf(99) else null, r.unknownCodes["type72"], tag)
                assertEquals(if (w in TfvCodes.WIDTH_TO_SXF && (expectArc || expectFill || expectPoly)) null else if (expectArc || expectFill || expectPoly) setOf(w) else null, r.unknownCodes["width"], tag)
                n++
            }
        }
        println("長さ72/N頂点 × 種別 × 印 × 線幅: $n 件")
    }

    /** 塗りの組(実ファイルの並び): 種別 57(局所座標) → 56+印(塗り) → 56(輪郭)。塗り 1・輪郭の折れ線 1・円弧 0 */
    @Test
    fun `実ファイルの塗りの組は塗り1と輪郭1になり 局所座標は読まない`() {
        val L = id("D-BGD")
        val tri = le(3, 4) + le(0, 4) + dbl(90341.519, 175558.994, 90156.943, 176684.477, 89966.520, 175559.969)
        for (copies in 1..3) {
            val recs = (0 until copies).flatMap {
                listOf(record(0x40000039, L, 1, 1, 0x08, dbl(0.0, 0.0, 0.0, 1.0, 0.0, 1.0, 0.0)), record(0x40000038, L, 1, 1, 0x08, tri), record(0x38, L, 1, 1, 0x08, tri))
            }
            val p = decode(*recs.toTypedArray()).parse
            assertEquals(copies, p.hatches.size, "copies=$copies"); assertEquals(copies, p.lwPolylines.size); assertEquals(0, p.arcs.size)
            assertEquals(p.hatches.map { it.vertices }, p.lwPolylines.map { it.vertices })
            assertTrue(p.hatches.all { it.lineWidth == 1 } && p.lwPolylines.all { it.lineWidth == 1 }, "線幅 0x08 → SXF 1")
        }
    }

    @Test
    fun `ポリラインの開閉フラグ(+34 0=閉 1=開)は3頂点とN頂点の両方で読まれ SFC の頂点数に反映される`() {
        val L = id("D-BGD")
        val rectClosed = record(56, L, 1, 1, 7, le(4, 4) + le(0, 4) + dbl(10.0, 10.0, 110.0, 10.0, 110.0, 60.0, 10.0, 60.0))
        val rectOpen = record(56, L, 1, 1, 7, le(4, 4) + le(1, 4) + dbl(200.0, 10.0, 300.0, 10.0, 300.0, 60.0, 200.0, 60.0))
        val triClosed = poly3(L, 1, 1, 7, openFlag = 0)
        val triOpen = poly3(L, 1, 1, 7, openFlag = 1)
        val alreadyRepeated = record(56, L, 1, 1, 7, le(5, 4) + le(0, 4) + dbl(10.0, 100.0, 50.0, 100.0, 50.0, 140.0, 10.0, 140.0, 10.0, 100.0))

        val p = decode(rectClosed, rectOpen, triClosed, triOpen, alreadyRepeated).parse
        assertEquals(listOf(true, false, true, false, true), p.lwPolylines.map { it.isClosed })
        assertEquals(listOf(4, 4, 3, 3, 5), p.lwPolylines.map { it.vertices.size })

        val sfc = com.jpaver.trianglelist.agent.DxfToSfc.convert(p, "t", "t.sfc").sfc
        val counts = Regex("""polyline_feature\('\d+','\d+','\d+','\d+','(\d+)'""").findAll(sfc).map { it.groupValues[1].toInt() }.toList()
        // 閉じた4頂点矩形→5頂点、開いた4頂点→4頂点、閉じた3頂点→4頂点、開いた3頂点→3頂点、既に始点終点一致の5頂点→5頂点(二重追加しない)
        assertEquals(listOf(5, 4, 4, 3, 5), counts)
        val back = SfcParser().parse(sfc)
        assertEquals(listOf(true, false, true, false, true), back.lwPolylines.map { it.isClosed })
    }

    @Test
    fun `実 tfv が無ければ何もしない`() {
        assertNotNull(TfvDecoder())
    }

    /** 塗りの色の塊: `04 00 05 00 16 01 00 00 RR GG BB 00 01 00 00 00`(実図面で塗りの組の直前に付く) */
    private fun fillRgb(rgb: Int): ByteArray = byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x16, 0x01, 0x00, 0x00,
        (rgb shr 16).toByte(), (rgb shr 8).toByte(), rgb.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00)

    /**
     * CADWe'll の塗りは「白(色コード 1)」の図形の前に RGB の塊が付き、画面はその RGB で塗る
     * (実図面: 塊 → 組 0x40000039 → 塗り 0x40000038 → 輪郭 0x38。CADWe'll 土木 11 で RGB(164,255,255) の水色を確認)。
     * 塊の有無 × 塗りの形(3頂点・5頂点) × RGB の全組合せで、塗りだけがその RGB を持ち、輪郭と後続の塗りには漏れない。
     */
    @Test
    fun `塗りの前の RGB の塊はその塗りの色になり 後の図形には漏れない`() {
        val L = id("D-BGD")
        val frame = record(0x40000039, L, 1, 1, 9, dbl(0.0, 0.0, 0.0, 1.0, 0.0, 1.0, 0.0))
        val shapes = mapOf(
            "3" to (le(3, 4) + le(0, 4) + dbl(0.0, 0.0, 100.0, 0.0, 100.0, 100.0)),
            "5" to (le(5, 4) + le(0, 4) + dbl(*DoubleArray(10) { (it * 10).toDouble() })),
        )
        for (withBlock in listOf(true, false)) for ((shape, data) in shapes) for (rgb in listOf(0xA4FFFF, 0xFF0000, 0x000000)) {
            val tag = "block=$withBlock shape=$shape rgb=${rgb.toString(16)}"
            val fill = record(TfvCodes.FILL_FLAG or 56, L, 1, 1, 9, data)
            val outline = record(56, L, 1, 1, 9, data)
            val head = if (withBlock) fillRgb(rgb) + frame else frame
            val r = decode(head + fill + outline + fill).parse
            assertEquals(2, r.hatches.size, tag)
            assertEquals(if (withBlock) rgb else null, r.hatches[0].trueColor, tag)
            assertEquals(null, r.hatches[1].trueColor, "$tag: the colour leaked to the next fill")
            assertTrue(r.lwPolylines.isNotEmpty(), tag)
        }
    }
}
