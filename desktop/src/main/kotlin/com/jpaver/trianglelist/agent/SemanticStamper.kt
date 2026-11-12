package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.SfcParser
import java.awt.image.BufferedImage
import java.io.File
import java.nio.charset.Charset
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min

/**
 * CADセマンティック・スタンプエンジン (Semantic Stamper)
 *
 * 標題欄(タイトル枠)の上端、主図面名の横など、図面上の「意味的なランドマーク」を
 * 基準として、縮尺や作図座標系を完全自動隠蔽した上で朱書き・文字を自動配置する。
 * オプションで配置周辺領域の局所クロップPNG（高解像度プレビュー）を自動生成し、
 * AIエージェントおよび人間が即座に目視検証（セルフチェック）できるループを提供する。
 */
object SemanticStamper {

    data class StampOptions(
        val text: String,
        val anchor: String = "title-box-top",      // "title-box-top", "title-box-top-left", "title-box-top-right", "title-right", "title-left"
        val marginMm: Double = 3.0,               // 基準枠・文字からの余白 (mm)
        val heightMm: Double = 5.0,               // 用紙上の文字高さ (mm)
        val colorName: String = "red",            // "red", "yellow", "white"
        val layer: String = "C-TTL",              // SFC出力レイヤ (既定: C-TTL)
        val alignH: Int? = null,                  // 0=下左, 1=下中央, 2=下右 (null=アンカー規定)
        val cropPng: File? = null                 // 局所クロップ画像の出力先
    )

    data class StampResult(
        val success: Boolean,
        val message: String,
        val placedXMm: Double,
        val placedYMm: Double,
        val placedXDrawing: Double,
        val placedYDrawing: Double,
        val heightMm: Double,
        val heightDrawing: Double,
        val cropPngFile: File? = null
    )

    private val MS932 = Charset.forName("MS932")

    /**
     * SFCファイルへ意味的アンカー指定で文字をスタンプし、新ファイルへ安全に出力する。
     */
    fun stamp(inputFile: File, outputFile: File, options: StampOptions): StampResult {
        require(inputFile.isFile) { "入力ファイルが見つかりません: ${inputFile.path}" }
        val sfcText = inputFile.readText(MS932)
        return stampText(sfcText, outputFile, options)
    }

