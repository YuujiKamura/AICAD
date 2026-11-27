package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.TfvTextRestyle.Polyline
import com.jpaver.trianglelist.agent.TfvTextRestyle.Text
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import testsupport.LocalData

/**
 * 劣化した図面の文字の字の幅・間隔を、元の図面の値に戻す(TfvTextRestyle)。
 * 劣化の形: 旧 AICAD の SFC を CADWe'll で保存し直した tfv は、字の幅が文字高の 1.061 倍・間隔 0・縦書きが横書き。
 */
class TfvTextRestyleTest {
    private fun close(a: Double, b: Double) = abs(a - b) <= 1e-9 * maxOf(1.0, abs(a), abs(b))

    private val heights = listOf(1750.0, 2500.0)
    private val originalStyles = mapOf("正方" to (1.0 to 0.0), "横長で字間あり" to (1.15 to 0.04), "均等割付" to (1.0 to 1.5))
    private val heightChanges = mapOf("文字高そのまま" to 1.0, "文字高を基準値に寄せた" to 3.5 / 3.915)
    private val shifts = mapOf("同じ位置" to 0.0, "少しずれた" to 400.0)

    /** 文字高 × 元の様式 × 文字高の変更 × 位置のずれ の全組合せ: 対応が付いた文字は「字の幅/文字高」「間隔/文字高」が元と同じになる */
    @Test
    fun `対応が付いた文字は元の比に戻る`() {
        for (h in heights) for ((sn, style) in originalStyles) for ((hn, hk) in heightChanges) for ((pn, shift) in shifts) {
            val tag = "h=$h/$sn/$hn/$pn"
            val original = listOf(Text("路線名", 1000.0, 2000.0, h, h * style.first, h * style.second, false))
            val ch = h * hk
            val current = listOf(Text("路線名", 1000.0 + shift, 2000.0 - shift, ch, ch * 1.061, 0.0, false))
            val row = TfvTextRestyle.plan(current, original).single()
            assertEquals("matched", row.how, tag)
            assertTrue(close(style.first * ch, row.newWidth), "$tag 字の幅 ${row.newWidth}")
            assertTrue(close(style.second * ch, row.newSpacing), "$tag 間隔 ${row.newSpacing}")
            assertEquals(null, row.direction, tag)
        }
    }

    /** 文字列の違い方の全種類: 置き換えた文字・前後や途中の空白の違いは同じ文字として当たる。別の文字列は当たらない */
    @Test
    fun `突き合わせの鍵`() {
        val same = listOf("改質Ⅱ型" to "改質II型", "路 線 名" to "路線名", "縮\u3000尺" to "縮尺", "t=5cm " to "t=5cm", "ｷﾞｬｯﾌﾟ" to "ギャップ")
        val different = listOf("3.24" to "3.26", "NO.22" to "NO.23", "白線(実線）" to "白線(破線）")
        for ((a, b) in same) assertEquals(TfvTextRestyle.key(a), TfvTextRestyle.key(b), "$a / $b")
        for ((a, b) in different) assertTrue(TfvTextRestyle.key(a) != TfvTextRestyle.key(b), "$a / $b")
    }

    /** 同じ文字列が複数ある時は、近いもの同士を 1 対 1 で当てる(様式が違う 2 つを取り違えない) */
    @Test
    fun `同じ文字列は近いもの同士を当てる`() {
        val h = 1750.0
        val original = listOf(Text("6.80", 0.0, 0.0, h, h * 1.0, 0.0, false), Text("6.80", 90000.0, 0.0, h, h * 1.15, 70.0, false))
        for (order in listOf(listOf(0, 1), listOf(1, 0))) {
            val current = order.map { i -> Text("6.80", original[i].x + 300.0, 200.0, h, h * 1.061, 0.0, false) }
            val rows = TfvTextRestyle.plan(current, original)
            order.forEachIndexed { k, i ->
                assertTrue(close(original[i].width, rows[k].newWidth), "並び $order の $k 番目")
                assertTrue(close(original[i].spacing, rows[k].newSpacing), "並び $order の $k 番目")
            }
        }
    }

