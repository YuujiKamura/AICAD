package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import com.jpaver.trianglelist.dxf.TfvLayerTable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Assume.assumeTrue
import testsupport.LocalData

/**
 * TfvLayerEditor を実 tfv(site-a 完成図面 横断図(1)(2)、読み取りのみ)で固定する。
 * 軸: 対象ファイル {横断図(1), 横断図(2)} × prefix {GH=} × 初期状態 {未適用, 適用済} を機械生成して全件回す。
 * 未適用の版は テスト用/<元名>_GH分離前.tfv(置き換え後の元ファイルは適用済なので、退避した版を優先する)。
 */
class TfvLayerEditorTest {
    private val ms932 = Charset.forName("MS932")
    private val project = LocalData.file("site-a")
    private val dir = File(project, "１９実施数量/作成中")
    private val names = listOf("完成図面_横断図（1）", "完成図面_横断図（2）")
    private val prefixes = listOf("GH=")
    private val states = listOf("未適用", "適用済")

    /** 未適用の原本(無ければ null = その環境では回さない) */
    private fun original(name: String): ByteArray? {
        val backup = File(dir, "テスト用/${name}_GH分離前.tfv")
        val f = if (backup.isFile) backup else File(dir, "$name.tfv")
        if (!f.isFile) return null
        val b = f.readBytes()
        // 置き換え後で退避も無い時は未適用の原本が無い
        return if (TfvDecoder().layersOf(b).any { it.name == "GH" }) null else b
    }

    private data class Case(val name: String, val prefix: String, val state: String)
    private val cases = names.flatMap { n -> prefixes.flatMap { p -> states.map { s -> Case(n, p, s) } } }

    private fun forEachCase(body: (Case, ByteArray, ByteArray) -> Unit) {
        var ran = 0
        for (c in cases) {
            val orig = original(c.name) ?: continue
            val input = if (c.state == "適用済") TfvLayerEditor.separateTexts(orig, c.prefix, "GH", false).bytes else orig
            body(c, orig, input); ran++
        }
        assumeTrue("実 tfv が無い環境ではスキップ", ran > 0)
        assertEquals(cases.size, ran, "全ケース回ること")
    }

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun inflatedInner(bytes: ByteArray): List<List<TfvContainer.Chunk>?> {
        val c = TfvContainer.read(bytes) ?: fail("container")
        return c.sections.flatMap { s -> s.orEmpty().map { ch -> if (ch.compressed) TfvContainer.innerChunks(ch.payload()) else listOf(ch) } }
    }

    // ---- レイヤ表の読み ---------------------------------------------------------------------------------

    @Test
    fun `案件の全 tfv でレイヤ表が構造どおり読め 総数欄が件数の和 名前長欄が名前長+1`() {
        val all = project.walkTopDown().filter { it.isFile && it.extension.equals("tfv", true) }.toList()
        assumeTrue("案件フォルダが無い環境ではスキップ", all.isNotEmpty())
        for (f in all) {
            val c = TfvContainer.read(f.readBytes()) ?: continue
            val body = c.sections.flatMap { it.orEmpty() }.filter { it.compressed }
                .mapNotNull { TfvContainer.innerChunks(it.payload())?.firstOrNull { x -> x.tag == TfvLayerTable.TAG } }.first().data
            val t = assertNotNull(TfvLayerTable.parse(body), f.name)
            assertEquals(t.groups.sumOf { it.count }, t.total, f.name)
            assertEquals(listOf(0, 1, 2).map { it + 1 }, t.groups.first { it.index == 0 }.entries.map { it.id }, "組み込み 3 つは 1..3: ${f.name}")
            for (e in t.entries) {
                assertEquals(e.name.toByteArray(ms932).size + 1, i32(body, e.sizePos) ushr 12, "${f.name} ${e.name}")
                assertEquals(e.group, e.seq ushr 28, "${f.name} ${e.name}")
            }
            for (g in t.groups) assertEquals((1..g.count).toList(), g.entries.map { it.seq and 0x0FFFFFFF }, "並びは 1..件数: ${f.name} g${g.index}")
        }
    }

