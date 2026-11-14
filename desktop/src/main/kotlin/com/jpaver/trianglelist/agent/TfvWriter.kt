package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * 図形(DxfParseResult)を CADWe'll の tfv に書く。AI が作った図面を人が CADWe'll で直せる正本にするため。
 *
 * 公開仕様が無いので、CADWe'll が保存した tfv を**ひな形**にする(2026-11-04 逆解析、cad-denshi-nouhin SKILL.md):
 * - 入れ物・用紙・レイヤ表・サムネイルはひな形のまま。図面の中の図形だけを入れ替える。
 * - 用紙ごとの図面は塊の並び: 用紙の見出し(種類 0x1000 台) のあと、図形ごとに 0002(番号, 種類) 0003(本体) 0005(区切り)。
 * - 本体は `1e 長さ 0f 長さ <図形>` + `1e 00000000`(付加属性なし)。図形の先頭 16 バイトは
 *   種類(4) レイヤ番号(2) 旗(2) 色(4) 線種(2) 線幅(2)、続けて座標(TfvDecoder の読み位置と同じ)。
 * - 分からない旗・欄は、ひな形にある同じ種類の図形から写す。
 * レイヤはひな形にある名前へ振る([layerFor])。ひな形に無いレイヤを作るのは未対応。
 */
object TfvWriter {

