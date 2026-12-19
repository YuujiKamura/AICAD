package com.jpaver.trianglelist.agent

/**
 * エージェント作図機構 (2026-08-29)
 *
 * 複数のエージェントが CAD Viewer 上で同時に作図するための機構。
 *
 * 設計の要点:
 *  - **1 エージェント = 1 レイヤ**。書き込みは自分のレイヤに限定される。
 *    peer 同士がお互いの成果物を壊す事故を、構造で防ぐ (共有 mutable state を持たない)。
 *  - エージェントは生の線分ではなく **部品 (part)** を置く。
 *    コーン間隔・テーパー角などの基準値は部品側に埋め込む。
 *    エージェントは「どこに何を置くか」だけを決める = 判断の層と作図の層を分離する。
 *  - 部品単位なので後から検査 (DRC) が書ける。
 *
 * 単位はモデル空間 = 紙面 mm (A3 420x297, 1:1) を想定。
 */
import com.jpaver.trianglelist.cadview.PaperStroke
import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfHatch
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** エージェントが書き込んだ図形を、レイヤ名をキーに保持する。 */
object AgentLayers {
    private val store = LinkedHashMap<String, MutableList<Any>>()
    private val owners = LinkedHashMap<String, String>()

    @Synchronized
    fun claim(layer: String, agent: String): Boolean {
        val cur = owners[layer]
        if (cur != null && cur != agent) return false
        owners[layer] = agent
        return true
    }

    @Synchronized
    fun add(layer: String, ents: List<Any>) {
        store.getOrPut(layer) { mutableListOf() }.addAll(ents)
    }

    @Synchronized
    fun clear(layer: String) { store.remove(layer) }

    @Synchronized
    fun clearAll() { store.clear(); owners.clear() }

    @Synchronized
    fun listing(): String =
        if (store.isEmpty()) "(empty)"
        else store.entries.joinToString("; ") { (k, v) ->
            "$k owner=${owners[k] ?: "-"} n=${v.size}"
        }

    /** ベースの解析結果に、全エージェントレイヤを重ねた結果を返す。 */
    @Synchronized
    fun merge(base: DxfParseResult?): DxfParseResult {
        val b = base ?: DxfParseResult()
        val all = store.values.flatten()
        return b.copy(
            lines = b.lines + all.filterIsInstance<DxfLine>(),
            circles = b.circles + all.filterIsInstance<DxfCircle>(),
            lwPolylines = b.lwPolylines + all.filterIsInstance<DxfLwPolyline>(),
            texts = b.texts + all.filterIsInstance<DxfText>(),
            hatches = b.hatches + all.filterIsInstance<DxfHatch>()
        )
    }

    @Synchronized
    fun isEmpty(): Boolean = store.isEmpty()

    /** 全レイヤの図形を (レイヤ名, 図形) の平坦な列として返す。index が編集の識別子になる。 */
    @Synchronized
    fun flat(): List<Pair<String, Any>> =
        store.entries.flatMap { (lay, list) -> list.map { lay to it } }

    /** flat() の index で図形を差し替える。 */
    @Synchronized
    fun replaceAt(index: Int, f: (Any) -> Any) {
        var i = 0
        for ((_, list) in store) {
            if (index < i + list.size) { list[index - i] = f(list[index - i]); return }
            i += list.size
        }
    }

    /** flat() の index で図形を削除する。 */
    @Synchronized
    fun deleteAt(index: Int) {
        var i = 0
        for ((_, list) in store) {
            if (index < i + list.size) { list.removeAt(index - i); return }
            i += list.size
        }
    }
}

/** `k=v k=v` 形式の引数をパースする。値に空白を含めたい場合は `k="a b"`。 */
fun parseArgs(s: String): Map<String, String> {
    val m = LinkedHashMap<String, String>()
    var i = 0
    while (i < s.length) {
        while (i < s.length && s[i] == ' ') i++
        val eq = s.indexOf('=', i); if (eq < 0) break
        val key = s.substring(i, eq).trim()
        var j = eq + 1
        val v: String
        if (j < s.length && s[j] == '"') {
            val end = s.indexOf('"', j + 1)
            v = if (end < 0) s.substring(j + 1) else s.substring(j + 1, end)
            j = if (end < 0) s.length else end + 1
        } else {
            var end = s.indexOf(' ', j); if (end < 0) end = s.length
            v = s.substring(j, end); j = end
        }
        m[key] = v; i = j
    }
    return m
}

