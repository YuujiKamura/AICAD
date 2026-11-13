package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import com.jpaver.trianglelist.dxf.TfvLayerTable
import java.io.File

/**
 * CADWe'll(.tfv)の中身を読むだけの道具。レイヤ一覧と図形件数、文字の一覧、2 つの tfv の差分。書き込みはしない。
 *
 * - レイヤ表は [TfvLayerTable](番号 = 各エントリの番号欄の値)。その形が読めない旧形だけ [TfvDecoder.layersOf]。
 * - 図形は [TfvDecoder] の読み方そのまま(非表示レイヤも含め、層番号で数える)。図面の外の座標など、変換が捨てる図形は数えない。
 * - 同じ名前のレイヤが複数グループにある(例: 通常 が group 0 と 14)ので、件数は層番号ごと。差分の突き合わせは
 *   「名前(重複する名前だけ 名前#g グループ)」で行う(層番号は図面ごとに違いうるため)。
 * - 出力は 1 行目が要約、以降が明細(CLI `--tfv-inspect` と CP `tfv_inspect` で同じ文字列)。
 */
object TfvInspector {

    enum class Kind(val label: String) { LINE("線"), CIRCLE("円"), ARC("円弧"), POLYLINE("ポリライン"), TEXT("文字") }

    /** 旗 3=表示 1=補助 0=非表示 */
    fun flagLabel(flag: Int): String = when (flag) { 3 -> "表示"; 1 -> "補助"; 0 -> "非表示"; else -> "旗$flag" }

    data class LayerRow(
        val id: Int, val name: String, val flag: Int,
        /** レイヤ表のグループ(旧形の表や表に無い番号は null) */
        val group: Int?,
        /** 表に載っているか(false = 図形が表に無い番号を使っている。name は "?番号") */
        val inTable: Boolean,
        val counts: Map<Kind, Int> = emptyMap(),
    ) {
        val total: Int get() = counts.values.sum()
    }

    data class TextRow(val text: String, val x: Double, val y: Double, val layerId: Int)

    data class Snapshot(val layers: List<LayerRow>, val texts: List<TextRow>) {
        private val byId = layers.associateBy { it.id }
        private val dupNames = layers.groupBy { it.name }.filter { it.value.size > 1 }.keys
        fun layer(id: Int): LayerRow? = byId[id]
        /** 差分で突き合わせる名前。同じ名前が複数ある時だけ "名前#gグループ" */
        fun key(l: LayerRow): String = if (l.name in dupNames) "${l.name}#g${l.group ?: "-"}" else l.name
        fun keyOf(id: Int): String = byId[id]?.let { key(it) } ?: "?$id"
        /** 表示用 "名前(層番号)" */
        fun title(id: Int): String = byId[id]?.let { "${key(it)}(層${it.id})" } ?: "?(層$id)"
        val duplicateNames: Set<String> get() = dupNames
    }

    /** レイヤ表(番号・名前・旗・グループ)。読めない時は空 */
    fun layerTable(bytes: ByteArray): List<LayerRow> {
        val c = TfvContainer.read(bytes)
        if (c != null) for (s in c.sections) for (ch in s.orEmpty()) {
            if (!ch.compressed) continue
            val body = TfvContainer.innerChunks(ch.payload())?.firstOrNull { it.tag == TfvLayerTable.TAG }?.data ?: continue
            val t = TfvLayerTable.parse(body) ?: continue
            return t.entries.map { LayerRow(it.id, it.name, it.flag, it.group, true) }
        }
        return TfvDecoder().layersOf(bytes).map { LayerRow(it.id, it.name, it.flag, null, true) }
    }