    @Test
    fun `図形の層番号はすべてレイヤ表の番号欄のどれかに当たる(表の順番ではない)`() {
        for (n in names) {
            val b = original(n) ?: continue
            val r = TfvDecoder().decode(b)
            val unknown = (r.parse.lines.map { it.layer } + r.parse.texts.map { it.layer } + r.parse.circles.map { it.layer } +
                r.parse.arcs.map { it.layer } + r.parse.lwPolylines.map { it.layer }).filter { it.startsWith("?") }.toSet()
            assertEquals(emptySet(), unknown, n)
            // GH= / NO. / DL= は D-BGD に居る(横断図(2) は番号 26 で、旧来の 13+順番では別名になっていた)
            assertEquals(setOf("D-BGD"), r.parse.texts.filter { it.text.startsWith("GH=") }.map { it.layer }.toSet(), n)
        }
    }

    // ---- 合成(separateTexts)の全ケース ------------------------------------------------------------------

    @Test
    fun `移した件数は元の GH= 文字の件数と一致し 非表示レイヤ GH に入り 読み戻すと GH= が消える`() = forEachCase { c, orig, input ->
        val before = TfvDecoder().decode(orig)
        val expected = before.parse.texts.count { it.text.startsWith(c.prefix) }
        assertTrue(expected > 0, "$c")
        val r = TfvLayerEditor.separateTexts(input, c.prefix, "GH", false)
        assertEquals(if (c.state == "未適用") expected else 0, r.moved.size, "$c moved")
        assertEquals(c.state == "未適用", r.created, "$c created")
        val after = TfvDecoder().decode(r.bytes)
        val gh = after.layers.single { it.name == "GH" }
        assertEquals(r.layerId, gh.id); assertEquals(0, gh.flag)
        assertEquals(expected, after.hidden["GH"], "$c hidden")
        assertEquals(0, after.parse.texts.count { it.text.startsWith(c.prefix) }, "$c texts")
    }

    @Test
    fun `GH= 以外の文字は位置 レイヤ 内容とも不変 NO と DL= は元のレイヤのまま`() = forEachCase { c, orig, input ->
        val before = TfvDecoder().decode(orig).parse.texts.filterNot { it.text.startsWith(c.prefix) }
        val after = TfvDecoder().decode(TfvLayerEditor.separateTexts(input, c.prefix, "GH", false).bytes).parse.texts
        assertEquals(before, after, "$c")
        assertTrue(after.any { it.text.startsWith("NO.") && it.layer == "D-BGD" }, "$c NO.")
        assertTrue(after.any { it.text.startsWith("DL=") && it.layer == "D-BGD" }, "$c DL=")
    }

    @Test
    fun `GH= 以外の全レコードとレイヤ表以外の塊はバイト列が不変 GH= は層番号の 2 バイトだけ変わる`() = forEachCase { c, orig, input ->
        val r = TfvLayerEditor.separateTexts(input, c.prefix, "GH", false)
        val a = inflatedInner(orig); val b = inflatedInner(r.bytes)
        assertEquals(a.size, b.size)
        var diffRecords = 0
        for (k in a.indices) {
            val x = a[k]; val y = b[k]
            if (x == null || y == null) { assertEquals(x == null, y == null); continue }
            // レイヤ表は下の試験で見る(図面の塊にも種類 0x1001 の見出しがあるので、レイヤ表として読めるものだけ外す)
            if (x.any { it.tag == TfvLayerTable.TAG && TfvLayerTable.parse(it.data) != null }) continue
            assertEquals(x.size, y.size, "$c chunk $k")
            for (j in x.indices) {
                if (x[j].data.contentEquals(y[j].data)) continue
                val d0 = x[j].data; val d1 = y[j].data
                assertEquals(d0.size, d1.size)
                val diff = d0.indices.filter { d0[it] != d1[it] }
                assertTrue(diff.all { it == 14 || it == 15 }, "$c 層番号(本体+4)以外が変わった: $diff")
                val pb = (c.prefix).toByteArray(ms932)
                assertTrue((0..d0.size - pb.size).any { i -> pb.indices.all { d0[i + it] == pb[it] } }, "$c GH= 以外のレコードが変わった: ${d0.joinToString("") { "%02x".format(it) }}")
                diffRecords++
            }
        }
        assertEquals(TfvDecoder().decode(orig).parse.texts.count { it.text.startsWith(c.prefix) }, diffRecords, "$c")
    }