    /**
     * SFC文字列へスタンプして出力ファイルへアトミック書き出しする。
     */
    fun stampText(sfcContent: String, outputFile: File, options: StampOptions): StampResult {
        // 1. 空間レイアウトの解析
        val layout = SpatialLayoutInspector.inspect(sfcContent)

        // 2. アンカー位置（用紙mm座標）の決定
        val anchorPoint = layout.anchors[options.anchor]
            ?: layout.anchors["title-box-top"]
            ?: error("有効なアンカーが見つかりません: ${options.anchor}")

        val targetXMm: Double
        val targetYMm: Double
        val finalAlignH: Int = options.alignH ?: anchorPoint.defaultAlignH

        when (options.anchor) {
            "title-box-top" -> {
                targetXMm = layout.titleBoxMm.centerX
                targetYMm = layout.titleBoxMm.y1 + options.marginMm
            }
            "title-box-top-left" -> {
                targetXMm = layout.titleBoxMm.x0
                targetYMm = layout.titleBoxMm.y1 + options.marginMm
            }
            "title-box-top-right" -> {
                targetXMm = layout.titleBoxMm.x1
                targetYMm = layout.titleBoxMm.y1 + options.marginMm
            }
            "title-right" -> {
                val tb = layout.mainTitleBoundsMm ?: error("主図面名が検出できないため title-right は指定できません")
                targetXMm = tb.x1 + options.marginMm
                targetYMm = tb.y0
            }
            "title-left" -> {
                val tb = layout.mainTitleBoundsMm ?: error("主図面名が検出できないため title-left は指定できません")
                targetXMm = tb.x0 - options.marginMm
                targetYMm = tb.y0
            }
            else -> {
                targetXMm = anchorPoint.xMm
                targetYMm = anchorPoint.yMm
            }
        }

        // 3. 作図座標への自動スケーリング変換
        val sfcUnitMultiplier = layout.sfcUnitMultiplier
        val sfcX = targetXMm * sfcUnitMultiplier
        val sfcY = targetYMm * sfcUnitMultiplier
        val sfcH = options.heightMm * sfcUnitMultiplier
        val textWeight = SpatialLayoutInspector.stringWidthWeight(options.text)
        val sfcW = textWeight * sfcH

        // 4. SFCテキストフィーチャ文字列の生成
        val sfcColor = when (options.colorName.lowercase()) {
            "yellow" -> "4"
            "white" -> "7"
            else -> "2" // red
        }
        val sfcAlign = when (finalAlignH) {
            1 -> "2" // 下中央
            2 -> "3" // 下右
            else -> "1" // 下左
        }

        // レイヤの解決 (名前 "C-TTL" から 1-based インデックス "1" への解決)
        val layerDefs = Regex("""#\d+\s*=\s*layer_feature\(\\?'([^'\\]*)\\?'""").findAll(sfcContent)
            .map { it.groupValues[1] }
            .toList()
        val resolvedLayer = if (options.layer.toIntOrNull() != null) {
            options.layer
        } else {
            val idx = layerDefs.indexOfFirst { it.equals(options.layer, ignoreCase = true) }
            if (idx >= 0) (idx + 1).toString() else "1"
        }

        val maxId = Regex("""#(\d+)\s*=""").findAll(sfcContent)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: 10000
        val newId = maxId + 10

        val font = if (options.text.contains("照査") || options.heightMm >= 7.0) "2" else "1"
        val us = java.util.Locale.US
        val line = "#$newId = text_string_feature('$resolvedLayer','$sfcColor','$font',\\\'${options.text}\\\','${"%.6f".format(us, sfcX)}','${"%.6f".format(us, sfcY)}','${"%.6f".format(us, sfcH)}','${"%.6f".format(us, sfcW)}','0.000000','0.00000000000000','0.00000000000000','$sfcAlign','1')"

        val newline = if (sfcContent.contains("\r\n")) "\r\n" else "\n"
        val newBlock = java.lang.StringBuilder()
            .append("/*SXF").append(newline)
            .append(line).append(newline)
            .append("SXF*/").append(newline)
            .toString()

        // 5. 挿入位置の決定:
        // 標題欄または参照テキストと同じ figure 内に配置するため、
        // 参照テキスト（工事箇所、熊本空港線など、または主図面名）のエンティティ直後を探索する
        val targetRefText = when {
            options.anchor.startsWith("title-right") || options.anchor.startsWith("title-left") -> layout.mainTitleText
            else -> listOf("工事箇所", "熊本空港線", "舗装補修", "図面名").firstOrNull { sfcContent.contains(it) }
        }

        val refRegex = targetRefText?.let {
            Regex("""/\*SXF[^\n]*\r?\n#[^\n]*\Q$it\E[^\n]*\r?\nSXF\*/\r?\n""")
        }
        val refMatch = refRegex?.find(sfcContent)

        val insertIdx = if (refMatch != null) {
            refMatch.range.last + 1
        } else {
            // フォールバック: drawing_sheet_feature の直前、または ENDSEC; 直前
            val sheetMatch = Regex("""/\*SXF[^\n]*\r?\n#\d+\s*=\s*drawing_sheet_feature\(""").find(sfcContent)
            sheetMatch?.range?.first ?: sfcContent.lastIndexOf("ENDSEC;")
        }

        val newContent = if (insertIdx in 0..sfcContent.length) {
            sfcContent.substring(0, insertIdx) + newBlock + sfcContent.substring(insertIdx)
        } else {
            sfcContent + newline + newBlock
        }

        // 6. SFC完全性検証 (機械監査)
        val validationResult = SfcIntegrityValidator.validateContent(newContent)
        if (!validationResult.isValid) {
            val errMsg = "SFC完全性検証エラー: " + validationResult.errors.joinToString("; ")
            return StampResult(false, errMsg, targetXMm, targetYMm, sfcX, sfcY, options.heightMm, sfcH)
        }

        // 7. アトミック書き出し
        outputFile.parentFile?.mkdirs()
        val tmpFile = File(outputFile.parentFile, "${outputFile.name}.tmp")
        try {
            tmpFile.writeText(newContent, MS932)
            java.nio.file.Files.move(
                tmpFile.toPath(),
                outputFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: Exception) {
            tmpFile.delete()
            return StampResult(false, "ファイル書き込み例外: ${e.message}", targetXMm, targetYMm, sfcX, sfcY, options.heightMm, sfcH)
        }

        // 7. 局所クロップ画像の生成 (自己検証用)
        var cropFileOut: File? = null
        if (options.cropPng != null) {
            try {
                cropFileOut = renderCropPreview(newContent, targetXMm, targetYMm, options.cropPng)
            } catch (e: Exception) {
                System.err.println("局所プレビュー生成警告: ${e.message}")
            }
        }

        val msg = "スタンプ成功: 「${options.text}」 用紙(${String.format(java.util.Locale.US, "%.1f", targetXMm)}mm, ${String.format(java.util.Locale.US, "%.1f", targetYMm)}mm) / 作図座標(${String.format(java.util.Locale.US, "%.2f", sfcX)}, ${String.format(java.util.Locale.US, "%.2f", sfcY)})"
        return StampResult(
            success = true,
            message = msg,
            placedXMm = targetXMm,
            placedYMm = targetYMm,
            placedXDrawing = sfcX,
            placedYDrawing = sfcY,
            heightMm = options.heightMm,
            heightDrawing = sfcH,
            cropPngFile = cropFileOut
        )
    }

    /**
     * スタンプ配置箇所の周辺を高解像度クロップPNG（4.0 px/mm）として書き出す。
     */
    private fun renderCropPreview(sfcContent: String, centerXMm: Double, centerYMm: Double, destPng: File): File {
        System.setProperty("java.awt.headless", "true")
        val parsed = SfcParser().parse(sfcContent)
        val sheetRect = com.jpaver.trianglelist.agent.DxfToSfc.findSheetRect(parsed)
        val k = sheetRect?.let { (it[2] - it[0]) / 841.0 } ?: 1.0
        val ox = sheetRect?.get(0) ?: 0.0
        val oy = sheetRect?.get(1) ?: 0.0

        val ppm = 4.0 // 4.0 px/mm
        val fullW = (841.0 * ppm).toInt()
        val fullH = (594.0 * ppm).toInt()

        val panel = AwtCadPanel()
        panel.setBounds(0, 0, fullW, fullH)
        panel.showGuides = false
        panel.setParseResult(parsed.copy(texts = parsed.texts.filter { it.text.isNotEmpty() }))
        val scale = ppm / k
        panel.setView(scale, -ox * scale, (oy + 594.0 * k) * scale)

        val fullImage = BufferedImage(fullW, fullH, BufferedImage.TYPE_INT_RGB).also { img ->
            val g = img.createGraphics()
            panel.paint(g)
            g.dispose()
        }

        // スタンプ周辺 160mm x 120mm 領域を切り出し
        val boxWidthMm = 180.0
        val boxHeightMm = 140.0
        val leftMm = max(0.0, centerXMm - boxWidthMm / 2.0)
        val bottomMm = max(0.0, centerYMm - boxHeightMm / 2.0)
        val rightMm = min(841.0, leftMm + boxWidthMm)
        val topMm = min(594.0, bottomMm + boxHeightMm)

        // 画像上では Y 軸が反転（上が0）
        val cropPxX = (leftMm * ppm).toInt().coerceIn(0, fullW - 10)
        val cropPxY = ((594.0 - topMm) * ppm).toInt().coerceIn(0, fullH - 10)
        val cropPxW = ((rightMm - leftMm) * ppm).toInt().coerceAtMost(fullW - cropPxX)
        val cropPxH = ((topMm - bottomMm) * ppm).toInt().coerceAtMost(fullH - cropPxY)

        val subImage = fullImage.getSubimage(cropPxX, cropPxY, cropPxW, cropPxH)
        destPng.parentFile?.mkdirs()
        ImageIO.write(subImage, "png", destPng)
        return destPng
    }
}
