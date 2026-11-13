package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.TfvLayerEditor.Kind
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import com.jpaver.trianglelist.dxf.TfvLayerTable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * TfvLayerEditor.separate(条件つき)を実 tfv(熊本空港線 完成図面 横断図(1)(2) の GH 分離前、読み取りのみ)で固定する。
 *
 * 軸(generator で積を全件): 対象ファイル {横断図(1), 横断図(2)} × 条件 {接頭辞 GH=, 正規表現 ^DL=(部分), ^NO\.(部分),
 * NO\.[0-9]+.*(完全), type=各種別, color=各 SXF 色, layer=D-BGD, layerid=D-BGD の番号, bbox 全体 / 空, 複数 AND 2 種}
 * × 状態 {未適用, 適用済(同じ操作を 1 回かけた後)} × 旗 {hidden, visible}。
 *
 * 期待値は TfvDecoder で読んだ図形から、条件の意味(テスト側で独立に書いたもの)で数える。
 */
class TfvLayerSeparateMatrixTest {
    private val dir = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中/テスト用")
    private val files = listOf("完成図面_横断図（1）_GH分離前.tfv", "完成図面_横断図（2）_GH分離前.tfv")
    private val newLayer = "分離"

    /** TfvDecoder の図形をテスト側の形に(種別・文字・ACI 色・レイヤ名・範囲で見る点) */
    private data class Item(val kind: Kind, val text: String?, val aci: Int, val layer: String, val pts: List<Pair<Double, Double>>, val raw: Any)

    private fun ring(cx: Double, cy: Double, r: Double) = listOf(cx - r to cy - r, cx + r to cy - r, cx + r to cy + r, cx - r to cy + r)

    private fun items(r: TfvDecoder.Result): List<Item> = with(r.parse) {
        lines.map { Item(Kind.LINE, null, it.color, it.layer, listOf(it.x1 to it.y1, it.x2 to it.y2), it) } +
            circles.map { Item(if (it.radius == TfvLayerEditor.POINT_R) Kind.POINT else Kind.CIRCLE, null, it.color, it.layer, ring(it.centerX, it.centerY, it.radius), it) } +
            arcs.map { Item(Kind.ARC, null, it.color, it.layer, ring(it.centerX, it.centerY, it.radius), it) } +
            lwPolylines.map { Item(Kind.POLYLINE, null, it.color, it.layer, it.vertices, it) } +
            hatches.map { Item(Kind.FILL, null, it.color, it.layer, it.vertices, it) } +
            texts.map { Item(Kind.TEXT, it.text, it.color, it.layer, listOf(it.x to it.y), it) }
    }

    /** 条件 = (CLI 語の並び, テスト側の独立な判定) */
    private data class Cond(val label: String, val tokens: List<String>, val expect: (Item, Map<String, Int>) -> Boolean)

