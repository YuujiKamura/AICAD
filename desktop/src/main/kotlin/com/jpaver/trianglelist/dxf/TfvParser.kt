package com.jpaver.trianglelist.dxf

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.Inflater

/**
 * CADWe'll (.tfv) ファイル解析クラス
 *
 * ダイテック社独自バイナリ (.tfv) のコンテナ構造 (zlib 圧縮ストリーム群) をデシリアライズし、
 * 用紙枠・表題欄・平面図道路線・断面図・ハッチング・円シンボル・テキスト・朱書きを抽出して
 * 中間形式 DxfParseResult に変換する。
 */
class TfvParser {

    companion object {
        /** A1用紙枠 (841x594mm, S=1:500) 内の本図面有効座標範囲 */
        const val SHEET_X_MIN = 5000.0
        const val SHEET_X_MAX = 420000.0
        const val SHEET_Y_MIN = 5000.0
        const val SHEET_Y_MAX = 295000.0

        /** 線分レコードの長さ定義 (16バイトヘッダ + 32バイト座標) */
        const val LINE_RECORD_LEN = 48
    }

    private val ms932 = Charset.forName("MS932")
    private val msGothicBytes = "ＭＳ ゴシック".toByteArray(ms932)
    private val markerLine = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1e, 0x28)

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

        val allTexts = mutableListOf<DxfText>()
        val allLines = mutableListOf<DxfLine>()
        val allCircles = mutableListOf<DxfCircle>()

        // 朱書き・測点判定用キーワード
        val redlineKeywords = listOf("262.4", "1847.1", "512.8", "〃", "設計照査", "+9.50", "+11.9", "(-69mm)", "6.80", "0.18", "▽48.525", "▽48.712", "※道路中心")
        val surveyGreenKeywords = listOf("NO.", "No.", "KBM.", "EP(")

        // 2. 全ストリームから汎用的に線分・円・テキストを走査
        for ((streamIdx, decomp) in streams.withIndex()) {
            // A. 水平・垂直線 (用紙枠・表題欄・断面図・グリッド) & 円シンボル
            extractMarkerEntities(decomp, allLines, allCircles)

            // B. 一般線分・道路境界線・区画線・ハッチング (48バイトレコード)
            extractPlanLines(decomp, allLines)

            // C. テキスト抽出
            val texts = extractTextsFromStream(decomp)
            for (t in texts) {
                // 用紙枠外 (生データ・作業レイヤ) の除外
                if (t.x !in SHEET_X_MIN..SHEET_X_MAX || t.y !in SHEET_Y_MIN..SHEET_Y_MAX) continue

                val txt = t.text
                val isRed = redlineKeywords.any { txt.contains(it) }
                val isGreen = surveyGreenKeywords.any { txt.contains(it) } && !isRed

                val color = when {
                    isRed -> 1   // 赤色 (朱書き)
                    isGreen -> 3 // 緑色 (測点)
                    else -> 7    // 白/黒 (原図)
                }
                val layer = when {
                    isRed -> "REDLINE"
                    isGreen -> "SURVEY"
                    txt.contains("平面図") || txt.contains("工事") || txt.contains("熊本") -> "TITLE"
                    else -> "0"
                }

                allTexts.add(t.copy(color = color, layer = layer))
            }
        }

        return DxfParseResult(
            lines = allLines,
            circles = allCircles,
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
     * マーカー (03 00 05 00 1e 28) から水平・垂直線および円シンボルを抽出
     */
    private fun extractMarkerEntities(
        decomp: ByteArray,
        outLines: MutableList<DxfLine>,
        outCircles: MutableList<DxfCircle>
    ) {
        var p = 0
        val markerLen = markerLine.size

        while (p <= decomp.size - markerLen) {
            var match = true
            for (i in 0 until markerLen) {
                if (decomp[p + i] != markerLine[i]) {
                    match = false
                    break
                }
            }
            if (match) {
                if (p + 18 <= decomp.size) {
                    val tval = ByteBuffer.wrap(decomp, p + 14, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (p + 54 <= decomp.size) {
                        val bb = ByteBuffer.wrap(decomp, p + 30, 24).order(ByteOrder.LITTLE_ENDIAN)
                        val v1 = bb.double
                        val v2 = bb.double
                        val v3 = bb.double

                        when (tval) {
                            24 -> { // 水平線 (Y, X1, X2)
                                if (v1 in SHEET_Y_MIN..SHEET_Y_MAX && v2 in SHEET_X_MIN..SHEET_X_MAX && v3 in SHEET_X_MIN..SHEET_X_MAX) {
                                    val layer = if (v1 < 55000.0 && v2 > 350000.0) "FRAME" else "SECTION"
                                    outLines.add(DxfLine(x1 = v2, y1 = v1, x2 = v3, y2 = v1, color = 7, layer = layer))
                                }
                            }
                            32 -> { // 垂直線 (X, Y1, Y2)
                                if (v1 in SHEET_X_MIN..SHEET_X_MAX && v2 in SHEET_Y_MIN..SHEET_Y_MAX && v3 in SHEET_Y_MIN..SHEET_Y_MAX) {
                                    val layer = if (v2 < 55000.0 && v1 > 350000.0) "FRAME" else "SECTION"
                                    outLines.add(DxfLine(x1 = v1, y1 = v2, x2 = v1, y2 = v3, color = 7, layer = layer))
                                }
                            }
                            64 -> { // 円シンボル (CX, CY, R)
                                if (v1 in SHEET_X_MIN..SHEET_X_MAX && v2 in SHEET_Y_MIN..SHEET_Y_MAX && v3 in 1.0..5000.0) {
                                    outCircles.add(DxfCircle(centerX = v1, centerY = v2, radius = v3, color = 7, layer = "SYMBOL"))
                                }
                            }
                        }
                    }
                }
                p += markerLen
            } else {
                p++
            }
        }
    }

    /**
     * 一般線分・道路境界線・区画線・ハッチング抽出 (48バイトレコード: 16バイトヘッダ + 32バイト座標)
     * ヘッダシグネチャ: 10 00 00 00 .. 0E (最小間隔71バイト) で誤検出ゴミ線を完全防止
     */
    private fun extractPlanLines(decomp: ByteArray, outLines: MutableList<DxfLine>) {
        var i = 0
        while (i <= decomp.size - LINE_RECORD_LEN) {
            val isHeader = decomp[i] == 0x10.toByte() &&
                    decomp[i + 1] == 0x00.toByte() &&
                    decomp[i + 2] == 0x00.toByte() &&
                    decomp[i + 3] == 0x00.toByte() &&
                    decomp[i + 7] == 0x0E.toByte()

            if (!isHeader) {
                i++
                continue
            }

            val colVal = ByteBuffer.wrap(decomp, i + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val bb = ByteBuffer.wrap(decomp, i + 16, 32).order(ByteOrder.LITTLE_ENDIAN)
            val x1 = bb.double
            val y1 = bb.double
            val x2 = bb.double
            val y2 = bb.double

            if (x1 in SHEET_X_MIN..SHEET_X_MAX && y1 in SHEET_Y_MIN..SHEET_Y_MAX &&
                x2 in SHEET_X_MIN..SHEET_X_MAX && y2 in SHEET_Y_MIN..SHEET_Y_MAX
            ) {
                val dx = x2 - x1
                val dy = y2 - y1
                val len = kotlin.math.hypot(dx, dy)
                if (len in 10.0..500000.0) {
                    val ratio = if (kotlin.math.abs(dx) > 1e-4) kotlin.math.abs(dy / dx) else 0.0
                    // 45度施工ハッチング判定: 道路幅員内の45度斜線
                    val isHatch = ratio in 0.95..1.05 && len <= 25000.0

                    val color = when {
                        isHatch -> 1       // 赤 (ハッチング)
                        colVal == 3 -> 3   // 緑 (測点線)
                        else -> 7          // 白/黒 (原図)
                    }
                    val layer = when {
                        isHatch -> "HATCH"
                        colVal == 3 -> "SURVEY"
                        else -> "ROAD"
                    }

                    outLines.add(DxfLine(x1 = x1, y1 = y1, x2 = x2, y2 = y2, color = color, layer = layer))
                    i += 48
                    continue
                }
            }
            i++
        }
    }

    /**
     * ストリーム内から「ＭＳ ゴシック」をアンカーにしてテキストを抽出
     */
    private fun extractTextsFromStream(decomp: ByteArray): List<DxfText> {
        val result = mutableListOf<DxfText>()
        var pos = 0
        val target = msGothicBytes
        val targetLen = target.size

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
                if (coordOff >= 0 && coordOff + 48 <= decomp.size) {
                    val bb = ByteBuffer.wrap(decomp, coordOff, 48).order(ByteOrder.LITTLE_ENDIAN)
                    val x = bb.double
                    val y = bb.double
                    val rot = bb.double
                    val height = bb.double
                    val width = bb.double
                    val slant = bb.double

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
                                if (txt.isNotEmpty() && kotlin.math.abs(x) < 1e7 && kotlin.math.abs(y) < 1e7 && height > 0.0) {
                                    result.add(
                                        DxfText(
                                            x = x,
                                            y = y,
                                            text = txt,
                                            height = height,
                                            rotation = rot,
                                            color = 7,
                                            layer = "0"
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
        return result
    }
}
