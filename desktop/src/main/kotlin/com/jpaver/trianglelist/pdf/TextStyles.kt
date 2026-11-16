package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.SfcFeatureArguments
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Inflater

/**
 * tfv の文字レコードから、TfvDecoder が読まない「字の幅・文字間隔・縦書き」を読む(PDF の字の送りと縦書き用)。
 *
 * 文字レコード(種別 112)の本体(レコード先頭 +14 から):
 *  +16 X, +24 Y, +32 角度, +40 文字高, **+48 字の幅, +56 文字間隔**(すべて f64、モデル mm)、
 *  **+74 の bit0 = 縦書き**(0x20 = 横、0x21 = 縦)。
 * 2026-11-13 完成図面_横断図（1）.tfv で確認: +74 が 0x21 の文字は 15 件 = CADWe'll の PDF で縦に並ぶ「白線(実線）」等 15 件。
 * 字の幅・間隔は CADWe'll の PDF の字の送りと一致(「路 線 名」 間隔 1427.7 → 送り 18.0pt、「NO.23」 間隔 0 → 半角 = 文字高/2)。
 *
 * TfvDecoder と同じレコードを読み、(X, Y, 文字列) の一致で [DxfParseResult.texts] に付ける。配置コードの位置([ALIGN_OFFSET])は TfvDecoder と共通。
 */
object TfvTextStyles {
    data class Style(val x: Double, val y: Double, val text: String, val width: Double, val spacing: Double, val vertical: Boolean, val align: Int = 0,
                     val recordNumber: Int? = null, val sideways: Boolean = false)

    /**
     * 縦書きの文字の配置コード(レコード +14 から 78 バイト目、[ALIGN_OFFSET]) → (水平0左/1中/2右, 垂直0基準/1下/2中/3上)、列(縦長の箱)に対して。
     * - 2 = 下中央: 完成図面_横断図（1）（2）の縦書き 38 件、CADWe'll の SFC は b_pnt=2、PDF の字の位置も下中央。
     * - 0x40 = 下左(列の左端が基準点): 完成図面_第1号_平面図の縦書き 3 件、CADWe'll の PDF で字の左端 = 基準点 x、下端 = 基準点 y(2026-11-16 実測)。
     *   横書きでは 0x40 は左上なので意味が違う。
     * 表に無いコードは横書きの表のまま(未確認)。
     */
    val VERTICAL_ALIGN: Map<Int, Pair<Int, Int>> = mapOf(2 to (1 to 1), 0x40 to (0 to 1))

    /**
     * 配置コードの位置(レコード +14 から)。フォント名の直前ではない: 横断図の縦書きはここ(0x02)とフォント名の間に 0x40 が 1 バイト入り、
     * フォント名が 1 バイト後ろにずれる(2026-11-16、golden 5 枚の全文字で確認: 横書き・平面図の縦書きはフォント名が +79、横断図の縦書きは +80)。
     */
    const val ALIGN_OFFSET = 78

    /** 配置コードの次(フォント名の前)にあれば縦書きフォント。無い縦書きは字を横倒しに描く([com.jpaver.trianglelist.dxf.DxfText.verticalSideways]) */
    const val VERTICAL_FONT_MARK = 0x40

