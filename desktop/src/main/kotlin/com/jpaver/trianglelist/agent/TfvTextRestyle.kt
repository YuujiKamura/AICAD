package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.hypot

/**
 * tfv の文字の「字の幅・文字間隔」と、ポリラインの「開閉の印(+34)」を、劣化する前の図面の値に戻す。
 *
 * 経緯(2026-11-14 / 2026-11-15): 完成図面の第1号・第4号・第5号は、旧 AICAD が書いた SFC を CADWe'll で開いて tfv に保存し直した
 * もの。旧 AICAD は横書きの文字範囲幅を推定値で書き、ポリラインの開閉フラグ(+34、0=閉・1=開)も読んでいなかったため、
 * 字の幅と間隔が元の値でなくなり、第1号・第5号の閉ポリラインもすべて開(+34=1)になった。図面にはその後の編集が入っているので
 * 丸ごとは戻せない。文字とポリラインを 1 つずつ元の図面と突き合わせ、文字は字の幅(+48)と間隔(+56)、ポリラインは開閉フラグ
 * (本体 +20 = レコード先頭 +34)の 4 バイトだけを書き換える。対応の無いポリラインは一切変えない。
 *
 * 文字レコードの本体: +16 x、+24 y、+32 角度、+40 文字高、+48 字の幅、+56 文字間隔、+74 bit0 縦書き(TfvDecoder / TfvTextStyles と同じ)。
 * ポリラインの本体: +16 頂点数(i32)、+20 開閉フラグ(i32、0=閉・1=開)、+24 頂点列(f64×2×頂点数)。
 * レコードの長さは変わらないので、書き換えた欄以外のバイトは動かない。
 */
