package com.jpaver.trianglelist.dxf

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Inflater
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * tfv の各種コード → SXF の番号の対応表。
 *
 * 2026-11-03、CADWe'll(土木 11)が同じ tfv から出した SFC を正解として、図形を座標で1対1に突き合わせて確定した
 * (実案件の 実施 第1号・第5号。線 3094 本・円弧 448・円 714・文字 249 で全て一致)。
 * 表に無いコードは [TfvDecoder.Result.unknownCodes] に必ず返し、黙って握りつぶさない。
 * 他の tfv で新しいコードが出たら、正解の SFC と突き合わせてここに足す。
 */
object TfvCodes {
    /** 色番号(レコード +22 の下位バイト) → SXF の定義済み色番号。1=白(黒で出る) 2=赤 3=緑 4=青 5=黄 6=マジェンタ 7=シアン 15=明灰 */
    val COLOUR_TO_SXF: Map<Int, Int> = mapOf(1 to 8, 3 to 2, 4 to 3, 5 to 4, 8 to 7, 15 to 15)

    /** 線種(レコード +26) → SXF の線種番号。1=実線 2=破線 7=点線 8=一点鎖線 */
    val LINETYPE_TO_SXF: Map<Int, Int> = mapOf(0x01 to 1, 0x1B to 2, 0x20 to 7, 0x21 to 8)

    /**
     * 線幅(レコード +28) → SXF の線幅番号。1=0.13 2=0.18 3=0.25 4=0.35 5=0.5 8=1.4mm。
     * 0x08 は 2026-11-13 横断図(1) の約 540 図形(塗り含む)と CADWe'll の SFC の突き合わせで線幅 1(0.13mm)。
     */
    val WIDTH_TO_SXF: Map<Int, Int> = mapOf(0x01 to 1, 0x05 to 5, 0x07 to 1, 0x08 to 1, 0x09 to 2, 0x0A to 3, 0x0B to 4, 0x0C to 8)

    /** 種別欄(レコード +14)の印 0x40000000。折れ線(種別 56)に付くと単色の塗り(H の PDF 実験・CADWe'll の SFC の fill_area_style_colour と件数一致) */
    const val FILL_FLAG: Int = 0x40000000

    /** 長さ 72 のレコードの種別(下位バイト)。56=3頂点の折れ線(印 FILL_FLAG なら塗り) 57=塗り・寸法の局所座標(原点と単位ベクトル。図形ではない) 72=円弧 */
    const val TYPE_POLY3 = 56
    const val TYPE_LOCAL_FRAME = 57
    const val TYPE_ARC = 72

    /**
     * 文字の配置フラグ → (水平0左/1中/2右, 垂直0基準/1下/2中/3上)。
     * 1-4,8,0x10,0x40 は CADWe'll の SXF 出力との突き合わせ(実施 第1・5号)。5,9 は 照査時_第4号_舗装展開図 の tfv(CADWe'll が DXF を読んで保存)と
     * 元の DXF の突き合わせ(--tfv-align-match、2026-11-04: 5=左上 32件、9=右中 32件)。書く時は表の先頭から逆引きするので 左上は 5 を使う。
     */
    val ALIGN: Map<Int, Pair<Int, Int>> = mapOf(
        1 to (0 to 1), 2 to (1 to 1), 3 to (2 to 1), 4 to (1 to 2), 8 to (0 to 2), 5 to (0 to 3), 9 to (2 to 2), 0x10 to (0 to 3), 0x40 to (0 to 3),
    )

    /** SXF 色番号 → DxfParseResult の color(ACI)。DxfToSfc.aciToSxf の逆 */
    fun sxfToAci(sxf: Int): Int = when (sxf) {
        2 -> 1; 3 -> 3; 4 -> 5; 5 -> 2; 6 -> 6; 7 -> 4; 15 -> 9; 16 -> 8; else -> 7
    }
}