    /** fallbacks: tfv の色コードが分からず白で書いた SXF 色など(種類 → 値)。黙って変えない */
    data class Result(val bytes: ByteArray, val written: Map<String, Int>, val skipped: Map<String, Int>, val fallbacks: Map<String, Set<Int>> = emptyMap())

    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)

    private const val T_LINE = 16
    private const val T_HLINE = 24
    private const val T_VLINE = 32
    private const val T_POLY = 56
    private const val T_CIRCLE = 64
    private const val T_ARC = 72
    private const val T_TEXT = 112

    /** 図形の種類(0002 の 2 つ目の値)のうち、入れ替える対象。8 は付随の設定(0004)で、元の図面の中身なので消す */
    private val CONTENT_TYPES = setOf(8, T_LINE, T_HLINE, T_VLINE, T_POLY, T_CIRCLE, T_ARC, T_TEXT)

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int

    /** SXF 色 → tfv の色コード(TfvCodes.COLOUR_TO_SXF の逆)。知らない色は 1(白=紙では黒) */
    internal fun colourCode(sxf: Int): Int = TfvCodes.COLOUR_TO_SXF.entries.firstOrNull { it.value == sxf }?.key ?: 1
    internal fun lineTypeCode(sxf: Int): Int = TfvCodes.LINETYPE_TO_SXF.entries.firstOrNull { it.value == sxf }?.key ?: 0x01
    /** 線幅番号 → tfv。0(指定なし)と 1 は 0x07(ひな形で最も多い 0.13mm の表し方) */
    internal fun widthCode(sxf: Int): Int = when (sxf) { 0, 1 -> 0x07; else -> TfvCodes.WIDTH_TO_SXF.entries.firstOrNull { it.value == sxf }?.key ?: 0x07 }
    internal fun alignCode(h: Int, v: Int): Int = TfvCodes.ALIGN.entries.firstOrNull { it.value == (h to v) }?.key ?: 1

    /** 図形の元レイヤ・色 → ひな形にあるレイヤ名。納品レイヤ(C-TTL / C-TTL-FRAM / C-STR / C-BGD)に畳んでから D- の同名へ */
    internal fun layerFor(src: String, aci: Int, names: Set<String>): String? {
        if (src in names) return src
        val delivered = DenshiLayerMap.fold(DenshiLayerMap.standardLayer(src) ?: "C-BGD", DxfToSfc.aciToSxf(aci))
        return listOf(delivered.replaceFirst("C-", "D-"), delivered, "D-BGD").firstOrNull { it in names }
    }

    /** [keepTemplate]: 試験用。ひな形の図形を消さずに足す */
    fun write(template: ByteArray, src: DxfParseResult, keepTemplate: Boolean = false): Result {
        val c = TfvContainer.read(template) ?: error("template is not a readable tfv")
        val layers = TfvDecoder().layersOf(template)
        val layerId = layers.associate { it.name to it.id }
        val names = layerId.keys

        // ひな形の図面(圧縮塊)を全部読み、図形の見本(種類ごとに付加属性なしの最初の 1 件)と最大番号を取る
        data class Sheet(val si: Int, val ci: Int, val inner: List<TfvContainer.Chunk>)
        val sheets = mutableListOf<Sheet>()
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            if (inner.any { it.tag == 2 } || inner.any { it.tag == 0x1003 }) sheets += Sheet(si, ci, inner)
        } }
        require(sheets.isNotEmpty()) { "template has no drawing sheet" }
        val samples = HashMap<Int, ByteArray>()
        var maxId = 0
        // 見本は図形が最も多い用紙(本図面)から先に取る。別の用紙の文字は枠幅(+56)を持ち、写すと CADWe'll で折り返される
        for (sh in sheets.sortedByDescending { s -> s.inner.count { it.tag == 2 } }) sh.inner.forEachIndexed { j, ch ->
            if (ch.tag == 2 && ch.data.size >= 8) {
                maxId = maxOf(maxId, i32(ch.data, 0))
                val ty = i32(ch.data, 4)
                val next = sh.inner.getOrNull(j + 1)
                if (ty !in samples && next?.tag == 3 && next.data.size > 14 && next.data[0] == 0x1E.toByte()) {
                    val len = i32(next.data, 1)
                    // 付加属性なし(本体の後が 1e 00000000)のものだけ見本にする
                    if (next.data.size == 10 + len + 5 && i32(next.data, 10 + len + 1) == 0) samples[ty] = next.data.copyOfRange(10, 10 + len)
                }
            }
        }
        val main = sheets.maxBy { sh -> sh.inner.count { it.tag == 2 } }
        // 次に使う図形番号: 図形のある区画の先頭の塊(種類 1)の最初の値
        val counter = c.sections[main.si]?.firstOrNull { it.tag == 1 && !it.compressed && it.data.size >= 8 }?.let { i32(it.data, 0) }
            ?: error("template has no next-id counter")
        val sec = main.inner.first { it.tag == 0x1003 }.section

        val written = LinkedHashMap<String, Int>(); val skipped = LinkedHashMap<String, Int>()
        val fallbacks = LinkedHashMap<String, MutableSet<Int>>()
        fun colour(aci: Int): Int { val sxf = DxfToSfc.aciToSxf(aci); if (TfvCodes.COLOUR_TO_SXF.values.none { it == sxf }) fallbacks.getOrPut("colour") { mutableSetOf() } += sxf; return colourCode(sxf) }
        val ents = mutableListOf<TfvContainer.Chunk>()
        var id = maxOf(maxId + 1, counter)
        fun add(kind: String, type: Int, body: ByteArray?) {
            if (body == null) { skipped.merge(kind, 1, Int::plus); return }
            ents += TfvContainer.Chunk(2, sec, le(8).putInt(id++).putInt(type).array())
            val wrap = le(10 + body.size + 5).put(0x1E).putInt(body.size).put(0x0F).putInt(body.size).put(body).put(0x1E).putInt(0)
            ents += TfvContainer.Chunk(3, sec, wrap.array())
            ents += TfvContainer.Chunk(5, sec, ByteArray(0))
            written.merge(kind, 1, Int::plus)
        }
        /** 見本の先頭 16 バイトを写し、レイヤ・色・線種・線幅だけ差し替えて、座標を後ろに付ける */
        fun body(type: Int, layer: String, aci: Int, lt: Int, w: Int, tail: ByteArray): ByteArray? {
            val s = samples[type] ?: return null
            val lid = layerFor(layer, aci, names)?.let { layerId[it] } ?: return null
            val b = le(16 + tail.size).put(s, 0, 16).put(tail).array()
            ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(4, lid.toShort())
                putInt(8, colour(aci))
                putShort(12, lineTypeCode(lt).toShort())
                // 線幅の指定が無い(0)図形は、SFC 変換と同じく納品レイヤの既定の線幅にする
                val w2 = if (w == 0) DenshiLayerMap.widthIndexFor(DenshiLayerMap.fold(DenshiLayerMap.standardLayer(layer) ?: "C-BGD", DxfToSfc.aciToSxf(aci))) else w
                putShort(14, widthCode(w2).toShort())
            }
            return b
        }
        fun dbl(vararg v: Double) = le(8 * v.size).apply { v.forEach { putDouble(it) } }.array()

        for (l in src.lines) {
            val (type, tail) = when {
                l.y1 == l.y2 -> T_HLINE to dbl(l.y1, l.x1, l.x2)
                l.x1 == l.x2 -> T_VLINE to dbl(l.x1, l.y1, l.y2)
                else -> T_LINE to dbl(l.x1, l.y1, l.x2, l.y2)
            }
            add("line", type, body(type, l.layer, l.color, l.lineType, l.lineWidth, tail) ?: body(T_LINE, l.layer, l.color, l.lineType, l.lineWidth, dbl(l.x1, l.y1, l.x2, l.y2)))
        }
        for (ci in src.circles) add("circle", T_CIRCLE, body(T_CIRCLE, ci.layer, ci.color, ci.lineType, ci.lineWidth, dbl(ci.centerX, ci.centerY, ci.radius)))
        for (a in src.arcs) {
            // 始点→終点は反時計回り(TfvDecoder と同じ向き)
            val sa = Math.toRadians(a.startAngle); val ea = Math.toRadians(a.endAngle)
            add("arc", T_ARC, body(T_ARC, a.layer, a.color, a.lineType, a.lineWidth,
                dbl(a.centerX, a.centerY, a.radius, a.centerX + a.radius * Math.cos(sa), a.centerY + a.radius * Math.sin(sa), a.centerX + a.radius * Math.cos(ea), a.centerY + a.radius * Math.sin(ea))))
        }
        for (p in src.lwPolylines) {
            val v = if (p.isClosed && p.vertices.size > 2 && p.vertices.first() != p.vertices.last()) p.vertices + p.vertices.first() else p.vertices
            if (v.size < 2 || v.size > 10000) { skipped.merge("polyline", 1, Int::plus); continue }
            val tail = le(8 + 16 * v.size).putInt(v.size).putInt(if (p.isClosed) 0 else 1).apply { v.forEach { (x, y) -> putDouble(x); putDouble(y) } }.array()
            add("polyline", T_POLY, body(T_POLY, p.layer, p.color, p.lineType, p.lineWidth, tail))
        }
        for (t in src.texts) add("text", T_TEXT, textBody(samples[T_TEXT], t, layerFor(t.layer, t.color, names)?.let { layerId[it] }, colour(t.color)))
        if (src.hatches.isNotEmpty()) skipped["hatch"] = src.hatches.size

        // 全用紙から元の図形を外し、主の用紙に新しい図形を足す
        val newSections = c.sections.mapIndexed { si, s -> s?.mapIndexed { ci, ch ->
            val sh = sheets.firstOrNull { it.si == si && it.ci == ci } ?: return@mapIndexed ch
            val kept = mutableListOf<TfvContainer.Chunk>()
            var j = 0
            while (j < sh.inner.size) {
                val x = sh.inner[j]
                if (!keepTemplate && x.tag == 2 && x.data.size >= 8 && i32(x.data, 4) in CONTENT_TYPES) {
                    j++ // 0002 の後ろ、次の 0002 か見出しまで(0003/0004/0005)を外す
                    while (j < sh.inner.size && sh.inner[j].tag in setOf(3, 4, 5)) j++
                    continue
                }
                kept += x; j++
            }
            ch.withPayload(TfvContainer.joinChunks(if (sh === main) kept + ents else kept))
        } }
        // 次に使う図形番号を進める。図形のある区画の先頭の塊(種類 1: 次の番号, 別の番号)と、区画 0 の種類 0x000c に同じ値がある。
        // 進めないと CADWe'll は番号がそれ以上の図形を表示しない(CADWe'll で円を 1 つ足して保存した前後の差分で確認、2026-11-04)
        val patched = newSections.map { s -> s?.map { ch ->
            if (ch.compressed || ch.data.size < 4 || i32(ch.data, 0) != counter) ch
            else TfvContainer.Chunk(ch.tag, ch.section, ch.data.copyOf().also { d ->
                val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
                bb.putInt(0, id)
                if (ch.tag == 1 && d.size >= 8) bb.putInt(4, i32(d, 4) + (id - counter))
            })
        } }
        return Result(TfvContainer(c.header, patched).write(), written, skipped, fallbacks)
    }

    /** 文字: 見本の前半(座標・高さ・幅)を差し替え、配置・フォント・文字列を作り直し、見本の後半を写す */
    private fun textBody(sample: ByteArray?, t: com.jpaver.trianglelist.dxf.DxfText, lid: Int?, colourCode: Int): ByteArray? {
        if (sample == null || lid == null) return null
        var fp = -1
        for (i in 0..sample.size - FONT_MS_GOTHIC.size) if ((FONT_MS_GOTHIC.indices).all { sample[i + it] == FONT_MS_GOTHIC[it] }) { fp = i; break }
        if (fp < 1) return null
        var e = fp + FONT_MS_GOTHIC.size; while (e < sample.size && sample[e] != 0.toByte()) e++ // フォント名の終わり
        var te = e + 1; while (te < sample.size && sample[te] != 0.toByte()) te++ // 文字列の終わり
        if (te >= sample.size) return null
        val head = sample.copyOfRange(0, fp - 1)
        ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(4, lid.toShort())
            putInt(8, colourCode)
            putDouble(16, t.x); putDouble(24, t.y); putDouble(32, t.rotation); putDouble(40, t.height); putDouble(48, t.height)
            // +56 は文字枠の幅(0 = 折り返さない)。値があると CADWe'll はその幅で折り返す(2026-11-04 画面で確認)
            putDouble(56, 0.0); putDouble(64, 0.0)
            // +72 は 1 行の文字数(半角単位)。これを超えると CADWe'll は折り返す。見本の値(例 7)のままだと長い文字が 2 行になる(画面で確認)
            if (limit() >= 74) putShort(72, (t.text.toByteArray(MS932).size + 2).coerceAtMost(Short.MAX_VALUE.toInt()).toShort())
        }
        val out = ByteArrayOutputStream()
        out.write(head); out.write(alignCode(t.alignH, t.alignV)); out.write(sample, fp, e - fp + 1)
        out.write((t.text + "\n").toByteArray(MS932)); out.write(0)
        out.write(sample, te + 1, sample.size - te - 1)
        return out.toByteArray().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0, i32(sample, 0)) }
    }
}
