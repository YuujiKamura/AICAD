package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs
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

    data class Hatched(val boundaryVertices: Int, val added: Int, val angleDeg: Double, val spacing: Double, val firstId: Int)

    /** 塗りでない折れ線の頂点列 */
    fun outlines(bytes: ByteArray): List<List<Pair<Double, Double>>> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<List<Pair<Double, Double>>>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (ch.compressed) TfvContainer.innerChunks(ch.payload())?.forEach { x ->
                if (x.tag == 3) polyOf(x.data)?.let { (tv, _, pts) -> if (tv and TfvCodes.FILL_FLAG == 0) out += pts }
            }
        } }
        return out
    }

    /** 線分の記録 (x1,y1,x2,y2)。そうでなければ null */
    fun lines(bytes: ByteArray): List<Seg> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<Seg>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (ch.compressed) TfvContainer.innerChunks(ch.payload())?.forEach { x -> if (x.tag == 3) segOf(x.data)?.let { out += it } }
        } }
        return out
    }

    /** 多角形 [poly] を、法線方向の位置 c (= -sin·x + cos·y) の直線で切った区間(偶奇規則) */
    fun clip(poly: List<Pair<Double, Double>>, ux: Double, uy: Double, c: Double): List<Seg> {
        val nx = -uy; val ny = ux
        val ts = mutableListOf<Double>()
        for (k in poly.indices) {
            val (ax, ay) = poly[k]; val (bx, by) = poly[(k + 1) % poly.size]
            val da = nx * ax + ny * ay - c; val db = nx * bx + ny * by - c
            if ((da < 0) == (db < 0)) continue // 同じ側(端点ちょうどは片側に数えて二重を防ぐ)
            val t = da / (da - db)
            val px = ax + (bx - ax) * t; val py = ay + (by - ay) * t
            ts += px * ux + py * uy
        }
        ts.sort()
        val out = mutableListOf<Seg>()
        for (i in 0 until ts.size - 1 step 2) {
            if (ts[i + 1] - ts[i] < 1e-6) continue
            out += Seg(ux * ts[i] + nx * c, uy * ts[i] + ny * c, ux * ts[i + 1] + nx * c, uy * ts[i + 1] + ny * c)
        }
        return out
    }

    /**
     * 輪郭の折れ線 [boundary](今の図面に同じ頂点列で 1 本あること)の中に、既存のハッチ線 [like] と同じ見た目(本体の先頭 16 バイト
     * = 種別・層・色・線種・線幅)・角度・間隔・位相の線分を足す。間隔は同じ見た目・同じ角度の線の法線方向の差の最頻値。
     * 足す図形は [like] の図形の直後に [id 2][本体 3][終端 5] で入れ、id は図面の最大 id の続き。他の塊は変えない。
     */
    fun addHatch(current: ByteArray, boundaries: List<List<Pair<Double, Double>>>, like: Seg, tol: Double = 0.5, vertexTol: Double = 0.5): Pair<ByteArray, List<Hatched>> {
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        data class Loc(val si: Int, val ci: Int, val j: Int)
        val inners = HashMap<Pair<Int, Int>, MutableList<TfvContainer.Chunk>>()
        val all = mutableListOf<Pair<Loc, TfvContainer.Chunk>>()
        var maxId = 0
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            inners[si to ci] = inner.toMutableList()
            inner.forEachIndexed { j, x ->
                if (x.tag == 3) all += Loc(si, ci, j) to x
                if (x.tag == 2 && x.data.size >= 4) maxId = maxOf(maxId, i32(x.data, 0))
            }
        } }
        val tpl = all.filter { segOf(it.second.data)?.same(like, tol) == true }
        require(tpl.size == 1) { "手本のハッチ線が ${tpl.size} 本(1 本のはず)" }
        val (tl, tx) = tpl[0]
        val style = tx.data.copyOfRange(BODY, BODY + 16)
        val ts = segOf(tx.data)!!
        val len = hypot(ts.x2 - ts.x1, ts.y2 - ts.y1)
        var ux = (ts.x2 - ts.x1) / len; var uy = (ts.y2 - ts.y1) / len
        if (ux < 0 || (ux == 0.0 && uy < 0)) { ux = -ux; uy = -uy }
        fun cOf(x: Double, y: Double) = -uy * x + ux * y
        // 同じ見た目・同じ向きの線の法線方向の位置
        val offs = all.mapNotNull { (_, x) ->
            val s = segOf(x.data) ?: return@mapNotNull null
            if (!x.data.copyOfRange(BODY, BODY + 16).contentEquals(style)) return@mapNotNull null
            val l = hypot(s.x2 - s.x1, s.y2 - s.y1)
            val cross = ((s.x2 - s.x1) * uy - (s.y2 - s.y1) * ux) / l
            if (abs(cross) > 1e-4) null else cOf(s.x1, s.y1)
        }.sorted()
        val gaps = offs.zipWithNext { a, b -> Math.round((b - a) * 1000) / 1000.0 }.filter { it > 1e-3 }
        require(gaps.isNotEmpty()) { "同じ見た目・向きのハッチ線が 2 本以上無いので間隔が決まらない" }
        val spacing = gaps.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        val phase = cOf(ts.x1, ts.y1)

        val idChunk = inners.getValue(tl.si to tl.ci)[tl.j - 1]
        require(idChunk.tag == 2) { "手本の前が id の塊ではない" }
        val tplList = inners.getValue(tl.si to tl.ci)
        require(tplList.getOrNull(tl.j + 1)?.tag == 5) { "手本の後ろが終端の塊ではない" }
        val outlinesNow = all.mapNotNull { polyOf(it.second.data)?.takeIf { p -> p.first and TfvCodes.FILL_FLAG == 0 }?.third }
        val newChunks = mutableListOf<TfvContainer.Chunk>()
        val report = mutableListOf<Hatched>()
        var id = maxId
        for (b in boundaries) {
            val n = outlinesNow.count { samePts(it, b, vertexTol) }
            require(n == 1) { "輪郭(頂点 ${b.size})が今の図面に $n 本(1 本のはず)" }
            val cs = b.map { cOf(it.first, it.second) }
            val k0 = Math.ceil((cs.min() - phase) / spacing).toLong(); val k1 = Math.floor((cs.max() - phase) / spacing).toLong()
            val first = id + 1
            var added = 0
            for (k in k0..k1) for (s in clip(b, ux, uy, phase + k * spacing)) {
                val d = tx.data.copyOf()
                putF64(d, BODY + 16, s.x1); putF64(d, BODY + 24, s.y1); putF64(d, BODY + 32, s.x2); putF64(d, BODY + 40, s.y2)
                val idd = idChunk.data.copyOf().also { putI32(it, 0, ++id) }
                newChunks += TfvContainer.Chunk(2, idChunk.section, idd)
                newChunks += TfvContainer.Chunk(3, tx.section, d)
                newChunks += TfvContainer.Chunk(5, tplList[tl.j + 1].section, tplList[tl.j + 1].data.copyOf())
                added++
            }
            report += Hatched(b.size, added, Math.toDegrees(Math.atan2(uy, ux)), spacing, first)
        }
        if (newChunks.isEmpty()) return current to report
        tplList.addAll(tl.j + 2, newChunks)
        val sections = c.sections.mapIndexed { si, s -> s?.mapIndexed { ci, ch ->
            if (si == tl.si && ci == tl.ci) ch.withPayload(TfvContainer.joinChunks(tplList)) else ch
        } }
        return TfvContainer(c.header, sections).write() to report
    }

    /**
     * 頂点列が [pts] と一致する(各頂点 [vertexTol] 以内)塗りでない折れ線を 1 本消す。ちょうど 1 本でなければ止める。
     * 図形の塊の組 [id 2][本体 3][付属 4...][終端 5] を抜くだけで、他の塊は変えない。
     */
    fun deleteOutline(current: ByteArray, pts: List<Pair<Double, Double>>, vertexTol: Double = 0.5): ByteArray =
        deleteOne(current, "消す輪郭(頂点 ${pts.size})") { d ->
            polyOf(d)?.let { (tv, _, p) -> tv and TfvCodes.FILL_FLAG == 0 && samePts(p, pts, vertexTol) } == true
        }

    /** 文字列が [label] で配置点が ([x],[y]) から [tol] 以内の文字を 1 つ消す。ちょうど 1 つでなければ止める。 */
    fun deleteText(current: ByteArray, label: String, x: Double, y: Double, tol: Double = 1.0): ByteArray =
        deleteOne(current, "消す文字「$label」(%.3f, %.3f)".format(x, y)) { d ->
            textOf(d) == label && hypot(f64(d, BODY + 16) - x, f64(d, BODY + 24) - y) <= tol
        }

    /** [match] に当たる図形がちょうど 1 つの時、その組 [id 2][本体 3][付属 4...][終端 5] を抜く。 */
    private fun deleteOne(current: ByteArray, what: String, match: (ByteArray) -> Boolean): ByteArray {
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        val hits = mutableListOf<Triple<Int, Int, Int>>()
        val inners = HashMap<Pair<Int, Int>, MutableList<TfvContainer.Chunk>>()
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            inners[si to ci] = inner.toMutableList()
            inner.forEachIndexed { j, x -> if (x.tag == 3 && match(x.data)) hits += Triple(si, ci, j) }
        } }
        require(hits.size == 1) { "$what が ${hits.size} 個(1 個のはず)" }
        val (si, ci, j) = hits[0]
        val inner = inners.getValue(si to ci)
        // 付属の塊(4)は本体の前(CADWe'll の文字: [2][4][3][5])にも後ろにも来る
        var start = j - 1
        while (start > 0 && inner[start].tag == 4) start--
        require(inner[start].tag == 2) { "$what の前が id の塊ではない" }
        var end = j + 1
        while (end < inner.size && inner[end].tag == 4) end++
        require(end < inner.size && inner[end].tag == 5) { "$what の後ろに終端の塊が無い" }
        repeat(end - start + 1) { inner.removeAt(start) }
        val sections = c.sections.mapIndexed { a, s -> s?.mapIndexed { b, ch -> if (a == si && b == ci) ch.withPayload(TfvContainer.joinChunks(inner)) else ch } }
        return TfvContainer(c.header, sections).write()
    }

    /** 延ばした線 1 本: 旧端点 -> 新端点 */
    data class Extended(val fromX: Double, val fromY: Double, val toX: Double, val toY: Double)
    /** 既存線の延長では埋まらない、帯の中の斜線の区間(足していない) */
    data class Gap(val seg: Seg)
    class ExtendResult(val bytes: ByteArray, val extended: List<List<Extended>>, val gaps: List<List<Gap>>)

    /**
     * 記録を足さずに、[like] と同じ見た目・同じ向きの既存のハッチ線の端点を、同じ直線上で帯 [strips] の外形まで延ばす。
     * 対象: 直線と帯の交わる区間のうち、近い端が線の端点から [tol] 以内で、遠い端が線の外側にあるもの。端点をその遠い端に書き換える。
     * 延ばした部分が他の同じ直線上の線分と重なれば止める。帯の中で位相(既存の間隔)の上にあるのに延ばす線が無い区間は gaps に返す。
     */
    fun extendHatch(current: ByteArray, strips: List<List<Pair<Double, Double>>>, like: Seg, tol: Double = 10.0, styleTol: Double = 0.5): ExtendResult {
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        data class Loc(val si: Int, val ci: Int, val j: Int)
        val inners = HashMap<Pair<Int, Int>, MutableList<TfvContainer.Chunk>>()
        val all = mutableListOf<Pair<Loc, TfvContainer.Chunk>>()
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            inners[si to ci] = inner.toMutableList()
            inner.forEachIndexed { j, x -> if (x.tag == 3) all += Loc(si, ci, j) to x }
        } }
        val tpl = all.filter { segOf(it.second.data)?.same(like, styleTol) == true }
        require(tpl.size == 1) { "手本のハッチ線が ${tpl.size} 本(1 本のはず)" }
        val style = tpl[0].second.data.copyOfRange(BODY, BODY + 16)
        val ts = segOf(tpl[0].second.data)!!
        val tl = hypot(ts.x2 - ts.x1, ts.y2 - ts.y1)
        var ux = (ts.x2 - ts.x1) / tl; var uy = (ts.y2 - ts.y1) / tl
        if (ux < 0 || (ux == 0.0 && uy < 0)) { ux = -ux; uy = -uy }
        fun cOf(x: Double, y: Double) = -uy * x + ux * y
        fun tOf(x: Double, y: Double) = ux * x + uy * y
        val segsAll = all.mapNotNull { (l, x) -> segOf(x.data)?.let { Triple(l, x, it) } }
        val hatch = segsAll.filter { (_, x, s) ->
            x.data.copyOfRange(BODY, BODY + 16).contentEquals(style) &&
                abs(((s.x2 - s.x1) * uy - (s.y2 - s.y1) * ux) / hypot(s.x2 - s.x1, s.y2 - s.y1)) < 1e-4
        }
        val offs = hatch.map { cOf(it.third.x1, it.third.y1) }.sorted()
        val gapsAll = offs.zipWithNext { a, b -> Math.round((b - a) * 1000) / 1000.0 }.filter { it > 1e-3 }
        require(gapsAll.isNotEmpty()) { "間隔が決まらない" }
        val spacing = gapsAll.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        val phase = cOf(ts.x1, ts.y1)

        val newSeg = HashMap<Loc, Seg>()
        val extReport = mutableListOf<List<Extended>>()
        val gapReport = mutableListOf<List<Gap>>()
        for (b in strips) {
            val exts = mutableListOf<Extended>()
            val usedC = mutableListOf<Double>()
            for ((l, _, s0) in hatch) {
                val s = newSeg[l] ?: s0
                val cc = cOf(s.x1, s.y1)
                val ivs = clip(b, ux, uy, cc)
                if (ivs.isEmpty()) continue
                val ta = tOf(s.x1, s.y1); val tb = tOf(s.x2, s.y2)
                val lo = minOf(ta, tb); val hi = maxOf(ta, tb)
                var ns: Seg? = null
                for (iv in ivs) {
                    val i0 = tOf(iv.x1, iv.y1); val i1 = tOf(iv.x2, iv.y2)
                    val p = if (abs(i0 - hi) <= tol && i1 > hi + tol) Triple(hi, i1, iv.x2 to iv.y2)
                        else if (abs(i1 - lo) <= tol && i0 < lo - tol) Triple(lo, i0, iv.x1 to iv.y1) else null
                    if (p == null) continue
                    val moveA = (if (p.first == hi) ta >= tb else ta < tb)
                    val (nx, ny) = p.third
                    val old = if (moveA) s.x1 to s.y1 else s.x2 to s.y2
                    // 同じ直線上の他の線分と、延ばした部分が重ならないこと
                    val spanLo = minOf(p.first, p.second); val spanHi = maxOf(p.first, p.second)
                    for ((ol, _, os) in segsAll) {
                        if (ol == l) continue
                        val oc = hypot(os.x2 - os.x1, os.y2 - os.y1)
                        if (oc == 0.0) continue
                        val par = abs(((os.x2 - os.x1) * uy - (os.y2 - os.y1) * ux) / oc) < 1e-4
                        if (!par || abs(cOf(os.x1, os.y1) - cc) > 0.01) continue
                        val a = minOf(tOf(os.x1, os.y1), tOf(os.x2, os.y2)); val bb = maxOf(tOf(os.x1, os.y1), tOf(os.x2, os.y2))
                        require(bb <= spanLo + 1e-6 || a >= spanHi - 1e-6) { "延ばした線が同じ直線上の別の線と重なる (c=%.3f)".format(cc) }
                    }
                    ns = if (moveA) Seg(nx, ny, s.x2, s.y2) else Seg(s.x1, s.y1, nx, ny)
                    exts += Extended(old.first, old.second, nx, ny)
                    usedC += cc
                    break
                }
                if (ns != null) newSeg[l] = ns
            }
            // 帯の中の位相の上の区間で、延ばした線が無いもの
            val cs = b.map { cOf(it.first, it.second) }
            val k0 = Math.ceil((cs.min() - phase) / spacing).toLong(); val k1 = Math.floor((cs.max() - phase) / spacing).toLong()
            val gaps = mutableListOf<Gap>()
            for (k in k0..k1) {
                val cc = phase + k * spacing
                if (usedC.any { abs(it - cc) < 0.01 }) continue
                clip(b, ux, uy, cc).forEach { gaps += Gap(it) }
            }
            extReport += exts; gapReport += gaps
        }
        if (newSeg.isEmpty()) return ExtendResult(current, extReport, gapReport)
        val dirty = HashSet<Pair<Int, Int>>()
        for ((l, s) in newSeg) {
            val inner = inners.getValue(l.si to l.ci)
            val d = inner[l.j].data.copyOf()
            putF64(d, BODY + 16, s.x1); putF64(d, BODY + 24, s.y1); putF64(d, BODY + 32, s.x2); putF64(d, BODY + 40, s.y2)
            inner[l.j] = TfvContainer.Chunk(inner[l.j].tag, inner[l.j].section, d)
            dirty += l.si to l.ci
        }
        val sections = c.sections.mapIndexed { si, s -> s?.mapIndexed { ci, ch ->
            if ((si to ci) in dirty) ch.withPayload(TfvContainer.joinChunks(inners.getValue(si to ci))) else ch
        } }
        return ExtendResult(TfvContainer(c.header, sections).write(), extReport, gapReport)
    }

    /** "x1,y1;x2,y2;..." */
    fun parsePts(s: String): List<Pair<Double, Double>> = s.split(';').map { p -> p.split(',').map { it.trim().toDouble() }.let { it[0] to it[1] } }

    /** 文字列の引数 "x1,y1,x2,y2" */
    fun parseSeg(s: String): Seg { val v = s.split(',').map { it.trim().toDouble() }; require(v.size == 4) { "x1,y1,x2,y2: $s" }; return Seg(v[0], v[1], v[2], v[3]) }
}