    private val MARKER = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)
    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)

    fun read(bytes: ByteArray): List<Style> = scan(bytes).first

    /**
     * 塗りつぶしの折れ線(頂点の並び)。種別欄(レコード +14 の i32)の bit30(0x40000000)が立った折れ線は塗りつぶし。
     * 2026-11-13 完成図面_横断図（1）: 矢じりの三角形が「種別 0x38 の輪郭」と「種別 0x40000038 の同じ頂点」の 2 件で入っていて、
     * 後者の 6 件 = CADWe'll の PDF の塗りつぶし 6 件(As の引出線の矢じり)。2026-11-13 から TfvDecoder も塗り(DxfHatch.solid)として読む。
     */
    fun readFills(bytes: ByteArray): List<List<Pair<Double, Double>>> = scan(bytes).second

    private fun scan(bytes: ByteArray): Pair<List<Style>, List<List<Pair<Double, Double>>>> {
        val out = mutableListOf<Style>()
        val fills = mutableListOf<List<Pair<Double, Double>>>()
        var recordNumber = 0
        for (buf in inflateAll(bytes)) {
            var p = 0
            while (p <= buf.size - 14) {
                val recLen = recordAt(buf, p)
                if (recLen == null) { p++; continue }
                recordNumber++
                val tval = i32(buf, p + 14)
                val type = tval and 0xFF
                if (type == 112 && recLen >= 76) textAt(buf, p, recLen)?.let { out += it.copy(recordNumber = recordNumber) }
                else if ((tval and 0x40000000) != 0 && ((recLen == 72 && type == 56) || (recLen > 72 && (recLen - 24) % 16 == 0))) {
                    val n = i32(buf, p + 30)
                    if (n in 3..10000 && p + 38 + n * 16 <= buf.size) fills += (0 until n).map { k -> f64(buf, p + 38 + k * 16) to f64(buf, p + 46 + k * 16) }
                }
                p += 14 + recLen
            }
        }
        return out to fills
    }

    /**
     * 塗りつぶしの折れ線を、同じ頂点の折れ線 1 本ずつと置き換えて塗り(DxfHatch)にする(輪郭の折れ線は残る)。
     */
    fun applyFills(p: DxfParseResult, fills: List<List<Pair<Double, Double>>>): DxfParseResult {
        if (fills.isEmpty()) return p
        val want = fills.groupingBy { it }.eachCount().toMutableMap()
        // TfvDecoder が既に塗り(DxfHatch.solid)にしたものは足さない(2026-11-13 から TfvDecoder が塗りを読む)
        for (h in p.hatches) if (h.solid) want[h.vertices]?.let { if (it > 0) want[h.vertices] = it - 1 }
        val polys = mutableListOf<com.jpaver.trianglelist.dxf.DxfLwPolyline>()
        val hatches = p.hatches.toMutableList()
        for (pl in p.lwPolylines) {
            val left = want[pl.vertices] ?: 0
            if (left > 0) {
                want[pl.vertices] = left - 1
                hatches += com.jpaver.trianglelist.dxf.DxfHatch(pl.vertices, pl.color, pl.layer)
            } else polys += pl
        }
        return p.copy(lwPolylines = polys, hatches = hatches)
    }

    /** [p] の文字に字の幅・間隔・縦書きを付ける。一致しない文字はそのまま */
    fun apply(p: DxfParseResult, styles: List<Style>): DxfParseResult {
        val byKey = styles.groupBy { Triple(it.x, it.y, it.text) }
        return p.copy(texts = p.texts.map { t ->
            val s = byKey[Triple(t.x, t.y, t.text)]?.firstOrNull() ?: return@map t
            val al = if (s.vertical) VERTICAL_ALIGN[s.align] else null
            t.copy(charWidth = s.width.takeIf { it > 0.0 }, charSpacing = s.spacing, vertical = s.vertical, verticalSideways = s.sideways,
                alignH = al?.first ?: t.alignH, alignV = al?.second ?: t.alignV)
        })
    }

    private fun textAt(buf: ByteArray, p: Int, recLen: Int): Style? {
        val b = p + 14; val end = b + recLen
        if (end > buf.size) return null
        var fontPos = -1
        var i = b
        while (i <= end - FONT_MS_GOTHIC.size) {
            var ok = true
            for (j in FONT_MS_GOTHIC.indices) if (buf[i + j] != FONT_MS_GOTHIC[j]) { ok = false; break }
            if (ok) { fontPos = i; break }
            i++
        }
        if (fontPos == -1 || fontPos < b + ALIGN_OFFSET + 1) return null
        var nul = fontPos + FONT_MS_GOTHIC.size
        while (nul < end && buf[nul] != 0.toByte()) nul++
        if (nul >= end) return null
        val ts = nul + 1
        var te = ts
        while (te < end && buf[te] != 0.toByte()) te++
        if (te <= ts) return null
        // TfvDecoder.textAt と同じ文字列の作り方(突き合わせのキー)
        val txt = String(buf.copyOfRange(ts, te), MS932).removeSuffix("\n").replace("\n", " ")
        val vertical = (buf[b + 74].toInt() and 0x01) != 0
        val verticalFont = fontPos == b + ALIGN_OFFSET + 2 && (buf[b + ALIGN_OFFSET + 1].toInt() and 0xFF) == VERTICAL_FONT_MARK
        return Style(f64(buf, b + 16), f64(buf, b + 24), txt, f64(buf, b + 48), f64(buf, b + 56), vertical, buf[b + ALIGN_OFFSET].toInt() and 0xFF,
            sideways = vertical && !verticalFont)
    }

    private fun recordAt(buf: ByteArray, p: Int): Int? {
        for (k in MARKER.indices) if (buf[p + k] != MARKER[k]) return null
        if (buf[p + 9] != 0x0F.toByte()) return null
        val recLen = i32(buf, p + 5)
        if (i32(buf, p + 10) != recLen || recLen < 16 || p + 14 + recLen > buf.size) return null
        return recLen
    }

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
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

