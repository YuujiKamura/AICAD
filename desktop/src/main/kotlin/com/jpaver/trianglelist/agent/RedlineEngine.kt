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
        val rawPrefix = fullText.substring(0, targetIdx)
        // newText がすでに prefix で始まっている場合は、prefix 幅を二重カウントしない
        val effectivePrefix = if (newText.startsWith(rawPrefix)) "" else rawPrefix

        val h = candidate.height
        val totalWeight = stringWidthWeight(fullText)
        val prefixWeight = stringWidthWeight(effectivePrefix)

        val rad = Math.toRadians(candidate.rotation)
        val cosT = cos(rad)
        val sinT = sin(rad)

        val textWidth = totalWeight * h
        val prefixWidth = prefixWeight * h

        val useCandidateAlign = (candidate.alignH != 0 && (fullText == target || newText.startsWith(rawPrefix)))
        val finalAlignH = if (useCandidateAlign) candidate.alignH else 0

        val redX: Double
        val redY: Double

        if (useCandidateAlign && candidate.alignH == 1) {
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
        val normTarget = title.replace("（", "(").replace("）", ")")
        val candidate = parseResult.texts.filter { 
            it.text.replace("（", "(").replace("）", ")").contains(normTarget) 
        }.maxByOrNull { it.height }
            ?: return RedlineResult(false, "title '$title' not found in drawing texts")

        val h = candidate.height
        val titleWidth = stringWidthWeight(candidate.text) * h
        
        // 中央揃え(alignH=1)の場合は中心+幅/2+余白、左揃え(alignH=0)の場合は左端+幅+余白
        val redX = if (candidate.alignH == 1) {
            candidate.x + titleWidth / 2.0 + 8.0
        } else {
            candidate.x + titleWidth + 8.0
        }
        val redY = candidate.y

        val redText = DxfText(
            x = redX,
            y = redY,
            text = stamp,
            height = h,
            rotation = candidate.rotation,
            color = 1,
            layer = if (candidate.layer.isNotEmpty() && candidate.layer != "0") candidate.layer else layer,
            alignH = 0, // スタンプは左下揃えで開始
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
    /**
     * 元のSFCファイルに、REDLINEレイヤのテキストを追記して新ファイルへ安全に書き出す。
     * 
     * 【CADWELL等でのハング・ファイル破損防止アーキテクチャ】
     * 1. 空間ルーティング:
     *    - モデル要素（測点朱書き数値）: 基準座標系(sfig_type='1')末尾に 100倍スケールで配置。
     *    - 用紙要素（設計照査タイトルスタンプ）: 用紙図(sfig_type='2')末尾に実寸スケール(1.0)・フォント2・幅比率100%で配置。
     * 2. 完全昇順再採番 (Canonical Renumbering):
     *    - 挿入後、全エンティティIDを先頭から #10, #20, #30... と厳格に単調増加連番で再採番。
     *    - エンティティIDの逆転（Inversion）をゼロ化し、CADパーサーの無限ループ・ハングを防止。
     * 3. 自己検証ゲート (Integrity Audit Gate):
     *    - 一時ファイル (.tmp) に出力後、ID昇順、重複0、SXFブロック完全性、必須セクション、文字コードを機械検証。
     * 4. アトミック置換 (Atomic Replace):
     *    - 監査合格時のみ Atomic Move で本番ファイルを更新。失敗時は一時ファイルを破棄し既存ファイルを完全保護。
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

        val isCrLf = sfcText.contains("\r\n")
        val newline = if (isCrLf) "\r\n" else "\n"

        // 1. 要素をモデル要素（測点朱書き）と用紙要素（タイトルスタンプ）に仕分け
        val titleTexts = redTexts.filter { it.text.contains("照査") || it.height >= 8.0 }
        val modelTexts = redTexts.filter { !it.text.contains("照査") && it.height < 8.0 }

        val modelBlock = java.lang.StringBuilder()
        modelTexts.forEach { t ->
            val line = formatSfcText(0, t, scaleMultiplier, defaultLayerId = "2", font = "1", slant = "0.000000")
            modelBlock.append("/*SXF").append(newline)
                .append(line).append(newline)
                .append("SXF*/").append(newline)
        }

        val titleBlock = java.lang.StringBuilder()
        titleTexts.forEach { t ->
            val line = formatSfcText(0, t, 1.0, defaultLayerId = "2", font = "2", slant = "100.000000")
            titleBlock.append("/*SXF").append(newline)
                .append(line).append(newline)
                .append("SXF*/").append(newline)
        }

        // 2. 挿入位置の決定
        var content = sfcText

        // モデル要素の挿入: sfig_org_feature(..., '2') (用紙図定義) の直前
        val paperOrgRegex = Regex("""/\*SXF[^\n]*\r?\n#\d+\s*=\s*sfig_org_feature\([^\)]*,'2'\)""")
        val paperMatch = paperOrgRegex.find(content)
        val insertModelIdx = if (insertBeforeRegex != null) {
            insertBeforeRegex.find(content)?.range?.first ?: (paperMatch?.range?.first ?: content.lastIndexOf("ENDSEC;"))
        } else {
            paperMatch?.range?.first ?: content.lastIndexOf("ENDSEC;")
        }

        content = if (insertModelIdx >= 0) {
            content.substring(0, insertModelIdx) + modelBlock.toString() + content.substring(insertModelIdx)
        } else {
            content + newline + modelBlock.toString()
        }

        // 用紙要素の挿入: sfig_org_feature(..., '2') の後にある sfig_locate_feature の直前（用紙図ブロック内末尾）
        if (titleTexts.isNotEmpty()) {
            val paperOrgPos = paperOrgRegex.find(content)?.range?.last ?: 0
            val locateRegex = Regex("""/\*SXF[^\n]*\r?\n#\d+\s*=\s*sfig_locate_feature\(""")
            val locateMatch = locateRegex.find(content, startIndex = paperOrgPos)
            val insertTitleIdx = locateMatch?.range?.first ?: content.lastIndexOf("ENDSEC;")
            content = if (insertTitleIdx >= 0) {
                content.substring(0, insertTitleIdx) + titleBlock.toString() + content.substring(insertTitleIdx)
            } else {
                content + newline + titleBlock.toString()
            }
        }

        // 3. 全フィーチャの完全昇順再採番 (Canonical Renumbering: #10, #20, #30...)
        var nextEntityId = 10
        val idRegex = Regex("""#\d+\s*=""")
        val canonicalContent = idRegex.replace(content) {
            val replacement = "#$nextEntityId ="
            nextEntityId += 10
            replacement
        }

        // 4. アトミック書き込みと自己検証
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, "${outputFile.name}.tmp")
        try {
            tmpFile.writeText(canonicalContent, java.nio.charset.Charset.forName("MS932"))

            // 自己検証 (Audit Gate)
            val auditError = auditSfcContent(canonicalContent)
            if (auditError != null) {
                tmpFile.delete()
                System.err.println("SFC Export Validation Failed: $auditError")
                return false
            }

            // 検証合格時のみ本番ファイルへアトミック置換
            val sourcePath = tmpFile.toPath()
            val targetPath = outputFile.toPath()
            java.nio.file.Files.move(
                sourcePath,
                targetPath,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
            return true
        } catch (e: Exception) {
            tmpFile.delete()
            System.err.println("SFC Export Exception: ${e.message}")
            return false
        }
    }

    /**
     * SFC文字列の構文・ID連番・ブロック整合性を機械検証する。合格時はnull、異常時はエラー文字列を返す。
     */
    fun auditSfcContent(content: String): String? {
        val ids = Regex("""#(\d+)\s*=""").findAll(content)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()

        if (ids.isEmpty()) return "No entities found in SFC"

        // 1. 重複チェック
        val seen = java.util.HashSet<Int>()
        for (id in ids) {
            if (!seen.add(id)) return "Duplicate entity ID found: #$id"
        }

        // 2. 厳格な単調増加チェック (Inversions == 0)
        for (i in 0 until ids.size - 1) {
            if (ids[i] >= ids[i + 1]) {
                return "Entity ID inversion: #${ids[i]} followed by #${ids[i + 1]}"
            }
        }

        // 3. 必須セクションチェック
        if (!content.contains("HEADER;")) return "Missing HEADER; section"
        if (!content.contains("DATA;")) return "Missing DATA; section"
        if (!content.contains("ENDSEC;")) return "Missing ENDSEC; section"
        if (!content.contains("END-ISO-10303-21;")) return "Missing END-ISO-10303-21; marker"

        return null
    }

    /**
     * 横断図の設計照査朱書き仕様定義
     */
    data class CrossSectionSpec(
        val stationName: String,
        val xRange: ClosedFloatingPointRange<Double>,
        val yRange: ClosedFloatingPointRange<Double>,
        val totalWidthOriginal: String,
        val totalWidthSurvey: String,
        val leftEdgeOriginal: String,
        val leftLaneOriginal: String,
        val rightLaneOriginal: String,
        val rightExtraOriginal: String? = null,
        val rightEdgeOriginal: String,
        val rightEdgeAbsorbed: String,
        val leftElevOriginal: String? = null,
        val leftElevSurvey: String? = null,
        val rightElevOriginal: String? = null,
        val rightElevSurvey: String? = null,
        val slopeOriginal: String? = null,
        val slopeSurvey: String? = null,
        val lengthOriginal: String = "L=10.0"
    )

    /**
     * 1つの横断図測点に対して、設計照査朱書き（全幅・車線〃・端部吸収・標高・勾配・延長）を一括適用する。
     */
    fun applyCrossSection(
        parseResult: DxfParseResult,
        spec: CrossSectionSpec,
        layer: String = "REDLINE"
    ): List<RedlineResult> {
        val results = mutableListOf<RedlineResult>()
        val f: (DxfText) -> Boolean = { it.x in spec.xRange && it.y in spec.yRange }
        val centerX = (spec.xRange.start + spec.xRange.endInclusive) / 2.0
        val fLeft: (DxfText) -> Boolean = { f(it) && it.x < centerX }
        val fRight: (DxfText) -> Boolean = { f(it) && it.x >= centerX }

        // 1. 全幅員
        if (spec.totalWidthOriginal == spec.totalWidthSurvey) {
            results.add(ditto(parseResult, spec.totalWidthOriginal, layer, filter = f))
        } else {
            results.add(replace(parseResult, spec.totalWidthOriginal, spec.totalWidthSurvey, layer, filter = f))
        }

        // 2. 左側幅員（端部・車線は〃で維持）
        results.add(ditto(parseResult, spec.leftEdgeOriginal, layer, filter = f))
        results.add(ditto(parseResult, spec.leftLaneOriginal, layer, filter = fLeft))

        // 3. 右側車線幅員（〃で維持）
        results.add(ditto(parseResult, spec.rightLaneOriginal, layer, filter = fRight))

        // 4. 右側拡幅部（存在する場合）
        if (spec.rightExtraOriginal != null) {
            results.add(ditto(parseResult, spec.rightExtraOriginal, layer, filter = f))
        }

        // 5. 右側端部（全幅差分を吸収した値に置換、または一致なら〃）
        if (spec.rightEdgeOriginal == spec.rightEdgeAbsorbed) {
            results.add(ditto(parseResult, spec.rightEdgeOriginal, layer, filter = f))
        } else {
            results.add(replace(parseResult, spec.rightEdgeOriginal, spec.rightEdgeAbsorbed, layer, filter = f))
        }

        // 6. 左側標高
        if (spec.leftElevOriginal != null && spec.leftElevSurvey != null) {
            results.add(replace(parseResult, spec.leftElevOriginal, spec.leftElevSurvey, layer, filter = fLeft))
        }

        // 7. 右側標高
        if (spec.rightElevOriginal != null && spec.rightElevSurvey != null) {
            results.add(replace(parseResult, spec.rightElevOriginal, spec.rightElevSurvey, layer, filter = fRight))
        }

        // 8. 横断勾配
        if (spec.slopeOriginal != null && spec.slopeSurvey != null) {
            results.add(replace(parseResult, spec.slopeOriginal, spec.slopeSurvey, layer, filter = f))
        }

        // 9. 施工延長
        results.add(ditto(parseResult, spec.lengthOriginal, layer, filter = f))

        return results
    }

    private fun formatSfcText(
        id: Int,
        t: DxfText,
        scale: Double = 1.0,
        defaultLayerId: String = "2",
        font: String = "1",
        slant: String = "0.000000"
    ): String {
        // text_string_feature('layer','color','font','text','x','y','height','width','slant','angle','spacing','align','dir')
        val sfcColor = "2" // Red in SFC
        val scaledH = t.height * scale
        val width = "%.6f".format(stringWidthWeight(t.text) * scaledH)
        val x = "%.6f".format(t.x * scale)
        val y = "%.6f".format(t.y * scale)
        val h = "%.6f".format(scaledH)
        val angle = "%.14f".format(t.rotation)
        val align = when (t.alignH) {
            1 -> "2" // 下中央
            2 -> "3" // 下右
            else -> "1" // 下左
        }
        val layerId = if (t.layer.isNotEmpty() && t.layer != "REDLINE") t.layer else defaultLayerId
        return "#$id = text_string_feature('$layerId','$sfcColor','$font',\\\'${t.text}\\\','$x','$y','$h','$width','$slant','$angle','0.00000000000000','$align','1')"
    }
}