    private fun conds(orig: ByteArray): List<Cond> {
        val ids = TfvDecoder().layersOf(orig).associate { it.name to it.id }
        val bgdId = ids.getValue("D-BGD")
        val base = listOf(
            Cond("prefix GH=", listOf("prefix=GH=")) { i, _ -> i.text?.startsWith("GH=") == true },
            Cond("text~ ^DL=", listOf("text~=^DL=")) { i, _ -> i.text?.startsWith("DL=") == true },
            Cond("text~ ^NO\\.", listOf("text~=^NO\\.")) { i, _ -> i.text?.startsWith("NO.") == true },
            Cond("text full NO\\.[0-9]+.*", listOf("text=NO\\.[0-9]+.*")) { i, _ -> i.text != null && Regex("NO\\.[0-9]+.*").matches(i.text) },
            Cond("layer=D-BGD", listOf("layer=D-BGD")) { i, _ -> i.layer == "D-BGD" },
            Cond("layerid=$bgdId", listOf("layerid=$bgdId")) { i, m -> m[i.layer] == bgdId },
            Cond("bbox 全体", listOf("bbox=-10000000,-10000000,10000000,10000000")) { _, _ -> true },
            Cond("bbox 空", listOf("bbox=-9000000,-9000000,-8999999,-8999999")) { _, _ -> false },
            Cond("AND text+D-BGD+^DL=", listOf("type=text", "layer=D-BGD", "text~=^DL=")) { i, _ -> i.kind == Kind.TEXT && i.layer == "D-BGD" && i.text!!.startsWith("DL=") },
            Cond("AND line+color8", listOf("type=line", "color=8")) { i, _ -> i.kind == Kind.LINE && i.aci == TfvCodes.sxfToAci(8) },
        )
        val types = Kind.entries.map { k -> Cond("type=${k.key}", listOf("type=${k.key}")) { i, _ -> i.kind == k } }
        val colours = TfvCodes.COLOUR_TO_SXF.values.toSortedSet().map { s -> Cond("color=$s", listOf("color=$s")) { i, _ -> i.aci == TfvCodes.sxfToAci(s) } }
        return base + types + colours
    }

    private data class Case(val file: String, val cond: Cond, val applied: Boolean, val visible: Boolean)

    private fun original(name: String): ByteArray? = File(dir, name).takeIf { it.isFile }?.readBytes()

    @Test
    fun `前提 原本は非表示レイヤに図形が無く 未知の色コードが無く 種別ごとの件数は(測点=半径 250 の円として) TfvDecoder と一致`() {
        var ran = 0
        for (n in files) {
            val b = original(n) ?: continue
            val d = TfvDecoder().decode(b)
            assertEquals(emptyMap(), d.hidden, n)
            assertEquals(null, d.unknownCodes["colour"], n)
            val e = TfvLayerEditor.entities(b).groupingBy { it.kind }.eachCount()
            val dec = items(d).groupingBy { it.kind }.eachCount()
            assertEquals(dec, e, n)
            ran++
        }
        if (ran == 0) println("Skip: 実 tfv が無い環境 (${files.size} 件 skip)")
    }

