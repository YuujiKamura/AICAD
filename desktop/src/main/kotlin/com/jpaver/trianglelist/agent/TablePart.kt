package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfText
import java.nio.charset.Charset

/**
 * 表の部品 (2026-12-19)。区画線数量図の内訳表を、セルの意味（列名・行）で置き、並べ替え・書き換えを
 * 座標を打ち直さずにできるようにする。
 *
 * なぜ: 43 秋津町秋田の数量図で、列幅を手で配って見出しが折れる・字が罫線に触る・並び順を変えるたびに
 * 全部を書き直す、を何度もやった。列幅は字の幅から決め、収まらない時だけ折り返す。
 *
 * 書き方 (part <layer> table k=v ...):
 *   cols="No.|線種|規格|数量(m)::r|単価番号:19:r"   列名[:幅mm][:r=右寄せ]。幅を省くと中身の最長に合わせる
 *   rows="1|外側線|実線 W=15cm|41.30|701;2|中央線|..."   行は ; か改行、セルは |
 *   x=左端 y=上端 h=字高(3.0) px=左右の余白(1.0) py=上下の余白(1.5) sort=列名か列番号(1始まり)
 * 字の幅は [TextOverlap.box] と同じ見積り（MS932 のバイト数 × 字高 × 0.5 × 字送り）。
 */
object TablePart {
    data class Col(val name: String, val width: Double?, val right: Boolean)
    data class Built(val entities: List<Any>, val widths: List<Double>, val wrapped: List<String>, val height: Double)

    private val MS932: Charset = Charset.forName("MS932")
    /** 行頭に来てはいけない字 */
    private const val NO_HEAD = "）)」』】〕、。，．,.・ー々ぁぃぅぇぉっゃゅょァィゥェォッャュョ"

    fun textWidth(s: String, h: Double, advance: Double = 1.0): Double = s.toByteArray(MS932).size * h * 0.5 * advance

    fun parseCols(spec: String): List<Col> = spec.split("|").map { c ->
        val p = c.split(":")
        Col(p[0], p.getOrNull(1)?.takeIf { it.isNotBlank() }?.toDouble(), p.getOrNull(2) == "r")
    }

    fun parseRows(spec: String): List<List<String>> =
        spec.split(Regex("[;\\n]")).filter { it.isNotBlank() }.map { it.split("|").map(String::trim) }

    /** 列名か 1 始まりの列番号で並べ替える。数として読めるなら数の順、同じ値は元の順を保つ。 */
    fun sortRows(rows: List<List<String>>, cols: List<Col>, key: String?): List<List<String>> {
        if (key.isNullOrBlank()) return rows
        val i = key.toIntOrNull()?.minus(1) ?: cols.indexOfFirst { it.name == key }
        require(i in cols.indices) { "sort の列が無い: $key" }
        return rows.sortedWith(compareBy<List<String>>({ it.getOrNull(i)?.toDoubleOrNull() ?: Double.MAX_VALUE }, { it.getOrNull(i) ?: "" }))
    }

    /** maxW に収まるよう字単位で折り返す。行頭禁則の字は前の行の最後の字と一緒に次の行へ送る。 */
    fun wrap(s: String, maxW: Double, h: Double, advance: Double = 1.0): List<String> {
        if (textWidth(s, h, advance) <= maxW) return listOf(s)
        val lines = mutableListOf<StringBuilder>(StringBuilder())
        for (ch in s) {
            val cur = lines.last()
            if (cur.isNotEmpty() && textWidth(cur.toString() + ch, h, advance) > maxW) {
                if (ch in NO_HEAD && cur.length > 1) {
                    // 行頭に置けない字は、前の行の最後の 1 字と一緒に次の行へ送る（前の行を枠の外へ伸ばさない）
                    val last = cur.last(); cur.setLength(cur.length - 1)
                    lines += StringBuilder().append(last)
                } else lines += StringBuilder()
            }
            lines.last().append(ch)
        }
        return lines.map { it.toString() }.filter { it.isNotEmpty() }
    }

    fun build(
        x: Double, top: Double, cols: List<Col>, rows: List<List<String>>, h: Double = 3.0,
        px: Double = 1.0, py: Double = 1.5, lineGap: Double = 0.4, color: Int = 7, layer: String = "0",
        advance: Double = 1.0
    ): Built {
        val all = listOf(cols.map { it.name }) + rows
        val widths = cols.mapIndexed { i, c ->
            c.width ?: (all.maxOf { r -> textWidth(r.getOrElse(i) { "" }, h, advance) } + 2 * px)
        }
        val xs = widths.runningFold(x) { acc, w -> acc + w }
        val lh = h * (1 + lineGap)
        val ents = mutableListOf<Any>()
        val wrapped = mutableListOf<String>()
        var y = top
        val rowTops = mutableListOf(top)
        for (r in all) {
            val cells = cols.indices.map { i -> wrap(r.getOrElse(i) { "" }, widths[i] - 2 * px, h, advance) }
            cols.indices.forEach { i -> if (cells[i].size > 1) wrapped += r.getOrElse(i) { "" } }
            val n = cells.maxOf { it.size }.coerceAtLeast(1)
            val rh = n * lh - (lh - h) + 2 * py
            cells.forEachIndexed { i, lines ->
                lines.forEachIndexed { k, s ->
                    val base = y - py - h - k * lh
                    val right = cols[i].right && r !== all[0]
                    ents += DxfText(if (right) xs[i + 1] - px else xs[i] + px, base, s, h, 0.0, color,
                        alignH = if (right) 2 else 0, alignV = 0, layer = layer)
                }
            }
            y -= rh
            rowTops += y
        }
        rowTops.forEach { yy -> ents += DxfLine(x, yy, xs.last(), yy, color, layer) }
        xs.forEach { xx -> ents += DxfLine(xx, top, xx, y, color, layer) }
        return Built(ents, widths, wrapped, top - y)
    }

    /** part コマンドの引数から作る。 */
    fun fromArgs(a: Map<String, String>, layer: String): List<Any> {
        val cols = parseCols(requireNotNull(a["cols"]) { "table には cols=\"列名|列名:幅|列名::r\" が要る" })
        val rows = sortRows(parseRows(a["rows"] ?: ""), cols, a["sort"])
        fun d(k: String, def: Double) = a[k]?.toDoubleOrNull() ?: def
        return build(d("x", 0.0), d("y", 0.0), cols, rows, d("h", 3.0), d("px", 1.0), d("py", 1.5),
            color = a["color"]?.toIntOrNull() ?: 7, layer = layer).entities
    }
}