private fun Map<String, String>.d(k: String, def: Double = 0.0) =
    this[k]?.toDoubleOrNull() ?: def
private fun Map<String, String>.i(k: String, def: Int) =
    this[k]?.toIntOrNull() ?: def

/** 部品を生成する。未知の kind は null を返す。 */
object Parts {
    /** 保安施設設置基準(案) 標準図の値。部品側に基準を埋め込む。 */
    const val CONE_PITCH_MIN_M = 3.0
    const val CONE_PITCH_MAX_M = 5.0
    const val TAPER_ANGLE_MIN_DEG = 15.0
    const val TAPER_ANGLE_MAX_DEG = 30.0

    fun build(kind: String, a: Map<String, String>, layer: String): List<Any>? = when (kind) {
        // w = SXF 線幅番号(1..9 = 0.13〜2.0mm)。0 = 指定なし
        "line" -> listOf(DxfLine(a.d("x1"), a.d("y1"), a.d("x2"), a.d("y2"), a.i("color", 7), layer, lineWidth = a.i("w", 0)))
        "rect" -> {
            val x = a.d("x"); val y = a.d("y"); val w = a.d("w"); val h = a.d("h")
            listOf(DxfLwPolyline(listOf(x to y, x + w to y, x + w to y + h, x to y + h), true, a.i("color", 7), layer))
        }
        "text" -> listOf(DxfText(a.d("x"), a.d("y"), a["t"] ?: "", a.d("h", 3.5), a.d("rot"), a.i("color", 7), layer = layer))
        // 表。セルの意味（列名・行）で置き、幅は字から決める（TablePart.kt）
        "table" -> TablePart.fromArgs(a, layer)
        "circle" -> listOf(DxfCircle(a.d("x"), a.d("y"), a.d("r", 2.0), a.i("color", 7), layer, lineWidth = a.i("w", 0)))
        // --- 保安施設の部品 ---
        "cone_line" -> {
            // x1,y1 -> x2,y2 を n 個のコーンで埋める。n 未指定なら pitch(紙mm) から求める。
            val x1 = a.d("x1"); val y1 = a.d("y1"); val x2 = a.d("x2"); val y2 = a.d("y2")
            val len = Math.hypot(x2 - x1, y2 - y1)
            val n = a["n"]?.toIntOrNull() ?: maxOf(2, (len / a.d("pitch", 7.0)).toInt() + 1)
            // n=1 は「その位置に1個だけ」の意味 (凡例など)。t の除算で 0 割りにならないよう分岐する。
            val out = mutableListOf<Any>()
            for (k in 0 until n) {
                val t = if (n == 1) 0.0 else k.toDouble() / (n - 1)
                val cx = x1 + (x2 - x1) * t; val cy = y1 + (y2 - y1) * t
                out += DxfLwPolyline(
                    listOf(cx - 1.0 to cy - 1.0, cx + 1.0 to cy - 1.0, cx to cy + 1.4),
                    true, a.i("color", 7), layer)
            }
            out
        }
        "island" -> {
            // 島（規制で囲う範囲）。pts="x,y x,y x,y ..." の閉じた多角形。3点未満は作らない。
            val pts = (a["pts"] ?: "").trim().split(Regex("[\\s;]+")).filter { it.isNotBlank() }.mapNotNull { p ->
                val xy = p.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                if (xy.size == 2) xy[0] to xy[1] else null
            }
            require(pts.size >= 3) { "island は3点以上: pts=\"x,y x,y x,y\"" }
            listOf(DxfLwPolyline(pts, true, a.i("color", 1), layer, lineWidth = a.i("w", 0)))
        }
        "guard" -> {
            // 交通誘導警備員。kind=A(検定合格者)/B。r = 円の半径(既定 2.2)。字は円に合わせて縮む
            val x = a.d("x"); val y = a.d("y"); val k = a["k"] ?: "B"
            val r = a.d("r", 2.2); require(r > 0) { "guard の r は正: r=$r" }
            val f = r / 2.2
            listOf(
                DxfCircle(x, y, r, a.i("color", 5), layer, lineWidth = a.i("w", 0)),
                DxfText(x - 0.9 * f, y - 1.2 * f, k, 2.5 * f, 0.0, a.i("color", 5), layer = layer)
            )
        }
        "sign" -> {
            // 標識・表示板。id は基準の記号番号 (①〜⑲)。
            val x = a.d("x"); val y = a.d("y"); val w = a.d("w", 14.0); val h = a.d("h", 8.0)
            val out = mutableListOf<Any>(
                DxfLwPolyline(listOf(x to y, x + w to y, x + w to y + h, x to y + h), true, a.i("color", 7), layer),
                DxfLine(x + w / 2, y, x + w / 2, y - 4.0, a.i("color", 7), layer)
            )
            (a["t"] ?: "").split("|").forEachIndexed { idx, ln ->
                out += DxfText(x + 1.0, y + h - 3.0 - idx * 3.0, ln, 2.5, 0.0, a.i("color", 7), layer = layer)
            }
            out
        }
        "dim" -> {
            // 寸法線 (水平)
            val x1 = a.d("x1"); val x2 = a.d("x2"); val y = a.d("y")
            val c = a.i("color", 7)
            listOf(
                DxfLine(x1, y, x2, y, c, layer),
                DxfLine(x1, y - 1.5, x1, y + 1.5, c, layer),
                DxfLine(x2, y - 1.5, x2, y + 1.5, c, layer),
                DxfText((x1 + x2) / 2 - (a["t"] ?: "").length * 0.9, y + 1.2, a["t"] ?: "", 3.5, 0.0, c, layer = layer)
            )
        }
        "frame" -> {
            // A3 図郭
            val m = a.d("m", 10.0); val w = a.d("w", 420.0); val h = a.d("h", 297.0)
            listOf(DxfLwPolyline(listOf(m to m, w - m to m, w - m to h - m, m to h - m), true, a.i("color", 7), layer))
        }
        "label_box" -> {
            // 白抜き背景 (0xFFFFFF SOLID HATCH) + 枠線 + 回転・アライメント対応テキスト
            buildLabelBox(
                text = a["t"] ?: "",
                x = a.d("x"),
                y = a.d("y"),
                height = a.d("h", 1.25),
                rotationDeg = a.d("rot", 0.0),
                align = a["align"] ?: "center",
                padX = a.d("pad_x", 0.45),
                padY = a.d("pad_y", 0.30),
                color = a.i("color", 7),
                border = a.i("border", 1) != 0,
                layer = layer,
            )
        }
        "station_callout" -> {
            // 測点横断線 + 引出線 (du!=0 で前後逃がし膝折れ) + 横断線方向揃えの白抜きラベル
            val x1 = a.d("x1"); val y1 = a.d("y1")
            val x2 = a.d("x2"); val y2 = a.d("y2")
            val dx = x2 - x1; val dy = y2 - y1
            val len = hypot(dx, dy)
            require(len > 1e-9) { "station_callout の2点は異なる座標が必要" }
            val nx = dx / len; val ny = dy / len
            // 路線軸方向ベクトル (横断線の右側向き)
            val ux = ny; val uy = -nx
            val dn = a.d("dn", 2.2)
            val du = a.d("du", 0.0)
            val c = a.i("color", 7)
            val h = a.d("h", 1.25)
            val rot = a["rot"]?.toDoubleOrNull() ?: normalizeReadableDeg(atan2(-ny, -nx) * 180.0 / PI)
            val lx = x2 + ux * du + nx * dn
            val ly = y2 + uy * du + ny * dn
            val out = mutableListOf<Any>(DxfLine(x1, y1, x2, y2, c, layer))
            if (kotlin.math.abs(du) > 1e-6) {
                val kneeDist = kotlin.math.min(0.9, dn * 0.5)
                out += DxfLwPolyline(
                    listOf(x2 to y2, (x2 + nx * kneeDist) to (y2 + ny * kneeDist), lx to ly),
                    false, c, layer
                )
            } else {
                out += DxfLine(x2, y2, lx, ly, c, layer)
            }
            out.addAll(buildLabelBox(
                text = a["t"] ?: "",
                x = lx, y = ly,
                height = h,
                rotationDeg = rot,
                align = a["align"] ?: "right",
                color = c,
                border = a.i("border", 1) != 0,
                layer = layer,
            ))
            out
        }
        "span_dim" -> {
            // 任意角度2点間の延長旗揚げ: 法線方向 off (side=+1/-1) に引出線・寸法線・45度ティック・白抜きラベル
            val x1 = a.d("x1"); val y1 = a.d("y1")
            val x2 = a.d("x2"); val y2 = a.d("y2")
            val dx = x2 - x1; val dy = y2 - y1
            val len = hypot(dx, dy)
            require(len > 1e-9) { "span_dim の2点は異なる座標が必要" }
            val ux = dx / len; val uy = dy / len
            val side = if (a.d("side", 1.0) >= 0.0) 1.0 else -1.0
            val nx = -uy * side; val ny = ux * side
            val off = a.d("off", 5.0)
            val extOver = a.d("over", 0.7)
            val tick = a.d("tick", 0.45)
            val c = a.i("color", 7)
            val h = a.d("h", 1.25)
            val perp = a.i("perp", 1) != 0
            val d1x = x1 + nx * off; val d1y = y1 + ny * off
            val d2x = x2 + nx * off; val d2y = y2 + ny * off
            val out = mutableListOf<Any>(
                DxfLine(x1, y1, d1x + nx * extOver, d1y + ny * extOver, c, layer),
                DxfLine(x2, y2, d2x + nx * extOver, d2y + ny * extOver, c, layer),
                DxfLine(d1x, d1y, d2x, d2y, c, layer),
                DxfLine(d1x - tick, d1y - tick, d1x + tick, d1y + tick, c, layer),
                DxfLine(d2x - tick, d2y - tick, d2x + tick, d2y + tick, c, layer),
            )
            val mx = 0.5 * (d1x + d2x); val my = 0.5 * (d1y + d2y)
            val gap = a.d("gap", 1.4)
            val lx = mx + nx * gap; val ly = my + ny * gap
            val rot = if (perp) normalizeReadableDeg(atan2(ny, nx) * 180.0 / PI)
                else normalizeReadableDeg(atan2(uy, ux) * 180.0 / PI)
            val align = a["align"] ?: if (perp) "left" else "center"
            if (gap > 0.3) out += DxfLine(mx, my, lx, ly, c, layer)
            out.addAll(buildLabelBox(
                text = a["t"] ?: "",
                x = lx, y = ly,
                height = h,
                rotationDeg = rot,
                align = align,
                color = c,
                border = a.i("border", 1) != 0,
                layer = layer,
            ))
            out
        }
        else -> null
    }

