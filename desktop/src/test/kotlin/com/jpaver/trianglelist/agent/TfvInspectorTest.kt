package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.TfvInspector.Kind
import com.jpaver.trianglelist.agent.TfvInspector.LayerRow
import com.jpaver.trianglelist.agent.TfvInspector.Snapshot
import com.jpaver.trianglelist.agent.TfvInspector.TextRow
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvLayerTable
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 合成データでの関数ごとのテスト(ファイル不要) */
class TfvInspectorTest {

    private fun snap(): Snapshot = Snapshot(
        listOf(
            LayerRow(1, "通常", 3, 0, true),
            LayerRow(16, "通常", 3, 14, true),
            LayerRow(22, "D-BGD", 3, 14, true, mapOf(Kind.LINE to 2, Kind.TEXT to 2)),
            LayerRow(30, "GH", 0, 14, true, mapOf(Kind.TEXT to 1)),
        ),
        listOf(TextRow("GH=1.00", 1.0, 2.0, 30), TextRow("No.1", 3.0, 4.0, 22), TextRow("GH=2.00", 5.0, 6.0, 22)),
    )

    @Test fun flagLabel_allFlags() {
        assertEquals(mapOf(3 to "表示", 1 to "補助", 0 to "非表示", 7 to "旗7"), listOf(3, 1, 0, 7).associateWith { TfvInspector.flagLabel(it) })
    }

    @Test fun countsText_listsEveryKindInOrder() {
        assertEquals("線=2 円=0 円弧=0 ポリライン=0 文字=1", TfvInspector.countsText(mapOf(Kind.TEXT to 1, Kind.LINE to 2)))
    }

    @Test fun layerRow_totalSumsKinds() {
        assertEquals(4, snap().layers[2].total)
        assertEquals(0, snap().layers[0].total)
    }

    @Test fun snapshot_keyQualifiesOnlyDuplicateNames() {
        val s = snap()
        assertEquals(listOf("通常#g0", "通常#g14", "D-BGD", "GH"), s.layers.map { s.key(it) })
        assertEquals(setOf("通常"), s.duplicateNames)
        assertEquals("D-BGD(層22)", s.title(22))
        assertEquals("?(層99)", s.title(99))
        assertEquals("?99", s.keyOf(99))
        assertNull(s.layer(99))
        assertNotNull(s.layer(30))
    }

    /** filterTexts: 軸 layer {null, 名前, #番号, 無い名前} × match {null, 合う, 合わない} の全組 */
    @Test fun filterTexts_cartesian() {
        val s = snap()
        val layers = listOf(null, "D-BGD", "#30", "無い")
        val matches = listOf(null, Regex("^GH="), Regex("zzz"))
        var n = 0
        for (l in layers) for (m in matches) {
            val expected = s.texts.filter { t ->
                val lok = when (l) { null -> true; "D-BGD" -> t.layerId == 22; "#30" -> t.layerId == 30; else -> false }
                lok && (m == null || m.containsMatchIn(t.text))
            }
            assertEquals(expected, TfvInspector.filterTexts(s, l, m), "layer=$l match=$m"); n++
        }
        assertEquals(layers.size * matches.size, n)
    }

    @Test fun layersReport_headAndRows() {
        val r = TfvInspector.layersReport(snap() .let { it.copy(layers = it.layers + LayerRow(40, "?40", -1, null, false, mapOf(Kind.LINE to 1))) }).lines()
        assertEquals("ok tfv_inspect layers count=5 figures=6 線=3 円=0 円弧=0 ポリライン=0 文字=3 dup_names=通常", r[0])
        assertEquals(6, r.size)
        assertEquals("layer id=30 name=GH group=14 非表示(旗0) total=1 線=0 円=0 円弧=0 ポリライン=0 文字=1", r[4])
        assertTrue(r[5].contains("表に無い番号"), r[5])
    }

    @Test fun textsReport_headCountsByLayer() {
        val r = TfvInspector.textsReport(snap(), null, Regex("^GH=")).lines()
        assertEquals("ok tfv_inspect texts count=2 match=^GH= by_layer={GH(層30)=1,D-BGD(層22)=1}", r[0])
        assertEquals("text layer=GH(層30) x=1.000 y=2.000 \"GH=1.00\"", r[1])
        assertEquals(3, r.size)
    }

