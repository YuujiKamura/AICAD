package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.TfvLayerEditor.Entity
import com.jpaver.trianglelist.agent.TfvLayerEditor.Kind
import com.jpaver.trianglelist.agent.TfvLayerEditor.Match
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 条件の部品・構文・レイヤ名の確かめ(実ファイル不要)。図形の見本 × 条件の積を全件回す */
class TfvLayerSpecTest {
    private val samples: List<Entity> = Kind.entries.flatMap { k ->
        listOf(null, 2, 8).flatMap { col ->
            listOf("D-BGD" to 26, "D-STR" to 30).flatMap { (ln, id) ->
                listOf(false, true).map { on ->
                    val t = if (k == Kind.TEXT) (if (col == 2) "GH=12.345" else "DL=10.000") else null
                    val pts = if (k == Kind.TEXT || k == Kind.POINT) listOf(5.0 to 5.0) else listOf(0.0 to 0.0, 10.0 to 10.0)
                    Entity(k, id, ln, col, t, pts, on)
                }
            }
        }
    }

    /** 構文 → 独立に書いた判定 */
    private val conds: List<Pair<List<String>, (Entity) -> Boolean>> = listOf(
        listOf("prefix=GH=") to { e: Entity -> e.text?.startsWith("GH=") == true },
        listOf("text~=^DL=") to { e: Entity -> e.text?.startsWith("DL=") == true },
        listOf("text~=345") to { e: Entity -> e.text?.contains("345") == true },
        listOf("text=GH=12\\.345") to { e: Entity -> e.text == "GH=12.345" },
        listOf("text=GH") to { _: Entity -> false },
        listOf("color=2") to { e: Entity -> e.colour == 2 },
        listOf("color=2,8") to { e: Entity -> e.colour == 2 || e.colour == 8 },
        listOf("layer=D-BGD") to { e: Entity -> e.onTarget || e.layerName == "D-BGD" },
        listOf("layerid=30") to { e: Entity -> e.onTarget || e.layerId == 30 },
        listOf("bbox=0,0,10,10") to { _: Entity -> true },
        listOf("bbox=10,10,0,0") to { _: Entity -> true },
        listOf("bbox=1,1,9,9") to { e: Entity -> e.kind == Kind.TEXT || e.kind == Kind.POINT },
        listOf("bbox=20,20,30,30") to { _: Entity -> false },
        listOf("type=text", "layer=D-BGD", "color=2") to { e: Entity -> e.kind == Kind.TEXT && (e.onTarget || e.layerName == "D-BGD") && e.colour == 2 },
    ) + Kind.entries.map { k -> listOf("type=${k.key}") to { e: Entity -> e.kind == k } } +
        listOf(listOf("type=line,arc") to { e: Entity -> e.kind == Kind.LINE || e.kind == Kind.ARC })

    @Test
    fun `条件 × 図形の見本 全件で 構文から作った判定が独立な判定と一致`() {
        for ((tokens, expect) in conds) for (vis in listOf(null, "hidden", "visible")) {
            val spec = TfvLayerEditor.parseSpec(listOf("name=X") + listOfNotNull(vis) + tokens)
            assertEquals("X", spec.layerName); assertEquals(vis == "visible", spec.visible)
            for (e in samples) assertEquals(expect(e), spec.matcher.test(e), "$tokens $e")
        }
    }

    @Test
    fun `旧構文 prefix layerName hidden visible は接頭辞で動く`() {
        for (vis in listOf(null, "hidden", "visible")) {
            val spec = TfvLayerEditor.parseSpec(listOfNotNull("GH=", "GH", vis))
            assertEquals("GH", spec.layerName); assertEquals(vis == "visible", spec.visible)
            for (e in samples) assertEquals(e.text?.startsWith("GH=") == true, spec.matcher.test(e))
        }
    }

