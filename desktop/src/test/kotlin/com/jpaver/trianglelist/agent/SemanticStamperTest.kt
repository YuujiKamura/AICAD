package com.jpaver.trianglelist.agent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.jpaver.trianglelist.dxf.SfcParser
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue

class SemanticStamperTest {

    private val sampleDir = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中")

    @Test
    fun `モデル空間図面と用紙空間図面の空間レイアウトが正しく認識され乗数が切り替わること`() {
        if (!sampleDir.isDirectory) return

        val planarFile = File(sampleDir, "完成図面_第1号_平面図.sfc")
        if (planarFile.isFile) {
            val planarLayout = SpatialLayoutInspector.inspect(planarFile)
            assertEquals("A1", planarLayout.paperSize)
            assertEquals(841.0, planarLayout.paperWidthMm)
            assertEquals(594.0, planarLayout.paperHeightMm)
            assertEquals(500.0, planarLayout.sfcUnitMultiplier, "平面図のSFC乗数は500倍であること")
            assertEquals(721.0, planarLayout.titleBoxMm.x0, 1.0, "標題欄左端")
            assertEquals(821.0, planarLayout.titleBoxMm.x1, 1.0, "標題欄右端")
            assertEquals(100.0, planarLayout.titleBoxMm.y1, 1.0, "標題欄上端")
            assertNotNull(planarLayout.mainTitleText, "主図面名が検出されること")
            val anchor = planarLayout.anchors["title-box-top"]
            assertNotNull(anchor)
            assertEquals(771.0, anchor.xMm, 1.0, "標題欄上端中央X")
            assertEquals(103.0, anchor.yMm, 1.0, "標題欄上端中央Y (余白3mm)")
        }

        val crossSectionFile = File(sampleDir, "完成図面_横断図（1）.SFC")
        if (crossSectionFile.isFile) {
            val crossLayout = SpatialLayoutInspector.inspect(crossSectionFile)
            assertEquals(1.0, crossLayout.sfcUnitMultiplier, "横断図(1)は用紙直描きのためSFC乗数は1.0であること")
            assertEquals(721.0, crossLayout.titleBoxMm.x0, 1.0, "標題欄左端")
            assertEquals(821.0, crossLayout.titleBoxMm.x1, 1.0, "標題欄右端")
            assertEquals(100.0, crossLayout.titleBoxMm.y1, 1.0, "標題欄上端")
            assertNotNull(crossLayout.mainTitleText, "主図面名が検出されること")
            val anchor = crossLayout.anchors["title-box-top"]
            assertNotNull(anchor)
            assertEquals(771.0, anchor.xMm, 1.0, "標題欄上端中央X")
            assertEquals(103.0, anchor.yMm, 1.0, "標題欄上端中央Y (余白3mm)")
        }
    }

    @Test
    fun `意味的アンカー指定で朱書きスタンプが正常に打刻され完全性検証にパスすること`() {
        if (!sampleDir.isDirectory) return

        val planarFile = File(sampleDir, "完成図面_第1号_平面図.sfc")
        if (!planarFile.isFile) return

        val outSfc = File.createTempFile("test_stamp_planar_", ".sfc")
        val outCrop = File.createTempFile("test_crop_planar_", ".png")
        try {
            val options = SemanticStamper.StampOptions(
                text = "完成図面",
                anchor = "title-box-top",
                marginMm = 3.0,
                heightMm = 5.0,
                colorName = "red",
                cropPng = outCrop
            )
            val res = SemanticStamper.stamp(planarFile, outSfc, options)
            assertTrue(res.success, "スタンプ処理が成功すること: ${res.message}")
            assertTrue(outSfc.length() > 0, "出力SFCが存在すること")

            // 作図座標が約500倍(モデル空間単位)になっていること
            assertEquals(771.0, res.placedXMm, 1.0)
            assertEquals(103.0, res.placedYMm, 1.0)
            assertEquals(385500.0, res.placedXDrawing, 500.0)
            assertEquals(51500.0, res.placedYDrawing, 500.0)

            // 出力SFCの整合性チェック
            val validation = SfcIntegrityValidator.validateContent(outSfc.readText(java.nio.charset.Charset.forName("MS932")))
            assertTrue(validation.isValid, "出力されたSFCが完全性検証にパスすること: ${validation.errors}")

            // 局所クロップ画像の生成確認
            assertTrue(outCrop.exists() && outCrop.length() > 0, "局所クロップPNGが生成されていること")
        } finally {
            outSfc.delete()
            outCrop.delete()
        }
    }