    /** 元の図面に無い文字: 同じ文字高で多い比を当てる。手がかりが無ければ変えない */
    @Test
    fun `対応が無い文字は同じ文字高の多数派の比 無ければそのまま`() {
        val h = 1750.0
        val original = (0 until 3).map { Text("表$it", it * 5000.0, 0.0, h, h, 0.0, false) } + Text("広い", 0.0, 9000.0, h, h * 1.15, 0.0, false)
        val k = TfvTextRestyle.DEGRADED_RATIO
        val current = original.map { it.copy(width = it.height * k) } +
            Text("足した文字(劣化あり)", 0.0, 0.0, h, h * k, 0.0, false) + Text("別の高さ", 0.0, 0.0, 9999.0, 9999.0 * k, 0.0, false)
        val rows = TfvTextRestyle.plan(current, original)
        assertEquals("ratio", rows[4].how); assertTrue(close(h, rows[4].newWidth), "多数派は 1.0 倍")
        assertEquals("kept", rows[5].how); assertTrue(close(9999.0 * k, rows[5].newWidth)); assertTrue(!rows[5].changed)
        // 劣化の印が無い文字(後から足して書いた人の様式のもの)は、同じ文字高に多数派があっても変えない。
        // 字の幅の比 × 間隔 の全組合せのうち、変えてよいのは「比が DEGRADED_RATIO で間隔 0」だけ
        for (ratio in listOf(1.0, k, 1.15, 0.85)) for (spacing in listOf(0.0, 70.0)) {
            val added = Text("完成図面", 0.0, 0.0, h, h * ratio, spacing, false)
            val row = TfvTextRestyle.plan(original.map { it.copy(width = it.height * k) } + added, original).last()
            val expectChange = ratio == k && spacing == 0.0
            assertEquals(expectChange, row.changed, "比 $ratio 間隔 $spacing")
            assertEquals(if (expectChange) "ratio" else "kept", row.how, "比 $ratio 間隔 $spacing")
        }
    }

    /** 縦書きが横書きになった文字: 近くに向きだけ違う同じ文字があれば向きごと戻す。遠ければ戻さない */
    @Test
    fun `向きが変わった文字は近くの元の文字で向きごと戻す`() {
        val h = 1750.0
        val original = listOf(Text("白線(実線）", 1000.0, 2000.0, h, h, 70.0, true, 0x40))
        for ((dist, expectRedirect) in listOf(0.0 to true, 5 * h to true, 11.9 * h to true, 12.1 * h to false, 100 * h to false)) {
            val current = listOf(Text("白線(実線）", 1000.0 + dist, 2000.0, h, h * 1.061, 0.0, false, 0x01))
            val row = TfvTextRestyle.plan(current, original).single()
            assertEquals(expectRedirect, row.direction != null, "距離 ${dist / h} 文字高")
            if (expectRedirect) { assertTrue(close(h, row.newWidth)); assertTrue(close(70.0, row.newSpacing)); assertEquals(original[0], row.direction) }
        }
    }

