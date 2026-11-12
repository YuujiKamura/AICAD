package com.jpaver.trianglelist.agent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
}
