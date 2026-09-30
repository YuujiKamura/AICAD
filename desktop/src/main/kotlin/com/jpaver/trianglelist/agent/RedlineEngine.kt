package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

/**
 * AICAD 赤書き（朱書き）エンジン
 *
 * ユーザー指定の数値や文言の直上に、赤文字（朱書き）を自動吸着配置する。
 * 正解完成品SFCおよびPDFの幾何解析に基づき、元テキストのベースライン・回転角・
 * 文字種別幅（CJK=1.0H, 半角=0.5H）から算出した正確なオフセット（法線 +1.0895H）で配置する。
 */
object RedlineEngine {

    data class RedlineResult(
        val success: Boolean,
        val message: String,
        val createdTexts: List<DxfText> = emptyList()
    )

    /**
     * 文字列中の各文字の相対幅比率を計算 (全角=1.0, 半角・スペース=0.5)
     */
    fun charWidthWeight(c: Char): Double {
        val code = c.code
        // ASCII 半角
        if (code in 0x20..0x7E) return 0.5
        // 半角カタカナ
        if (code in 0xFF61..0xFF9F) return 0.5
        // 全角
        return 1.0
    }

    /**
     * 文字列の概算幅（文字高 H を乗算する前の重み合計）
     */
    fun stringWidthWeight(s: String): Double {
        return s.sumOf { charWidthWeight(it) }
    }

    /**
     * target を含むテキストを検索し、target 部分の直上に newText を赤色で配置する。
     */
    fun replace(
        parseResult: DxfParseResult,
        target: String,
        newText: String,
        layer: String = "REDLINE",
        filter: (DxfText) -> Boolean = { true }
    ): RedlineResult {
        val candidate = parseResult.texts.filter(filter).firstOrNull { it.text.contains(target) }
            ?: return RedlineResult(false, "target '$target' not found in drawing texts")

        val fullText = candidate.text
        val targetIdx = fullText.indexOf(target)
        val prefix = fullText.substring(0, targetIdx)

        val h = candidate.height
        val totalWeight = stringWidthWeight(fullText)
        val prefixWeight = stringWidthWeight(prefix)

        val rad = Math.toRadians(candidate.rotation)
        val cosT = cos(rad)
        val sinT = sin(rad)

        val textWidth = totalWeight * h
        val prefixWidth = prefixWeight * h

        val useCandidateAlign = (fullText == target && candidate.alignH != 0)
        val finalAlignH = if (useCandidateAlign) candidate.alignH else 0

        val redX: Double
        val redY: Double

        if (useCandidateAlign) {
            val vOffset = 1.0895 * h
            redX = candidate.x - vOffset * sinT
            redY = candidate.y + vOffset * cosT
        } else {
            val leftX = when (candidate.alignH) {
                1 -> candidate.x - textWidth / 2.0 * cosT
                2 -> candidate.x - textWidth * cosT
                else -> candidate.x
            }
            val leftY = when (candidate.alignH) {
                1 -> candidate.y - textWidth / 2.0 * sinT
                2 -> candidate.y - textWidth * sinT
                else -> candidate.y
            }
            val targetBaseX = leftX + prefixWidth * cosT
            val targetBaseY = leftY + prefixWidth * sinT
            val vOffset = 1.0895 * h
            redX = targetBaseX - vOffset * sinT
            redY = targetBaseY + vOffset * cosT
        }

        val redText = DxfText(
            x = redX,
            y = redY,
            text = newText,
            height = h,
            rotation = candidate.rotation,
            color = 1, // AutoCAD Red (1)
            layer = if (candidate.layer.isNotEmpty() && candidate.layer != "0") candidate.layer else layer,
            alignH = finalAlignH,
            alignV = candidate.alignV
        )

        AgentLayers.add(layer, listOf(redText))
        val posStr = "(${String.format(java.util.Locale.US, "%.2f", redX)}, ${String.format(java.util.Locale.US, "%.2f", redY)})"
        return RedlineResult(true, "added redline '$newText' above '$target' at $posStr", listOf(redText))
    }

