package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.charset.Charset
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class No24CrossSectionRedlineTest {

    private val sourceSfcPath = """I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\提供資料1（9.18）\図面\02＿横断図（1）.SFC"""
    private val outputDir = File("build/redline_test")

    @Test
    fun `NO24横断図に今回測量データを自動朱書きして検証画像を生成する`() {
        val sourceFile = File(sourceSfcPath)
        if (!sourceFile.exists()) {
            println("Skip: Source SFC file not found on disk")
            return
        }

        outputDir.mkdirs()
        AgentLayers.clearAll()

        // 1. 原本SFCをパース
        val parser = SfcParser()
        val originalText = sourceFile.readText(Charset.forName("MS932"))
        val baseParsed = parser.parse(originalText)

        // NO.24 領域のフィルタ (X in [480, 605], Y in [110, 205])
        val no24Filter: (DxfText) -> Boolean = { t ->
            t.x in 480.0..605.0 && t.y in 110.0..205.0
        }

        println("=== NO.24 原設計テキスト一覧 ===")
        val no24Texts = baseParsed.texts.filter(no24Filter)
        no24Texts.forEach {
            println("  '${it.text}' at (${it.x}, ${it.y}) H=${it.height}")
        }
        assertTrue(no24Texts.isNotEmpty(), "NO.24のテキストが存在すること")

        // 2. 朱書きエンジンによる各項目の直上吸着配置
        // (1) 全幅員: 原設計 6.85 -> 実測 6.80
        val r1 = RedlineEngine.replace(baseParsed, "6.85", "6.80", filter = no24Filter)
        assertTrue(r1.success, "全幅員 6.85 -> 6.80 朱書き成功: ${r1.message}")

        // (2) 左車線幅員: 原設計 3.24 -> 実測 3.36 (X < 550)
        val leftLaneFilter: (DxfText) -> Boolean = { no24Filter(it) && it.x < 550.0 }
        val r2 = RedlineEngine.replace(baseParsed, "3.24", "3.36", filter = leftLaneFilter)
        assertTrue(r2.success, "左車線幅員 3.24 -> 3.36 朱書き成功: ${r2.message}")

        // (3) 右車線幅員: 原設計 3.26 -> 実測 3.44 (X > 550)
        val rightLaneFilter: (DxfText) -> Boolean = { no24Filter(it) && it.x > 550.0 }
        val r3 = RedlineEngine.replace(baseParsed, "3.26", "3.44", filter = rightLaneFilter)
        assertTrue(r3.success, "右車線幅員 3.26 -> 3.44 朱書き成功: ${r3.message}")

        // (4) 側溝幅員: 原設計 0.12 -> 〃 (同上)
        val r4 = RedlineEngine.ditto(baseParsed, "0.12", filter = no24Filter)
        assertTrue(r4.success, "側溝幅員 0.12 -> 〃 朱書き成功: ${r4.message}")

        // (5) 路肩幅員: 原設計 0.23 -> 〃 (同上)
        val r5 = RedlineEngine.ditto(baseParsed, "0.23", filter = no24Filter)
        assertTrue(r5.success, "路肩幅員 0.23 -> 〃 朱書き成功: ${r5.message}")

        // (6) 左側標高: 原設計 ▽48.52 -> 実測 ▽48.455 (X < 540)
        val r6 = RedlineEngine.replace(baseParsed, "48.52", "▽48.455", filter = leftLaneFilter)
        assertTrue(r6.success, "左側標高 ▽48.52 -> ▽48.455 朱書き成功: ${r6.message}")

        // (7) 右側標高: 原設計 ▽48.67 -> 実測 ▽48.624 (X > 550)
        val r7 = RedlineEngine.replace(baseParsed, "48.67", "▽48.624", filter = rightLaneFilter)
        assertTrue(r7.success, "右側標高 ▽48.67 -> ▽48.624 朱書き成功: ${r7.message}")

        // (8) 横断勾配: 原設計 2.19% -> 実測 2.5%
        val r8 = RedlineEngine.replace(baseParsed, "2.19%", "2.5%", filter = no24Filter)
        assertTrue(r8.success, "横断勾配 2.19% -> 2.5% 朱書き成功: ${r8.message}")

        // (9) 施工延長: 原設計 L=10.0 -> 〃 (同上)
        val r9 = RedlineEngine.ditto(baseParsed, "L=10.0", filter = no24Filter)
        assertTrue(r9.success, "施工延長 L=10.0 -> 〃 朱書き成功: ${r9.message}")

        // (10) 表題スタンプ: 横断図(1) の横に （設計照査）
        val r10 = RedlineEngine.shousa(baseParsed, "横断図(1)")
        println("表題スタンプ結果: ${r10.message}")

        val redTexts = RedlineEngine.list()
        println("配置された朱書きテキスト数: ${redTexts.size}")
        redTexts.forEach {
            println("  [朱書き] '${it.text}' at (${it.x}, ${it.y}), color=${it.color}")
        }
        assertTrue(redTexts.size >= 9, "最低9件以上の朱書きが配置されていること")

        // 3. SFC出力（別名検証ファイル）
        val outputSfcFile = File(outputDir, "02＿横断図（1）_NO24朱書き検証.SFC")
        val exportOk = RedlineEngine.exportSfc(
            sourceSfcFile = sourceFile,
            outputFile = outputSfcFile,
            scaleMultiplier = 100.0,
            insertBeforeRegex = Regex("""#\d+\s*=\s*sfig_locate_feature\('0',\\\'基準座標系""")
        )
        assertTrue(exportOk, "SFCエクスポートが成功すること")
        assertTrue(outputSfcFile.exists() && outputSfcFile.length() > 1000, "出力SFCが存在すること")
        println("Exported SFC: ${outputSfcFile.absolutePath} (${outputSfcFile.length()} bytes)")

        // 4. メモリ上で合成してレンダリング
        // baseParsed に redTexts を合成
        val mergedTexts = baseParsed.texts + redTexts
        val mergedResult = baseParsed.copy(texts = mergedTexts)

        // 4-1. 全体図面 PNG レンダリング (1682 x 1188)
        val totalW = 1682
        val totalH = 1188
        val fullPanel = AwtCadPanel()
        fullPanel.setBounds(0, 0, totalW, totalH)
        fullPanel.setParseResult(mergedResult)

        val fullImage = BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_RGB)
        val gFull = fullImage.createGraphics()
        gFull.color = Color.WHITE
        gFull.fillRect(0, 0, totalW, totalH)
        fullPanel.paint(gFull)
        gFull.dispose()

        val fullPng = File(outputDir, "02＿横断図（1）_全体朱書き.png")
        ImageIO.write(fullImage, "png", fullPng)
        println("Rendered Full PNG: ${fullPng.absolutePath} (${fullPng.length()} bytes)")

        // 4-2. NO.24 横断図の拡大フォーカス PNG レンダリング (高解像度 1400 x 900)
        // 用紙座標: X in [480, 610], Y in [110, 205]
        // 用紙サイズ 841 x 594 に対し、AwtCadPanel は (0,0) を左下または左上として描画する
        // AwtCadPanel の座標変換ロジックを確認し、NO.24 の矩形を正確に切り出す
        val cropImage = renderFocusedRegion(
            parsed = mergedResult,
            minX = 475.0, maxX = 615.0,
            minY = 110.0, maxY = 205.0,
            imgW = 1400, imgH = 950
        )
        val cropPng = File(outputDir, "02＿横断図（1）_NO24拡大フォーカス朱書き.png")
        ImageIO.write(cropImage, "png", cropPng)
        println("Rendered Focused NO.24 PNG: ${cropPng.absolutePath} (${cropPng.length()} bytes)")
        assertTrue(cropPng.exists() && cropPng.length() > 5000, "拡大フォーカス画像が生成されていること")

        // 5. 出力されたSFCファイルの再パース健全性検証 (Round-trip verification)
        val reparsed = parser.parse(outputSfcFile.readText(Charset.forName("MS932")))
        val reparsedRed = reparsed.texts.filter { it.color == 1 || (it.layer == "8" && it.text in listOf("6.80", "3.36", "3.44", "2.5%")) }
        println("Reparsed red texts count: ${reparsedRed.size}")
        assertTrue(reparsedRed.size >= 4, "再パース後も朱書きテキストが正しく抽出されること")
    }

    /**
     * 指定された図面領域 (minX..maxX, minY..maxY) を高解像度でレンダリングするヘルパー
     */
    private fun renderFocusedRegion(
        parsed: DxfParseResult,
        minX: Double, maxX: Double,
        minY: Double, maxY: Double,
        imgW: Int, imgH: Int
    ): BufferedImage {
        val img = BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color.WHITE
        g.fillRect(0, 0, imgW, imgH)

        val padding = 40.0
        val drawW = imgW - 2 * padding
        val drawH = imgH - 2 * padding

        val modelW = maxX - minX
        val modelH = maxY - minY
        val scale = minOf(drawW / modelW, drawH / modelH)

        // 座標変換: CAD (X, Y) -> Screen (sx, sy) (Y軸反転: CADはY上が正、画面はY下が正)
        fun toScreenX(x: Double): Double = padding + (x - minX) * scale
        fun toScreenY(y: Double): Double = padding + (maxY - y) * scale

        // 1. 線分の描画
        g.color = Color.BLACK
        parsed.lines.forEach { line ->
            if ((line.x1 in minX..maxX || line.x2 in minX..maxX) &&
                (line.y1 in minY..maxY || line.y2 in minY..maxY)) {
                val x1 = toScreenX(line.x1).toInt()
                val y1 = toScreenY(line.y1).toInt()
                val x2 = toScreenX(line.x2).toInt()
                val y2 = toScreenY(line.y2).toInt()
                g.color = if (line.color == 1) Color.RED else Color.DARK_GRAY
                g.drawLine(x1, y1, x2, y2)
            }
        }

        // 2. ポリラインの描画
        parsed.lwPolylines.forEach { pl ->
            val pts = pl.vertices
            if (pts.any { it.first in minX..maxX && it.second in minY..maxY }) {
                g.color = if (pl.color == 1) Color.RED else Color.DARK_GRAY
                for (i in 0 until pts.size - 1) {
                    val p1 = pts[i]
                    val p2 = pts[i + 1]
                    g.drawLine(
                        toScreenX(p1.first).toInt(), toScreenY(p1.second).toInt(),
                        toScreenX(p2.first).toInt(), toScreenY(p2.second).toInt()
                    )
                }
                if (pl.isClosed && pts.size > 2) {
                    val p1 = pts.last()
                    val p2 = pts.first()
                    g.drawLine(
                        toScreenX(p1.first).toInt(), toScreenY(p1.second).toInt(),
                        toScreenX(p2.first).toInt(), toScreenY(p2.second).toInt()
                    )
                }
            }
        }

        // 3. テキストの描画
        parsed.texts.forEach { t ->
            if (t.x in minX..maxX && t.y in minY..maxY) {
                val sx = toScreenX(t.x)
                val sy = toScreenY(t.y)
                val fontSize = (t.height * scale).toFloat().coerceAtLeast(10f)
                val isRed = t.color == 1 || t.layer == "REDLINE"
                g.color = if (isRed) Color.RED else Color(30, 30, 30)
                g.font = java.awt.Font("MS Gothic", if (isRed) java.awt.Font.BOLD else java.awt.Font.PLAIN, fontSize.toInt())
                
                // 回転対応
                val rad = Math.toRadians(-t.rotation) // 画面Y下向きのため回転反転
                val oldT = g.transform
                g.translate(sx, sy)
                if (t.rotation != 0.0) {
                    g.rotate(rad)
                }
                g.drawString(t.text, 0, 0)
                g.transform = oldT
            }
        }

        // 4. 外枠とスケール・タイトル情報
        g.color = Color.LIGHT_GRAY
        g.drawRect(5, 5, imgW - 10, imgH - 10)
        g.color = Color.BLUE
        g.font = java.awt.Font("MS Gothic", java.awt.Font.BOLD, 16)
        g.drawString("【実地検証】NO.24 横断図 設計照査朱書き (AICAD Redline Engine)", 20, 25)

        g.dispose()
        return img
    }
}