    @Test
    fun `構文の誤りは理由つきで落ちる`() {
        val bad = listOf(
            listOf("GH="), listOf("GH=", "GH", "maybe"), listOf("GH=", "GH", "hidden", "x"),
            listOf("name=X"), listOf("name=X", "foo=1"), listOf("name=X", "type=square"), listOf("name=X", "color=red"),
            listOf("name=X", "bbox=1,2,3"), listOf("name=X", "bbox=a,b,c,d"), listOf("name=X", "layerid=x"), listOf("name=X", "prefix="),
            listOf("name=X", "name=Y", "type=text"), listOf("name=X", "hidden", "visible", "type=text"), listOf("name=X", "nokey"),
            listOf("name=X", "text=("),
        )
        for (b in bad) assertTrue(runCatching { TfvLayerEditor.parseSpec(b) }.isFailure, "$b")
    }

    @Test
    fun `Match の合成 and all any`() {
        val t = Match.kinds(setOf(Kind.TEXT)); val c = Match.colours(setOf(2))
        for (e in samples) {
            assertEquals(t.test(e) && c.test(e), (t and c).test(e))
            assertEquals(t.test(e) && c.test(e), Match.all(listOf(t, c)).test(e))
            assertTrue(Match.any.test(e)); assertTrue(Match.all(emptyList()).test(e))
        }
        assertFailsWith<IllegalArgumentException> { Match.prefix("") }
    }

    @Test
    fun `レイヤ名は MS932 で書けて 上限以下のものだけ`() {
        val ok = listOf("GH", "分離", "ＤＬ非表示", "a".repeat(TfvLayerEditor.MAX_LAYER_NAME_BYTES), "あ".repeat(TfvLayerEditor.MAX_LAYER_NAME_BYTES / 2))
        for (n in ok) assertEquals(n, String(TfvLayerEditor.checkLayerName(n), charset("MS932")))
        val ng = listOf("", "a".repeat(TfvLayerEditor.MAX_LAYER_NAME_BYTES + 1), "あ".repeat(TfvLayerEditor.MAX_LAYER_NAME_BYTES / 2 + 1), "emoji\uD83D\uDE00", "tab\tname", "한글", "€")
        for (n in ng) assertFailsWith<IllegalArgumentException>(n) { TfvLayerEditor.checkLayerName(n) }
    }

    @Test
    fun `separateFile 0件なら書かず 0件 と分かるエラー 出力先が既にあれば書かない`() {
        val b = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中/テスト用/完成図面_横断図（1）_GH分離前.tfv")
            .takeIf { it.isFile }?.readBytes() ?: run { println("Skip: 実 tfv が無い (1 件 skip)"); return }
        val tmp = kotlin.io.path.createTempDirectory("tfvsep").toFile()
        try {
            val inF = File(tmp, "in.tfv").also { it.writeBytes(b) }
            for (tokens in listOf(listOf("name=X", "text~=^存在しない"), listOf("name=X", "bbox=-9e6,-9e6,-8e6,-8e6"))) {
                val out = File(tmp, "zero.tfv")
                val e = runCatching { TfvLayerEditor.separateFile(inF, out, TfvLayerEditor.parseSpec(tokens)) }.exceptionOrNull()
                assertTrue(e is TfvLayerEditor.NoMatchException && e.message!!.startsWith("0件"), "$tokens $e")
                assertFalse(out.exists(), "$tokens")
            }
            val outF = File(tmp, "out.tfv").also { it.writeText("keep") }
            assertTrue(runCatching { TfvLayerEditor.separateFile(inF, outF, TfvLayerEditor.parseSpec(listOf("name=X", "text~=^DL="))) }.isFailure)
            assertEquals("keep", outF.readText())
            val ok = File(tmp, "ok.tfv")
            val msg = TfvLayerEditor.separateFile(inF, ok, TfvLayerEditor.parseSpec(listOf("name=DL", "hidden", "text~=^DL=")))
            assertTrue(msg.startsWith("ok tfv_separate layer=DL") && "kinds={text=" in msg && "hidden=true" in msg, msg)
        } finally { tmp.deleteRecursively() }
    }
}
