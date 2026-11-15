package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.hypot

/**
 * 測点の旗(文字)を旧測点線から新測点線へ動かし、旧測点線を消す。塗りの印を元の図面から戻す。
 *
 * 経緯(2026-11-16): 照査で施工範囲が NO.21+10.50 -> NO.21+9.50、EP(NO.34+11.06) -> EP(NO.34+12.25) に広がった。
 * JisshiInPlace が文字だけを書き換えたため「NO.21+9.50」が旧測点線(21+10.50)の横に立っていた。
 * また SFC 経由の保存し直しで塗り(種別欄の印 FILL_FLAG)が落ち、塗りの境界が輪郭の折れ線になっていた。
 *
 * [TfvWriter.write] は塗りを落とすので使わない。圧縮塊を展開し、該当する塊の中身だけを書き換える(長さは変えない)。
 * 線の削除は 1 図形ぶんの塊の組([id 2][本体 3][付属 4...][終端 5])を抜くだけで、他の塊は 1 バイトも変えない。
 * CADWe'll が保存した図面にも id の欠番はある(試作_実施_第1号 で 20 か所)ので、欠番は問題にならない。
 *
 * 本体の形: +0 種別欄(i32)、+4 層番号(u16)。線分(長さ 0x30): +16 x1 +24 y1 +32 x2 +40 y2。
 * 文字: +16 x +24 y。折れ線: +16 頂点数 +20 開閉フラグ(0=閉) +24 頂点列。
 */
object TfvStationFix {
    private val MS932: Charset = Charset.forName("MS932")
    private val FONT = "ＭＳ ゴシック".toByteArray(MS932)
    private const val T_TEXT = 112
    private const val BODY = 10

    data class Seg(val x1: Double, val y1: Double, val x2: Double, val y2: Double) {
        /** 測点線の上端(y の大きい方の端) */
        val top get() = if (y1 >= y2) x1 to y1 else x2 to y2
        fun same(o: Seg, tol: Double) =
            (hypot(x1 - o.x1, y1 - o.y1) <= tol && hypot(x2 - o.x2, y2 - o.y2) <= tol) ||
                (hypot(x1 - o.x2, y1 - o.y2) <= tol && hypot(x2 - o.x1, y2 - o.y1) <= tol)
    }

    /** 1 か所の測点の付け替え: 文字 [label] を [oldLine] から [newLine] へ(上端の差だけ平行移動)、[oldLine] を消す */
    data class StationMove(val label: String, val oldLine: Seg, val newLine: Seg)