    private fun normalizeReadableDeg(deg: Double): Double {
        var d = ((deg % 360.0) + 360.0) % 360.0
        if (d > 180.0) d -= 360.0
        if (d > 90.0) d -= 180.0
        if (d < -90.0) d += 180.0
        return d
    }

    private fun textBoxWidth(txt: String, h: Double): Double =
        txt.sumOf { ch -> (if (ch.code > 127) 1.32 else 0.67) * h } * 1.08

    fun buildLabelBox(
        text: String,
        x: Double,
        y: Double,
        height: Double = 1.25,
        rotationDeg: Double = 0.0,
        align: String = "center",
        padX: Double = 0.45,
        padY: Double = 0.30,
        color: Int = 7,
        bgColor: Int = 51,
        bgTrueColor: Int = 0xFFFFDC,
        border: Boolean = true,
        layer: String = "0",
    ): List<Any> {
        val tw = textBoxWidth(text, height)
        val (lx0, lx1, textOffX) = when (align.lowercase()) {
            "right" -> Triple(-tw - padX, padX, -tw)
            "left" -> Triple(-padX, tw + padX, 0.0)
            else -> Triple(-tw / 2.0 - padX, tw / 2.0 + padX, -tw / 2.0)
        }
        val ly0 = -height / 2.0 - padY
        val ly1 = height / 2.0 + padY
        val rad = rotationDeg * PI / 180.0
        val ca = cos(rad); val sa = sin(rad)
        val rect = listOf(lx0 to ly0, lx1 to ly0, lx1 to ly1, lx0 to ly1).map { (dx, dy) ->
            (x + dx * ca - dy * sa) to (y + dx * sa + dy * ca)
        }
        val out = mutableListOf<Any>(
            DxfHatch(vertices = rect, color = bgColor, layer = layer, trueColor = bgTrueColor, solid = true)
        )
        if (border) out += DxfLwPolyline(rect, true, color, layer)
        // 全 CAD 互換のため LEFT(alignH=0, alignV=0) の左下座標を計算して配置
        val tx = x + textOffX * ca - (-height * 0.42) * sa
        val ty = y + textOffX * sa + (-height * 0.42) * ca
        out += DxfText(x = tx, y = ty, text = text, height = height, rotation = rotationDeg, color = color, alignH = 0, alignV = 0, layer = layer)
        return out
    }