    /** diff: 軸 変化の種類 {無し, レイヤ追加, レイヤ削除, 旗, 番号, 件数, 移動, 文字追加, 文字削除} を 1 つずつ入れる */
    @Test fun diff_eachChangeKind() {
        val a = snap()
        val cases: Map<String, Pair<Snapshot, (TfvInspector.Diff) -> Boolean>> = mapOf(
            "無し" to (a to { d -> d.isEmpty }),
            "レイヤ追加" to (a.copy(layers = a.layers + LayerRow(31, "NEW", 3, 14, true)) to { d -> d.addedLayers.map { it.name } == listOf("NEW") && d.removedLayers.isEmpty() }),
            "レイヤ削除" to (a.copy(layers = a.layers.filter { it.id != 30 }, texts = a.texts.filter { it.layerId != 30 }) to { d -> d.removedLayers.map { it.name } == listOf("GH") && d.removedTexts.size == 1 }),
            "旗" to (a.copy(layers = a.layers.map { if (it.id == 30) it.copy(flag = 3) else it }) to { d -> d.flagChanges == mapOf("GH" to (0 to 3)) }),
            "番号" to (a.copy(layers = a.layers.map { if (it.id == 30) it.copy(id = 31) else it }, texts = a.texts.map { if (it.layerId == 30) it.copy(layerId = 31) else it }) to
                { d -> d.idChanges == mapOf("GH" to (30 to 31)) && d.moved.isEmpty() }),
            "件数" to (a.copy(layers = a.layers.map { if (it.id == 22) it.copy(counts = mapOf(Kind.LINE to 3, Kind.TEXT to 2)) else it }) to
                { d -> d.countChanges.keys == setOf("D-BGD") }),
            "移動" to (a.copy(texts = a.texts.map { if (it.text == "GH=2.00") it.copy(layerId = 30) else it }) to
                { d -> d.moved == listOf(TfvInspector.Move("GH=2.00", 22, 30)) && d.addedTexts.isEmpty() && d.removedTexts.isEmpty() }),
            "文字追加" to (a.copy(texts = a.texts + TextRow("X", 9.0, 9.0, 22)) to { d -> d.addedTexts.map { it.text } == listOf("X") && d.moved.isEmpty() }),
            "文字削除" to (a.copy(texts = a.texts.drop(1)) to { d -> d.removedTexts.map { it.text } == listOf("GH=1.00") && d.moved.isEmpty() }),
        )
        for ((name, c) in cases) {
            val d = TfvInspector.diff(a, c.first)
            assertTrue(c.second(d), "$name: $d")
            assertEquals(name == "無し", d.isEmpty, name)
        }
    }

    @Test fun diff_sameTextSameLayerIsNotMove_duplicatesPairedOnce() {
        val a = Snapshot(listOf(LayerRow(1, "A", 3, 0, true), LayerRow(2, "B", 3, 0, true)),
            listOf(TextRow("t", 0.0, 0.0, 1), TextRow("t", 0.0, 0.0, 1)))
        val b = a.copy(texts = listOf(TextRow("t", 0.0, 0.0, 1), TextRow("t", 0.0, 0.0, 2)))
        val d = TfvInspector.diff(a, b)
        assertEquals(listOf(TfvInspector.Move("t", 1, 2)), d.moved)
        assertTrue(d.addedTexts.isEmpty() && d.removedTexts.isEmpty())
    }

    @Test fun diffReport_headAndMoveLines() {
        val a = snap(); val b = a.copy(texts = a.texts.map { if (it.text == "GH=2.00") it.copy(layerId = 30) else it })
        val r = TfvInspector.diffReport(a, b).lines()
        assertEquals("ok tfv_inspect diff same=false layers+=0 layers-=0 flags=0 ids=0 count_changed=0 moved=1 texts+=0 texts-=0 moves={D-BGD(層22)->GH(層30):1}", r[0])
        assertEquals(listOf("text_moved D-BGD(層22) -> GH(層30) count=1", "  \"GH=2.00\""), r.drop(1))
        assertTrue(TfvInspector.diffReport(a, a).startsWith("ok tfv_inspect diff same=true"))
    }

    /** parseCpLine: 軸 コマンド {layers, texts, diff} × オプション {無し, --layer, --match, 両方} (diff/layers はオプション無しのみ有効) */
    @Test fun parseCpLine_cartesian() {
        val path = "I:/a b　c/図（1）.tfv"
        val opts = listOf(emptyList(), listOf("--layer", "D-BGD"), listOf("--match", "^GH= x"), listOf("--layer", "GH", "--match", "^GH="))
        for (o in opts) {
            val line = "texts $path" + o.chunked(2).joinToString("") { " => ${it[0]} ${it[1]}" }
            assertEquals(listOf("texts", path) + o, TfvInspector.parseCpLine(line), line)
        }
        assertEquals(listOf("layers", path), TfvInspector.parseCpLine("layers $path"))
        assertEquals(listOf("diff", path, "$path.b"), TfvInspector.parseCpLine("diff $path => $path.b"))
        assertEquals(listOf("layers"), TfvInspector.parseCpLine("layers"))
    }

