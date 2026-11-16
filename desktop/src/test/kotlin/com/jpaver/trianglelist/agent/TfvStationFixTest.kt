package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.TfvStationFix.Seg
import com.jpaver.trianglelist.agent.TfvStationFix.StationMove
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.math.abs

/** 測点の文字を新測点線へ動かし旧線を消す・塗りの印を戻す(TfvStationFix)。他の図形は 1 バイトも動かないこと */
class TfvStationFixTest {
    private val ms932 = Charset.forName("MS932")
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun wrap(body: ByteArray) = le(10 + body.size + 5).put(0x1E).putInt(body.size).put(0x0F).putInt(body.size).put(body).put(0x1E).putInt(0).array()

    private sealed interface E
    private data class L(val s: Seg) : E
    private data class T(val text: String, val x: Double, val y: Double) : E
    private data class P(val pts: List<Pair<Double, Double>>, val fill: Boolean, val open: Int) : E

    private fun body(e: E): ByteArray = when (e) {
        is L -> le(0x30).putInt(0x10).putShort(19).putShort(0x0E00.toShort()).putInt(1).putShort(1).putShort(7)
            .putDouble(e.s.x1).putDouble(e.s.y1).putDouble(e.s.x2).putDouble(e.s.y2).array()
        is T -> {
            val tail = byteArrayOf(0) + "ＭＳ ゴシック".toByteArray(ms932) + byteArrayOf(0) + e.text.toByteArray(ms932) + byteArrayOf(0)
            val head = le(80).putInt(112).putShort(19).putShort(0x0E00.toShort()).putInt(1).putShort(1).putShort(7)
                .putDouble(e.x).putDouble(e.y).putDouble(270.0).putDouble(1250.0).putDouble(1250.0).putDouble(0.0).array()
            head + tail
        }
        is P -> le(24 + 16 * e.pts.size).putInt(56 or (if (e.fill) TfvCodes.FILL_FLAG else 0)).putShort(20).putShort(0x0E00.toShort())
            .putInt(3).putShort(1).putShort(7).putInt(e.pts.size).putInt(e.open).apply { e.pts.forEach { (x, y) -> putDouble(x); putDouble(y) } }.array()
    }

    /** [attachBefore]: 文字の付属の塊を本体の前に置く(CADWe'll が保存した図面の並び [2][4][3][5]) */
    private fun tfv(es: List<E>, attachBefore: Boolean = false): ByteArray {
        val header = ByteArray(TfvContainer.HEADER_SIZE).also { "TFAS".toByteArray().copyInto(it) }
        val chunks = mutableListOf(TfvContainer.Chunk(0x1001, 5, ByteArray(0)), TfvContainer.Chunk(0x1003, 5, ByteArray(0)))
        es.forEachIndexed { i, e ->
            chunks += TfvContainer.Chunk(2, 5, le(8).putInt(100 + i).putInt(16).array())
            if (e is T && attachBefore) chunks += TfvContainer.Chunk(4, 5, byteArrayOf(1, 2, 3))
            chunks += TfvContainer.Chunk(3, 5, wrap(body(e)))
            if (e is T && !attachBefore) chunks += TfvContainer.Chunk(4, 5, byteArrayOf(1, 2, 3))
            chunks += TfvContainer.Chunk(5, 5, ByteArray(0))
        }
        val sections = (0 until TfvContainer.SECTION_COUNT).map { i ->
            if (i == 4) listOf(TfvContainer.Chunk(0x2001, 5, TfvContainer.deflate(TfvContainer.joinChunks(chunks)))) else null
        }
        return TfvContainer(header, sections).write()
    }

    private fun inner(b: ByteArray) = TfvContainer.read(b)!!.sections[4]!!.single().payload().let { TfvContainer.innerChunks(it)!! }