/**
 * CADWe'll(.tfv) を、レイヤ名・表示/非表示・色・線種・線幅を保ったまま読む。電子納品の SFC 変換用。
 *
 * 既存の [TfvParser] は朱書き編集用に、色やレイヤを「朱書き/測点/ハッチ」などへ推測で分類している
 * (特定工事の数値を直接書いた判定も含む)。変換には使えないので、こちらは tfv の実際の値だけを読む。
 *
 * 構造(逆解析、正解の SFC との突き合わせで確認済み):
 * - コンテナ: 'TFAS' + zlib 圧縮ブロック群。
 * - レイヤ表: `0f LL 00 00 00 <名前 LL バイト> 0a 05 14 <旗>` の並び。旗 0x03=表示 0x01=補助 0x00=非表示。図形の層番号 = 13 + 表の順番。
 * - 図形レコード: `03 00 05 00 1e <長さ4> 0f <長さ4>` の後に、種別(4) 層番号(2) ? (2) 色(4) 線種(2) 線幅(2) と座標が続く。
 */
class TfvDecoder(
    /** true なら非表示レイヤの図形も出力に含める(数えるだけの道具 TfvInspector 用)。hidden の集計は同じ */
    private val includeHidden: Boolean = false,
    /** true なら図形のレイヤ欄を名前でなく "#層番号" で返す(同じ名前のレイヤが複数あっても区別して数える用) */
    private val layerIdAsName: Boolean = false,
) {

    data class Layer(val id: Int, val name: String, val flag: Int) {
        /** 旗 0 は非表示。0x01(補助線)は表示のみ */
        val visible: Boolean get() = flag != 0
    }

    data class Result(
        val parse: DxfParseResult,
        val layers: List<Layer>,
        /** 非表示レイヤのため出力から外した図形の件数(レイヤ名 → 件数) */
        val hidden: Map<String, Int>,
        /** 表に無かったコード(色/線種/線幅/配置 → 値の集合)。新しい値は正解の SFC と突き合わせて TfvCodes に足す */
        val unknownCodes: Map<String, Set<Int>>,
        /** 文字ごとの tfv の配置コード(texts と同じ順)。表に無いコードの意味を突き合わせで調べる用 */
        val textAlignCodes: List<Int> = emptyList(),
    )

    companion object {
        const val FIRST_LAYER_ID = 13
        private const val SHEET_MIN = -1_000_000.0
        private const val SHEET_MAX = 2_000_000.0
        /** CADWe'll の文字送り: 全角1字 = 文字高 × 1.0607 (画面実測) */
        const val CADWELL_ADVANCE = 1.0607
        private val MARKER = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)
        private val MS932: Charset = Charset.forName("MS932")
        private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)
    }

    fun decode(file: File): Result = decode(file.readBytes())

    /** レイヤ表だけ読む(番号 = 図形のレイヤ欄の値) */
    fun layersOf(bytes: ByteArray): List<Layer> = parseLayerTable(inflateAll(bytes))

    fun decode(bytes: ByteArray): Result {
        if (bytes.size < 4 || bytes[0] != 0x54.toByte() || bytes[1] != 0x46.toByte() || bytes[2] != 0x41.toByte() || bytes[3] != 0x53.toByte()) {
            return Result(DxfParseResult(), emptyList(), emptyMap(), emptyMap())
        }
        val streams = inflateAll(bytes)
        val layers = parseLayerTable(streams)
        val byId = layers.associateBy { it.id }

        val unknown = mutableMapOf<String, MutableSet<Int>>()
        val hidden = mutableMapOf<String, Int>()
        val lines = mutableListOf<DxfLine>()
        val circles = mutableListOf<DxfCircle>()
        val arcs = mutableListOf<DxfArc>()
        val polys = mutableListOf<DxfLwPolyline>()
        val texts = mutableListOf<DxfText>()
        val hatches = mutableListOf<DxfHatch>()
        val textAligns = mutableListOf<Int>()

        // CADWe'll の複合寸法は局所座標(0x40000039)、文字、補助線2本、寸法線の順。
        // 矢印は独立した図形レコードでなく寸法オブジェクトの属性なので、線だけ読むと消える。
        data class Dimension(val layer: String, var textHeight: Double = 0.0, val lines: MutableList<DxfLine> = mutableListOf())

        for (buf in streams) {
            var p = 0
            var dimension: Dimension? = null
            fun finishDimension() {
                val d = dimension ?: return
                dimension = null
                if (d.textHeight <= 0.0 || d.lines.size != 3) return
                fun onSegment(x: Double, y: Double, l: DxfLine): Boolean {
                    val dx = l.x2 - l.x1; val dy = l.y2 - l.y1
                    val len = hypot(dx, dy)
                    if (len == 0.0) return false
                    val cross = ((x - l.x1) * dy - (y - l.y1) * dx) / len
                    val dot = ((x - l.x1) * dx + (y - l.y1) * dy) / len
                    return kotlin.math.abs(cross) < 0.01 && dot >= -0.01 && dot <= len + 0.01
                }
                val main = d.lines.firstOrNull { candidate ->
                    val others = d.lines.filter { it !== candidate }
                    (onSegment(candidate.x1, candidate.y1, others[0]) && onSegment(candidate.x2, candidate.y2, others[1])) ||
                        (onSegment(candidate.x1, candidate.y1, others[1]) && onSegment(candidate.x2, candidate.y2, others[0]))
                } ?: return
                val length = hypot(main.x2 - main.x1, main.y2 - main.y1)
                if (length == 0.0) return
                val ux = (main.x2 - main.x1) / length; val uy = (main.y2 - main.y1) / length
                val arrowLength = d.textHeight * 2.0 / 7.0 // CADWe'll: 高さ1750の寸法文字に長さ500・半幅125
                val halfWidth = d.textHeight / 14.0
                if (length <= 2 * arrowLength) return
                fun at(x: Double, y: Double, inward: Double) {
                    // 同じ端に既存の矢印があれば二重描画しない。
                    val nearby = lines.filter { l -> l.layer == d.layer &&
                        (hypot(l.x1 - x, l.y1 - y) < 0.01 || hypot(l.x2 - x, l.y2 - y) < 0.01) &&
                        hypot(l.x2 - l.x1, l.y2 - l.y1) in 0.01..(arrowLength * 2) }
                    if (nearby.size >= 2) return
                    for (side in listOf(-1.0, 1.0)) lines += DxfLine(
                        x, y, x + inward * arrowLength * ux - side * halfWidth * uy,
                        y + inward * arrowLength * uy + side * halfWidth * ux,
                        main.color, main.layer, main.lineType, main.lineWidth,
                    )
                }
                at(main.x1, main.y1, 1.0)
                at(main.x2, main.y2, -1.0)
            }
            fun addLine(line: DxfLine) {
                lines += line
                if (dimension?.layer == line.layer && dimension!!.textHeight > 0.0 && dimension!!.lines.size < 3) {
                    dimension!!.lines += line
                }
            }
            // 塗りの色の塊(`04 00 05 00 16 01 00 00 RR GG BB 00`)。次の塗り 1 件の画面色になる。
            // CADWe'll は塗りを「白(コード 1)」で書き、この塊の RGB で描く(2026-12-11 CADWe'll 土木 11 の画面で RGB(164,255,255) を確認)
            var pendingFillRgb: Int? = null
            while (p <= buf.size - 14) {
                if (p + 12 <= buf.size && buf[p] == 0x04.toByte() && buf[p + 1] == 0.toByte() && buf[p + 2] == 0x05.toByte() && buf[p + 3] == 0.toByte() &&
                    buf[p + 4] == 0x16.toByte() && buf[p + 5] == 0x01.toByte() && buf[p + 6] == 0.toByte() && buf[p + 7] == 0.toByte() && buf[p + 11] == 0.toByte()
                ) {
                    pendingFillRgb = ((buf[p + 8].toInt() and 0xFF) shl 16) or ((buf[p + 9].toInt() and 0xFF) shl 8) or (buf[p + 10].toInt() and 0xFF)
                    p += 12; continue
                }
                val rec = recordAt(buf, p)
                if (rec == null) { p++; continue }
                val recLen = rec
                val tval = i32(buf, p + 14)
                val tvalType = tval and 0xFF
                val layerId = u16(buf, p + 18)
                val colourCode = buf[p + 22].toInt() and 0xFF
                val ltCode = buf[p + 26].toInt() and 0xFF
                val wCode = buf[p + 28].toInt() and 0xFF
                val layer = byId[layerId]
                val layerName = if (layerIdAsName) "#$layerId" else layer?.name ?: "?$layerId"
                val isFill = tval and TfvCodes.FILL_FLAG != 0 &&
                    ((recLen == 72 && tvalType == TfvCodes.TYPE_POLY3) || (recLen > 72 && (recLen - 24) % 16 == 0 && tvalType != 112))
                val fillRgb = if (isFill) pendingFillRgb else null
                if (isFill || tvalType != TfvCodes.TYPE_LOCAL_FRAME) pendingFillRgb = null

                fun colour(): Int {
                    val sxf = TfvCodes.COLOUR_TO_SXF[colourCode]
                    if (sxf == null) { unknown.getOrPut("colour") { mutableSetOf() } += colourCode; return TfvCodes.sxfToAci(8) }
                    return TfvCodes.sxfToAci(sxf)
                }
                fun lineType(): Int = TfvCodes.LINETYPE_TO_SXF[ltCode] ?: run { unknown.getOrPut("linetype") { mutableSetOf() } += ltCode; 1 }
                fun width(): Int = TfvCodes.WIDTH_TO_SXF[wCode] ?: run { unknown.getOrPut("width") { mutableSetOf() } += wCode; 0 }
                fun keep(): Boolean {
                    if (layer != null && !layer.visible) { hidden.merge(layerName, 1, Int::plus); return includeHidden }
                    return true
                }

                when {
                    recLen == 32 && tvalType == 8 -> { // 測点ポイント
                        val x = f64(buf, p + 30); val y = f64(buf, p + 38)
                        if (inBounds(x, y) && keep()) circles += DxfCircle(x, y, 250.0, colour(), layerName, lineType(), width())
                    }
                    recLen == 0x28 -> when (tval) {
                        24 -> { // 水平線 (Y, X1, X2)
                            val y = f64(buf, p + 30); val x1 = f64(buf, p + 38); val x2 = f64(buf, p + 46)
                            if (inBounds(x1, y) && inBounds(x2, y) && keep()) addLine(DxfLine(x1, y, x2, y, colour(), layerName, lineType(), width()))
                        }
                        32 -> { // 垂直線 (X, Y1, Y2)
                            val x = f64(buf, p + 30); val y1 = f64(buf, p + 38); val y2 = f64(buf, p + 46)
                            if (inBounds(x, y1) && inBounds(x, y2) && keep()) addLine(DxfLine(x, y1, x, y2, colour(), layerName, lineType(), width()))
                        }
                        64 -> { // 円 (CX, CY, R)
                            val cx = f64(buf, p + 30); val cy = f64(buf, p + 38); val r = f64(buf, p + 46)
                            if (inBounds(cx, cy) && r > 0.0 && keep()) circles += DxfCircle(cx, cy, r, colour(), layerName, lineType(), width())
                        }
                    }
                    recLen == 0x30 -> { // 独立線分
                        val x1 = f64(buf, p + 30); val y1 = f64(buf, p + 38); val x2 = f64(buf, p + 46); val y2 = f64(buf, p + 54)
                        if (inBounds(x1, y1) && inBounds(x2, y2) && keep()) addLine(DxfLine(x1, y1, x2, y2, colour(), layerName, lineType(), width()))
                    }
                    recLen == 72 -> when (tvalType) {
                        TfvCodes.TYPE_POLY3 -> { // 3頂点ポリライン。印 FILL_FLAG なら塗り(直後に同じ頂点の輪郭の折れ線が普通は続く)
                            val closed = i32(buf, p + 34) == 0
                            val pts = vertices(buf, p + 38, 3)
                            if (pts.isNotEmpty() && keep()) {
                                if (tval and TfvCodes.FILL_FLAG != 0) hatches += DxfHatch(pts, colour(), layerName, trueColor = fillRgb, solid = true, lineType = lineType(), lineWidth = width())
                                else polys += DxfLwPolyline(pts, closed, colour(), layerName, lineType(), width())
                            }
                        }
                        TfvCodes.TYPE_ARC -> { // 円弧。始点→終点は反時計回り(CADWe'll の SXF 出力で確認)。種別欄の上位(0x10000000 など)は見ない
                            val cx = f64(buf, p + 30); val cy = f64(buf, p + 38); val r = f64(buf, p + 46)
                            val sx = f64(buf, p + 54); val sy = f64(buf, p + 62); val ex = f64(buf, p + 70); val ey = f64(buf, p + 78)
                            if (inBounds(cx, cy) && r > 0.0 && keep()) {
                                val sa = Math.toDegrees(atan2(sy - cy, sx - cx)).let { if (it < 0) it + 360.0 else it }
                                val ea = Math.toDegrees(atan2(ey - cy, ex - cx)).let { if (it < 0) it + 360.0 else it }
                                arcs += DxfArc(cx, cy, r, sa, ea, colour(), layerName, lineType(), width())
                            }
                        }
                        // 局所座標(図形ではない)。円弧と読むと幻の円弧になる(2026-11-13 横断図(1)・第1号: 中心(0,69218.758) 半径 192659 の 1 件)
                        TfvCodes.TYPE_LOCAL_FRAME -> {
                            finishDimension()
                            if (tval and TfvCodes.FILL_FLAG != 0 &&
                                (f64(buf, p + 38) != 0.0 || f64(buf, p + 46) != 0.0) &&
                                (layer?.visible != false || includeHidden)
                            ) dimension = Dimension(layerName)
                        }
                        else -> unknown.getOrPut("type72") { mutableSetOf() } += tvalType
                    }
                    // 文字(種別 112)は長さが偶然 N頂点ポリラインの条件に合うことがあるので、そちらを先に除く
                    recLen > 72 && (recLen - 24) % 16 == 0 && tvalType != 112 -> { // N頂点ポリライン(印 FILL_FLAG なら塗り)
                        val n = i32(buf, p + 30)
                        val closed = i32(buf, p + 34) == 0
                        if (n == (recLen - 24) / 16 && n in 2..10000) {
                            val pts = vertices(buf, p + 38, n)
                            if (pts.isNotEmpty() && keep()) {
                                if (tval and TfvCodes.FILL_FLAG != 0 && n >= 3) hatches += DxfHatch(pts, colour(), layerName, trueColor = fillRgb, solid = true, lineType = lineType(), lineWidth = width())
                                else polys += DxfLwPolyline(pts, closed, colour(), layerName, lineType(), width())
                            }
                        }
                    }
                    tvalType == 112 -> { // 文字
                        val t = textAt(buf, p, recLen)
                        if (t != null && inBounds(t.x, t.y) && t.height > 0.0 && keep()) {
                            if (dimension?.layer == layerName && tval and 0x03000000 == 0x03000000) dimension!!.textHeight = t.height
                            val al = TfvCodes.ALIGN[t.align] ?: run { unknown.getOrPut("align") { mutableSetOf() } += t.align; 0 to 1 }
                            texts += DxfText(t.x, t.y, t.text, t.height, t.rotation, colour(), al.first, al.second, layerName); textAligns += t.align
                        }
                    }
                }
                p += 14 + recLen
            }
            finishDimension()
        }

        val parse = DxfParseResult(
            lines = lines, circles = circles, arcs = arcs, lwPolylines = polys, texts = texts, hatches = hatches,
            monospaceAdvance = CADWELL_ADVANCE,
        )
        return Result(parse, layers, hidden, unknown, textAligns)
    }

    // ---- レイヤ表 ------------------------------------------------------------------------------

    /**
     * レイヤ表を持つブロックから名前・旗・層番号を読む。
     * 実ファイルの形(塊 0x1001)なら [TfvLayerTable] で各レイヤの番号欄の値を層番号にする(表の順番ではない。2026-11-13 横断図(2) で確認)。
     * その形が無い時だけ、旧来の「13 + 表の順番」で読む。
     */
    internal fun parseLayerTable(streams: List<ByteArray>): List<Layer> {
        for (buf in streams) {
            val body = TfvContainer.innerChunks(buf)?.firstOrNull { it.tag == TfvLayerTable.TAG }?.data ?: continue
            val t = TfvLayerTable.parse(body) ?: continue
            return t.entries.map { Layer(it.id, it.name, it.flag) }
        }
        for (buf in streams) {
            val found = mutableListOf<Pair<String, Int>>()
            var i = 0
            while (i + 3 < buf.size) {
                if (buf[i] == 0x0A.toByte() && buf[i + 1] == 0x05.toByte() && buf[i + 2] == 0x14.toByte()) {
                    val flag = buf[i + 3].toInt() and 0xFF
                    for (ll in 1..63) {
                        val s = i - ll - 5
                        if (s < 0) break
                        if (buf[s] == 0x0F.toByte() && (buf[s + 1].toInt() and 0xFF) == ll && buf[s + 2] == 0.toByte() && buf[s + 3] == 0.toByte() && buf[s + 4] == 0.toByte()) {
                            found += String(buf, i - ll, ll, MS932) to flag
                            break
                        }
                    }
                    i += 4
                } else i++
            }
            if (found.isNotEmpty()) return found.mapIndexed { k, (n, f) -> Layer(FIRST_LAYER_ID + k, n, f) }
        }
        return emptyList()
    }

    // ---- バイナリ補助 -------------------------------------------------------------------------

    private data class TextRec(val x: Double, val y: Double, val rotation: Double, val height: Double, val text: String, val align: Int)

    private fun textAt(buf: ByteArray, p: Int, recLen: Int): TextRec? {
        if (p + 30 + 40 > buf.size) return null
        val bStart = p + 14; val bEnd = bStart + recLen
        if (bEnd > buf.size) return null
        var fontPos = -1
        var i = bStart
        while (i <= bEnd - FONT_MS_GOTHIC.size) {
            var ok = true
            for (j in FONT_MS_GOTHIC.indices) if (buf[i + j] != FONT_MS_GOTHIC[j]) { ok = false; break }
            if (ok) { fontPos = i; break }
            i++
        }
        if (fontPos == -1) return null
        var nul = fontPos + FONT_MS_GOTHIC.size
        while (nul < bEnd && buf[nul] != 0.toByte()) nul++
        if (nul >= bEnd) return null
        val ts = nul + 1
        var te = ts
        while (te < bEnd && buf[te] != 0.toByte()) te++
        if (te <= ts) return null
        val txt = String(buf.copyOfRange(ts, te), MS932).removeSuffix("\n").replace("\n", " ")
        return TextRec(f64(buf, p + 30), f64(buf, p + 38), f64(buf, p + 46), f64(buf, p + 54), txt, buf[bStart + com.jpaver.trianglelist.pdf.TfvTextStyles.ALIGN_OFFSET].toInt() and 0xFF)
    }

    /** `p` に図形レコードがあれば本体長(recLen)、無ければ null */
    private fun recordAt(buf: ByteArray, p: Int): Int? {
        for (k in MARKER.indices) if (buf[p + k] != MARKER[k]) return null
        if (buf[p + 9] != 0x0F.toByte()) return null
        val recLen = i32(buf, p + 5)
        val len2 = i32(buf, p + 10)
        if (len2 != recLen || recLen < 16 || p + 14 + recLen > buf.size) return null
        return recLen
    }

    private fun vertices(buf: ByteArray, off: Int, n: Int): List<Pair<Double, Double>> {
        if (off + n * 16 > buf.size) return emptyList()
        val out = ArrayList<Pair<Double, Double>>(n)
        for (k in 0 until n) {
            val x = f64(buf, off + k * 16); val y = f64(buf, off + k * 16 + 8)
            if (!inBounds(x, y)) return emptyList()
            out += x to y
        }
        return out
    }

    private fun inBounds(x: Double, y: Double) = x in SHEET_MIN..SHEET_MAX && y in SHEET_MIN..SHEET_MAX && !x.isNaN() && !y.isNaN()

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double

    private fun inflateAll(data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < data.size - 2) {
            if (data[pos] == 0x78.toByte() && data[pos + 1] == 0x9C.toByte()) {
                val inf = Inflater()
                inf.setInput(data, pos, data.size - pos)
                val buf = ByteArray(1 shl 16)
                val bos = java.io.ByteArrayOutputStream()
                var ok = true
                try {
                    while (!inf.finished()) {
                        val n = inf.inflate(buf)
                        if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                        bos.write(buf, 0, n)
                    }
                } catch (_: Exception) { ok = false } finally { inf.end() }
                if (ok && bos.size() > 0) { out += bos.toByteArray(); pos += 2; continue }
            }
            pos++
        }
        return out
    }
}
