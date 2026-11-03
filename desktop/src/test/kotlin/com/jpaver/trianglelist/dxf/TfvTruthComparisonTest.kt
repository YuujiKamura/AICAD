package com.jpaver.trianglelist.dxf

import com.jpaver.trianglelist.agent.DenshiNohinSfcChecker
import java.io.File
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 実 tfv を TfvDecoder で読んだ結果と、CADWe'll が同じ tfv から出した SFC(正解)を、図形の種類ごと・属性ごとに数えて突き合わせる。
 *
 * 実ファイルは案件の資料なのでリポジトリに入れない。環境変数 DENSHI_TFV_TRUTH_DIR に、同名の `X.tfv` と `X.sfc`(CADWe'll の
 * 「名前を付けて保存 → SFC」で出したもの)を置いたフォルダを渡した時だけ動く。無ければ何もしない。
 */
class TfvTruthComparisonTest {

    private val ms932 = Charset.forName("MS932")
    private val entLine = Regex("""^#(\d+)\s*=\s*(\w+)\((.*)\)\s*$""")

    private data class Truth(
        val lines: Map<Triple<Int, Int, Int>, Int>, val circles: Map<Triple<Int, Int, Int>, Int>, val arcs: Map<Triple<Int, Int, Int>, Int>,
        val polylines: Int, val texts: Int, val hiddenLayers: Set<String>,
    )

    private fun truth(sfc: File): Truth {
        val ents = sfc.readText(ms932).lineSequence().mapNotNull { entLine.find(it.trim()) }
            .map { Triple(it.groupValues[2], DenshiNohinSfcChecker.splitArgs(it.groupValues[3]), it.groupValues[1]) }.toList()
        val layers = ents.filter { it.first == "layer_feature" }.map { it.second[0] to it.second[1] }
        val hidden = layers.filter { it.second == "0" }.map { it.first }.toSet()
        fun visible(a: List<String>) = layers[a[0].toInt() - 1].first !in hidden
        fun hist(name: String): Map<Triple<Int, Int, Int>, Int> =
            ents.filter { it.first == name && visible(it.second) }.groupingBy { Triple(it.second[1].toInt(), it.second[2].toInt(), it.second[3].toInt()) }.eachCount()
        return Truth(
            hist("line_feature"), hist("circle_feature"), hist("arc_feature"),
            ents.count { it.first == "polyline_feature" && visible(it.second) },
            ents.count { it.first == "text_string_feature" && it.second.size >= 13 && visible(it.second) },
            hidden,
        )
    }

    private fun sxfColour(aci: Int) = com.jpaver.trianglelist.agent.DxfToSfc.aciToSxf(aci)

    @Test
    fun `実tfvの読み取りは CADWell の SXF 出力と図形数・色・線種・線幅が一致する`() {
        val dir = System.getenv("DENSHI_TFV_TRUTH_DIR")?.let(::File) ?: return
        val pairs = dir.listFiles { f -> f.extension.equals("tfv", true) }!!.map { it to File(dir, it.nameWithoutExtension + ".sfc") }.filter { it.second.isFile }
        assertTrue(pairs.isNotEmpty(), "tfv と同名の sfc の組が無い: $dir")
        for ((tfvFile, sfcFile) in pairs) {
            val r = TfvDecoder().decode(tfvFile)
            val t = truth(sfcFile)
            val p = r.parse
            val tag = tfvFile.name
            assertTrue(r.unknownCodes.isEmpty(), "$tag 表に無いコード: ${r.unknownCodes}")
            // 非表示レイヤは CADWe'll の SXF では表示 0 のレイヤとして残る。こちらは図形ごと外すので、正解側も非表示を除いて比べる
            assertEquals(t.hiddenLayers, r.layers.filter { !it.visible }.map { it.name }.toSet().intersect(t.hiddenLayers), "$tag 非表示レイヤ")
            fun <T> hist(list: List<T>, key: (T) -> Triple<Int, Int, Int>) = list.groupingBy(key).eachCount()
            val lines = hist(p.lines) { Triple(sxfColour(it.color), it.lineType, it.lineWidth) }
            val circles = hist(p.circles) { Triple(sxfColour(it.color), it.lineType, it.lineWidth) }
            val arcs = hist(p.arcs) { Triple(sxfColour(it.color), it.lineType, it.lineWidth) }
            println("[$tag] decoded lines=${p.lines.size} circles=${p.circles.size} arcs=${p.arcs.size} polylines=${p.lwPolylines.size} texts=${p.texts.size} / truth lines=${t.lines.values.sum()} circles=${t.circles.values.sum()} arcs=${t.arcs.values.sum()} polylines=${t.polylines} texts=${t.texts}")
            // 円: 測点ポイントの印(SXF では point_marker)は円として出るので、正解の円 + 印 以上
            for ((k, n) in t.circles) assertTrue((circles[k] ?: 0) >= n, "$tag 円 $k: 正解 $n 読み取り ${circles[k]}")
            for ((k, n) in t.arcs) assertTrue((arcs[k] ?: 0) >= n, "$tag 円弧 $k: 正解 $n 読み取り ${arcs[k]}")
            // 線: tfv は塗り(ハッチ)を1本ずつの線で持ち、SXF はハッチ図形にまとめる。読み取りは正解以上で、属性ごとにも不足しない
            for ((k, n) in t.lines) assertTrue((lines[k] ?: 0) >= n, "$tag 線 $k: 正解 $n 読み取り ${lines[k]}")
            assertTrue(p.lwPolylines.size >= t.polylines, "$tag ポリライン: 正解 ${t.polylines} 読み取り ${p.lwPolylines.size}")
            assertTrue(p.texts.size in (t.texts - 2)..(t.texts + 2), "$tag 文字: 正解 ${t.texts} 読み取り ${p.texts.size}")
            // 余分(塗りの境界など)の上限。塗りの無い図面は完全一致になる
            val tl = t.lines.values.sum(); val tc = t.circles.values.sum(); val ta = t.arcs.values.sum()
            assertTrue(p.lines.size - tl <= tl * 0.15, "$tag 線の余分 ${p.lines.size - tl}")
            assertTrue(p.arcs.size - ta <= ta * 0.03, "$tag 円弧の余分 ${p.arcs.size - ta}")
            assertTrue(p.lwPolylines.size - t.polylines <= t.polylines * 0.06, "$tag ポリラインの余分 ${p.lwPolylines.size - t.polylines}")
            assertTrue(p.circles.size - tc <= tc * 0.08, "$tag 円の余分 ${p.circles.size - tc}")
            if ("第5号" in tag) { // 塗りの無い図面: 正解と完全に一致する(2026-11-03 確認)
                assertEquals(tl, p.lines.size, "$tag 線"); assertEquals(ta, p.arcs.size, "$tag 円弧")
                assertEquals(t.polylines, p.lwPolylines.size, "$tag ポリライン"); assertEquals(t.texts, p.texts.size, "$tag 文字")
                assertEquals(t.lines, lines, "$tag 線の(色,線種,線幅)ごとの数")
                assertEquals(t.arcs, arcs, "$tag 円弧の(色,線種,線幅)ごとの数")
            }
        }
    }
}