    private val oldLine = Seg(76074.4, 138577.4, 76074.2, 130376.9)
    private val newLine = Seg(75090.6, 138413.0, 75090.3, 130212.6)
    private val strip = listOf(73524.4 to 147570.2, 73874.3 to 147537.6, 74570.1 to 147584.4, 75852.5 to 139906.0, 74828.4 to 139762.5)
    private val rect = listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 5.0, 0.0 to 5.0)
    private val other = L(Seg(1.0, 2.0, 3.0, 4.0))

    private fun current(withNew: Boolean = true) = tfv(listOfNotNull(
        other, T("NO.21+9.50", 76220.966, 137930.092), L(oldLine), if (withNew) L(newLine) else null,
        P(strip, fill = false, open = 1), P(rect, fill = false, open = 0),
    ))
    // 元の図面: strip は塗り 1 本だけ、rect は塗り+同じ頂点の輪郭(=今の図面の輪郭を塗りにすると輪郭が消えるので戻さない)
    private val original = tfv(listOf(P(strip, fill = true, open = 0), P(rect, fill = true, open = 0), P(rect, fill = false, open = 0)))
    private val move = StationMove("NO.21+9.50", oldLine, newLine)

    @Test fun `文字は新測点線の上端へ平行移動し旧線は消え他は変わらない`() {
        val before = inner(current())
        val r = TfvStationFix.fix(current(), listOf(move), original)
        val after = inner(r.bytes)
        assertEquals(1, r.moved.size)
        val m = r.moved.single()
        assertEquals(76220.966 - 983.8, m.toX, 1e-6)
        assertEquals(137930.092 - 164.4, m.toY, 1e-6)
        assertEquals(102, m.deletedId)
        // 旧線の 3 塊(id/本体/終端)だけ抜けた
        assertEquals(before.size - 3, after.size)
        val keptBefore = before.filterIndexed { k, _ -> k !in 9..11 }
        assertEquals(keptBefore.size, after.size)
        var changed = 0
        for (k in after.indices) {
            assertEquals(keptBefore[k].tag, after[k].tag)
            if (!keptBefore[k].data.contentEquals(after[k].data)) changed++
        }
        assertEquals(2, changed, "文字 1 + 塗りに戻した strip 1 だけが変わる")
        assertEquals(listOf(strip), TfvStationFix.fills(r.bytes))
        assertEquals(1, r.filled.single().oldOpenFlag)
    }

    @Test fun `新測点線が無ければ止める`() {
        assertFailsWith<IllegalArgumentException> { TfvStationFix.fix(current(withNew = false), listOf(move)) }
    }

    @Test fun `文字が無ければ止める`() {
        assertFailsWith<IllegalArgumentException> { TfvStationFix.fix(current(), listOf(move.copy(label = "NO.99"))) }
    }

    @Test fun `何もしなければ入力のまま`() {
        val c = current()
        assertContentEquals(c, TfvStationFix.fix(c, emptyList(), null).bytes)
    }

    @Test fun `二度かけても塗りは増えない`() {
        val once = TfvStationFix.fix(current(), emptyList(), original).bytes
        val twice = TfvStationFix.fix(once, emptyList(), original)
        assertTrue(twice.filled.isEmpty())
        assertContentEquals(once, twice.bytes)
    }

    // ---- ハッチ線の追加 ----
    private val r2 = Math.sqrt(2.0)
    /** 45° のハッチ線(法線位置 c = (y-x)/√2 = phase + 500k)を x∈[0,4000] あたりに 3 本 */
    private fun hatchLine(k: Int, phase: Double = 199.43) = (phase + 500 * k).let { c -> Seg(0.0, c * r2, 3000.0, 3000.0 + c * r2) }
    private val square = listOf(-5000.0 to 0.0, -2000.0 to 0.0, -2000.0 to 3000.0, -5000.0 to 3000.0)

    private fun hatchTfv() = tfv(listOf(other, L(hatchLine(0)), L(hatchLine(1)), L(hatchLine(2)), P(square, fill = false, open = 1)))

    @Test fun `ハッチ線は同じ角度・間隔・位相で輪郭の中だけに足され他は変わらない`() {
        val before = hatchTfv()
        val (out, rep) = TfvStationFix.addHatch(before, listOf(square), hatchLine(1))
        val r = rep.single()
        assertEquals(45.0, r.angleDeg, 1e-9)
        assertEquals(500.0, r.spacing, 1e-9)
        assertEquals(105, r.firstId)
        val added = TfvStationFix.lines(out) - TfvStationFix.lines(before).toSet()
        // 正方形の法線範囲 c∈[(0-(-2000))/√2 ... ] を phase+500k が通る本数
        val cs = square.map { (x, y) -> (y - x) / r2 }
        val expect = ((Math.ceil((cs.min() - 199.43) / 500)).toInt()..(Math.floor((cs.max() - 199.43) / 500)).toInt()).count()
        assertEquals(expect, added.size); assertEquals(expect, r.added)
        for (s in added) {
            assertEquals(s.x2 - s.x1, s.y2 - s.y1, 1e-6) // 45°
            val c = (s.y1 - s.x1) / r2
            val k = (c - 199.43) / 500
            assertEquals(Math.round(k).toDouble(), k, 1e-6, "位相")
            for ((x, y) in listOf(s.x1 to s.y1, s.x2 to s.y2)) {
                assertTrue(x in -5000.0 - 1e-6..-2000.0 + 1e-6 && y in -1e-6..3000.0 + 1e-6, "輪郭の中 $x,$y")
                assertTrue(abs(x + 5000) < 1e-6 || abs(x + 2000) < 1e-6 || abs(y) < 1e-6 || abs(y - 3000) < 1e-6, "端は輪郭の上 $x,$y")
            }
        }
        // 元の塊は全部そのまま並び、足した塊は手本の直後に [2][3][5] で入る
        val bi = inner(before); val ai = inner(out)
        assertEquals(bi.size + 3 * expect, ai.size)
        val tplEnd = 2 + 3 * 2 + 2 // 先頭2塊 + other・1本目の 3 塊ずつ + 手本の [2][3] → 手本の [5] の位置
        for (k in 0..tplEnd) assertContentEquals(bi[k].data, ai[k].data)
        for (k in tplEnd + 1 until bi.size) assertContentEquals(bi[k].data, ai[k + 3 * expect].data)
        assertEquals(listOf(2, 3, 5), ai.subList(tplEnd + 1, tplEnd + 4).map { it.tag })
        // 見た目(本体の先頭 16 バイト)は手本と同じ
        val styleOf = { c: TfvContainer.Chunk -> c.data.copyOfRange(10, 26) }
        assertContentEquals(styleOf(bi[tplEnd - 1]), styleOf(ai[tplEnd + 2]))
    }

    @Test fun `凹んだ輪郭は区間ごとに分けて切る`() {
        // コの字: 水平線 y=1 は x∈[0,1] と x∈[2,3] の 2 区間
        val u = listOf(0.0 to 0.0, 3.0 to 0.0, 3.0 to 2.0, 2.0 to 2.0, 2.0 to 0.5, 1.0 to 0.5, 1.0 to 2.0, 0.0 to 2.0)
        val segs = TfvStationFix.clip(u, 1.0, 0.0, 1.0)
        assertEquals(listOf(Seg(0.0, 1.0, 1.0, 1.0), Seg(2.0, 1.0, 3.0, 1.0)), segs)
    }

    @Test fun `輪郭が見つからなければ止める`() {
        assertFailsWith<IllegalArgumentException> { TfvStationFix.addHatch(hatchTfv(), listOf(square.map { (x, y) -> x + 10 to y }), hatchLine(1)) }
    }

    @Test fun `輪郭を 1 本だけ消し他の塊は変えない`() {
        val before = hatchTfv()
        val out = TfvStationFix.deleteOutline(before, square.map { (x, y) -> x + 0.1 to y })
        assertEquals(emptyList(), TfvStationFix.outlines(out))
        val bi = inner(before); val ai = inner(out)
        assertEquals(bi.size - 3, ai.size)
        val kept = bi.subList(0, bi.size - 3) // 輪郭は最後の図形
        for (k in kept.indices) assertContentEquals(kept[k].data, ai[k].data)
        assertFailsWith<IllegalArgumentException> { TfvStationFix.deleteOutline(out, square) }
    }

    // ---- 同じ文字列が 2 か所(上中央と表題欄)にある時、位置で 1 つだけ消す ----
    private fun titleTfv(attachBefore: Boolean = false) =
        tfv(listOf(other, T("完成図面", 177592.41, 275402.337), T("完成図面", 361029.05, 51783.737), T("工事名", 1.0, 1.0)), attachBefore)

    @Test fun `位置で指定した文字だけを付属の塊ごと消し他は変えない`() {
        for (attachBefore in listOf(false, true)) checkDeleteText(titleTfv(attachBefore))
    }

    private fun checkDeleteText(before: ByteArray) {
        val out = TfvStationFix.deleteText(before, "完成図面", 177592.5, 275402.3)
        val bi = inner(before); val ai = inner(out)
        // 上中央の文字の [id 2][本体 3][付属 4][終端 5] の 4 塊だけ抜ける(先頭 2 塊 + other の 3 塊の後ろ)
        assertEquals(bi.size - 4, ai.size)
        val kept = bi.filterIndexed { k, _ -> k !in 5..8 }
        for (k in kept.indices) assertContentEquals(kept[k].data, ai[k].data)
        // 表題欄の方は残っていて、同じ指定ではもう見つからない
        TfvStationFix.deleteText(out, "完成図面", 361029.05, 51783.737)
        assertFailsWith<IllegalArgumentException> { TfvStationFix.deleteText(out, "完成図面", 177592.41, 275402.337) }
    }

    @Test fun `文字列か位置が合わなければ消さずに止める`() {
        assertFailsWith<IllegalArgumentException> { TfvStationFix.deleteText(titleTfv(), "完成図面", 177600.0, 275402.337) }
        assertFailsWith<IllegalArgumentException> { TfvStationFix.deleteText(titleTfv(), "完成図", 177592.41, 275402.337) }
    }

    // ---- 既存のハッチ線を帯の外形まで延ばす(記録を足さない) ----
    /** 主の区域 x∈[0,3000] の 45° 線(区域の左辺 x=0 で止まる)、帯 x∈[-1000,0] */
    private val band = listOf(-1000.0 to -1000.0, 0.0 to -1000.0, 0.0 to 4000.0, -1000.0 to 4000.0)
    private fun mainLine(k: Int, phase: Double = 199.43): Seg { val c = phase + 500 * k; val y0 = c * r2; return Seg(0.0, y0, 3000.0, 3000.0 + y0) }
    private fun extendTfv(extra: List<E> = emptyList()) = tfv(listOf<E>(L(Seg(1.0, 2.0, 3.0, 10.0))) + (0..4).map { L(mainLine(it)) } + listOf(P(band, false, 1)) + extra)

    @Test fun `既存線の端点だけを同じ直線上で帯の外形まで延ばし記録は増えない`() {
        val before = extendTfv()
        val r = TfvStationFix.extendHatch(before, listOf(band), mainLine(1))
        val ex = r.extended.single()
        assertEquals(5, ex.size)
        val bi = inner(before); val ai = inner(r.bytes)
        assertEquals(bi.size, ai.size, "記録の数は変わらない")
        var changed = 0
        for (k in bi.indices) if (!bi[k].data.contentEquals(ai[k].data)) {
            changed++
            assertContentEquals(bi[k].data.copyOfRange(0, 26), ai[k].data.copyOfRange(0, 26), "見た目は変えない")
        }
        assertEquals(5, changed)
        for (e in ex) {
            assertEquals(0.0, e.fromX, 1e-6)
            assertEquals(-1000.0, e.toX, 1e-6) // 帯の外側の辺まで
            assertEquals(e.fromX - e.toX, e.fromY - e.toY, 1e-6) // 同じ直線(45°)
        }
        // 帯の下の角: 位相の上にあるが延ばす線が無い区間は gaps として返し、足さない
        val cs = band.map { (x, y) -> (y - x) / r2 }
        val ks = (Math.ceil((cs.min() - 199.43) / 500).toInt()..Math.floor((cs.max() - 199.43) / 500).toInt()).toList()
        assertEquals(ks.size - 5, r.gaps.single().size)
        // もう一度かけても延びない(端点は外形の上)
        val ext1 = mainLine(1).let { Seg(-1000.0, it.y1 - 1000.0, it.x2, it.y2) } // 延ばした後の手本
        assertEquals(0, TfvStationFix.extendHatch(r.bytes, listOf(band), ext1).extended.single().size)
    }

    @Test fun `延ばした先に同じ直線上の線があれば止める`() {
        val blocker = L(Seg(-800.0, mainLine(2).y1 - 800.0, -600.0, mainLine(2).y1 - 600.0))
        assertFailsWith<IllegalArgumentException> { TfvStationFix.extendHatch(extendTfv(listOf(blocker)), listOf(band), mainLine(1)) }
    }
}