    /** ポリラインの開閉フラグ(+34、0=閉・1=開): 頂点数・頂点座標が許容差以内のものだけ元のフラグを写し、対応が無いものは一切変えず、2 回掛けても冪等 */
    @Test
    fun `ポリラインの開閉フラグは幾何一致のものだけ復元し 未一致は触らず 冪等`() {
        val tol = TfvTextRestyle.POLYLINE_VERTEX_TOLERANCE
        val rectPts = listOf(100.0 to 200.0, 300.0 to 200.0, 300.0 to 400.0, 100.0 to 400.0)
        val triPts = listOf(10.0 to 10.0, 50.0 to 10.0, 30.0 to 40.0)
        val openPts = listOf(0.0 to 0.0, 10.0 to 0.0, 20.0 to 5.0, 30.0 to 5.0)
        val addedPts = listOf(9000.0 to 9000.0, 9500.0 to 9000.0, 9500.0 to 9500.0, 9000.0 to 9500.0)
        val movedPts = rectPts.map { (x, y) -> x to (y - 2000.0) }

        val origPolys = listOf(
            Polyline(rectPts, 0),
            Polyline(triPts, 0),
            Polyline(openPts, 1),
        )
        val curPolys = listOf(
            Polyline(rectPts.map { (x, y) -> (x + tol * 0.5) to (y - tol * 0.5) }, 1), // 許容差内: 1 -> 0 に復元
            Polyline(triPts, 1), // 3頂点一致: 1 -> 0 に復元
            Polyline(openPts, 1), // 元から開(1): 1 のまま(changed=false)
            Polyline(addedPts, 1), // 元の図面に無い(後から追加): 触らない(matched=false, 1 のまま)
            Polyline(movedPts, 1), // 2000 移動した別位置: 触らない(matched=false, 1 のまま)
        )
        val plan = TfvTextRestyle.planPolylines(curPolys, origPolys)
        assertEquals(listOf(true, true, true, false, false), plan.map { it.matched })
        assertEquals(listOf(0, 0, 1, 1, 1), plan.map { it.newOpenFlag })
        assertEquals(listOf(true, true, false, false, false), plan.map { it.changed })

        // バイナリ tfv での検証: 開閉フラグ(+34 = 本体+20)の 4 バイトだけが変わり、未一致のポリラインや他のバイトは 1 バイトも動かないこと・冪等であること
        fun makeTfv(polys: List<Polyline>): ByteArray {
            val le = { n: Int -> ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN) }
            val header = ByteArray(TfvContainer.HEADER_SIZE).also { "TFAS".toByteArray().copyInto(it) }
            val chunks = mutableListOf(TfvContainer.Chunk(0x1001, 5, ByteArray(0)), TfvContainer.Chunk(0x1003, 5, ByteArray(0)))
            polys.forEachIndexed { idx, p ->
                val v = p.vertices
                val body = le(24 + 16 * v.size).putInt(56).putShort(13).putShort(0x0E00.toShort()).putInt(4).putShort(1).putShort(7)
                    .putInt(v.size).putInt(p.openFlag).apply { v.forEach { (x, y) -> putDouble(x); putDouble(y) } }.array()
                val wrap = le(10 + body.size + 5).put(0x1E).putInt(body.size).put(0x0F).putInt(body.size).put(body).put(0x1E).putInt(0).array()
                chunks += TfvContainer.Chunk(2, 5, le(8).putInt(40 + idx).putInt(56).array())
                chunks += TfvContainer.Chunk(3, 5, wrap)
                chunks += TfvContainer.Chunk(5, 5, ByteArray(0))
            }
            val sections = (0 until TfvContainer.SECTION_COUNT).map { i ->
                if (i == 4) listOf(TfvContainer.Chunk(0x2001, 5, TfvContainer.deflate(TfvContainer.joinChunks(chunks)))) else null
            }
            return TfvContainer(header, sections).write()
        }

        val curBytes = makeTfv(curPolys)
        val origBytes = makeTfv(origPolys)
        val res = TfvTextRestyle.restyle(curBytes, origBytes)
        assertEquals(3, res.polylinesMatched)
        assertEquals(2, res.polylinesChanged)
        assertEquals(2, res.polylinesUnmatched)
        assertEquals(listOf(0, 0, 1, 1, 1), TfvTextRestyle.polylines(res.bytes).map { it.openFlag })
        assertEquals(listOf(true, true, false, false, false), TfvDecoder().decode(res.bytes).parse.lwPolylines.map { it.isClosed })