    val kinds = listOf(
        "line", "rect", "text", "circle", "cone_line", "island", "guard", "sign", "dim", "frame",
        "label_box", "station_callout", "span_dim", "table"
    )
}

/**
 * DxfParseResult を DXF テキストへ書き出す (最小構成)。
 * 呼び出し側は MS932 で書く (trianglelist の従来出力に合わせる)。
 * viewer 側は 2026-08-30 から UTF-8/MS932 を自動判定して読むので、他社 CAD が
 * UTF-8 (DXF R2007 以降) で保存し直したファイルも開ける。
 */
fun exportDxf(r: DxfParseResult): String {
    val sb = StringBuilder()
    fun g(code: Int, v: Any) { sb.append(code).append('\n').append(v).append('\n') }
    // LWPOLYLINE は R2000 以降の図形。版を書かないと R12 扱いになり、ezdxf などは
    // LWPOLYLINE を断るかレイヤ名を落とす。版を AC1015 と書き、各図形に 100 の印をつける。
    g(0, "SECTION"); g(2, "HEADER")
    g(9, "\$ACADVER"); g(1, "AC1015")
    g(9, "\$INSUNITS"); g(70, 4)
    g(9, "\$DWGCODEPAGE"); g(3, "ANSI_932")
    g(0, "ENDSEC")
    g(0, "SECTION"); g(2, "ENTITIES")
    // 線幅は 370(lineweight、1/100mm)。SXF 線幅番号 0(指定なし)は書かない
    fun head(type: String, layer: String, color: Int, sub: String, width: Int = 0) {
        g(0, type); g(100, "AcDbEntity"); g(8, layer); g(62, color)
        if (width in 1..9) g(370, Math.round(PaperStroke.SXF_WIDTH_MM[width - 1] * 100))
        g(100, sub)
    }
    for (e in r.lines) {
        head("LINE", e.layer, e.color, "AcDbLine", e.lineWidth)
        g(10, e.x1); g(20, e.y1); g(30, 0.0); g(11, e.x2); g(21, e.y2); g(31, 0.0)
    }
    for (e in r.circles) {
        head("CIRCLE", e.layer, e.color, "AcDbCircle", e.lineWidth)
        g(10, e.centerX); g(20, e.centerY); g(30, 0.0); g(40, e.radius)
    }
    for (e in r.lwPolylines) {
        head("LWPOLYLINE", e.layer, e.color, "AcDbPolyline", e.lineWidth)
        g(90, e.vertices.size); g(70, if (e.isClosed) 1 else 0)
        for (v in e.vertices) { g(10, v.first); g(20, v.second) }
    }
    for (e in r.hatches) {
        if (e.vertices.size < 3) continue
        head("HATCH", e.layer, e.color, "AcDbHatch")
        e.trueColor?.let { g(420, it) }
        g(10, 0.0); g(20, 0.0); g(30, 0.0)
        g(210, 0.0); g(220, 0.0); g(230, 1.0)
        g(2, "SOLID"); g(70, 1); g(71, 0)
        g(91, 1); g(92, 2); g(72, 0); g(73, 1); g(93, e.vertices.size)
        for (v in e.vertices) { g(10, v.first); g(20, v.second) }
        g(97, 0); g(75, 0); g(76, 1)
    }
    for (e in r.texts) {
        head("TEXT", e.layer, e.color, "AcDbText")
        g(10, e.x); g(20, e.y); g(30, 0.0); g(40, e.height); g(1, e.text); g(50, e.rotation)
        if (e.alignH != 0) { g(72, e.alignH); g(11, e.x); g(21, e.y); g(31, 0.0) }
        g(100, "AcDbText")
        if (e.alignV != 0) g(73, e.alignV)
    }
    g(0, "ENDSEC"); g(0, "EOF")
    return sb.toString()
}