    @Test
    fun `用紙空間の横断図に対しても外枠突き抜けを起こさずミリメートル単位で作図配置されること`() {
        if (!sampleDir.isDirectory) return

        val crossSectionFile = File(sampleDir, "完成図面_横断図（1）.SFC")
        if (!crossSectionFile.isFile) return

        val outSfc = File.createTempFile("test_stamp_cross_", ".sfc")
        val outCrop = File.createTempFile("test_crop_cross_", ".png")
        try {
            val options = SemanticStamper.StampOptions(
                text = "完成図面",
                anchor = "title-box-top",
                marginMm = 3.0,
                heightMm = 5.0,
                colorName = "red",
                cropPng = outCrop
            )
            val res = SemanticStamper.stamp(crossSectionFile, outSfc, options)
            assertTrue(res.success, "スタンプ処理が成功すること: ${res.message}")

            // 作図座標が用紙ミリ単位(1000未満)であること
            assertEquals(771.0, res.placedXMm, 1.0)
            assertEquals(103.0, res.placedYMm, 1.0)
            assertEquals(771.0, res.placedXDrawing, 1.0)
            assertEquals(103.0, res.placedYDrawing, 1.0)

            // 出力SFCの整合性チェック
            val validation = SfcIntegrityValidator.validateContent(outSfc.readText(java.nio.charset.Charset.forName("MS932")))
            assertTrue(validation.isValid, "出力されたSFCが完全性検証にパスすること")
        } finally {
            outSfc.delete()
            outCrop.delete()
        }
    }

    @Test
    fun `実図面5枚の標題欄と縮尺を部分図の配置倍率から特定すること`() {
        assumeTrue("実図面が無い環境では実図面テストをスキップ", sampleDir.isDirectory)
        val examples = mapOf(
            "完成図面_第1号_平面図.sfc" to (500.0 to 500.0),
            "完成図面_横断図（1）.SFC" to (100.0 to 1.0),
            "完成図面_横断図（2）.SFC" to (100.0 to 1.0),
            "完成図面_第4号_舗装展開図.sfc" to (500.0 to 500.0),
            "完成図面_第5号_区画線平面図.sfc" to (500.0 to 500.0)
        )
        for ((name, expected) in examples) {
            val file = File(sampleDir, name)
            assertTrue(file.isFile, "実図面が不足しています: $name")
            val layout = SpatialLayoutInspector.inspect(file)
            assertEquals(expected.first, layout.scaleDenominator, 0.01, name)
            assertEquals(expected.second, layout.sfcUnitMultiplier, 0.01, name)
            assertEquals(721.0, layout.titleBoxMm.x0, 0.1, name)
            assertEquals(821.0, layout.titleBoxMm.x1, 0.1, name)
            assertEquals(100.0, layout.titleBoxMm.y1, 0.1, name)
        }
    }

    @Test
    fun `既存の完成図面だけを一時出力で移動し文字数と元図面を保つこと`() {
        assumeTrue("実図面が無い環境では実図面テストをスキップ", sampleDir.isDirectory)
        for (name in listOf("完成図面_第1号_平面図.sfc", "完成図面_横断図（1）.SFC", "完成図面_第4号_舗装展開図.sfc")) {
            val source = File(sampleDir, name)
            assertTrue(source.isFile, "実図面が不足しています: $name")
            val before = source.readText(java.nio.charset.Charset.forName("MS932"))
            val out = File.createTempFile("move_existing_", ".sfc")
            val crop = File.createTempFile("move_existing_", ".png")
            try {
                val result = SemanticStamper.stamp(source, out, SemanticStamper.StampOptions(
                    text = "完成図面", anchor = "title-box-top-left", heightMm = 5.0,
                    moveExisting = true, cropPng = crop
                ))
                assertTrue(result.success, result.message)
                val after = out.readText(java.nio.charset.Charset.forName("MS932"))
                assertEquals(before, source.readText(java.nio.charset.Charset.forName("MS932")), "元図面を変更しない: $name")
                assertEquals(before.lineSequence().count(), after.lineSequence().count(), "エンティティを追加しない: $name")
                assertEquals(1, before.lineSequence().zip(after.lineSequence()).count { (a, b) -> a != b }, "既存文字1件だけを変更: $name")
                val moved = SfcParser().parse(after).texts.filter { it.text == "完成図面" }
                    .minBy { kotlin.math.hypot(it.x - 721.0, it.y - 103.0) }
                assertEquals(721.0, moved.x, 0.1, name)
                assertEquals(103.0, moved.y, 0.1, name)
                assertEquals(5.0, moved.height, 0.1, name)
                assertTrue(result.placedXDrawing > 1000.0, "部分図内の生座標を報告する: $name")
                val image = ImageIO.read(crop)
                assertNotNull(image)
                val redPixels = (0 until image.height).sumOf { y ->
                    (0 until image.width).count { x ->
                        val c = java.awt.Color(image.getRGB(x, y))
                        c.red > 150 && c.red > c.green * 1.4 && c.red > c.blue * 1.4
                    }
                }
                assertTrue(redPixels > 50, "局所プレビューに赤文字が描画される: $name")
            } finally {
                out.delete()
                crop.delete()
            }
        }
    }

    @Test
    fun `対象文字が見つからないときは失敗を返して出力しないこと`() {
        assumeTrue("実図面が無い環境では実図面テストをスキップ", sampleDir.isDirectory)
        val source = File(sampleDir, "完成図面_第1号_平面図.sfc")
        assertTrue(source.isFile, "実図面が不足しています: ${source.name}")
        val out = File.createTempFile("move_existing_missing_", ".sfc")
        try {
            val result = SemanticStamper.stamp(source, out, SemanticStamper.StampOptions(
                text = "完成図面", matchText = "存在しない文字", moveExisting = true
            ))
            assertTrue(!result.success)
            assertEquals(0L, out.length())
        } finally {
            out.delete()
        }
    }
}