    @Test
    fun `レイヤ表は 1 件足しただけで 既存レイヤの番号 名前 旗 並びは不変`() = forEachCase { c, orig, input ->
        val t0 = assertNotNull(TfvLayerEditor.layers(orig))
        val t1 = assertNotNull(TfvLayerEditor.layers(TfvLayerEditor.separateTexts(input, c.prefix, "GH", false).bytes))
        assertEquals(t0.total + 1, t1.total)
        val key = { e: TfvLayerTable.Entry -> listOf(e.id, e.name, e.flag, e.group, e.seq) }
        assertEquals(t0.entries.map(key), t1.entries.filter { it.name != "GH" }.map(key), "$c")
        val gh = t1.entries.single { it.name == "GH" }
        val g = t0.groups.single { it.index == gh.group }
        assertEquals(14, gh.group)
        assertEquals((gh.group shl 28) or (g.count + 1), gh.seq)
        assertEquals(t0.entries.maxOf { it.id } + 1, gh.id, "$c 番号は最大+1")
    }

    @Test
    fun `入れ物として読み戻せ 2 回かけても同じバイト列`() = forEachCase { c, _, input ->
        val once = TfvLayerEditor.separateTexts(input, c.prefix, "GH", false).bytes
        assertNotNull(TfvContainer.read(once), "$c")
        assertContentEquals(once, TfvLayerEditor.separateTexts(once, c.prefix, "GH", false).bytes, "$c")
    }

    // ---- 部品(addLayer / moveTextsToLayer / separateFile) ---------------------------------------------

    @Test
    fun `addLayer は表示 非表示の旗を書き 同名なら足さない`() {
        for (n in names) {
            val b = original(n) ?: continue
            for (visible in listOf(true, false)) {
                val (b1, id) = TfvLayerEditor.addLayer(b, "テスト層", visible)
                val l = TfvDecoder().layersOf(b1).single { it.name == "テスト層" }
                assertEquals(id, l.id); assertEquals(if (visible) 3 else 0, l.flag)
                val (b2, id2) = TfvLayerEditor.addLayer(b1, "テスト層", visible)
                assertEquals(id, id2); assertContentEquals(b1, b2)
                // 図形は変わらない
                assertEquals(TfvDecoder().decode(b).parse, TfvDecoder().decode(b1).parse)
            }
        }
    }

    @Test
    fun `moveTextsToLayer は条件に合う文字だけを移し 合わなければ何も変えない`() {
        for (n in names) {
            val b = original(n) ?: continue
            val (b1, id) = TfvLayerEditor.addLayer(b, "X", true)
            val (b2, moved) = TfvLayerEditor.moveTextsToLayer(b1, { it.startsWith("DL=") }, id)
            val t = TfvDecoder().decode(b2).parse.texts
            assertEquals(TfvDecoder().decode(b).parse.texts.count { it.text.startsWith("DL=") }, moved.size)
            assertTrue(t.filter { it.text.startsWith("DL=") }.all { it.layer == "X" })
            assertTrue(t.filterNot { it.text.startsWith("DL=") }.none { it.layer == "X" })
            val (b3, none) = TfvLayerEditor.moveTextsToLayer(b1, { false }, id)
            assertEquals(0, none.size); assertContentEquals(b1, b3)
        }
    }

    @Test
    fun `separateFile は出力先が既にあれば書かない`() {
        val b = original(names[0]) ?: return
        val tmp = kotlin.io.path.createTempDirectory("tfvsep").toFile()
        try {
            val inF = File(tmp, "in.tfv").also { it.writeBytes(b) }
            val outF = File(tmp, "out.tfv").also { it.writeText("keep") }
            val e = runCatching { TfvLayerEditor.separateFile(inF, outF, "GH=", "GH", false) }.exceptionOrNull()
            assertNotNull(e); assertEquals("keep", outF.readText())
            val out2 = File(tmp, "out2.tfv")
            val msg = TfvLayerEditor.separateFile(inF, out2, "GH=", "GH", false)
            assertTrue(msg.startsWith("ok tfv_separate"), msg)
            assertFalse(TfvDecoder().decode(out2.readBytes()).parse.texts.any { it.text.startsWith("GH=") })
        } finally { tmp.deleteRecursively() }
    }
}