    /**
     * 変更のない数値 target の中央直上に 〃 (同上) を赤色で配置する。
     */
    fun ditto(
        parseResult: DxfParseResult,
        target: String,
        layer: String = "REDLINE",
        filter: (DxfText) -> Boolean = { true }
    ): RedlineResult {
        val candidate = parseResult.texts.filter(filter).firstOrNull { it.text.contains(target) }
            ?: return RedlineResult(false, "target '$target' not found in drawing texts")

        val fullText = candidate.text
        val targetIdx = fullText.indexOf(target)
        val prefix = fullText.substring(0, targetIdx)

        val h = candidate.height
        val rad = Math.toRadians(candidate.rotation)
        val cosT = cos(rad)
        val sinT = sin(rad)
        val vOffset = 1.0895 * h

        val useCandidateAlign = (fullText == target && candidate.alignH == 1)
        val redX: Double
        val redY: Double
        val finalAlignH: Int

        if (useCandidateAlign) {
            redX = candidate.x - vOffset * sinT
            redY = candidate.y + vOffset * cosT
            finalAlignH = 1
        } else {
            val totalWeight = stringWidthWeight(fullText)
            val prefixWeight = stringWidthWeight(prefix)
            val targetWeight = stringWidthWeight(target)
            val dittoWeight = stringWidthWeight("〃")

            val textWidth = totalWeight * h
            val prefixWidth = prefixWeight * h
            val targetWidth = targetWeight * h
            val dittoWidth = dittoWeight * h

            val leftX = when (candidate.alignH) {
                1 -> candidate.x - textWidth / 2.0 * cosT
                2 -> candidate.x - textWidth * cosT
                else -> candidate.x
            }
            val leftY = when (candidate.alignH) {
                1 -> candidate.y - textWidth / 2.0 * sinT
                2 -> candidate.y - textWidth * sinT
                else -> candidate.y
            }

            val centerOffset = prefixWidth + (targetWidth - dittoWidth) / 2.0
            val targetBaseX = leftX + centerOffset * cosT
            val targetBaseY = leftY + centerOffset * sinT

            redX = targetBaseX - vOffset * sinT
            redY = targetBaseY + vOffset * cosT
            finalAlignH = 0
        }

        val redText = DxfText(
            x = redX,
            y = redY,
            text = "〃",
            height = h,
            rotation = candidate.rotation,
            color = 1,
            layer = if (candidate.layer.isNotEmpty() && candidate.layer != "0") candidate.layer else layer,
            alignH = finalAlignH,
            alignV = candidate.alignV
        )

        AgentLayers.add(layer, listOf(redText))
        val posStr = "(${String.format(java.util.Locale.US, "%.2f", redX)}, ${String.format(java.util.Locale.US, "%.2f", redY)})"
        return RedlineResult(true, "added ditto '〃' above '$target' at $posStr", listOf(redText))
    }

    /**
     * 表題欄のタイトル (既定: "平面図") を探し、その右横に「（設計照査）」を配置する。
     */
    fun shousa(
        parseResult: DxfParseResult,
        title: String = "平面図",
        stamp: String = "（設計照査）",
        layer: String = "REDLINE"
    ): RedlineResult {
        val candidate = parseResult.texts.filter { it.text.contains(title) }
            .maxByOrNull { it.height }
            ?: return RedlineResult(false, "title '$title' not found in drawing texts")

        val h = candidate.height
        val titleWidth = stringWidthWeight(candidate.text) * h
        
        val redX = candidate.x + titleWidth + 8.0
        val redY = candidate.y

        val redText = DxfText(
            x = redX,
            y = redY,
            text = stamp,
            height = h,
            rotation = candidate.rotation,
            color = 1,
            layer = layer,
            alignH = candidate.alignH,
            alignV = candidate.alignV
        )

        AgentLayers.add(layer, listOf(redText))
        val posStr = "(${String.format(java.util.Locale.US, "%.2f", redX)}, ${String.format(java.util.Locale.US, "%.2f", redY)})"
        return RedlineResult(true, "added stamp '$stamp' next to '$title' at $posStr", listOf(redText))
    }