    data class Moved(val label: String, val fromX: Double, val fromY: Double, val toX: Double, val toY: Double, val deletedId: Int)
    data class Filled(val vertexCount: Int, val oldOpenFlag: Int, val minX: Double, val minY: Double, val maxX: Double, val maxY: Double)
    class Result(val bytes: ByteArray, val moved: List<Moved>, val filled: List<Filled>)

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double
    private fun putI32(b: ByteArray, o: Int, v: Int) { ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v) }
    private fun putF64(b: ByteArray, o: Int, v: Double) { ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v) }

    /** 本体の長さ。図形の塊(`1e 長さ 0f 長さ <本体>`)でなければ null */
    private fun bodyLen(d: ByteArray): Int? {
        if (d.size < BODY || d[0] != 0x1E.toByte() || d[5] != 0x0F.toByte()) return null
        val len = i32(d, 1)
        if (i32(d, 6) != len || len < 16 || BODY + len > d.size) return null
        return len
    }

    private fun segOf(d: ByteArray): Seg? {
        val len = bodyLen(d) ?: return null
        if (len != 0x30 || (i32(d, BODY) and 0xFF) == T_TEXT) return null
        return Seg(f64(d, BODY + 16), f64(d, BODY + 24), f64(d, BODY + 32), f64(d, BODY + 40))
    }

    private fun textOf(d: ByteArray): String? {
        val len = bodyLen(d) ?: return null
        if ((i32(d, BODY) and 0xFF) != T_TEXT) return null
        val end = BODY + len
        var f = -1
        var i = BODY
        while (i <= end - FONT.size) { if (FONT.indices.all { d[i + it] == FONT[it] }) { f = i; break }; i++ }
        if (f < 0) return null
        var nul = f + FONT.size
        while (nul < end && d[nul] != 0.toByte()) nul++
        var te = nul + 1
        while (te < end && d[te] != 0.toByte()) te++
        if (nul >= end || te <= nul + 1) return null
        return String(d, nul + 1, te - nul - 1, MS932).removeSuffix("\n")
    }

    /** 折れ線(塗りを含む)の (種別欄, 開閉フラグ, 頂点列)。そうでなければ null */
    private fun polyOf(d: ByteArray): Triple<Int, Int, List<Pair<Double, Double>>>? {
        val len = bodyLen(d) ?: return null
        val tval = i32(d, BODY)
        val t = tval and 0xFF
        if (t == T_TEXT || len < 72 || (len - 24) % 16 != 0) return null
        if (len == 72 && t != TfvCodes.TYPE_POLY3) return null
        val n = (len - 24) / 16
        if (len > 72 && i32(d, BODY + 16) != n) return null
        val pts = (0 until n).map { k -> f64(d, BODY + 24 + 16 * k) to f64(d, BODY + 32 + 16 * k) }
        return Triple(tval, i32(d, BODY + 20), pts)
    }

    private fun samePts(a: List<Pair<Double, Double>>, b: List<Pair<Double, Double>>, tol: Double) =
        a.size == b.size && a.indices.all { hypot(a[it].first - b[it].first, a[it].second - b[it].second) <= tol }

    /** 図面の中の、塗りの印が付いた折れ線の頂点列 */
    fun fills(bytes: ByteArray): List<List<Pair<Double, Double>>> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<List<Pair<Double, Double>>>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            TfvContainer.innerChunks(ch.payload())?.forEach { x ->
                if (x.tag == 3) polyOf(x.data)?.let { (tv, _, pts) -> if (tv and TfvCodes.FILL_FLAG != 0) out += pts }
            }
        } }
        return out
    }

    /**
     * [moves] の測点を付け替え、[fillsFrom] の塗りのうち [current] で輪郭の折れ線になってしまったものに塗りの印を戻す。
     * 塗りを戻すのは、元の図面のその頂点列が「塗り 1 本だけ(同じ頂点の輪郭は無い)」で、今の図面に同じ頂点列の折れ線が
     * ちょうど 1 本あり、それが塗りでない時だけ(輪郭が別に残っている形は、輪郭を消してしまうので戻さない)。
     * 測点は文字・旧線・新線がそれぞれちょうど 1 つ見つからなければ止める(推測で動かさない)。
     */
    fun fix(current: ByteArray, moves: List<StationMove>, fillsFrom: ByteArray? = null, tol: Double = 0.5, fillTol: Double = 1e-3): Result {
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        // 元の図面: 塗りの頂点列と、同じ頂点列の塗りでない折れ線の数
        val fillPlans: List<List<Pair<Double, Double>>> = fillsFrom?.let { orig ->
            val oc = TfvContainer.read(orig) ?: error("original is not a readable tfv")
            val polys = mutableListOf<Triple<Int, Int, List<Pair<Double, Double>>>>()
            oc.sections.forEach { s -> s?.forEach { ch ->
                if (ch.compressed) TfvContainer.innerChunks(ch.payload())?.forEach { x -> if (x.tag == 3) polyOf(x.data)?.let { polys += it } }
            } }
            polys.filter { it.first and TfvCodes.FILL_FLAG != 0 }.map { it.third }
                .filter { f -> polys.count { samePts(it.third, f, fillTol) } == 1 }
        } ?: emptyList()

        data class Loc(val si: Int, val ci: Int, val j: Int)
        val inners = HashMap<Pair<Int, Int>, MutableList<TfvContainer.Chunk>>()
        val all = mutableListOf<Pair<Loc, TfvContainer.Chunk>>()
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            inners[si to ci] = inner.toMutableList()
            inner.forEachIndexed { j, x -> if (x.tag == 3) all += Loc(si, ci, j) to x }
        } }
        val dirty = HashSet<Pair<Int, Int>>()
        fun put(l: Loc, d: ByteArray) { dirty += l.si to l.ci; val inner = inners.getValue(l.si to l.ci); inner[l.j] = TfvContainer.Chunk(inner[l.j].tag, inner[l.j].section, d) }

        val deletes = mutableListOf<Loc>()
        val moved = mutableListOf<Moved>()
        for (m in moves) {
            val texts = all.filter { textOf(it.second.data) == m.label }
            require(texts.size == 1) { "文字「${m.label}」が ${texts.size} 個(1 個のはず)" }
            val olds = all.filter { segOf(it.second.data)?.same(m.oldLine, tol) == true }
            require(olds.size == 1) { "「${m.label}」の旧測点線が ${olds.size} 本(1 本のはず)" }
            val news = all.filter { segOf(it.second.data)?.same(m.newLine, tol) == true }
            require(news.size == 1) { "「${m.label}」の新測点線が ${news.size} 本(1 本のはず)。新しい測点線が無い時は付け替えない" }
            val o = segOf(olds[0].second.data)!!.top
            val n = segOf(news[0].second.data)!!.top
            val (tl, tx) = texts[0]
            val d = tx.data.copyOf()
            val x0 = f64(d, BODY + 16); val y0 = f64(d, BODY + 24)
            putF64(d, BODY + 16, x0 + n.first - o.first); putF64(d, BODY + 24, y0 + n.second - o.second)
            put(tl, d)
            val ol = olds[0].first
            val idChunk = inners.getValue(ol.si to ol.ci)[ol.j - 1]
            require(idChunk.tag == 2) { "旧測点線の前が id の塊ではない(tag=${idChunk.tag})" }
            deletes += ol
            moved += Moved(m.label, x0, y0, x0 + n.first - o.first, y0 + n.second - o.second, i32(idChunk.data, 0))
        }

        val filled = mutableListOf<Filled>()
        for (f in fillPlans) {
            val hits = all.filter { (_, x) -> polyOf(x.data)?.let { samePts(it.third, f, fillTol) } == true }
            if (hits.size != 1) continue
            val (l, x) = hits[0]
            val (tv, open, pts) = polyOf(x.data)!!
            if (tv and TfvCodes.FILL_FLAG != 0) continue
            val d = x.data.copyOf()
            putI32(d, BODY, tv or TfvCodes.FILL_FLAG)
            putI32(d, BODY + 20, 0)
            put(l, d)
            filled += Filled(pts.size, open, pts.minOf { it.first }, pts.minOf { it.second }, pts.maxOf { it.first }, pts.maxOf { it.second })
        }

        // 消す図形: [id 2][本体 3][付属 4...][終端 5] をまとめて抜く(後ろから)
        for (l in deletes.sortedWith(compareBy<Loc>({ it.si }, { it.ci }, { -it.j }))) {
            val inner = inners.getValue(l.si to l.ci)
            dirty += l.si to l.ci
            var end = l.j + 1
            while (end < inner.size && inner[end].tag == 4) end++
            require(end < inner.size && inner[end].tag == 5) { "旧測点線の後ろに終端の塊が無い" }
            repeat(end - (l.j - 1) + 1) { inner.removeAt(l.j - 1) }
        }
        if (moved.isEmpty() && filled.isEmpty()) return Result(current, moved, filled)
        val sections = c.sections.mapIndexed { si, s -> s?.mapIndexed { ci, ch ->
            inners[si to ci]?.takeIf { (si to ci) in dirty }?.let { ch.withPayload(TfvContainer.joinChunks(it)) } ?: ch
        } }
        return Result(TfvContainer(c.header, sections).write(), moved, filled)
    }

    /** 文字列の引数 "x1,y1,x2,y2" */
    fun parseSeg(s: String): Seg { val v = s.split(',').map { it.trim().toDouble() }; require(v.size == 4) { "x1,y1,x2,y2: $s" }; return Seg(v[0], v[1], v[2], v[3]) }
}