        // レコード中の +34 (本体 +20 = wrap 内の index 30..33) 以外のバイトは完全一致、未変更ポリラインは全バイト一致
        val beforeInner = TfvContainer.innerChunks(TfvContainer.read(curBytes)!!.sections[4]!!.single().payload())!!
        val afterInner = TfvContainer.innerChunks(TfvContainer.read(res.bytes)!!.sections[4]!!.single().payload())!!
        assertEquals(beforeInner.size, afterInner.size)
        var polyIdx = 0
        beforeInner.zip(afterInner).forEach { (b, a) ->
            assertEquals(b.tag, a.tag)
            assertEquals(b.data.size, a.data.size)
            if (b.tag == 3) {
                val row = res.polylineRows[polyIdx++]
                if (!row.changed) {
                    assertTrue(b.data.contentEquals(a.data), "未変更・未一致のポリラインのバイトが変わった")
                } else {
                    for (k in b.data.indices) if (k !in 30..33) assertEquals(b.data[k], a.data[k], "byte $k changed")
                }
            } else {
                assertTrue(b.data.contentEquals(a.data))
            }
        }

        // 冪等: 2 回目を掛けても変更 0 でバイト列も完全一致
        val again = TfvTextRestyle.restyle(res.bytes, origBytes)
        assertEquals(0, again.polylinesChanged)
        assertTrue(again.bytes.contentEquals(res.bytes))
    }

    /** 平行移動したポリライン群: 同じ (dx, dy) を 2 本以上で共有するグループだけ matchedByShift として復元し、単独の移動は偶然一致を防ぐため採用しない */
    @Test
    fun `平行移動したポリラインは同じ移動量を2本以上共有する時だけ復元する`() {
        val tol = TfvTextRestyle.POLYLINE_VERTEX_TOLERANCE
        val tri1 = listOf(100.0 to 100.0, 200.0 to 100.0, 150.0 to 180.0)
        val rect1 = listOf(300.0 to 100.0, 400.0 to 100.0, 400.0 to 200.0, 300.0 to 200.0)
        val loneRect = listOf(1000.0 to 1000.0, 1200.0 to 1000.0, 1200.0 to 1100.0, 1000.0 to 1100.0)
        val exactRect = listOf(0.0 to 0.0, 50.0 to 0.0, 50.0 to 50.0, 0.0 to 50.0)

        val origPolys = listOf(
            Polyline(exactRect, 0),
            Polyline(tri1, 0),
            Polyline(rect1, 0),
            Polyline(loneRect, 0),
        )
        // tri1 と rect1 は同じ (dx=0, dy=-2000) で移動(2本共有 → 採用)。loneRect は単独で (dx=500, dy=-300) 移動(1本のみ → 不採用)
        val curPolys = listOf(
            Polyline(exactRect, 1),
            Polyline(tri1.map { (x, y) -> (x + tol * 0.3) to (y - 2000.0 - tol * 0.3) }, 1),
            Polyline(rect1.map { (x, y) -> x to (y - 2000.0) }, 1),
            Polyline(loneRect.map { (x, y) -> (x + 500.0) to (y - 300.0) }, 1),
        )
        val plan = TfvTextRestyle.planPolylines(curPolys, origPolys)
        assertEquals(listOf(true, true, true, false), plan.map { it.matched })
        assertEquals(listOf(false, true, true, false), plan.map { it.byShift })
        assertEquals(listOf(0, 0, 0, 1), plan.map { it.newOpenFlag })
        assertEquals(2, plan.count { it.byShift })
    }

    private val dir = LocalData.file("site-a", "１９実施数量/作成中/テスト用")

    /** 実ファイル(劣化した版を テスト用/ に残したもの)。件数を固定し、文字とポリラインの該当欄以外が 1 バイトも変わらないこと・2 回掛けても同じことを確かめる */
    @Test
    fun `実ファイル 3 枚で 文字の様式だけが変わり 冪等`() {
        // 劣化した版(差し替え前の正本の控え) → 元の図面 → 期待(文字: 対応, 比, 向きを戻した数, そのまま / ポリライン: 対応, 平行移動対応, 変更, 未対応)
        val cases: List<Triple<String, String, List<Int>>> = listOf(
            Triple("完成図面_第1号_平面図_字幅修正前.tfv", "試作_実施_第1号_平面図.tfv", listOf(219, 5, 3, 4, 329, 0, 105, 3)),
            Triple("完成図面_第4号_舗装展開図_字幅修正前.tfv", "実施_第4号_舗装展開図_backup_20261104_1049.tfv", listOf(379, 0, 0, 2, 0, 0, 0, 4)),
            Triple("完成図面_第5号_区画線平面図_字幅修正前.tfv", "実施_第5号_区画線平面図_方位記号移動前.tfv", listOf(203, 2, 0, 3, 340, 13, 109, 1)),
        )
        LocalData.require(dir)
        for ((degraded, original, expected) in cases) {
            val a = File(dir, degraded); val o = File(dir, original)
            if (!a.isFile || !o.isFile) continue
            val before = a.readBytes()
            val r = TfvTextRestyle.restyle(before, o.readBytes())
            assertEquals(expected.take(4), listOf(r.matched, r.byRatio, r.redirected, r.kept), "$degraded 対応・比・向き・そのまま")
            assertEquals(expected.drop(4), listOf(r.polylinesMatched, r.matchedByShift, r.polylinesChanged, r.polylinesUnmatched), "$degraded ポリライン 対応・平行移動・変更・未対応")
            // 劣化の後で足した文字(「完成図面」)は 1 バイトも変えない
            r.rows.filter { it.text == "完成図面" }.also { assertTrue(it.isNotEmpty(), degraded) }.forEach { assertTrue(!it.changed, "$degraded 完成図面を変えた") }

            // 文字: 内容・文字高は同じ。位置が変わるのは向きを戻した文字だけ
            val tb = TfvTextRestyle.texts(before); val ta = TfvTextRestyle.texts(r.bytes)
            assertEquals(tb.size, ta.size, degraded)
            var moved = 0
            tb.zip(ta).forEach { (x, y) ->
                assertEquals(x.text, y.text, degraded); assertTrue(close(x.height, y.height), degraded)
                if (!close(x.x, y.x) || !close(x.y, y.y) || x.vertical != y.vertical) moved++
            }
            assertEquals(expected[2], moved, "$degraded 位置・向きが変わった文字")

            // 文字・ポリライン以外の塊はバイト一致、ポリラインは +34(wrap 内の 30..33)以外バイト一致
            val cb = TfvContainer.read(before)!!; val ca = TfvContainer.read(r.bytes)!!
            assertEquals(cb.sections.size, ca.sections.size, degraded)
            cb.sections.zip(ca.sections).forEach { (sb, sa) ->
                assertEquals(sb?.size, sa?.size, degraded)
                if (sb == null || sa == null) return@forEach
                sb.zip(sa).forEach { (x, y) ->
                    val ib = if (x.compressed) TfvContainer.innerChunks(x.payload()) else null
                    val ia = if (y.compressed) TfvContainer.innerChunks(y.payload()) else null
                    if (ib == null || ia == null) { assertTrue(x.payload().contentEquals(y.payload()), "$degraded 圧縮でない塊"); return@forEach }
                    assertEquals(ib.size, ia.size, degraded)
                    ib.zip(ia).forEach { (p, q) ->
                        assertEquals(p.tag, q.tag, degraded); assertEquals(p.data.size, q.data.size, "$degraded レコードの長さ")
                        val isText = p.tag == 3 && p.data.size > 14 && (p.data[10].toInt() and 0xFF) == 112
                        val isPoly = p.tag == 3 && p.data.size >= 66 && (p.data[10].toInt() and 0xFF) == 56
                        if (isPoly) {
                            for (k in p.data.indices) if (k !in 30..33) assertEquals(p.data[k], q.data[k], "$degraded ポリラインの開閉フラグ以外のバイトが変わった")
                        } else if (!isText) {
                            assertTrue(p.data.contentEquals(q.data), "$degraded 文字・ポリライン以外のレコードが変わった")
                        }
                    }
                }
            }

            // 冪等
            val again = TfvTextRestyle.restyle(r.bytes, o.readBytes())
            assertEquals(0, again.changed, "$degraded 2 回目 文字")
            assertEquals(0, again.polylinesChanged, "$degraded 2 回目 ポリライン")
            assertTrue(again.bytes.contentEquals(r.bytes), "$degraded 2 回目のバイト")
        }
    }
}