    /** レイヤごと(層番号ごと)の図形件数と文字の一覧 */
    fun snapshot(bytes: ByteArray): Snapshot {
        val p = TfvDecoder(includeHidden = true, layerIdAsName = true).decode(bytes).parse
        fun idOf(layer: String): Int = layer.removePrefix("#").toInt()
        val counts = HashMap<Int, MutableMap<Kind, Int>>()
        fun add(layer: String, k: Kind) { counts.getOrPut(idOf(layer)) { mutableMapOf() }.merge(k, 1, Int::plus) }
        p.lines.forEach { add(it.layer, Kind.LINE) }
        p.circles.forEach { add(it.layer, Kind.CIRCLE) }
        p.arcs.forEach { add(it.layer, Kind.ARC) }
        p.lwPolylines.forEach { add(it.layer, Kind.POLYLINE) }
        p.texts.forEach { add(it.layer, Kind.TEXT) }
        val table = layerTable(bytes)
        val rows = table.map { it.copy(counts = counts[it.id].orEmpty().toMap()) }.toMutableList()
        val known = table.map { it.id }.toSet()
        counts.keys.filter { it !in known }.sorted().forEach { id -> rows += LayerRow(id, "?$id", -1, null, false, counts[id]!!.toMap()) }
        return Snapshot(rows, p.texts.map { TextRow(it.text, it.x, it.y, idOf(it.layer)) })
    }

    fun countsText(c: Map<Kind, Int>): String = Kind.entries.joinToString(" ") { "${it.label}=${c[it] ?: 0}" }

    private fun fmt(v: Double) = String.format("%.3f", v)

    // ---- layers --------------------------------------------------------------------------------

    fun layersReport(s: Snapshot): String {
        val sum = Kind.entries.associateWith { k -> s.layers.sumOf { it.counts[k] ?: 0 } }
        val head = "ok tfv_inspect layers count=${s.layers.size} figures=${sum.values.sum()} " + countsText(sum) +
            (if (s.duplicateNames.isNotEmpty()) " dup_names=${s.duplicateNames.joinToString(",")}" else "")
        val body = s.layers.map { l ->
            val flag = if (l.inTable) "${flagLabel(l.flag)}(旗${l.flag})" else "表に無い番号"
            "layer id=${l.id} name=${l.name} group=${l.group ?: "-"} $flag total=${l.total} ${countsText(l.counts)}"
        }
        return (listOf(head) + body).joinToString("\n")
    }

    // ---- texts ---------------------------------------------------------------------------------

    /** [layer] はレイヤ名(同名が複数あれば全部)または "#層番号" */
    fun filterTexts(s: Snapshot, layer: String? = null, match: Regex? = null): List<TextRow> =
        s.texts.filter { t ->
            (layer == null || (if (layer.startsWith("#")) "#${t.layerId}" == layer else s.layer(t.layerId)?.name == layer)) &&
                (match == null || match.containsMatchIn(t.text))
        }

    fun textsReport(s: Snapshot, layer: String? = null, match: Regex? = null): String {
        val rows = filterTexts(s, layer, match)
        val byLayer = rows.groupingBy { s.title(it.layerId) }.eachCount().entries.joinToString(",") { "${it.key}=${it.value}" }
        val cond = listOfNotNull(layer?.let { "layer=$it" }, match?.let { "match=${it.pattern}" }).joinToString(" ")
        val head = "ok tfv_inspect texts count=${rows.size}" + (if (cond.isNotEmpty()) " $cond" else "") + " by_layer={$byLayer}"
        val body = rows.map { "text layer=${s.title(it.layerId)} x=${fmt(it.x)} y=${fmt(it.y)} \"${it.text}\"" }
        return (listOf(head) + body).joinToString("\n")
    }

    // ---- diff ----------------------------------------------------------------------------------

    /** from / to はそれぞれ a / b の層番号 */
    data class Move(val text: String, val from: Int, val to: Int)

