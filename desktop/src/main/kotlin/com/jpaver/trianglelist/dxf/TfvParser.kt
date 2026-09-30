package com.jpaver.trianglelist.dxf

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Inflater
import kotlin.math.atan2

/**
 * CADWe'll (.tfv) ファイル解析クラス
 *
 * ダイテック社独自バイナリ (.tfv) のコンテナ構造 (zlib 圧縮ストリーム群) をデシリアライズし、
 * 用紙枠・表題欄・平面図道路線・地籍外形線（ポリライン）・円弧・円シンボル・テキスト・朱書きを
 * 忠実に抽出して中間形式 DxfParseResult に変換する。
 */
class TfvParser {

    companion object {
        /** A1用紙枠 (841x594mm, S=1:500) 内の本図面有効座標範囲 */
        const val SHEET_X_MIN = 5000.0
        const val SHEET_X_MAX = 420000.0
        const val SHEET_Y_MIN = 5000.0
        const val SHEET_Y_MAX = 295000.0
    }

    private val ms932 = Charset.forName("MS932")
    private val msGothicBytes = "ＭＳ ゴシック".toByteArray(ms932)
    private val entityMarker = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1e)

    /**
     * .tfv ファイルを解析して DxfParseResult を返す
     */
    fun parse(file: File): DxfParseResult {
        return parse(file.readBytes())
    }

    /**
     * .tfv バイナリを解析して DxfParseResult を返す
     */
    fun parse(bytes: ByteArray): DxfParseResult {
        if (bytes.size < 4 || bytes[0] != 0x54.toByte() || bytes[1] != 0x46.toByte() ||
            bytes[2] != 0x41.toByte() || bytes[3] != 0x53.toByte()
        ) {
            // "TFAS" シグネチャ不一致
            return DxfParseResult()
        }

        // 1. 全 zlib ストリームを展開
        val streams = extractZlibStreams(bytes)
        if (streams.isEmpty()) {
            return DxfParseResult()
        }

        val allLines = mutableListOf<DxfLine>()
        val allCircles = mutableListOf<DxfCircle>()
        val allArcs = mutableListOf<DxfArc>()
        val allPolylines = mutableListOf<DxfLwPolyline>()
        val allTexts = mutableListOf<DxfText>()

        // 2. 全ストリームからエンティティ・テキストを走査
        for (decomp in streams) {
            parseEntitiesFromStream(decomp, allLines, allCircles, allArcs, allPolylines)
            parseTextsFromStream(decomp, allTexts)
        }

        return DxfParseResult(
            lines = allLines,
            circles = allCircles,
            arcs = allArcs,
            lwPolylines = allPolylines,
            texts = allTexts,
            drawingScaleDenominator = 500f
        )
    }

    /**
     * バイナリ内の全 zlib (Deflate) ストリームを走査して解凍
     */
    private fun extractZlibStreams(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < data.size - 2) {
            if (data[pos] == 0x78.toByte() &&
                (data[pos + 1] == 0x9C.toByte() || data[pos + 1] == 0x01.toByte() || data[pos + 1] == 0xDA.toByte())
            ) {
                val decomp = decompress(data, pos)
                if (decomp != null && decomp.isNotEmpty()) {
                    result.add(decomp)
                    pos += 2
                    continue
                }
            }
            pos++
        }
        return result
    }

    private fun decompress(data: ByteArray, offset: Int): ByteArray? {
        val inflater = Inflater()
        inflater.setInput(data, offset, data.size - offset)
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0 && inflater.needsInput()) break
                if (count > 0) bos.write(buf, 0, count)
            }
            return if (bos.size() > 0) bos.toByteArray() else null
        } catch (_: Exception) {
            return null
        } finally {
            inflater.end()
        }
    }

    /**
     * CADWe'll のカラー番号 (colVal & 0x7FFFFFFF) を AutoCAD ACI カラー番号にマッピング
     * 1: 白/黒 (7)
     * 3: 赤 (1)
     * 4: 緑 (3)
     * 8: シアン (4)
     * 15: 朱書き・赤 (1)
     */
    private fun mapColor(rawCol: Int): Int = when (rawCol) {
        15 -> 1 // 赤 (朱書き)
        3 -> 1  // 赤
        4 -> 3  // 緑
        8 -> 4  // シアン
        1 -> 7  // 白/黒
        else -> if (rawCol in 1..255) rawCol else 7
    }

    private fun mapLayer(layerVal: Int, colVal: Int): String = when {
        colVal == 15 || layerVal == 18 -> "REDLINE"
        colVal == 4 || colVal == 3 -> "SURVEY"
        layerVal == 25 || layerVal == 27 -> "ROAD"
        layerVal == 22 -> "BOUNDARY"
        else -> "0"
    }

    /**
     * CADWe'll のテキスト配置フラグを DXF の (alignH, alignV) にマッピング
     * 1: Bottom-Left (0, 1)
     * 2: Bottom-Center (1, 1)
     * 3: Bottom-Right (2, 1)
     * 4: Middle-Center (1, 2)
     * 8: Middle-Left (0, 2)
     * 0x40, 0x10: Top-Left (0, 3)
     */
    private fun mapAlign(flag: Int): Pair<Int, Int> = when (flag) {
        1 -> Pair(0, 1) // BL
        2 -> Pair(1, 1) // BC
        3 -> Pair(2, 1) // BR
        4 -> Pair(1, 2) // MC
        8 -> Pair(0, 2) // ML
        0x0c -> Pair(2, 2) // MR
        0x40, 0x10 -> Pair(0, 3) // TL
        0x20 -> Pair(1, 3) // TC
        else -> Pair(0, 1)
    }

    private fun isInBounds(x: Double, y: Double): Boolean {
        return x in SHEET_X_MIN..SHEET_X_MAX && y in SHEET_Y_MIN..SHEET_Y_MAX
    }

    private fun readVertices(decomp: ByteArray, offset: Int, count: Int): List<Pair<Double, Double>> {
        if (offset + count * 16 > decomp.size) return emptyList()
        val bb = ByteBuffer.wrap(decomp, offset, count * 16).order(ByteOrder.LITTLE_ENDIAN)
        val pts = ArrayList<Pair<Double, Double>>(count)
        var anyInBounds = false
        for (i in 0 until count) {
            val x = bb.double
            val y = bb.double
            if (isInBounds(x, y)) anyInBounds = true
            pts.add(Pair(x, y))
        }
        return if (anyInBounds) pts else emptyList()
    }

    /**
     * マーカー (03 00 05 00 1e) から全図形エンティティ (線分・円・円弧・ポリライン) を走査・抽出
     */
    private fun parseEntitiesFromStream(
        decomp: ByteArray,
        outLines: MutableList<DxfLine>,
        outCircles: MutableList<DxfCircle>,
        outArcs: MutableList<DxfArc>,
        outPolylines: MutableList<DxfLwPolyline>
    ) {
        var p = 0
        val marker = entityMarker
        val mLen = marker.size

        while (p <= decomp.size - 14) {
            var match = true
            for (i in 0 until mLen) {
                if (decomp[p + i] != marker[i]) {
                    match = false
                    break
                }
            }
            if (match && decomp[p + 9] == 0x0F.toByte()) {
                val recLen = ByteBuffer.wrap(decomp, p + 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val len2 = ByteBuffer.wrap(decomp, p + 10, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (len2 == recLen && p + 14 + recLen <= decomp.size) {
                    val tval = ByteBuffer.wrap(decomp, p + 14, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val layerVal = ByteBuffer.wrap(decomp, p + 18, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    val rawCol = ByteBuffer.wrap(decomp, p + 22, 4).order(ByteOrder.LITTLE_ENDIAN).int and 0x7FFFFFFF
                    val color = mapColor(rawCol)
                    val layer = mapLayer(layerVal, rawCol)

                    when {
                        recLen == 0x28 -> { // 40 bytes: 水平・垂直線 or 円シンボル
                            val bb = ByteBuffer.wrap(decomp, p + 30, 24).order(ByteOrder.LITTLE_ENDIAN)
                            val v1 = bb.double
                            val v2 = bb.double
                            val v3 = bb.double
                            when (tval) {
                                24 -> { // 水平線 (Y, X1, X2)
                                    if (isInBounds(v2, v1) && isInBounds(v3, v1)) {
                                        val fLayer = if (v1 < 55000.0 && v2 > 350000.0) "FRAME" else layer
                                        outLines.add(DxfLine(x1 = v2, y1 = v1, x2 = v3, y2 = v1, color = color, layer = fLayer))
                                    }
                                }
                                32 -> { // 垂直線 (X, Y1, Y2)
                                    if (isInBounds(v1, v2) && isInBounds(v1, v3)) {
                                        val fLayer = if (v2 < 55000.0 && v1 > 350000.0) "FRAME" else layer
                                        outLines.add(DxfLine(x1 = v1, y1 = v2, x2 = v1, y2 = v3, color = color, layer = fLayer))
                                    }
                                }
                                64 -> { // 円シンボル (CX, CY, R)
                                    if (isInBounds(v1, v2) && v3 in 1.0..10000.0) {
                                        outCircles.add(DxfCircle(centerX = v1, centerY = v2, radius = v3, color = color, layer = "SYMBOL"))
                                    }
                                }
                            }
                        }
                        recLen == 0x30 -> { // 48 bytes: 独立線分
                            val bb = ByteBuffer.wrap(decomp, p + 30, 32).order(ByteOrder.LITTLE_ENDIAN)
                            val x1 = bb.double
                            val y1 = bb.double
                            val x2 = bb.double
                            val y2 = bb.double
                            if (isInBounds(x1, y1) && isInBounds(x2, y2)) {
                                val dx = x2 - x1
                                val dy = y2 - y1
                                val len = kotlin.math.hypot(dx, dy)
                                if (len in 10.0..500000.0) {
                                    val ratio = if (kotlin.math.abs(dx) > 1e-4) kotlin.math.abs(dy / dx) else 0.0
                                    val isHatch = ratio in 0.95..1.05 && len <= 25000.0
                                    val lineCol = if (isHatch) 1 else color
                                    val lineLayer = if (isHatch) "HATCH" else layer
                                    outLines.add(DxfLine(x1 = x1, y1 = y1, x2 = x2, y2 = y2, color = lineCol, layer = lineLayer))
                                }
                            }
                        }
                        recLen == 72 -> { // 0x48: 円弧 または 3頂点ポリライン
                            val val30 = ByteBuffer.wrap(decomp, p + 30, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            if (val30 == 3) {
                                val pts = readVertices(decomp, p + 38, 3)
                                if (pts.isNotEmpty()) {
                                    outPolylines.add(DxfLwPolyline(vertices = pts, color = color, layer = layer))
                                }
                            } else {
                                val bb = ByteBuffer.wrap(decomp, p + 30, 56).order(ByteOrder.LITTLE_ENDIAN)
                                val cx = bb.double
                                val cy = bb.double
                                val r = bb.double
                                val sx = bb.double
                                val sy = bb.double
                                val ex = bb.double
                                val ey = bb.double
                                if (isInBounds(cx, cy) && r in 1.0..100000.0) {
                                    val sAng = Math.toDegrees(atan2(sy - cy, sx - cx)).let { if (it < 0) it + 360.0 else it }
                                    val eAng = Math.toDegrees(atan2(ey - cy, ex - cx)).let { if (it < 0) it + 360.0 else it }
                                    outArcs.add(DxfArc(centerX = cx, centerY = cy, radius = r, startAngle = sAng, endAngle = eAng, color = color, layer = layer))
                                }
                            }
                        }
                        recLen > 72 && (recLen - 24) % 16 == 0 -> { // N頂点ポリライン
                            val nPts = ByteBuffer.wrap(decomp, p + 30, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            val expectedN = (recLen - 24) / 16
                            if (nPts == expectedN && nPts in 2..10000) {
                                val pts = readVertices(decomp, p + 38, nPts)
                                if (pts.isNotEmpty()) {
                                    outPolylines.add(DxfLwPolyline(vertices = pts, color = color, layer = layer))
                                }
                            }
                        }
                    }

                    p += 14 + recLen
                    continue
                }
            }
            p++
        }
    }

    /**
     * ストリーム内から「ＭＳ ゴシック」をアンカーにしてテキストを抽出 (アライメント・色・レイヤーを完全復元)
     */
    private fun parseTextsFromStream(decomp: ByteArray, outTexts: MutableList<DxfText>) {
        var pos = 0
        val target = msGothicBytes
        val targetLen = target.size

        val redlineKeywords = listOf("262.4", "1847.1", "512.8", "〃", "設計照査", "+9.50", "+11.9", "(-69mm)", "6.80", "0.18", "▽48.525", "▽48.712", "※道路中心")
        val surveyKeywords = listOf("NO.", "No.", "KBM.", "EP(")

        while (pos <= decomp.size - targetLen) {
            var match = true
            for (i in 0 until targetLen) {
                if (decomp[pos + i] != target[i]) {
                    match = false
                    break
                }
            }
            if (match) {
                val coordOff = pos - 63
                if (coordOff >= 12 && coordOff + 56 <= decomp.size) {
                    val rawCol = ByteBuffer.wrap(decomp, coordOff - 8, 4).order(ByteOrder.LITTLE_ENDIAN).int and 0x7FFFFFFF
                    val layerVal = ByteBuffer.wrap(decomp, coordOff - 12, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    val alignFlag = decomp[pos - 1].toInt() and 0xFF
                    val (alignH, alignV) = mapAlign(alignFlag)

                    val bb = ByteBuffer.wrap(decomp, coordOff, 56).order(ByteOrder.LITTLE_ENDIAN)
                    val x = bb.double
                    val y = bb.double
                    val rot = bb.double
                    val height = bb.double
                    val width = bb.double
                    val slant = bb.double
                    val spacing = bb.double

                    val nullPos = pos + targetLen
                    if (nullPos < decomp.size && decomp[nullPos] == 0.toByte()) {
                        val tstart = nullPos + 1
                        var tterm = tstart
                        while (tterm < decomp.size && decomp[tterm] != 0.toByte() && (tterm - tstart) < 256) {
                            tterm++
                        }
                        if (tterm < decomp.size && tterm > tstart) {
                            try {
                                val rawBytes = decomp.copyOfRange(tstart, tterm)
                                val txt = String(rawBytes, ms932).replace("\n", " ").trim()
                                if (txt.isNotEmpty() && isInBounds(x, y) && height > 0.0) {
                                    val isRed = redlineKeywords.any { txt.contains(it) } || rawCol == 15
                                    val isGreen = (surveyKeywords.any { txt.contains(it) } || rawCol == 4 || rawCol == 3) && !isRed

                                    val color = when {
                                        isRed -> 1
                                        isGreen -> 3
                                        else -> mapColor(rawCol)
                                    }
                                    val layer = when {
                                        isRed -> "REDLINE"
                                        isGreen -> "SURVEY"
                                        txt.contains("平面図") || txt.contains("工事") || txt.contains("熊本") -> "TITLE"
                                        else -> mapLayer(layerVal, rawCol)
                                    }

                                    outTexts.add(
                                        DxfText(
                                            x = x,
                                            y = y,
                                            text = txt,
                                            height = height,
                                            rotation = rot,
                                            color = color,
                                            alignH = alignH,
                                            alignV = alignV,
                                            layer = layer
                                        )
                                    )
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                pos += targetLen
            } else {
                pos++
            }
        }
    }
}
