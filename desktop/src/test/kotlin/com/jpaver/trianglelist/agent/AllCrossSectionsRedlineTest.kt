package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.charset.Charset
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

class AllCrossSectionsRedlineTest {

    private val baseDrawingDir = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\提供資料1（9.18）\図面""")
    private val deployDir = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図""")
    private val outputDir = File("build/redline_test_all")

    @Test
    fun `全15測点の横断図に工夫を凝らした設計照査朱書きを一括適用してSFCおよび検証画像を生成する`() {
        if (!baseDrawingDir.exists()) {
            println("Skip: Base drawing directory not found")
            return
        }

        outputDir.mkdirs()
        deployDir.mkdirs()

        // 1. 横断図（1）の全数朱書き (NO.21+10.50 〜 NO.27)
        processCrossSection1()

        // 2. 横断図（2）の全数朱書き (NO.28 〜 EP)
        processCrossSection2()

        // 3. 参考: 照査平面図のメインタイトルのレンダリング
        renderPlanTitle()
    }

    private fun renderPlanTitle() {
        val planFile = File(deployDir, "01＿平面図.SFC")
        if (!planFile.exists()) return
        val parsed = SfcParser().parse(planFile.readText(Charset.forName("MS932")))
        val img = renderFocusedRegion(
            parsed = parsed,
            minX = 350.0, maxX = 550.0,
            minY = 525.0, maxY = 565.0,
            title = "【参考：01_平面図 照査タイトル実物】",
            imgW = 1200, imgH = 400
        )
        ImageIO.write(img, "png", File(outputDir, "01_参考_平面図タイトル実物.png"))
        println("Rendered 01_参考_平面図タイトル実物.png")
    }

    private fun processCrossSection1() {
        println("\n==========================================")
        println("=== 02＿横断図（1）.SFC 朱書き処理開始 ===")
        println("==========================================")
        val sfcFile = File(baseDrawingDir, "02＿横断図（1）.SFC")
        assertTrue(sfcFile.exists(), "02＿横断図（1）.SFCが存在すること")

        AgentLayers.clearAll()
        val parser = SfcParser()
        val baseParsed = parser.parse(sfcFile.readText(Charset.forName("MS932")))

        // --- (1) NO.21+10.50 (X in 80..240, Y in 210..300) ---
        val f21: (DxfText) -> Boolean = { it.x in 80.0..240.0 && it.y in 210.0..300.0 }
        RedlineEngine.replace(baseParsed, "8.00", "7.60", filter = f21)
        RedlineEngine.ditto(baseParsed, "0.09", filter = f21)
        RedlineEngine.ditto(baseParsed, "3.23", filter = f21)
        RedlineEngine.ditto(baseParsed, "3.26", filter = f21)
        RedlineEngine.replace(baseParsed, "1.42", "1.02", filter = f21)
        RedlineEngine.replace(baseParsed, "▽48.35", "▽48.200", filter = f21)
        RedlineEngine.replace(baseParsed, "2.28%", "2.7%", filter = f21)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f21)

        // --- (2) NO.22 (X in 80..240, Y in 310..400) ---
        val f22: (DxfText) -> Boolean = { it.x in 80.0..240.0 && it.y in 310.0..400.0 }
        RedlineEngine.replace(baseParsed, "7.40", "7.05", filter = f22)
        RedlineEngine.ditto(baseParsed, "0.09", filter = f22)
        RedlineEngine.ditto(baseParsed, "3.23", filter = f22)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f22)
        RedlineEngine.replace(baseParsed, "0.84", "0.49", filter = f22)
        RedlineEngine.replace(baseParsed, "▽48.35", "▽48.284", filter = f22)
        RedlineEngine.replace(baseParsed, "2.28%", "2.5%", filter = f22)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f22)

        // --- (3) NO.23 (X in 80..240, Y in 410..510) ---
        val f23: (DxfText) -> Boolean = { it.x in 80.0..240.0 && it.y in 410.0..510.0 }
        val f23L: (DxfText) -> Boolean = { f23(it) && it.x < 150.0 }
        val f23R: (DxfText) -> Boolean = { f23(it) && it.x > 150.0 }
        RedlineEngine.replace(baseParsed, "6.83", "6.80", filter = f23)
        RedlineEngine.ditto(baseParsed, "0.10", filter = f23)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f23L)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f23R)
        RedlineEngine.replace(baseParsed, "0.25", "0.22", filter = f23)
        RedlineEngine.replace(baseParsed, "▽48.46", "▽48.384", filter = f23L)
        RedlineEngine.replace(baseParsed, "▽48.60", "▽48.555", filter = f23R)
        RedlineEngine.replace(baseParsed, "2.06%", "2.5%", filter = f23)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f23)

        // --- (4) NO.24 (X in 480..610, Y in 110..205) ---
        val f24: (DxfText) -> Boolean = { it.x in 480.0..610.0 && it.y in 110.0..205.0 }
        val f24L: (DxfText) -> Boolean = { f24(it) && it.x < 550.0 }
        val f24R: (DxfText) -> Boolean = { f24(it) && it.x > 550.0 }
        RedlineEngine.replace(baseParsed, "6.85", "6.80", filter = f24)
        RedlineEngine.ditto(baseParsed, "0.12", filter = f24)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f24L)
        RedlineEngine.ditto(baseParsed, "3.26", filter = f24R)
        RedlineEngine.replace(baseParsed, "0.23", "0.18", filter = f24)
        RedlineEngine.replace(baseParsed, "▽48.52", "▽48.455", filter = f24L)
        RedlineEngine.replace(baseParsed, "▽48.67", "▽48.624", filter = f24R)
        RedlineEngine.replace(baseParsed, "2.19%", "2.5%", filter = f24)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f24)

        // --- (5) NO.25 (X in 480..610, Y in 205..300) ---
        val f25: (DxfText) -> Boolean = { it.x in 480.0..610.0 && it.y in 205.0..300.0 }
        val f25L: (DxfText) -> Boolean = { f25(it) && it.x < 550.0 }
        val f25R: (DxfText) -> Boolean = { f25(it) && it.x > 550.0 }
        RedlineEngine.replace(baseParsed, "6.84", "6.80", filter = f25)
        RedlineEngine.ditto(baseParsed, "0.12", filter = f25)
        RedlineEngine.ditto(baseParsed, "3.26", filter = f25L)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f25R)
        RedlineEngine.replace(baseParsed, "0.22", "0.18", filter = f25)
        RedlineEngine.replace(baseParsed, "▽48.59", "▽48.525", filter = f25L)
        RedlineEngine.replace(baseParsed, "▽47.74", "▽48.712", filter = f25R) // 原本誤記47.74を実測48.712へ
        RedlineEngine.replace(baseParsed, "2.20%", "2.8%", filter = f25)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f25)

        // --- (6) NO.26 (X in 480..610, Y in 305..400) ---
        val f26: (DxfText) -> Boolean = { it.x in 480.0..610.0 && it.y in 305.0..400.0 }
        val f26L: (DxfText) -> Boolean = { f26(it) && it.x < 550.0 }
        val f26R: (DxfText) -> Boolean = { f26(it) && it.x > 550.0 }
        RedlineEngine.replace(baseParsed, "6.85", "6.80", filter = f26)
        RedlineEngine.ditto(baseParsed, "0.12", filter = f26)
        RedlineEngine.ditto(baseParsed, "3.21", filter = f26L)
        RedlineEngine.ditto(baseParsed, "3.24", filter = f26R)
        RedlineEngine.replace(baseParsed, "0.28", "0.23", filter = f26)
        RedlineEngine.replace(baseParsed, "▽48.69", "▽48.619", filter = f26L)
        RedlineEngine.replace(baseParsed, "▽48.82", "▽48.774", filter = f26R)
        RedlineEngine.replace(baseParsed, "1.90%", "2.3%", filter = f26)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f26)

        // --- (7) NO.27 (X in 480..610, Y in 405..505) ---
        val f27: (DxfText) -> Boolean = { it.x in 480.0..610.0 && it.y in 405.0..505.0 }
        val f27L: (DxfText) -> Boolean = { f27(it) && it.x < 550.0 }
        val f27R: (DxfText) -> Boolean = { f27(it) && it.x > 550.0 }
        RedlineEngine.replace(baseParsed, "6.84", "6.80", filter = f27)
        RedlineEngine.ditto(baseParsed, "0.09", filter = f27)
        RedlineEngine.ditto(baseParsed, "3.21", filter = f27L)
        RedlineEngine.ditto(baseParsed, "3.25", filter = f27R)
        RedlineEngine.replace(baseParsed, "0.29", "0.25", filter = f27)
        RedlineEngine.replace(baseParsed, "▽48.76", "▽48.697", filter = f27L)
        RedlineEngine.replace(baseParsed, "▽48.91", "▽48.842", filter = f27R)
        RedlineEngine.replace(baseParsed, "2.20%", "2.1%", filter = f27)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f27)

        // --- 表題部スタンプ ---
        RedlineEngine.shousa(baseParsed, "横断図(1)")

        val redTexts1 = RedlineEngine.list()
        println("横断図(1) 朱書き配置件数: ${redTexts1.size}件")
        assertTrue(redTexts1.size >= 50, "横断図(1)に50件以上の朱書きが配置されること")

        // SFCエクスポート (モデル/用紙空間自動仕分け + 完全昇順再採番 + 自己検証ゲート)
        val outputSfc1 = File(outputDir, "02＿横断図（1）_設計照査朱書き.SFC")
        val exportOk1 = RedlineEngine.exportSfc(
            sourceSfcFile = sfcFile,
            outputFile = outputSfc1,
            scaleMultiplier = 100.0
        )
        assertTrue(exportOk1, "横断図(1)のSFCエクスポート成功")
        val auditErr1 = RedlineEngine.auditSfcContent(outputSfc1.readText(Charset.forName("MS932")))
        assertTrue(auditErr1 == null, "横断図(1)のSFC自己検証に合格すること: $auditErr1")
        println("Exported & Audited OK: ${outputSfc1.absolutePath} (${outputSfc1.length()} bytes)")

        // SfcParser での読み込み検証 (CADパーサー互換性)
        val reloaded1 = SfcParser().parse(outputSfc1.readText(Charset.forName("MS932")))
        assertTrue(reloaded1.texts.any { it.text.contains("照査") }, "再パースで照査スタンプが存在すること")

        // Google Drive への配備
        val deploySfc1 = File(deployDir, "02＿横断図（1）_設計照査朱書き.SFC")
        outputSfc1.copyTo(deploySfc1, overwrite = true)
        println("Deployed to Drive: ${deploySfc1.absolutePath}")

        // 全体図面 PNG レンダリング
        renderAndSaveFull(baseParsed, redTexts1, File(outputDir, "02＿横断図（1）_全体朱書き.png"))

        // 標題欄（タイトル枠）周辺フォーカス画像
        val titleBlockImg1 = renderFocusedRegion(
            parsed = baseParsed.copy(texts = baseParsed.texts + redTexts1),
            minX = 690.0, maxX = 835.0,
            minY = 10.0, maxY = 120.0,
            title = "【横断図(1) 標題欄（タイトル枠）照査スタンプ】",
            imgW = 1200, imgH = 800
        )
        ImageIO.write(titleBlockImg1, "png", File(outputDir, "02_フォーカス_標題欄_設計照査.png"))

        // 各測点の拡大フォーカス PNG レンダリング
        val sections1 = listOf(
            Triple("NO.21+10.50", Pair(80.0, 240.0), Pair(210.0, 295.0)),
            Triple("NO.22", Pair(80.0, 240.0), Pair(310.0, 395.0)),
            Triple("NO.23", Pair(80.0, 240.0), Pair(410.0, 505.0)),
            Triple("NO.24", Pair(480.0, 610.0), Pair(110.0, 205.0)),
            Triple("NO.25", Pair(480.0, 610.0), Pair(210.0, 300.0)),
            Triple("NO.26", Pair(480.0, 610.0), Pair(310.0, 400.0)),
            Triple("NO.27", Pair(480.0, 610.0), Pair(410.0, 505.0))
        )
        for ((name, xRange, yRange) in sections1) {
            val img = renderFocusedRegion(
                parsed = baseParsed.copy(texts = baseParsed.texts + redTexts1),
                minX = xRange.first, maxX = xRange.second,
                minY = yRange.first, maxY = yRange.second,
                title = "【設計照査】$name 横断図",
                imgW = 1200, imgH = 800
            )
            val pngFile = File(outputDir, "02_フォーカス_${name.replace('+', '_').replace('.', '_')}.png")
            ImageIO.write(img, "png", pngFile)
        }
        println("横断図(1) フォーカス画像全7断面生成完了")
    }

    private fun processCrossSection2() {
        println("\n==========================================")
        println("=== 03＿横断図（2）.SFC 朱書き処理開始 ===")
        println("==========================================")
        val sfcFile = File(baseDrawingDir, "03＿横断図（2）.SFC")
        assertTrue(sfcFile.exists(), "03＿横断図（2）.SFCが存在すること")

        AgentLayers.clearAll()
        val parser = SfcParser()
        val baseParsed = parser.parse(sfcFile.readText(Charset.forName("MS932")))

        // --- (8) NO.28 (X in 140..270, Y in 10..100) ---
        val f28: (DxfText) -> Boolean = { it.x in 140.0..270.0 && it.y in 10.0..100.0 }
        val f28L: (DxfText) -> Boolean = { f28(it) && it.x < 210.0 }
        val f28R: (DxfText) -> Boolean = { f28(it) && it.x > 210.0 }
        RedlineEngine.replace(baseParsed, "6.84", "6.80", filter = f28)
        RedlineEngine.ditto(baseParsed, "0.10", filter = f28)
        RedlineEngine.ditto(baseParsed, "3.20", filter = f28L)
        RedlineEngine.ditto(baseParsed, "3.29", filter = f28R)
        RedlineEngine.replace(baseParsed, "0.25", "0.21", filter = f28)
        RedlineEngine.replace(baseParsed, "▽48.85", "▽48.784", filter = f28L)
        RedlineEngine.replace(baseParsed, "▽48.99", "▽48.925", filter = f28R)
        RedlineEngine.replace(baseParsed, "2.05%", "2.1%", filter = f28)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f28)

        // --- (9) NO.29 (X in 140..270, Y in 105..200) ---
        val f29: (DxfText) -> Boolean = { it.x in 140.0..270.0 && it.y in 105.0..200.0 }
        val f29L: (DxfText) -> Boolean = { f29(it) && it.x < 210.0 }
        val f29R: (DxfText) -> Boolean = { f29(it) && it.x > 210.0 }
        RedlineEngine.replace(baseParsed, "6.84", "6.80", filter = f29)
        RedlineEngine.ditto(baseParsed, "0.11", filter = f29)
        RedlineEngine.ditto(baseParsed, "3.20", filter = f29L)
        RedlineEngine.ditto(baseParsed, "3.27", filter = f29R)
        RedlineEngine.replace(baseParsed, "0.26", "0.22", filter = f29)
        RedlineEngine.replace(baseParsed, "▽48.92", "▽48.851", filter = f29L)
        RedlineEngine.replace(baseParsed, "▽49.07", "▽49.004", filter = f29R)
        RedlineEngine.replace(baseParsed, "2.20%", "2.2%", filter = f29)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f29)

        // --- (10) NO.30 (X in 140..270, Y in 205..300) ---
        val f30: (DxfText) -> Boolean = { it.x in 140.0..270.0 && it.y in 205.0..300.0 }
        val f30L: (DxfText) -> Boolean = { f30(it) && it.x < 210.0 }
        val f30R: (DxfText) -> Boolean = { f30(it) && it.x > 210.0 }
        RedlineEngine.replace(baseParsed, "6.84", "6.80", filter = f30)
        RedlineEngine.ditto(baseParsed, "0.11", filter = f30)
        RedlineEngine.ditto(baseParsed, "3.18", filter = f30L)
        RedlineEngine.ditto(baseParsed, "3.31", filter = f30R)
        RedlineEngine.replace(baseParsed, "0.24", "0.20", filter = f30)
        RedlineEngine.replace(baseParsed, "▽49.00", "▽48.932", filter = f30L)
        RedlineEngine.replace(baseParsed, "▽49.15", "▽49.083", filter = f30R)
        RedlineEngine.replace(baseParsed, "2.20%", "2.2%", filter = f30)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f30)

        // --- (11) NO.31 (X in 140..270, Y in 320..415) ---
        val f31: (DxfText) -> Boolean = { it.x in 140.0..270.0 && it.y in 320.0..415.0 }
        val f31L: (DxfText) -> Boolean = { f31(it) && it.x < 210.0 }
        val f31R: (DxfText) -> Boolean = { f31(it) && it.x > 210.0 }
        RedlineEngine.replace(baseParsed, "6.83", "6.80", filter = f31)
        RedlineEngine.ditto(baseParsed, "0.12", filter = f31)
        RedlineEngine.ditto(baseParsed, "3.21", filter = f31L)
        RedlineEngine.ditto(baseParsed, "3.26", filter = f31R)
        RedlineEngine.replace(baseParsed, "0.24", "0.21", filter = f31)
        RedlineEngine.replace(baseParsed, "▽49.07", "▽49.004", filter = f31L)
        RedlineEngine.replace(baseParsed, "▽49.23", "▽49.152", filter = f31R)
        RedlineEngine.replace(baseParsed, "2.35%", "2.2%", filter = f31)
        RedlineEngine.ditto(baseParsed, "L= 9.0", filter = f31)

        // --- (12) NO.32 (X in 140..270, Y in 420..525) ---
        val f32: (DxfText) -> Boolean = { it.x in 140.0..270.0 && it.y in 420.0..525.0 }
        val f32L: (DxfText) -> Boolean = { f32(it) && it.x < 210.0 }
        val f32R: (DxfText) -> Boolean = { f32(it) && it.x > 210.0 }
        RedlineEngine.replace(baseParsed, "6.88", "6.85", filter = f32)
        RedlineEngine.ditto(baseParsed, "0.12", filter = f32)
        RedlineEngine.ditto(baseParsed, "3.25", filter = f32L)
        RedlineEngine.ditto(baseParsed, "3.28", filter = f32R)
        RedlineEngine.replace(baseParsed, "0.23", "0.20", filter = f32)
        RedlineEngine.replace(baseParsed, "▽49.20", "▽49.132", filter = f32L)
        RedlineEngine.replace(baseParsed, "▽49.33", "▽49.271", filter = f32R)
        RedlineEngine.replace(baseParsed, "1.90%", "2.0%", filter = f32)
        RedlineEngine.ditto(baseParsed, "L=10.5", filter = f32)

        // --- (13) NO.33 (X in 480..630, Y in 220..320) ---
        val f33: (DxfText) -> Boolean = { it.x in 480.0..630.0 && it.y in 220.0..320.0 }
        val f33L: (DxfText) -> Boolean = { f33(it) && it.x < 560.0 }
        val f33R: (DxfText) -> Boolean = { f33(it) && it.x > 560.0 }
        RedlineEngine.ditto(baseParsed, "7.42", filter = f33) // 全幅較差0
        RedlineEngine.ditto(baseParsed, "0.11", filter = f33)
        RedlineEngine.ditto(baseParsed, "3.26", filter = f33L)
        RedlineEngine.ditto(baseParsed, "3.23", filter = f33R)
        RedlineEngine.ditto(baseParsed, "0.57", filter = f33)
        RedlineEngine.ditto(baseParsed, "0.25", filter = f33)
        RedlineEngine.replace(baseParsed, "▽49.36", "▽49.288", filter = f33L)
        RedlineEngine.replace(baseParsed, "▽49.52", "▽49.451", filter = f33R)
        RedlineEngine.replace(baseParsed, "2.16%", "2.2%", filter = f33)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = f33)

        // --- (14) NO.34 (X in 480..630, Y in 330..435) ---
        val f34: (DxfText) -> Boolean = { it.x in 480.0..630.0 && it.y in 330.0..435.0 }
        val f34L: (DxfText) -> Boolean = { f34(it) && it.x < 560.0 }
        val f34R: (DxfText) -> Boolean = { f34(it) && it.x > 560.0 }
        RedlineEngine.replace(baseParsed, "8.59", "8.60", filter = f34)
        RedlineEngine.ditto(baseParsed, "0.11", filter = f34)
        RedlineEngine.ditto(baseParsed, "3.32", filter = f34L)
        RedlineEngine.ditto(baseParsed, "3.29", filter = f34R)
        RedlineEngine.ditto(baseParsed, "1.64", filter = f34)
        RedlineEngine.replace(baseParsed, "0.23", "0.24", filter = f34)
        RedlineEngine.replace(baseParsed, "▽49.57", "▽49.503", filter = f34L)
        RedlineEngine.replace(baseParsed, "▽49.73", "▽49.628", filter = f34R)
        RedlineEngine.replace(baseParsed, "1.86%", "1.5%", filter = f34)
        RedlineEngine.ditto(baseParsed, "L=10.5", filter = f34)

        // --- (15) EP(No.34+11.06) (X in 480..630, Y in 440..545) ---
        val fEp: (DxfText) -> Boolean = { it.x in 480.0..630.0 && it.y in 440.0..545.0 }
        val fEpL: (DxfText) -> Boolean = { fEp(it) && it.x < 560.0 }
        val fEpR: (DxfText) -> Boolean = { fEp(it) && it.x > 560.0 }
        RedlineEngine.replace(baseParsed, "9.22", "9.20", filter = fEp)
        RedlineEngine.ditto(baseParsed, "0.12", filter = fEp)
        RedlineEngine.ditto(baseParsed, "3.23", filter = fEpL)
        RedlineEngine.ditto(baseParsed, "3.21", filter = fEpR)
        RedlineEngine.ditto(baseParsed, "2.38", filter = fEp)
        RedlineEngine.replace(baseParsed, "0.28", "0.26", filter = fEp)
        RedlineEngine.replace(baseParsed, "▽49.69", "▽49.632", filter = fEpL)
        RedlineEngine.replace(baseParsed, "▽49.84", "▽49.775", filter = fEpR)
        RedlineEngine.replace(baseParsed, "1.63%", "1.6%", filter = fEp)
        RedlineEngine.ditto(baseParsed, "L=10.0", filter = fEp)

        // --- 表題部スタンプ ---
        RedlineEngine.shousa(baseParsed, "横断図(2)")

        val redTexts2 = RedlineEngine.list()
        println("横断図(2) 朱書き配置件数: ${redTexts2.size}件")
        assertTrue(redTexts2.size >= 55, "横断図(2)に55件以上の朱書きが配置されること")

        // SFCエクスポート (モデル/用紙空間自動仕分け + 完全昇順再採番 + 自己検証ゲート)
        val outputSfc2 = File(outputDir, "03＿横断図（2）_設計照査朱書き.SFC")
        val exportOk2 = RedlineEngine.exportSfc(
            sourceSfcFile = sfcFile,
            outputFile = outputSfc2,
            scaleMultiplier = 100.0
        )
        assertTrue(exportOk2, "横断図(2)のSFCエクスポート成功")
        val auditErr2 = RedlineEngine.auditSfcContent(outputSfc2.readText(Charset.forName("MS932")))
        assertTrue(auditErr2 == null, "横断図(2)のSFC自己検証に合格すること: $auditErr2")
        println("Exported & Audited OK: ${outputSfc2.absolutePath} (${outputSfc2.length()} bytes)")

        // SfcParser での読み込み検証 (CADパーサー互換性)
        val reloaded2 = SfcParser().parse(outputSfc2.readText(Charset.forName("MS932")))
        assertTrue(reloaded2.texts.any { it.text.contains("照査") }, "再パースで照査スタンプが存在すること")

        // Google Drive への配備
        val deploySfc2 = File(deployDir, "03＿横断図（2）_設計照査朱書き.SFC")
        outputSfc2.copyTo(deploySfc2, overwrite = true)
        println("Deployed to Drive: ${deploySfc2.absolutePath}")

        // 全体図面 PNG レンダリング
        renderAndSaveFull(baseParsed, redTexts2, File(outputDir, "03＿横断図（2）_全体朱書き.png"))

        // 標題欄（タイトル枠）周辺フォーカス画像
        val titleBlockImg2 = renderFocusedRegion(
            parsed = baseParsed.copy(texts = baseParsed.texts + redTexts2),
            minX = 690.0, maxX = 835.0,
            minY = 10.0, maxY = 120.0,
            title = "【横断図(2) 標題欄（タイトル枠）照査スタンプ】",
            imgW = 1200, imgH = 800
        )
        ImageIO.write(titleBlockImg2, "png", File(outputDir, "03_フォーカス_標題欄_設計照査.png"))

        // 各測点の拡大フォーカス PNG レンダリング
        val sections2 = listOf(
            Triple("NO.28", Pair(140.0, 270.0), Pair(10.0, 100.0)),
            Triple("NO.29", Pair(140.0, 270.0), Pair(105.0, 200.0)),
            Triple("NO.30", Pair(140.0, 270.0), Pair(205.0, 300.0)),
            Triple("NO.31", Pair(140.0, 270.0), Pair(320.0, 415.0)),
            Triple("NO.32", Pair(140.0, 270.0), Pair(420.0, 525.0)),
            Triple("NO.33", Pair(480.0, 630.0), Pair(220.0, 320.0)),
            Triple("NO.34", Pair(480.0, 630.0), Pair(330.0, 435.0)),
            Triple("EP", Pair(480.0, 630.0), Pair(440.0, 545.0))
        )
        for ((name, xRange, yRange) in sections2) {
            val img = renderFocusedRegion(
                parsed = baseParsed.copy(texts = baseParsed.texts + redTexts2),
                minX = xRange.first, maxX = xRange.second,
                minY = yRange.first, maxY = yRange.second,
                title = "【設計照査】$name 横断図",
                imgW = 1200, imgH = 800
            )
            val pngFile = File(outputDir, "03_フォーカス_${name.replace('+', '_').replace('.', '_')}.png")
            ImageIO.write(img, "png", pngFile)
        }
        println("横断図(2) フォーカス画像全8断面生成完了")
    }

    private fun renderAndSaveFull(baseParsed: DxfParseResult, redTexts: List<DxfText>, outputFile: File) {
        val mergedResult = baseParsed.copy(texts = baseParsed.texts + redTexts)
        val totalW = 1682
        val totalH = 1188
        val fullPanel = AwtCadPanel()
        fullPanel.setBounds(0, 0, totalW, totalH)
        fullPanel.setParseResult(mergedResult)

        val fullImage = BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_RGB)
        val g = fullImage.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, totalW, totalH)
        fullPanel.paint(g)
        g.dispose()

        ImageIO.write(fullImage, "png", outputFile)
        println("Rendered Full PNG: ${outputFile.name} (${outputFile.length()} bytes)")
    }

    private fun renderFocusedRegion(
        parsed: DxfParseResult,
        minX: Double, maxX: Double,
        minY: Double, maxY: Double,
        title: String,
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

        fun toScreenX(x: Double): Double = padding + (x - minX) * scale
        fun toScreenY(y: Double): Double = padding + (maxY - y) * scale

        // 1. 線分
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

        // 2. ポリライン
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

        // 3. テキスト
        parsed.texts.forEach { t ->
            if (t.x in minX..maxX && t.y in minY..maxY) {
                val sx = toScreenX(t.x)
                val sy = toScreenY(t.y)
                val fontSize = (t.height * scale).toFloat().coerceAtLeast(10f)
                val isRed = t.color == 1 || t.layer == "REDLINE"
                g.color = if (isRed) Color.RED else Color(30, 30, 30)
                g.font = java.awt.Font("MS Gothic", if (isRed) java.awt.Font.BOLD else java.awt.Font.PLAIN, fontSize.toInt())

                val rad = Math.toRadians(-t.rotation)
                val oldT = g.transform
                g.translate(sx, sy)
                if (t.rotation != 0.0) {
                    g.rotate(rad)
                }
                g.drawString(t.text, 0, 0)
                g.transform = oldT
            }
        }

        // 4. 外枠とタイトル
        g.color = Color.LIGHT_GRAY
        g.drawRect(5, 5, imgW - 10, imgH - 10)
        g.color = Color.BLUE
        g.font = java.awt.Font("MS Gothic", java.awt.Font.BOLD, 16)
        g.drawString("$title (AICAD Redline Engine)", 20, 25)

        g.dispose()
        return img
    }
}