    /**
     * 現在配置されている赤書きテキストの一覧を取得する。
     */
    fun list(layer: String = "REDLINE"): List<DxfText> {
        return AgentLayers.flat()
            .filter { it.first == layer && it.second is DxfText }
            .map { it.second as DxfText }
    }

    /**
     * 赤書きレイヤをクリアする。
     */
    fun clear(layer: String = "REDLINE") {
        AgentLayers.clear(layer)
    }

    /**
     * 元のSFCファイルに、REDLINEレイヤのテキストを追記して新ファイルへ書き出す。
     * 部分図（sfig）内に書き込む場合は scaleMultiplier (例: 100.0) を指定し、
     * 該当 sfig_locate_feature の直前等に挿入できる。
     */
    fun exportSfc(
        sourceSfcFile: File,
        outputFile: File,
        layer: String = "REDLINE",
        scaleMultiplier: Double = 1.0,
        insertBeforeRegex: Regex? = null
    ): Boolean {
        if (!sourceSfcFile.exists()) return false
        val sfcText = sourceSfcFile.readText(java.nio.charset.Charset.forName("MS932"))

        val redTexts = list(layer)
        if (redTexts.isEmpty()) {
            outputFile.writeText(sfcText, java.nio.charset.Charset.forName("MS932"))
            return true
        }

        val maxId = Regex("""#(\d+)\s*=""").findAll(sfcText)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: 50000

        var nextId = maxId + 10

        val isCrLf = sfcText.contains("\r\n")
        val newline = if (isCrLf) "\r\n" else "\n"

        val insertedBlock = java.lang.StringBuilder()
        redTexts.forEach { t ->
            val line = formatSfcText(nextId, t, scaleMultiplier, defaultLayerId = "2")
            insertedBlock.append("/*SXF").append(newline)
                .append(line).append(newline)
                .append("SXF*/").append(newline)
            nextId += 10
        }

        val sb = java.lang.StringBuilder()
        val insertIdx = if (insertBeforeRegex != null) {
            val m = insertBeforeRegex.find(sfcText)
            m?.range?.first ?: sfcText.lastIndexOf("ENDSEC;")
        } else {
            sfcText.lastIndexOf("ENDSEC;")
        }

        if (insertIdx < 0) {
            sb.append(sfcText).append(newline).append(insertedBlock)
        } else {
            sb.append(sfcText.substring(0, insertIdx))
            sb.append(insertedBlock)
            sb.append(sfcText.substring(insertIdx))
        }

        outputFile.parentFile?.mkdirs()
        outputFile.writeText(sb.toString(), java.nio.charset.Charset.forName("MS932"))
        return true
    }

    private fun formatSfcText(id: Int, t: DxfText, scale: Double = 1.0, defaultLayerId: String = "2"): String {
        // text_string_feature('layer','color','font','text','x','y','height','width','slant','angle','spacing','align','dir')
        val sfcColor = "2" // Red in SFC
        val font = "1"
        val scaledH = t.height * scale
        val width = "%.6f".format(stringWidthWeight(t.text) * scaledH)
        val x = "%.6f".format(t.x * scale)
        val y = "%.6f".format(t.y * scale)
        val h = "%.6f".format(scaledH)
        val angle = "%.14f".format(t.rotation)
        val slant = "0.000000" // 直立書体 (原本黒書きと完全同一)
        val align = when (t.alignH) {
            1 -> "2" // 下中央
            2 -> "3" // 下右
            else -> "1" // 下左
        }
        val layerId = if (t.layer.isNotEmpty() && t.layer != "REDLINE") t.layer else defaultLayerId
        return "#$id = text_string_feature('$layerId','$sfcColor','$font',\\\'${t.text}\\\','$x','$y','$h','$width','$slant','$angle','0.00000000000000','$align','1')"
    }
}