    @Test
    fun `条件 × 状態 × 旗 の全件で 件数 不変条件 冪等`() {
        var ran = 0; var skipped = 0; var zero = 0
        for (n in files) {
            val orig = original(n)
            if (orig == null) { skipped++; continue }
            val dec0 = TfvDecoder().decode(orig)
            val ids = dec0.layers.associate { it.name to it.id }
            val all0 = items(dec0)
            val t0 = assertNotNull(TfvLayerEditor.layers(orig))
            val cases = conds(orig).flatMap { c -> listOf(false, true).flatMap { a -> listOf(false, true).map { v -> Case(n, c, a, v) } } }
            for (cs in cases) {
                val spec = TfvLayerEditor.parseSpec(listOf("name=$newLayer", if (cs.visible) "visible" else "hidden") + cs.cond.tokens)
                val matched = all0.filter { cs.cond.expect(it, ids) }
                val label = "$n ${cs.cond.label} applied=${cs.applied} visible=${cs.visible}"
                if (matched.isEmpty()) {
                    // 0 件: 未適用・適用済どちらでも NoMatch(適用済の版は作れないので未適用の入力で 2 回確かめる)
                    assertFailsWith<TfvLayerEditor.NoMatchException>(label) { TfvLayerEditor.separate(orig, spec.matcher, spec.layerName, spec.visible, spec.desc) }
                    zero++; ran++; continue
                }
                val input = if (cs.applied) TfvLayerEditor.separate(orig, spec.matcher, spec.layerName, spec.visible).bytes else orig
                val r = TfvLayerEditor.separate(input, spec.matcher, spec.layerName, spec.visible, spec.desc)

                // 件数
                assertEquals(matched.size, r.matched, "$label matched")
                assertEquals(if (cs.applied) 0 else matched.size, r.moved.size, "$label moved")
                assertEquals(if (cs.applied) matched.size else 0, r.already, "$label already")
                assertEquals(!cs.applied, r.created, "$label created")
                if (!cs.applied) assertEquals(matched.groupingBy { it.kind }.eachCount(), r.movedByKind, "$label kinds")
                if (cs.applied) assertContentEquals(input, r.bytes, "$label 2 回目はバイト列不変")

                // 入れ物・レイヤ表
                assertNotNull(TfvContainer.read(r.bytes), label)
                val t1 = assertNotNull(TfvLayerEditor.layers(r.bytes), label)
                assertEquals(t0.total + 1, t1.total, label)
                assertEquals(t1.groups.sumOf { it.count }, t1.total, label)
                val key = { e: TfvLayerTable.Entry -> listOf(e.id, e.name, e.flag, e.group, e.seq) }
                assertEquals(t0.entries.map(key), t1.entries.filter { it.name != newLayer }.map(key), "$label 他レイヤ不変")
                val nl = t1.entries.single { it.name == newLayer }
                assertEquals(r.layerId, nl.id); assertEquals(if (cs.visible) 3 else 0, nl.flag, label); assertEquals(nl.flag, r.flag)

                // 図形: 条件外は全く同じ(レイヤも)、条件内は新レイヤへ(非表示なら読み出しから消える)
                val dec1 = TfvDecoder().decode(r.bytes)
                val all1 = items(dec1)
                val rest0 = all0.filterNot { cs.cond.expect(it, ids) }
                assertEquals(rest0.map { it.raw }.groupingBy { it }.eachCount(), all1.filter { it.layer != newLayer }.map { it.raw }.groupingBy { it }.eachCount(), "$label 条件外不変")
                if (cs.visible) assertEquals(matched.size, all1.count { it.layer == newLayer }, label)
                else assertEquals(matched.size, dec1.hidden[newLayer], label)

                // バイト列: 変わった本体は条件に合うものだけで、層番号の 2 バイトだけ
                assertEquals(matched.size, changedRecords(orig, r.bytes), "$label 変わったレコード数")
                // 冪等(もう 1 回)
                val r2 = TfvLayerEditor.separate(r.bytes, spec.matcher, spec.layerName, spec.visible)
                assertEquals(0, r2.moved.size, label); assertEquals(matched.size, r2.already, label); assertContentEquals(r.bytes, r2.bytes, label)
                ran++
            }
        }
        println("matrix: ran=$ran zero-hit=$zero skipped-files=$skipped")
        if (ran == 0) println("Skip: 実 tfv が無い環境 (${files.size} 件 skip)")
    }

    /** 原本と結果で中身の違う図形レコードを数える(レイヤ表の塊は除く)。違いは本体 +4,+5(データの 14,15)だけであること */
    private fun changedRecords(a: ByteArray, b: ByteArray): Int {
        fun inner(x: ByteArray) = (TfvContainer.read(x) ?: fail("container")).sections.flatMap { s -> s.orEmpty().map { ch -> if (ch.compressed) TfvContainer.innerChunks(ch.payload()) else listOf(ch) } }
        val x = inner(a); val y = inner(b)
        assertEquals(x.size, y.size)
        var n = 0
        for (k in x.indices) {
            val p = x[k]; val q = y[k]
            if (p == null || q == null) { assertEquals(p == null, q == null); continue }
            if (p.any { it.tag == TfvLayerTable.TAG && TfvLayerTable.parse(it.data) != null }) continue
            assertEquals(p.size, q.size)
            for (j in p.indices) {
                if (p[j].data.contentEquals(q[j].data)) continue
                val d0 = p[j].data; val d1 = q[j].data
                assertEquals(d0.size, d1.size)
                assertTrue(d0.indices.filter { d0[it] != d1[it] }.all { it == 14 || it == 15 }, "層番号以外が変わった")
                n++
            }
        }
        return n
    }
}
