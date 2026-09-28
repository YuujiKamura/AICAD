package com.jpaver.trianglelist.label

import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DxfOverlapAnalyzerTest {

    @Test
    fun `重なりゼロの配置では overlappingTexts もペアも 0 になる`() {
        val parseResult = DxfParseResult(
            lines = listOf(DxfLine(x1 = 100.0, y1 = 100.0, x2 = 110.0, y2 = 100.0)),
            circles = listOf(DxfCircle(centerX = -100.0, centerY = -100.0, radius = 2.0)),
            texts = listOf(
                DxfText(x = 0.0, y = 0.0, text = "AB", height = 1.0),
                DxfText(x = 50.0, y = 50.0, text = "CD", height = 1.0),
            ),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(2, report.totalTexts)
        assertEquals(0, report.overlappingTexts, "離れた配置で重なりが出るのはおかしい: ${report.pairs}")
        assertTrue(report.pairs.isEmpty(), "ペアは空のはず: ${report.pairs}")
    }

    @Test
    fun `中身の無い TEXT は判定の世界に入らない`() {
        // 図枠の表には空セル (空文字 TEXT) が並ぶ。インク幅 0 の box は「重なり深さ = 無限大」
        // という幽霊ペアを作り、ビューワーでは中身の無い所に衝突色の枠が出る
        // (2026-08-27 実データ 8.25 で text:90 x text:96 @Infinity として観測)。
        // 読めなくなる文字が無い以上、判定の対象にも障害物にもならない。
        val parseResult = DxfParseResult(
            texts = listOf(
                DxfText(x = 0.0, y = 0.0, text = "", height = 1.0),
                DxfText(x = 0.0, y = 0.0, text = "   ", height = 1.0),
                DxfText(x = 0.0, y = 0.0, text = "AB", height = 1.0),
            ),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(1, report.totalTexts, "空文字/空白のみの TEXT が判定に残っている: ${report.pairs}")
        assertTrue(report.pairs.isEmpty(), "空 TEXT との幽霊ペアが出た: ${report.pairs}")
        assertEquals(
            listOf("text:2:AB"),
            DxfOverlapAnalyzer.textBoxes(parseResult).map { it.first },
            "overlay にも空 TEXT の枠が出てはいけない",
        )
    }

    @Test
    fun `テキストを辺が貫くと EDGE 種別のペアが深さ付きで返る`() {
        // 半角 "ABCD" height=2 → 幅 = 4×0.5×2×1.299 = 5.196、box は x∈[0,5.196], y∈[0,2]。
        // x=2 の縦線が貫く → 押し出し量は左端まで 2 (右端 3.196 より近い)
        val parseResult = DxfParseResult(
            lines = listOf(DxfLine(x1 = 2.0, y1 = -5.0, x2 = 2.0, y2 = 5.0)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 2.0)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(1, report.overlappingTexts)
        assertEquals(1, report.pairs.size, "辺貫通 1 件のはず: ${report.pairs}")
        val pair = report.pairs.single()
        assertEquals("line:0", pair.otherId)
        assertEquals(ObstacleKind.EDGE, pair.otherKind)
        assertEquals("text:0:ABCD", pair.textId)
        assertEquals(2.0, pair.depthMm, 1e-3, "中央貫通の押し出し量は 2 のはず: $pair")
    }

    @Test
    fun `自分の辺に寄り添う寸法値配置は深さ 0 の contact になる`() {
        // 中央寄せ・上寄せの "10.0" をアンカーごと辺上に置く = 実図面の寸法値配置。
        // box 上辺が辺と同一線上 → ヒットはするが深さ 0 (めり込みではない)
        val parseResult = DxfParseResult(
            lines = listOf(DxfLine(x1 = -5.0, y1 = 0.0, x2 = 5.0, y2 = 0.0)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "10.0", height = 1.0, alignH = 1, alignV = 3)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(1, report.pairs.size, "接触 1 件のはず: ${report.pairs}")
        assertEquals(0.0, report.pairs.single().depthMm, 1e-3, "寄り添い配置の深さは 0 のはず: ${report.pairs}")
    }

    @Test
    fun `テキスト同士の重なりは A-B と B-A を 1 ペアに正規化する`() {
        // 両方左寄せ height=1 (幅 2.598、インク高 = 1 × DIGIT_INK_PER_CAP): "ABCD" は
        // y∈[0, ink]、"EFGH" は y∈[0.5, 0.5+ink] → y 方向の食い込み (ink - 0.5) が最小軸
        val parseResult = DxfParseResult(
            texts = listOf(
                DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 1.0),
                DxfText(x = 1.0, y = 0.5, text = "EFGH", height = 1.0),
            ),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(2, report.overlappingTexts, "両テキストとも重なり持ちのはず")
        assertEquals(1, report.pairs.size, "A-B と B-A は 1 ペアに正規化されるはず: ${report.pairs}")
        val pair = report.pairs.single()
        assertEquals(ObstacleKind.LABEL, pair.otherKind)
        assertTrue(
            setOf(pair.textId, pair.otherId) == setOf("text:0:ABCD", "text:1:EFGH"),
            "ペアの両端が 2 テキストの id のはず: $pair",
        )
        assertEquals(
            LabelMetrics.Approximate.DIGIT_INK_PER_CAP - 0.5, pair.depthMm, 1e-3,
            "y 方向の食い込み (インク高 - 0.5) が最小のはず: $pair",
        )
    }

    @Test
    fun `alignH=中央 はアンカーを中心として左右に広がる`() {
        // "ABCD" height=2 → 幅 5.196。中央寄せなら box は x∈[-2.598,2.598] で x=-1 の縦線にヒット、
        // 左寄せなら x∈[0,5.196] でヒットしない。同じ線で補正の有無を弁別する
        val edge = DxfLine(x1 = -1.0, y1 = -5.0, x2 = -1.0, y2 = 5.0)
        val centered = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 2.0, alignH = 1, alignV = 2)),
        )
        val leftAligned = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 2.0, alignH = 0, alignV = 2)),
        )

        assertEquals(1, DxfOverlapAnalyzer.analyze(centered).overlappingTexts, "中央寄せは x=-1 の線を含むはず")
        assertEquals(0, DxfOverlapAnalyzer.analyze(leftAligned).overlappingTexts, "左寄せは x=-1 に届かないはず")
    }

    @Test
    fun `回転テキストは回転後の矩形で判定される`() {
        // 中央アンカー "ABCD" height=1 → 幅 2.598。無回転なら x∈[-1.299,1.299], y∈[-0.5,0.5]。
        // 90 度回転で x∈[-0.5,0.5], y∈[-1.299,1.299] になり、y=0.8 の水平線にヒットする
        val edge = DxfLine(x1 = -1.0, y1 = 0.8, x2 = 1.0, y2 = 0.8)
        val rotated = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 1.0, rotation = 90.0, alignH = 1, alignV = 2)),
        )
        val unrotated = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 1.0, rotation = 0.0, alignH = 1, alignV = 2)),
        )

        assertEquals(1, DxfOverlapAnalyzer.analyze(rotated).overlappingTexts, "90 度回転後は y=0.8 に届くはず")
        assertEquals(0, DxfOverlapAnalyzer.analyze(unrotated).overlappingTexts, "無回転は y=0.8 に届かないはず")
    }

    @Test
    fun `textWidthFactor で幅の係数を変えると判定が変わる`() {
        // 左寄せ "AB" height=1: factor=1.0 で x∈[0,1.299]、factor=2.0 で x∈[0,2.598]。x=1.5 の縦線で弁別
        val parseResult = DxfParseResult(
            lines = listOf(DxfLine(x1 = 1.5, y1 = -5.0, x2 = 1.5, y2 = 5.0)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "AB", height = 1.0)),
        )

        assertEquals(0, DxfOverlapAnalyzer.analyze(parseResult, textWidthFactor = 1.0f).overlappingTexts)
        assertEquals(1, DxfOverlapAnalyzer.analyze(parseResult, textWidthFactor = 2.0f).overlappingTexts)
    }

    @Test
    fun `全角文字は半角の倍の幅で数える`() {
        // 同じ 2 文字でも "あい" (全角) は幅 2.598、"AB" (半角) は幅 1.299。x=1.5 の縦線で弁別
        val edge = DxfLine(x1 = 1.5, y1 = -5.0, x2 = 1.5, y2 = 5.0)
        val zenkaku = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "あい", height = 1.0)),
        )
        val hankaku = DxfParseResult(
            lines = listOf(edge),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "AB", height = 1.0)),
        )

        assertEquals(1, DxfOverlapAnalyzer.analyze(zenkaku).overlappingTexts, "全角 2 文字は x=1.5 に届くはず")
        assertEquals(0, DxfOverlapAnalyzer.analyze(hankaku).overlappingTexts, "半角 2 文字は x=1.5 に届かないはず")
    }

    @Test
    fun `サークルは円プリミティブの CIRCLE 障害物としてヒットする`() {
        // 左寄せ "ABCD" height=1 → box x∈[0,2.598], y∈[0,1]。中心 (3.598,0.5) r=1.5 の円は
        // box 最近点 (2.598,0.5) まで距離 1 → 深さ 0.5 (外接 box 近似なら 0.5 より過大に出る)
        val parseResult = DxfParseResult(
            circles = listOf(DxfCircle(centerX = 3.598, centerY = 0.5, radius = 1.5)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 1.0)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(1, report.pairs.size, "円とのペア 1 件のはず: ${report.pairs}")
        val pair = report.pairs.single()
        assertEquals("circle:0", pair.otherId)
        assertEquals(ObstacleKind.CIRCLE, pair.otherKind)
        assertEquals(0.5, pair.depthMm, 1e-3, "深さ = r - 最近点距離 = 0.5 のはず: $pair")
    }

    @Test
    fun `同心で内包される番号 TEXT は円とペアリングされ判定の世界から消える`() {
        // writer の番号サークル形 (DxfFileWriter.kt:167): 中央アンカーの番号と同心の円。
        // "1" height=1 → box 幅 0.65、円 r=0.85 に内包される
        val parseResult = DxfParseResult(
            lines = listOf(DxfLine(x1 = -0.3, y1 = -5.0, x2 = -0.3, y2 = 5.0)), // box を貫くはずの線
            circles = listOf(DxfCircle(centerX = 0.0, centerY = 0.0, radius = 0.85)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "1", height = 1.0, alignH = 1, alignV = 2)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertEquals(listOf(CircledNumber("text:0:1", "circle:0")), report.circledNumbers, "番号と円がペアリングされるはず")
        assertEquals(0, report.totalTexts, "番号 TEXT は判定対象から構造的に消えるはず")
        assertTrue(report.pairs.isEmpty(), "番号 TEXT は線と当たらないはず (世界に居ない): ${report.pairs}")
    }

    @Test
    fun `円から離れた TEXT はペアリングされない`() {
        val parseResult = DxfParseResult(
            circles = listOf(DxfCircle(centerX = 0.0, centerY = 0.0, radius = 0.85)),
            texts = listOf(DxfText(x = 10.0, y = 10.0, text = "1", height = 1.0, alignH = 1, alignV = 2)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertTrue(report.circledNumbers.isEmpty(), "離れた TEXT は番号扱いしないはず")
        assertEquals(1, report.totalTexts)
    }

    @Test
    fun `同心でも円に内包されない大きい TEXT はペアリングされず円とのペアが出る`() {
        // "12345678" height=2 → 幅 10.392、r=1 の円には収まらない → 番号扱いせず、
        // 円は障害物として残るので CIRCLE ペアが観測される
        val parseResult = DxfParseResult(
            circles = listOf(DxfCircle(centerX = 0.0, centerY = 0.0, radius = 1.0)),
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "12345678", height = 2.0, alignH = 1, alignV = 2)),
        )

        val report = DxfOverlapAnalyzer.analyze(parseResult)

        assertTrue(report.circledNumbers.isEmpty(), "内包されない TEXT は番号扱いしないはず")
        assertEquals(1, report.pairs.size, "円との重なりが観測されるはず: ${report.pairs}")
        assertEquals(ObstacleKind.CIRCLE, report.pairs.single().otherKind)
    }

    @Test
    fun `LabelMetrics を差し替えると box の幅が実測値になる`() {
        // 固定幅 5mm のインク矩形を返す fake metrics ── 実測実装の差し込み口を pin する
        val fixedWidth = object : LabelMetrics {
            override fun inkBoxLocal(text: String, heightMm: Double, alignH: Int, alignV: Int) =
                LabelMetrics.InkBox(-2.5, 2.5, -heightMm / 2.0, heightMm / 2.0)
        }
        val parseResult = DxfParseResult(
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 2.0, alignH = 1, alignV = 2)),
        )

        val box = DxfOverlapAnalyzer.textBoxes(parseResult, metrics = fixedWidth).single().second

        assertEquals(5.0, box.widthMm, 1e-3, "幅は metrics の実測値が使われるはず")
        assertEquals(2.0, box.heightMm, 1e-3, "高さは DXF height のまま")
    }

    @Test
    fun `textBoxes は analyze と同じ box を返す (viewer overlay 用の単一経路)`() {
        val parseResult = DxfParseResult(
            texts = listOf(DxfText(x = 0.0, y = 0.0, text = "ABCD", height = 2.0, alignH = 1, alignV = 2)),
        )

        val boxes = DxfOverlapAnalyzer.textBoxes(parseResult)

        assertEquals(1, boxes.size)
        val (id, box) = boxes.single()
        assertEquals("text:0:ABCD", id)
        assertEquals(5.196, box.widthMm, 1e-3, "半角 4 文字 × 0.5 × height 2 × em/cap 1.299 = 5.196")
        // インク高 = height × DIGIT_INK_PER_CAP (実 MS Gothic のインク実測に較正した係数)。
        // 数値を直書きすると較正のたびに意味なく落ちるので、定数から導く
        assertEquals(
            2.0 * LabelMetrics.Approximate.DIGIT_INK_PER_CAP, box.heightMm, 1e-3,
            "インク高 = height × DIGIT_INK_PER_CAP",
        )
        assertEquals(0.0, box.center.x, 1e-3, "中央寄せはアンカーが中心")
        assertEquals(0.0, box.center.y, 1e-3)
    }
}