    data class Diff(
        val addedLayers: List<LayerRow>,
        val removedLayers: List<LayerRow>,
        /** 突き合わせ名 → (a の旗, b の旗) */
        val flagChanges: Map<String, Pair<Int, Int>>,
        /** 突き合わせ名 → (a の番号, b の番号) */
        val idChanges: Map<String, Pair<Int, Int>>,
        /** 突き合わせ名 → (a の件数, b の件数)。件数が変わったレイヤだけ */
        val countChanges: Map<String, Pair<Map<Kind, Int>, Map<Kind, Int>>>,
        /** 本文と座標が同じで、レイヤだけ変わった文字 */
        val moved: List<Move>,
        val addedTexts: List<TextRow>,
        val removedTexts: List<TextRow>,
    ) {
        val isEmpty: Boolean get() = addedLayers.isEmpty() && removedLayers.isEmpty() && flagChanges.isEmpty() && idChanges.isEmpty() &&
            countChanges.isEmpty() && moved.isEmpty() && addedTexts.isEmpty() && removedTexts.isEmpty()
    }

    /** 文字の同一性: 本文 + 座標(1e-3 で丸め)。レイヤは含めない(移動を見つけるため) */
    private fun textKey(t: TextRow) = Triple(t.text, Math.round(t.x * 1000), Math.round(t.y * 1000))

    fun diff(a: Snapshot, b: Snapshot): Diff {
        val an = a.layers.associateBy { a.key(it) }; val bn = b.layers.associateBy { b.key(it) }
        val both = an.keys.intersect(bn.keys)
        val none = emptyMap<Kind, Int>()
        val flags = both.filter { an[it]!!.flag != bn[it]!!.flag }.associateWith { an[it]!!.flag to bn[it]!!.flag }
        val ids = both.filter { an[it]!!.id != bn[it]!!.id }.associateWith { an[it]!!.id to bn[it]!!.id }
        val counts = (an.keys + bn.keys).filter { (an[it]?.counts ?: none) != (bn[it]?.counts ?: none) }
            .associateWith { (an[it]?.counts ?: none) to (bn[it]?.counts ?: none) }

        // 文字: 同じ鍵どうしで、同じ突き合わせ名のレイヤのものを先に消し合い、残りを組にして「移動」、さらに残りを増減とする
        val ag = a.texts.groupBy { textKey(it) }; val bg = b.texts.groupBy { textKey(it) }
        val moved = mutableListOf<Move>(); val addT = mutableListOf<TextRow>(); val remT = mutableListOf<TextRow>()
        for (k in (ag.keys + bg.keys)) {
            val ra = ag[k].orEmpty().toMutableList(); val rb = bg[k].orEmpty().toMutableList()
            val itr = ra.iterator()
            while (itr.hasNext()) {
                val x = itr.next()
                val j = rb.indexOfFirst { y -> b.keyOf(y.layerId) == a.keyOf(x.layerId) }
                if (j >= 0) { rb.removeAt(j); itr.remove() }
            }
            val n = minOf(ra.size, rb.size)
            for (i in 0 until n) moved += Move(ra[i].text, ra[i].layerId, rb[i].layerId)
            remT += ra.drop(n); addT += rb.drop(n)
        }
        return Diff(bn.filterKeys { it !in an }.values.toList(), an.filterKeys { it !in bn }.values.toList(), flags, ids, counts, moved, addT, remT)
    }