/**
 * SFC の text_string_feature から字の幅・文字間隔・縦書きを補う。
 * SXF: text_string_feature(layer, color, font, str, x, y, height, width, spacing, angle, slant, b_pnt, direct)。
 * 横書き(direct=1): height = 字の高さ、width = 文字列全体の幅。縦書き(direct=2): height = 列全体の長さ、width = 字の幅。
 * (完成図面_横断図（1）.SFC: 「NO.23」 height 500 width 1250 = 半角 5 字 × 250、「白線(実線）」 height 1995 = 全角 5 字 × 350 + 半角 175 + 間隔 14 × 5)
 * 図形には SfcParser が付けた sourceId(#番号)で対応させる。座標の倍率は SfcParser が出した文字高 / 元の文字高 から求める。
 */
object SfcTextStyles {
    private val TEXT_LINE = Regex("""^#(\d+)\s*=\s*text_string_feature\((.*)\)\s*;?\s*$""")

    fun apply(p: DxfParseResult, sfcText: String): DxfParseResult {
        val args = HashMap<Int, List<String>>()
        sfcText.lineSequence().forEach { l -> TEXT_LINE.find(l.trim())?.let { m -> args[m.groupValues[1].toInt()] = SfcFeatureArguments.values(m.groupValues[2]) } }
        return p.copy(texts = p.texts.map { t ->
            val a = t.sourceId?.let { args[it] } ?: return@map t
            if (a.size < 13 || t.text.isEmpty()) return@map t
            // SfcParser が既に同じ式で復元した文字には二重適用しない。
            if (t.charWidth != null) return@map t
            val rawH = a[6].toDoubleOrNull() ?: return@map t
            val rawW = a[7].toDoubleOrNull() ?: return@map t
            val rawSp = a[8].toDoubleOrNull() ?: 0.0
            val dir = a[12].toIntOrNull() ?: 1
            // SfcParser が文字高に使った元の値(同じ決め方)
            val usedH = if (dir == 2 && rawW > 0.0) rawW else if (dir == 2 && rawH > 500.0) rawH / t.text.length else if (rawH > 1000.0 && rawW in 100.0..500.0) rawW else rawH
            if (usedH <= 0.0) return@map t
            val s = t.height / usedH
            val weights = t.text.sumOf { c -> if (c.code in 0x20..0x7E || c.code in 0xFF61..0xFF9F) 0.5 else 1.0 }
            if (dir == 2) {
                t.copy(height = rawW * s, charWidth = rawW * s, charSpacing = rawSp * s, vertical = true)
            } else {
                val cw = (rawW - rawSp * (t.text.length - 1)) / weights
                if (cw <= 0.0) t else t.copy(charWidth = cw * s, charSpacing = rawSp * s)
            }
        })
    }
}