    @Test fun run_usageErrors() {
        val bad = listOf(emptyList(), listOf("nope"), listOf("layers"), listOf("texts"), listOf("texts", "x", "--layer"),
            listOf("texts", "x", "--bad", "v"), listOf("diff", "x"))
        for (a in bad) assertFailsWith<IllegalArgumentException>(a.toString()) { TfvInspector.run(a) }
        val e = assertFailsWith<IllegalArgumentException> { TfvInspector.run(listOf("layers", "Z:/no/such.tfv")) }
        assertTrue(e.message!!.startsWith("input not found"))
    }

    @Test fun readTfv_rejectsNonTfv() {
        val f = File.createTempFile("notfv", ".tfv"); f.writeText("hello"); f.deleteOnExit()
        assertFailsWith<IllegalArgumentException> { TfvInspector.readTfv(f.path) }
    }
}

/** 実 tfv(熊本空港線 完成図面 横断図、読み取りのみ) */
internal object TfvInspectorFiles {
    private val dir = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中")
    val drawings = listOf("1", "2")
    val states = listOf("分離前", "分離後")
    fun file(drawing: String, state: String): File =
        // 分離後は、生きた正本ではなく凍結した写し(2026-11-16 上中央の「完成図面」削除の直前、GH 分離の後)を読む
        if (state == "分離後") File(dir, "テスト用/完成図面_横断図（$drawing）_完成図面文字削除前.tfv") else File(dir, "テスト用/完成図面_横断図（$drawing）_GH分離前.tfv")
    /** 図面ごとの GH= の元のレイヤ(層番号はエントリの番号欄。(2) は表の順番どおりではない) */
    val srcLayerId = mapOf("1" to 22, "2" to 26)
}

/** 軸: 図面 {1, 2} × 状態 {分離前, 分離後} × コマンド {layers, texts} */
@RunWith(Parameterized::class)
class TfvInspectorRealFileTest(private val drawing: String, private val state: String, private val command: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "横断図({0}) {1} {2}")
        fun cases(): List<Array<String>> = TfvInspectorFiles.drawings.flatMap { d ->
            TfvInspectorFiles.states.flatMap { s -> listOf("layers", "texts").map { c -> arrayOf(d, s, c) } }
        }
    }

    @Test fun inspect() {
        val f = TfvInspectorFiles.file(drawing, state)
        val other = TfvInspectorFiles.file(drawing, if (state == "分離後") "分離前" else "分離後")
        assumeTrue("実 tfv が無い環境: ${f.path}", f.isFile && other.isFile)
        val bytes = f.readBytes()
        val s = TfvInspector.snapshot(bytes)
        val after = state == "分離後"
        val gh = s.layers.filter { it.name == "GH" }
        val src = s.layer(TfvInspectorFiles.srcLayerId.getValue(drawing))!!
        assertEquals("D-BGD", src.name, "層番号がエントリの番号欄どおり")
        when (command) {
            "layers" -> {
                // 層番号・名前・旗がレイヤ表どおり
                val c = TfvContainer.read(bytes)!!
                val table = c.sections.flatMap { it.orEmpty() }.filter { it.compressed }
                    .firstNotNullOf { ch -> TfvContainer.innerChunks(ch.payload())?.firstOrNull { it.tag == TfvLayerTable.TAG }?.let { TfvLayerTable.parse(it.data) } }
                assertEquals(table.entries.map { Triple(it.id, it.name, it.flag) }, s.layers.filter { it.inTable }.map { Triple(it.id, it.name, it.flag) })
                assertTrue(s.layers.all { it.inTable }, "表に無い番号を使う図形が無い")
                if (after) {
                    assertEquals(1, gh.size); assertEquals(0, gh[0].flag); assertEquals(14, gh[0].group)
                    assertEquals(gh[0].total, gh[0].counts[Kind.TEXT], "GH は文字だけ")
                } else assertTrue(gh.isEmpty())
                // 他の版と図形の総数・種別ごとの数が同じ
                val o = TfvInspector.snapshot(other.readBytes())
                for (k in Kind.entries) assertEquals(o.layers.sumOf { it.counts[k] ?: 0 }, s.layers.sumOf { it.counts[k] ?: 0 }, k.label)
                val rep = TfvInspector.run(listOf("layers", f.path)).lines()
                assertTrue(rep[0].startsWith("ok tfv_inspect layers count=${s.layers.size} "), rep[0])
                assertEquals(s.layers.size + 1, rep.size)
            }
            "texts" -> {
                val ghTexts = TfvInspector.filterTexts(s, null, Regex("^GH="))
                assertTrue(ghTexts.isNotEmpty())
                val expectLayer = if (after) gh.single().id else src.id
                assertTrue(ghTexts.all { it.layerId == expectLayer }, "GH= 文字の居場所")
                if (after) assertEquals(ghTexts, TfvInspector.filterTexts(s, "GH", null), "GH レイヤには GH= 文字だけ")
                val o = TfvInspector.snapshot(other.readBytes())
                assertEquals(TfvInspector.filterTexts(o, null, Regex("^GH=")).size, ghTexts.size, "分離前後で GH= の件数一致")
                assertEquals(o.texts.size, s.texts.size)
                val rep = TfvInspector.run(listOf("texts", f.path, "--match", "^GH=")).lines()
                assertTrue(rep[0].startsWith("ok tfv_inspect texts count=${ghTexts.size} match=^GH= by_layer={${s.title(expectLayer)}=${ghTexts.size}}"), rep[0])
                assertEquals(ghTexts.size + 1, rep.size)
            }
        }
    }
}