    fun diffReport(a: Snapshot, b: Snapshot, d: Diff = diff(a, b)): String {
        val moveGroups = d.moved.groupBy { it.from to it.to }
        val head = "ok tfv_inspect diff same=${d.isEmpty} layers+=${d.addedLayers.size} layers-=${d.removedLayers.size} flags=${d.flagChanges.size}" +
            " ids=${d.idChanges.size} count_changed=${d.countChanges.size} moved=${d.moved.size} texts+=${d.addedTexts.size} texts-=${d.removedTexts.size}" +
            " moves={" + moveGroups.entries.joinToString(",") { (k, v) -> "${a.title(k.first)}->${b.title(k.second)}:${v.size}" } + "}"
        val out = mutableListOf(head)
        fun row(l: LayerRow) = "${l.name}(層${l.id}) group=${l.group ?: "-"} ${flagLabel(l.flag)}(旗${l.flag}) ${countsText(l.counts)}"
        d.addedLayers.forEach { out += "layer_added ${row(it)}" }
        d.removedLayers.forEach { out += "layer_removed ${row(it)}" }
        d.idChanges.forEach { (n, v) -> out += "layer_id $n 層${v.first} -> 層${v.second}" }
        d.flagChanges.forEach { (n, v) -> out += "layer_flag $n ${flagLabel(v.first)}(旗${v.first}) -> ${flagLabel(v.second)}(旗${v.second})" }
        d.countChanges.forEach { (n, v) ->
            val delta = Kind.entries.mapNotNull { k -> val x = (v.second[k] ?: 0) - (v.first[k] ?: 0); if (x != 0) "${k.label}${if (x > 0) "+" else ""}$x" else null }
            out += "layer_count $n ${countsText(v.first)} -> ${countsText(v.second)} (${delta.joinToString(" ")})"
        }
        moveGroups.forEach { (k, v) -> out += "text_moved ${a.title(k.first)} -> ${b.title(k.second)} count=${v.size}" + v.joinToString("") { "\n  \"${it.text}\"" } }
        d.removedTexts.forEach { out += "text_removed layer=${a.title(it.layerId)} x=${fmt(it.x)} y=${fmt(it.y)} \"${it.text}\"" }
        d.addedTexts.forEach { out += "text_added layer=${b.title(it.layerId)} x=${fmt(it.x)} y=${fmt(it.y)} \"${it.text}\"" }
        return out.joinToString("\n")
    }

    // ---- CLI / CP 共通の入口 -------------------------------------------------------------------

    const val USAGE = "usage: tfv_inspect layers <a.tfv> | texts <a.tfv> [--layer 名|#層番号] [--match 正規表現] | diff <a.tfv> <b.tfv>"

    fun readTfv(path: String): ByteArray {
        val f = File(path)
        require(f.isFile) { "input not found: $path" }
        val b = f.readBytes()
        require(TfvContainer.read(b) != null) { "not a readable tfv: $path" }
        return b
    }

    /** 引数(パスは空白を含みうるので、呼ぶ側で分けて渡す)を実行して結果の文字列を返す。使い方の誤りは IllegalArgumentException */
    fun run(args: List<String>): String {
        val cmd = args.firstOrNull() ?: throw IllegalArgumentException(USAGE)
        return when (cmd) {
            "layers" -> { require(args.size == 2) { USAGE }; layersReport(snapshot(readTfv(args[1]))) }
            "texts" -> {
                require(args.size >= 2 && args.size % 2 == 0) { USAGE }
                var layer: String? = null; var match: Regex? = null
                for (i in 2 until args.size step 2) when (args[i]) {
                    "--layer" -> layer = args[i + 1]
                    "--match" -> match = Regex(args[i + 1])
                    else -> throw IllegalArgumentException(USAGE)
                }
                textsReport(snapshot(readTfv(args[1])), layer, match)
            }
            "diff" -> { require(args.size == 3) { USAGE }; diffReport(snapshot(readTfv(args[1])), snapshot(readTfv(args[2]))) }
            else -> throw IllegalArgumentException(USAGE)
        }
    }

    /**
     * CP の 1 行(`tfv_inspect ` の後ろ)を引数に分ける。パスは空白(全角含む)を含みうるので ` => ` で区切る:
     * `layers <a.tfv>` / `texts <a.tfv> [=> --layer 名] [=> --match 正規表現]` / `diff <a.tfv> => <b.tfv>`
     */
    fun parseCpLine(rest: String): List<String> {
        val parts = rest.trim().split(" => ").map { it.trim() }
        val first = parts[0]
        val sp = first.indexOf(' ')
        if (sp < 0) return listOf(first)
        val out = mutableListOf(first.substring(0, sp), first.substring(sp + 1).trim())
        for (p in parts.drop(1)) {
            val opt = listOf("--layer ", "--match ").firstOrNull { p.startsWith(it) }
            if (opt != null) { out += opt.trim(); out += p.substring(opt.length) } else out += p
        }
        return out
    }
}