object TfvTextRestyle {
    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)
    private const val T_POLY = TfvCodes.TYPE_POLY3
    private const val T_TEXT = 112

    /** ポリラインの頂点突き合わせ許容差(図面内部座標: 1/1000 mm 単位で 1e-3 = 10^-6 mm。SFC 出力小数 6 桁の丸め誤差 ~7e-7 を吸収し、実際の編集移動 ≥741 と分離) */
    const val POLYLINE_VERTEX_TOLERANCE = 1e-3

    data class Text(val text: String, val x: Double, val y: Double, val height: Double, val width: Double,
                    val spacing: Double, val vertical: Boolean, val align: Int = 0)

    data class Polyline(val vertices: List<Pair<Double, Double>>, val openFlag: Int)

    /** 1 ポリラインぶんの結果。matched=元の図面に同じ頂点列のポリラインがあったか、byShift=平行移動で一致したか */
    data class PolylineRow(
        val vertexCount: Int,
        val oldOpenFlag: Int,
        val newOpenFlag: Int,
        val matched: Boolean,
        val byShift: Boolean = false,
    ) {
        val changed get() = oldOpenFlag != newOpenFlag
    }

    /** 1 文字ぶんの結果。how: matched(元の図面の同じ文字) / ratio(同じ文字高の多数派の比) / kept(手がかり無し、そのまま) */
    data class Row(val text: String, val height: Double, val oldWidth: Double, val oldSpacing: Double,
                   val newWidth: Double, val newSpacing: Double, val how: String,
                   /** 向きを元に戻す時だけ: 元の図面の文字(位置・縦書き・配置コードを写す) */
                   val direction: Text? = null) {
        val changed get() = direction != null || abs(oldWidth - newWidth) > 1e-9 || abs(oldSpacing - newSpacing) > 1e-9
    }

    class Result(val bytes: ByteArray, val rows: List<Row>, val polylineRows: List<PolylineRow> = emptyList()) {
        val matched get() = rows.count { it.how == "matched" }
        val byRatio get() = rows.count { it.how == "ratio" }
        val kept get() = rows.count { it.how == "kept" }
        val redirected get() = rows.count { it.direction != null }
        val changed get() = rows.count { it.changed }
        val polylinesMatched get() = polylineRows.count { it.matched }
        val matchedByShift get() = polylineRows.count { it.byShift }
        val polylinesMatchedByShift get() = matchedByShift
        val polylinesChanged get() = polylineRows.count { it.changed }
        val polylinesUnmatched get() = polylineRows.count { !it.matched }
        fun oneLine() = "texts=${rows.size} matched=$matched ratio=$byRatio kept=$kept redirected=$redirected changed=$changed" +
            " polylines=${polylineRows.size} poly_matched=$polylinesMatched poly_shift=$matchedByShift poly_changed=$polylinesChanged poly_unmatched=$polylinesUnmatched"
    }

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun putI32(b: ByteArray, o: Int, v: Int) { ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v) }
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double
    private fun putF64(b: ByteArray, o: Int, v: Double) { ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v) }

    /** 図形の本体の位置(塊の種類 3、`1e 長さ 0f 長さ <本体>`)。文字でなければ null */
    private fun textBody(d: ByteArray): Pair<Int, Int>? {
        if (d.size < 10 || d[0] != 0x1E.toByte() || d[5] != 0x0F.toByte()) return null
        val len = i32(d, 1)
        if (i32(d, 6) != len || len < 80 || 10 + len > d.size) return null
        if ((i32(d, 10) and 0xFF) != T_TEXT) return null
        return 10 to len
    }

    private fun readText(d: ByteArray, p: Int, len: Int): Text? {
        val end = p + len
        var f = -1
        var i = p
        while (i <= end - FONT_MS_GOTHIC.size) { if (FONT_MS_GOTHIC.indices.all { d[i + it] == FONT_MS_GOTHIC[it] }) { f = i; break }; i++ }
        if (f < p + 76) return null
        var nul = f + FONT_MS_GOTHIC.size
        while (nul < end && d[nul] != 0.toByte()) nul++
        if (nul >= end) return null
        var te = nul + 1
        while (te < end && d[te] != 0.toByte()) te++
        if (te <= nul + 1) return null
        val s = String(d, nul + 1, te - nul - 1, MS932).removeSuffix("\n").replace("\n", " ")
        return Text(s, f64(d, p + 16), f64(d, p + 24), f64(d, p + 40), f64(d, p + 48), f64(d, p + 56), (d[p + 74].toInt() and 1) != 0,
            d[f - 1].toInt() and 0xFF)
    }

    /** 図形の本体の位置(塊の種類 3、`1e 長さ 0f 長さ <本体>`)。塗りではないポリラインであれば (本体先頭, 本体長) を返す */
    private fun polyBody(d: ByteArray): Pair<Int, Int>? {
        if (d.size < 10 || d[0] != 0x1E.toByte() || d[5] != 0x0F.toByte()) return null
        val len = i32(d, 1)
        if (i32(d, 6) != len || len < 56 || 10 + len > d.size) return null
        val tval = i32(d, 10)
        val tvalType = tval and 0xFF
        if (tval and TfvCodes.FILL_FLAG != 0) return null
        val isPoly3 = len == 72 && tvalType == T_POLY
        val isPolyN = len > 72 && (len - 24) % 16 == 0 && tvalType != T_TEXT
        if (!isPoly3 && !isPolyN) return null
        val n = if (isPoly3) 3 else i32(d, 10 + 16)
        if (n != (len - 24) / 16 || n !in 2..10000) return null
        return 10 to len
    }

    private fun readPoly(d: ByteArray, p: Int, len: Int): Polyline? {
        val n = (len - 24) / 16
        if (p + 24 + n * 16 > d.size) return null
        val pts = ArrayList<Pair<Double, Double>>(n)
        for (k in 0 until n) {
            val x = f64(d, p + 24 + k * 16); val y = f64(d, p + 24 + k * 16 + 8)
            if (x.isNaN() || y.isNaN()) return null
            pts += x to y
        }
        return Polyline(pts, i32(d, p + 20))
    }

    /** 図面のポリライン(塗りを除く)を、ファイルの中の並び順で */
    fun polylines(bytes: ByteArray): List<Polyline> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<Polyline>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEach
            for (x in inner) {
                if (x.tag != 3) continue
                val (p, len) = polyBody(x.data) ?: continue
                readPoly(x.data, p, len)?.let { out += it }
            }
        } }
        return out
    }

    private fun maxVertexDist(a: List<Pair<Double, Double>>, b: List<Pair<Double, Double>>, dx: Double = 0.0, dy: Double = 0.0): Double {
        if (a.size != b.size) return Double.POSITIVE_INFINITY
        var m = 0.0
        for (k in a.indices) {
            val d = hypot(a[k].first - (b[k].first + dx), a[k].second - (b[k].second + dy))
            if (d > m) m = d
        }
        return m
    }

    /**
     * [current] の各ポリラインを [original] と幾何で 1 対 1 に突き合わせ、対応が付いたものだけ元の開閉フラグ(+34、0=閉・1=開)を写す。
     * 1. 完全一致: 頂点数が同じで、全頂点の距離が [tolerance] 以下。
     * 2. 平行移動一致: 1 で残った未一致ポリライン同士で、頂点数が同じかつ全頂点が同じ平行移動 (dx, dy) で [tolerance] 以内に重なり、
     *    その同じ (dx, dy) を共有する未一致ポリラインが 2 本以上ある時だけ採用する(方位記号の一括移動など。単独の偶然一致は採らない)。
     */
    fun planPolylines(
        current: List<Polyline>,
        original: List<Polyline>,
        tolerance: Double = POLYLINE_VERTEX_TOLERANCE,
    ): List<PolylineRow> {
        val pool = original.withIndex().groupBy { it.value.vertices.size }
        val assigned = arrayOfNulls<Polyline>(current.size)
        val byShift = BooleanArray(current.size)
        val usedC = HashSet<Int>()
        val usedO = HashSet<Int>()
        for ((n, idx) in current.withIndex().groupBy { it.value.vertices.size }) {
            val cands = pool[n] ?: continue
            val pairs = mutableListOf<Triple<Int, IndexedValue<Polyline>, Double>>()
            for (c in idx) for (o in cands) {
                val d = maxVertexDist(c.value.vertices, o.value.vertices)
                if (d <= tolerance) pairs += Triple(c.index, o, d)
            }
            pairs.sortBy { it.third }
            for ((ci, o, _) in pairs) {
                if (ci in usedC || o.index in usedO) continue
                usedC += ci; usedO += o.index; assigned[ci] = o.value
            }
        }
        // 残った未一致ポリライン同士で平行移動 (dx, dy) の候補を集める
        data class ShiftCand(val ci: Int, val o: IndexedValue<Polyline>, val dx: Double, val dy: Double, val err: Double)
        val shiftCands = mutableListOf<ShiftCand>()
        for (c in current.withIndex()) {
            if (c.index in usedC || c.value.vertices.isEmpty()) continue
            val cands = pool[c.value.vertices.size] ?: continue
            for (o in cands) {
                if (o.index in usedO) continue
                val dx = c.value.vertices.indices.sumOf { k -> c.value.vertices[k].first - o.value.vertices[k].first } / c.value.vertices.size
                val dy = c.value.vertices.indices.sumOf { k -> c.value.vertices[k].second - o.value.vertices[k].second } / c.value.vertices.size
                val err = maxVertexDist(c.value.vertices, o.value.vertices, dx, dy)
                if (err <= tolerance) shiftCands += ShiftCand(c.index, o, dx, dy, err)
            }
        }
        // 同じ平行移動 (dx, dy) を [tolerance] 以内で共有するグループに分け、2 本以上対応付くものだけ採用する
        val remaining = shiftCands.sortedBy { it.err }.toMutableList()
        while (remaining.isNotEmpty()) {
            val seed = remaining.first()
            val group = remaining.filter { hypot(it.dx - seed.dx, it.dy - seed.dy) <= tolerance }
            remaining.removeAll(group.toSet())
            val groupC = HashSet<Int>(); val groupO = HashSet<Int>()
            val chosen = mutableListOf<ShiftCand>()
            for (sc in group) {
                if (sc.ci in usedC || sc.o.index in usedO || sc.ci in groupC || sc.o.index in groupO) continue
                groupC += sc.ci; groupO += sc.o.index; chosen += sc
            }
            if (chosen.size >= 2) {
                for (sc in chosen) {
                    usedC += sc.ci; usedO += sc.o.index
                    assigned[sc.ci] = sc.o.value; byShift[sc.ci] = true
                }
            }
        }
        return current.mapIndexed { i, c ->
            val o = assigned[i]
            if (o != null) PolylineRow(c.vertices.size, c.openFlag, o.openFlag, matched = true, byShift = byShift[i])
            else PolylineRow(c.vertices.size, c.openFlag, c.openFlag, matched = false, byShift = false)
        }
    }

    /** 旧 AICAD の SFC が持っていた字の幅の推定値(文字高に対する比)。CADWe'll がこれを tfv に保存した */
    const val DEGRADED_RATIO = 1.0607

    /** 劣化した文字の印: 字の幅が文字高の [DEGRADED_RATIO] 倍(±0.5%)で、間隔が 0 */
    fun degraded(t: Text) = t.height > 0.0 && abs(t.width / t.height - DEGRADED_RATIO) <= 0.005 && abs(t.spacing) <= 1e-9

    /** 向きを戻す時に、元の文字を探す範囲(文字高の何倍まで離れていてよいか) */
    const val DIRECTION_REACH = 12.0

    private fun alignPos(d: ByteArray, p: Int, len: Int): Int {
        val end = p + len
        var i = p
        while (i <= end - FONT_MS_GOTHIC.size) { if (FONT_MS_GOTHIC.indices.all { d[i + it] == FONT_MS_GOTHIC[it] }) return i - 1; i++ }
        error("文字レコードに書体名が無い")
    }

    /** 図面の文字を、ファイルの中の並び順で */
    fun texts(bytes: ByteArray): List<Text> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<Text>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEach
            for (x in inner) {
                if (x.tag != 3) continue
                val (p, len) = textBody(x.data) ?: continue
                readText(x.data, p, len)?.let { out += it }
            }
        } }
        return out
    }

    /** 突き合わせの鍵: 旧 AICAD が置き換えた文字(Ⅱ→2、半角カナ→全角 など)と前後の空白の違いを吸収する */
    fun key(s: String) = DenshiTextChars.normalize(s).filterNot { it == ' ' || it == '　' }

    private fun r6(v: Double) = Math.round(v * 1e6) / 1e6

    /**
     * [current] の各文字の字の幅・間隔を決める。
     * 1. 元の図面に同じ文字列(鍵が同じ)・同じ向きの文字があれば、いちばん近い位置のものを 1 対 1 で当て、
     *    「字の幅/文字高」「間隔/文字高」の比を今の文字高に掛ける(文字高が基準値に寄せられていても比は保つ)。
     * 2. 無ければ、対応が付いた文字のうち同じ文字高で最も多い比を当てる。
     * 3. それも無ければ変えない。
     */
    fun plan(current: List<Text>, original: List<Text>): List<Row> {
        val pool = original.withIndex().groupBy { key(it.value.text) to it.value.vertical }.mapValues { it.value.toMutableList() }
        val assigned = arrayOfNulls<Text>(current.size)
        // 候補の少ない鍵から、近い順に 1 対 1 で当てる
        for ((k, idx) in current.withIndex().groupBy { key(it.value.text) to it.value.vertical }) {
            val cands = pool[k] ?: continue
            val pairs = idx.flatMap { c -> cands.map { o -> Triple(c.index, o, hypot(c.value.x - o.value.x, c.value.y - o.value.y)) } }.sortedBy { it.third }
            val usedC = HashSet<Int>(); val usedO = HashSet<Int>()
            for ((ci, o, _) in pairs) {
                if (ci in usedC || o.index in usedO) continue
                usedC += ci; usedO += o.index; assigned[ci] = o.value
            }
            // 元の図面より数が多い時(同じ文字を足した)は、同じ鍵の元の文字の比をそのまま使う
            for (c in idx) if (assigned[c.index] == null) assigned[c.index] = cands.minByOrNull { hypot(c.value.x - it.value.x, c.value.y - it.value.y) }?.value
        }
        // 向きが元と違う文字(縦書きが SFC 経由で横書きになった): 同じ文字列・同じ文字高で、向きだけ違う元の文字が
        // 近く([DIRECTION_REACH] × 文字高 以内)にあれば、それを当てて向きごと戻す。
        val redirect = arrayOfNulls<Text>(current.size)
        val usedOriginal = HashSet<Int>()
        current.forEachIndexed { i, c ->
            if (assigned[i] != null) return@forEachIndexed
            val o = pool[key(c.text) to !c.vertical]?.filter { it.index !in usedOriginal && abs(it.value.height - c.height) <= 1e-6 * maxOf(1.0, c.height) &&
                hypot(c.x - it.value.x, c.y - it.value.y) <= DIRECTION_REACH * c.height }?.minByOrNull { hypot(c.x - it.value.x, c.y - it.value.y) } ?: return@forEachIndexed
            usedOriginal += o.index; assigned[i] = o.value; redirect[i] = o.value
        }
        fun ratios(c: Text, o: Text) = (o.width / o.height) to (o.spacing / o.height)
        val byHeight = HashMap<Double, MutableMap<Pair<Double, Double>, Int>>()
        current.forEachIndexed { i, c ->
            val o = assigned[i] ?: return@forEachIndexed
            if (o.height <= 0.0 || c.vertical || redirect[i] != null) return@forEachIndexed
            val (rw, rs) = ratios(c, o)
            byHeight.getOrPut(r6(c.height)) { HashMap() }.merge(r6(rw) to r6(rs), 1, Int::plus)
        }
        return current.mapIndexed { i, c ->
            val o = assigned[i]
            if (o != null && o.height > 0.0) {
                val (rw, rs) = ratios(c, o)
                Row(c.text, c.height, c.width, c.spacing, rw * c.height, rs * c.height, "matched", redirect[i])
            } else {
                // 元の図面に無い文字は、劣化の印(字の幅が文字高の DEGRADED_RATIO 倍・間隔 0)がある時だけ直す。
                // 劣化の後で足した文字(「完成図面」など)は書いた人の様式のまま残す。直すと字の幅が文字の枠を越え、
                // CADWe'll が折り返す(2026-11-14 に第1号の「完成図面」を 3500 → 4025 にして折り返させた)。
                val best = if (c.vertical || !degraded(c)) null else byHeight[r6(c.height)]?.maxByOrNull { it.value }?.key
                if (best != null) Row(c.text, c.height, c.width, c.spacing, best.first * c.height, best.second * c.height, "ratio")
                else Row(c.text, c.height, c.width, c.spacing, c.width, c.spacing, "kept")
            }
        }
    }

    /** [current] の字の幅・間隔およびポリラインの開閉フラグを [original] に合わせて書き換えた tfv と、文字・ポリラインごとの結果 */
    fun restyle(current: ByteArray, original: ByteArray): Result {
        val rows = plan(texts(current), texts(original))
        val polyRows = planPolylines(polylines(current), polylines(original))
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        var n = 0
        var pn = 0
        val sections = c.sections.map { s -> s?.map { ch ->
            if (!ch.compressed) return@map ch
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@map ch
            var changed: MutableList<TfvContainer.Chunk>? = null
            inner.forEachIndexed { j, x ->
                if (x.tag != 3) return@forEachIndexed
                val tb = textBody(x.data)
                if (tb != null && readText(x.data, tb.first, tb.second) != null) {
                    val (p, len) = tb
                    val row = rows[n++]
                    if (!row.changed) return@forEachIndexed
                    val nd = x.data.copyOf().also { putF64(it, p + 48, row.newWidth); putF64(it, p + 56, row.newSpacing) }
                    row.direction?.let { o -> // 位置・縦書きの印・配置コードを元の文字から写す
                        putF64(nd, p + 16, o.x); putF64(nd, p + 24, o.y)
                        nd[p + 74] = ((nd[p + 74].toInt() and 1.inv()) or (if (o.vertical) 1 else 0)).toByte()
                        nd[alignPos(nd, p, len)] = o.align.toByte()
                    }
                    (changed ?: inner.toMutableList().also { changed = it })[j] = TfvContainer.Chunk(x.tag, x.section, nd)
                    return@forEachIndexed
                }
                val pb = polyBody(x.data)
                if (pb != null && readPoly(x.data, pb.first, pb.second) != null) {
                    val (p, _) = pb
                    val row = polyRows[pn++]
                    if (!row.changed) return@forEachIndexed
                    val nd = x.data.copyOf().also { putI32(it, p + 20, row.newOpenFlag) }
                    (changed ?: inner.toMutableList().also { changed = it })[j] = TfvContainer.Chunk(x.tag, x.section, nd)
                }
            }
            changed?.let { ch.withPayload(TfvContainer.joinChunks(it)) } ?: ch
        } }
        check(n == rows.size) { "文字の数が合わない: 書き換え $n / 計画 ${rows.size}" }
        check(pn == polyRows.size) { "ポリラインの数が合わない: 書き換え $pn / 計画 ${polyRows.size}" }
        val anyChanged = rows.any { it.changed } || polyRows.any { it.changed }
        return Result(if (!anyChanged) current else TfvContainer(c.header, sections).write(), rows, polyRows)
    }

    fun tsv(rows: List<Row>) = buildString {
        append("how\ttext\theight\told_width\told_spacing\tnew_width\tnew_spacing\n")
        for (r in rows) append("${r.how}\t${r.text}\t${r.height}\t${r.oldWidth}\t${r.oldSpacing}\t${r.newWidth}\t${r.newSpacing}\n")
    }
}