/** 軸: 図面 {1, 2} × a {分離前, 分離後} × b {分離前, 分離後} */
@RunWith(Parameterized::class)
class TfvInspectorDiffRealFileTest(private val drawing: String, private val sa: String, private val sb: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "横断図({0}) {1}->{2}")
        fun cases(): List<Array<String>> = TfvInspectorFiles.drawings.flatMap { d ->
            TfvInspectorFiles.states.flatMap { a -> TfvInspectorFiles.states.map { b -> arrayOf(d, a, b) } }
        }
    }

    @Test fun diff() {
        val fa = TfvInspectorFiles.file(drawing, sa); val fb = TfvInspectorFiles.file(drawing, sb)
        assumeTrue("実 tfv が無い環境", fa.isFile && fb.isFile)
        val a = TfvInspector.snapshot(fa.readBytes()); val b = TfvInspector.snapshot(fb.readBytes())
        val d = TfvInspector.diff(a, b)
        val rep = TfvInspector.run(listOf("diff", fa.path, fb.path)).lines()
        if (sa == sb) {
            assertTrue(d.isEmpty, d.toString()); assertTrue(rep[0].startsWith("ok tfv_inspect diff same=true")); assertEquals(1, rep.size)
            return
        }
        val forward = sa == "分離前"
        val (before, after) = if (forward) a to b else b to a
        val gh = after.layers.single { it.name == "GH" }
        val src = before.layer(TfvInspectorFiles.srcLayerId.getValue(drawing))!!
        val n = before.texts.count { it.text.startsWith("GH=") }
        assertTrue(n > 0)
        assertEquals(if (forward) listOf("GH") else emptyList(), d.addedLayers.map { it.name })
        assertEquals(if (forward) emptyList() else listOf("GH"), d.removedLayers.map { it.name })
        assertTrue(d.flagChanges.isEmpty() && d.idChanges.isEmpty())
        assertEquals(setOf("D-BGD", "GH"), d.countChanges.keys, "他レイヤの件数は不変")
        assertEquals(n, d.moved.size)
        assertTrue(d.moved.all { it.text.startsWith("GH=") })
        val expectMove = if (forward) src.id to gh.id else gh.id to src.id
        assertTrue(d.moved.all { (it.from to it.to) == expectMove }, d.moved.toString())
        assertTrue(d.addedTexts.isEmpty() && d.removedTexts.isEmpty())
        val moveTitle = if (forward) "D-BGD(層${src.id})->GH(層${gh.id}):$n" else "GH(層${gh.id})->D-BGD(層${src.id}):$n"
        assertTrue(rep[0].endsWith("moved=$n texts+=0 texts-=0 moves={$moveTitle}"), rep[0])
        assertTrue(rep.any { it.startsWith(if (forward) "layer_added GH(層${gh.id}) group=14 非表示(旗0)" else "layer_removed GH(層${gh.id}) group=14 非表示(旗0)") })
    }
}
