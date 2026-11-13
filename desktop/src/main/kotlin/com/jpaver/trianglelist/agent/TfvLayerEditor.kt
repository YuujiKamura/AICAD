package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvLayerTable
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * CADWe'll(.tfv)のレイヤを足し、条件に合う図形だけをそのレイヤへ移す。編集の正本 tfv をそのまま直すための道具。
 *
 * - レイヤ表の形は [TfvLayerTable](2026-11-13 逆解析)。新しいレイヤは同じグループの最後のレイヤを写して、
 *   番号・名前・旗・並びを差し替え、グループの件数と総数を 1 つ増やす。番号は表と図形で使われている最大 + 1。
 * - 図形の移動は図形の本体(`1e 長さ 0f 長さ <本体>`)の層番号(本体 +4 の u16)だけを書き換える。長さは変わらない。
 * - 手を入れた圧縮塊だけ圧縮し直す。他の塊はバイト列のまま写す。
 * - 図形の種別・座標・色の読み方は [com.jpaver.trianglelist.dxf.TfvDecoder] と同じ(本体 +0 種別, +4 層, +8 色, +16 座標)。
 *   TfvDecoder が図形として読まないもの(座標が範囲外・半径 0・ＭＳ ゴシック以外の文字など)は条件に合わない扱い。
 *
 * 条件は [Matcher] を `and` で合成する。CLI/CP の文字列からは [parseSpec] で作る(構文は [SPEC_USAGE])。
 */
object TfvLayerEditor {

    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)
    private const val T_TEXT = 112
    private const val SHEET_MIN = -1_000_000.0
    private const val SHEET_MAX = 2_000_000.0
    /** レイヤ名の長さ上限(MS932 のバイト数)。名前長欄は 1 バイト(0x0F LL 00 00 00)の範囲で読まれるので 255 未満に抑える */
    const val MAX_LAYER_NAME_BYTES = 63
    /** 測点ポイント(種別 8)の描く円の半径。TfvDecoder と同じ(範囲条件はこの円の外接矩形で見る) */
    const val POINT_R = 250.0

    // ---- 図形 ------------------------------------------------------------------------------------------

    enum class Kind(val key: String) {
        TEXT("text"), LINE("line"), CIRCLE("circle"), ARC("arc"), POLYLINE("polyline"), POINT("point"),
        /** 単色の塗り(折れ線に印 [com.jpaver.trianglelist.dxf.TfvCodes.FILL_FLAG])。TfvDecoder は DxfHatch(solid) で読む */
        FILL("fill");
        companion object { fun of(key: String): Kind = entries.firstOrNull { it.key == key } ?: error("unknown type '$key' (${entries.joinToString(",") { it.key }})") }
    }

    /**
     * 条件で見る図形の値。
     * [colour] は SXF の色番号(2=赤 3=緑 4=青 5=黄 6=マジェンタ 7=シアン 8=白(黒) 15=明灰。表に無い色コードは null)。
     * [points] は範囲条件で見る点(文字=挿入点、線=両端、ポリライン=全頂点、円・円弧・測点=外接矩形の 4 隅(測点は半径 [POINT_R]))。
     * [onTarget] は既に移し先のレイヤに居ること(元レイヤ条件はこの時「合う」とみなす = 2 回目も同じ図形を数える)。
     */
    data class Entity(
        val kind: Kind, val layerId: Int, val layerName: String?, val colour: Int?, val text: String?,
        val points: List<Pair<Double, Double>>, val onTarget: Boolean = false,
    )

    fun interface Matcher {
        fun test(e: Entity): Boolean
        infix fun and(o: Matcher): Matcher = Matcher { test(it) && o.test(it) }
    }

    /** 条件の部品。複数は [Matcher.and](または [all])で AND */
    object Match {
        val any = Matcher { true }
        fun all(ms: List<Matcher>): Matcher = ms.fold(any) { a, b -> a and b }
        fun prefix(p: String): Matcher { require(p.isNotEmpty()) { "prefix must not be empty" }; return Matcher { it.text?.startsWith(p) == true } }
        /** 正規表現の部分一致 */
        fun regexFind(re: String): Matcher { val r = Regex(re); return Matcher { e -> e.text?.let { r.containsMatchIn(it) } == true } }
        /** 正規表現の完全一致 */
        fun regexFull(re: String): Matcher { val r = Regex(re); return Matcher { e -> e.text?.let { r.matches(it) } == true } }
        fun kinds(ks: Set<Kind>): Matcher = Matcher { it.kind in ks }
        fun colours(cs: Set<Int>): Matcher = Matcher { it.colour in cs }
        fun layerNames(ns: Set<String>): Matcher = Matcher { it.onTarget || it.layerName in ns }
        fun layerIds(ids: Set<Int>): Matcher = Matcher { it.onTarget || it.layerId in ids }
        /** 図形の点([Entity.points])がすべて矩形の中(境界を含む) */
        fun bbox(x1: Double, y1: Double, x2: Double, y2: Double): Matcher {
            val (lx, hx) = minOf(x1, x2) to maxOf(x1, x2); val (ly, hy) = minOf(y1, y2) to maxOf(y1, y2)
            return Matcher { e -> e.points.isNotEmpty() && e.points.all { (x, y) -> x in lx..hx && y in ly..hy } }
        }
    }

    data class Moved(val text: String, val fromLayer: Int, val kind: Kind = Kind.TEXT)

    data class Result(
        val bytes: ByteArray,
        val layerId: Int,
        /** レイヤを新しく作ったか(既に同じ名前があれば作らずそれを使う) */
        val created: Boolean,
        val moved: List<Moved>,
        /** 条件に合ったが既に移し先に居た件数(2 回目の適用ではこれが前回の moved と同じになる) */
        val already: Int = 0,
        /** 移し先レイヤの旗(0=非表示 3=表示。既存レイヤを使った時はその旗のまま) */
        val flag: Int = -1,
    ) {
        val matched: Int get() = moved.size + already
        val movedByKind: Map<Kind, Int> get() = moved.groupingBy { it.kind }.eachCount()
    }

    /** 条件に 1 件も合わなかった(出力は書かない) */
    class NoMatchException(desc: String) : IllegalStateException("0件: 条件に合う図形がありません ($desc)")

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double
    private fun putI32(b: ByteArray, o: Int, v: Int) { ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v) }
    private fun putU16(b: ByteArray, o: Int, v: Int) { ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()) }

    /** レイヤ表の在りか(区画番号, 塊番号, 塊の中の並び, 0x1001 の番号) */
    private class TableLoc(val si: Int, val ci: Int, val inner: List<TfvContainer.Chunk>, val k: Int) {
        val body: ByteArray get() = inner[k].data
    }

    private fun locateTable(c: TfvContainer): TableLoc? {
        c.sections.forEachIndexed { si, s -> s?.forEachIndexed { ci, ch ->
            if (!ch.compressed) return@forEachIndexed
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEachIndexed
            val k = inner.indexOfFirst { it.tag == TfvLayerTable.TAG }
            if (k >= 0 && TfvLayerTable.parse(inner[k].data) != null) return TableLoc(si, ci, inner, k)
        } }
        return null
    }

    private fun tableOf(c: TfvContainer): TfvLayerTable.Table =
        locateTable(c)?.let { TfvLayerTable.parse(it.body) } ?: error("tfv has no readable layer table")

    private fun replaceChunk(c: TfvContainer, si: Int, ci: Int, ch: TfvContainer.Chunk): TfvContainer =
        TfvContainer(c.header, c.sections.mapIndexed { i, s -> if (i != si || s == null) s else s.mapIndexed { j, x -> if (j == ci) ch else x } })

    /** 図形の本体(層番号は本体 +4)。塊の種類 3 の中身 `1e 長さ 0f 長さ <本体> ...` */
    private class Rec(val inner: Int, val bodyPos: Int, val len: Int)

    private fun records(inner: List<TfvContainer.Chunk>): List<Rec> = inner.indices.mapNotNull { j ->
        val d = inner[j].data
        if (inner[j].tag != 3 || d.size < 10 || d[0] != 0x1E.toByte() || d[5] != 0x0F.toByte()) return@mapNotNull null
        val len = i32(d, 1)
        if (i32(d, 6) != len || len < 16 || 10 + len > d.size) return@mapNotNull null
        Rec(j, 10, len)
    }

    /** 文字の本体なら文字列(TfvDecoder.textAt と同じ読み方)、それ以外は null */
    private fun textOf(d: ByteArray, p: Int, len: Int): String? {
        if ((i32(d, p) and 0xFF) != T_TEXT) return null
        val end = p + len
        var f = -1
        var i = p
        while (i <= end - FONT_MS_GOTHIC.size) { if (FONT_MS_GOTHIC.indices.all { d[i + it] == FONT_MS_GOTHIC[it] }) { f = i; break }; i++ }
        if (f < 0) return null
        var nul = f + FONT_MS_GOTHIC.size
        while (nul < end && d[nul] != 0.toByte()) nul++
        if (nul >= end) return null
        var te = nul + 1
        while (te < end && d[te] != 0.toByte()) te++
        if (te <= nul + 1) return null
        return String(d, nul + 1, te - nul - 1, MS932).removeSuffix("\n").replace("\n", " ")
    }

    private fun inB(x: Double, y: Double) = x in SHEET_MIN..SHEET_MAX && y in SHEET_MIN..SHEET_MAX

    private fun ring(cx: Double, cy: Double, r: Double) = listOf(cx - r to cy - r, cx + r to cy - r, cx + r to cy + r, cx - r to cy + r)

    private fun verts(d: ByteArray, off: Int, n: Int, end: Int): List<Pair<Double, Double>>? {
        if (off + n * 16 > end) return null
        val pts = (0 until n).map { f64(d, off + it * 16) to f64(d, off + it * 16 + 8) }
        return pts.takeIf { it.all { (x, y) -> inB(x, y) } }
    }

    /** 本体 [p] の図形の種別・点(TfvDecoder.decode と同じ分け方)。図形として読めなければ null */
    private fun shapeOf(d: ByteArray, p: Int, len: Int): Triple<Kind, String?, List<Pair<Double, Double>>>? {
        val end = p + len
        if (p + 16 > end) return null
        val tval = i32(d, p); val type = tval and 0xFF
        fun f(o: Int) = if (p + o + 8 <= end) f64(d, p + o) else Double.NaN
        return when {
            len == 32 && type == 8 -> { val x = f(16); val y = f(24); if (inB(x, y)) Triple(Kind.POINT, null, ring(x, y, POINT_R)) else null }
            len == 0x28 -> when (tval) {
                24 -> { val y = f(16); val x1 = f(24); val x2 = f(32); if (inB(x1, y) && inB(x2, y)) Triple(Kind.LINE, null, listOf(x1 to y, x2 to y)) else null }
                32 -> { val x = f(16); val y1 = f(24); val y2 = f(32); if (inB(x, y1) && inB(x, y2)) Triple(Kind.LINE, null, listOf(x to y1, x to y2)) else null }
                64 -> { val cx = f(16); val cy = f(24); val r = f(32); if (inB(cx, cy) && r > 0.0) Triple(Kind.CIRCLE, null, ring(cx, cy, r)) else null }
                else -> null
            }
            len == 0x30 -> { val x1 = f(16); val y1 = f(24); val x2 = f(32); val y2 = f(40); if (inB(x1, y1) && inB(x2, y2)) Triple(Kind.LINE, null, listOf(x1 to y1, x2 to y2)) else null }
            len == 72 -> when (type) {
                TfvCodes.TYPE_POLY3 -> verts(d, p + 24, 3, end)?.let { Triple(if (tval and TfvCodes.FILL_FLAG != 0) Kind.FILL else Kind.POLYLINE, null, it) }
                TfvCodes.TYPE_ARC -> { val cx = f(16); val cy = f(24); val r = f(32); if (inB(cx, cy) && r > 0.0) Triple(Kind.ARC, null, ring(cx, cy, r)) else null }
                else -> null // 57 = 局所座標(図形でない)
            }
            len > 72 && (len - 24) % 16 == 0 && type != T_TEXT -> {
                val n = i32(d, p + 16)
                if (n == (len - 24) / 16 && n in 2..10000) verts(d, p + 24, n, end)?.let { Triple(if (tval and TfvCodes.FILL_FLAG != 0 && n >= 3) Kind.FILL else Kind.POLYLINE, null, it) } else null
            }
            type == T_TEXT -> {
                val t = textOf(d, p, len) ?: return null
                val x = f(16); val y = f(24); val h = f(40)
                if (inB(x, y) && h > 0.0) Triple(Kind.TEXT, t, listOf(x to y)) else null
            }
            else -> null
        }
    }

    private fun entityOf(d: ByteArray, p: Int, len: Int, names: Map<Int, String>, target: Int): Entity? {
        val (k, t, pts) = shapeOf(d, p, len) ?: return null
        val id = u16(d, p + 4)
        return Entity(k, id, names[id], TfvCodes.COLOUR_TO_SXF[d[p + 8].toInt() and 0xFF], t, pts, onTarget = id == target)
    }

    /** 図面の図形を [Entity] で並べる(条件の確かめ・数え用) */
    fun entities(bytes: ByteArray): List<Entity> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val names = locateTable(c)?.let { TfvLayerTable.parse(it.body) }?.entries?.associate { it.id to it.name }.orEmpty()
        val out = mutableListOf<Entity>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEach
            for (r in records(inner)) entityOf(inner[r.inner].data, r.bodyPos, r.len, names, -1)?.let { out += it }
        } }
        return out
    }

    /** 図面の図形が使っている層番号の集合 */
    private fun usedLayerIds(c: TfvContainer): Set<Int> {
        val out = HashSet<Int>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEach
            for (r in records(inner)) out += u16(inner[r.inner].data, r.bodyPos + 4)
        } }
        return out
    }

    /** レイヤ表を読む(読めない形は null) */
    fun layers(bytes: ByteArray): TfvLayerTable.Table? {
        val c = TfvContainer.read(bytes) ?: return null
        return locateTable(c)?.let { TfvLayerTable.parse(it.body) }
    }

    /** レイヤ名を確かめる: 空でない、制御文字なし、MS932 で正しく書ける、[MAX_LAYER_NAME_BYTES] バイト以下 */
    fun checkLayerName(name: String): ByteArray {
        require(name.isNotEmpty()) { "layer name must not be empty" }
        require(name.none { it.isISOControl() }) { "layer name must not contain control characters" }
        val enc = MS932.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val bb = try { enc.encode(CharBuffer.wrap(name)) } catch (e: CharacterCodingException) { throw IllegalArgumentException("layer name '$name' has characters MS932 cannot write") }
        val nb = ByteArray(bb.remaining()).also { bb.get(it) }
        require(String(nb, MS932) == name) { "layer name '$name' does not round-trip in MS932" }
        require(nb.size <= MAX_LAYER_NAME_BYTES) { "layer name is ${nb.size} bytes (max $MAX_LAYER_NAME_BYTES in MS932)" }
        return nb
    }

    /**
     * レイヤ [name] を [group] の最後に足す。同じグループに同じ名前があれば足さずにその番号を返す(何度かけても 1 つ)。
     * [group] を省くと、図面のレイヤが最も多いグループ(通常 14)。
     */
    fun addLayer(bytes: ByteArray, name: String, visible: Boolean, group: Int? = null): Pair<ByteArray, Int> {
        val r = addLayerTo(TfvContainer.read(bytes) ?: error("not a readable tfv"), name, visible, group)
        return r.first.write() to r.second
    }

    private fun addLayerTo(c: TfvContainer, name: String, visible: Boolean, group: Int?): Triple<TfvContainer, Int, Boolean> {
        val loc = locateTable(c) ?: error("tfv has no readable layer table")
        val body = loc.body
        val table = TfvLayerTable.parse(body)!!
        val g = (if (group != null) table.groups.firstOrNull { it.index == group } else table.groups.maxBy { it.count })
            ?.takeIf { it.entries.isNotEmpty() } ?: error("layer group ${group ?: "?"} has no layer to copy")
        g.entries.firstOrNull { it.name == name }?.let { return Triple(c, it.id, false) }

        val nb = checkLayerName(name)
        val newId = maxOf(table.entries.maxOf { it.id }, usedLayerIds(c).maxOrNull() ?: 0) + 1
        require(newId <= 0xFFFF) { "no free layer id" }
        val tpl = g.entries.last()
        require((tpl.seq and 0x0FFFFFFF) == g.count) { "unexpected layer order value ${tpl.seq.toString(16)}" }

        val prefix = body.copyOfRange(tpl.start, tpl.nameTokStart).also {
            putU16(it, tpl.idPos - tpl.start, newId)
            val sizeOff = tpl.sizePos - tpl.start
            putI32(it, sizeOff, (i32(it, sizeOff) and 0xFFF) or ((nb.size + 1) shl 12))
            putI32(it, tpl.lenPos - tpl.start, nb.size)
        }
        val nameTok = ByteBuffer.allocate(5 + nb.size).order(ByteOrder.LITTLE_ENDIAN).put(0x0F).putInt(nb.size).put(nb).array()
        val suffix = body.copyOfRange(tpl.nameTokEnd, tpl.end).also {
            it[tpl.flagPos - tpl.nameTokEnd] = (if (visible) 3 else 0).toByte()
            putI32(it, tpl.seqPos - tpl.nameTokEnd, (tpl.seq and 0xF0000000.toInt()) or (g.count + 1))
        }
        val out = ByteArrayOutputStream()
        out.write(body, 0, tpl.end); out.write(prefix); out.write(nameTok); out.write(suffix); out.write(body, tpl.end, body.size - tpl.end)
        val nbody = out.toByteArray()
        putI32(nbody, g.countPos, g.count + 1)
        putI32(nbody, 4, table.total + 1)
        check(TfvLayerTable.parse(nbody)?.entries?.any { it.id == newId && it.name == name } == true) { "new layer table does not parse" }

        val inner = loc.inner.toMutableList().also { it[loc.k] = TfvContainer.Chunk(it[loc.k].tag, it[loc.k].section, nbody) }
        val ch = c.sections[loc.si]!![loc.ci]
        return Triple(replaceChunk(c, loc.si, loc.ci, ch.withPayload(TfvContainer.joinChunks(inner))), newId, true)
    }

    /** [m] に合う図形の層番号を [layerId] にする。既にそのレイヤの図形は移さず already に数える */
    private fun moveWhere(c: TfvContainer, m: Matcher, layerId: Int): Triple<TfvContainer, List<Moved>, Int> {
        val names = locateTable(c)?.let { TfvLayerTable.parse(it.body) }?.entries?.associate { it.id to it.name }.orEmpty()
        val moved = mutableListOf<Moved>()
        var already = 0
        val sections = c.sections.map { s -> s?.map { ch ->
            if (!ch.compressed) return@map ch
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@map ch
            var changed: MutableList<TfvContainer.Chunk>? = null
            for (r in records(inner)) {
                val d = inner[r.inner].data
                val e = entityOf(d, r.bodyPos, r.len, names, layerId) ?: continue
                if (!m.test(e)) continue
                if (e.onTarget) { already++; continue }
                val list = changed ?: inner.toMutableList().also { changed = it }
                val nd = d.copyOf().also { putU16(it, r.bodyPos + 4, layerId) }
                list[r.inner] = TfvContainer.Chunk(inner[r.inner].tag, inner[r.inner].section, nd)
                moved += Moved(e.text ?: "", e.layerId, e.kind)
            }
            changed?.let { ch.withPayload(TfvContainer.joinChunks(it)) } ?: ch
        } }
        return Triple(TfvContainer(c.header, sections), moved, already)
    }

    /** [predicate] に合う文字の層番号を [layerId] にする。既にそのレイヤの文字は数えない */
    fun moveTextsToLayer(bytes: ByteArray, predicate: (String) -> Boolean, layerId: Int): Pair<ByteArray, List<Moved>> {
        val r = moveWhere(TfvContainer.read(bytes) ?: error("not a readable tfv"), Matcher { e -> e.kind == Kind.TEXT && predicate(e.text!!) }, layerId)
        return r.first.write() to r.second
    }

    /**
     * [m] に合う図形だけを、レイヤ [layerName](無ければ作る。[visible]=false で非表示)へ移す。
     * レイヤは移す図形の元のレイヤと同じグループに作る。何度かけても結果は同じ(2 回目は moved=0, already=前回の件数)。
     * 1 件も合わなければ [NoMatchException]。
     */
    fun separate(bytes: ByteArray, m: Matcher, layerName: String, visible: Boolean, desc: String = "?"): Result {
        checkLayerName(layerName)
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val table = tableOf(c)
        val byId = table.entries.associateBy { it.id }
        val probe = moveWhere(c, m, -1).second
        if (probe.isEmpty()) {
            // 既に移し先へ移し終えている(2 回目)なら、そのレイヤの中で数える
            val ex = table.entries.filter { it.name == layerName }
            val again = ex.firstNotNullOfOrNull { e -> moveWhere(c, m, e.id).takeIf { it.third > 0 }?.let { e to it } }
                ?: throw NoMatchException(desc)
            return Result(bytes, again.first.id, false, emptyList(), again.second.third, again.first.flag)
        }
        // 移す図形の元のレイヤのグループ(図面のグループ)。見つからなければ addLayer の既定
        val srcGroup = probe.firstNotNullOfOrNull { byId[it.fromLayer]?.group }
        val existing = table.entries.firstOrNull { it.name == layerName && (srcGroup == null || it.group == srcGroup) }
        val (c2, id, created) = if (existing != null) Triple(c, existing.id, false) else addLayerTo(c, layerName, visible, srcGroup)
        val (c3, moved, already) = moveWhere(c2, m, id)
        val flag = tableOf(c3).entries.first { it.id == id }.flag
        return Result(c3.write(), id, created, moved, already, flag)
    }

    /**
     * [prefix] で始まる文字だけを、レイヤ [layerName](無ければ作る。[visible]=false で非表示)へ移す。
     * レイヤは移す文字の元のレイヤと同じグループに作る。何度かけても結果は同じ。
     */
    fun separateTexts(bytes: ByteArray, prefix: String = "GH=", layerName: String = "GH", visible: Boolean = false): Result =
        separate(bytes, Match.prefix(prefix), layerName, visible, "prefix=$prefix")

    // ---- CLI / CP の条件構文 ------------------------------------------------------------------------------

    /** 移し先と条件 */
    data class Spec(val layerName: String, val visible: Boolean, val matcher: Matcher, val desc: String)

    const val SPEC_USAGE =
        "<prefix> <layerName> [hidden|visible]  (旧構文: 接頭辞が一致する文字)\n" +
        "  または name=<layerName> [hidden|visible] <条件>...  (条件は AND。同じ key の , 区切りは OR)\n" +
        "  条件: prefix=<文字列> | text=<正規表現 完全一致> | text~=<正規表現 部分一致> | type=text,line,circle,arc,polyline,point" +
        " | color=<SXF色番号,...>(2=赤 3=緑 4=青 5=黄 6=マジェンタ 7=シアン 8=白 15=明灰) | layer=<元レイヤ名,...> | layerid=<元層番号,...>" +
        " | bbox=x1,y1,x2,y2(全点が矩形内)"

    private val KEYS = setOf("name", "prefix", "text", "text~", "type", "color", "layer", "layerid", "bbox")

    /** 新構文か(どれかの語が name= で始まる) */
    fun isKeyValueSpec(tokens: List<String>): Boolean = tokens.any { it.startsWith("name=") }

    /** CLI/CP の語の並びを [Spec] にする。旧構文 `<prefix> <layerName> [hidden|visible]` もそのまま受ける */
    fun parseSpec(tokens: List<String>): Spec {
        if (!isKeyValueSpec(tokens)) {
            require(tokens.size in 2..3 && (tokens.size == 2 || tokens[2] in setOf("hidden", "visible"))) { "usage: $SPEC_USAGE" }
            return Spec(tokens[1], tokens.getOrNull(2) == "visible", Match.prefix(tokens[0]), "prefix=${tokens[0]}")
        }
        var name: String? = null
        var visible: Boolean? = null
        val ms = mutableListOf<Matcher>()
        val desc = mutableListOf<String>()
        for (t in tokens) {
            if (t == "hidden" || t == "visible") { require(visible == null) { "hidden/visible given twice" }; visible = t == "visible"; continue }
            val eq = t.indexOf('=')
            require(eq > 0) { "not key=value: '$t'\nusage: $SPEC_USAGE" }
            val key = t.substring(0, eq); val v = t.substring(eq + 1)
            require(key in KEYS) { "unknown key '$key' (${KEYS.joinToString(" ")})" }
            require(v.isNotEmpty()) { "empty value for '$key'" }
            fun list() = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            when (key) {
                "name" -> { require(name == null) { "name given twice" }; name = v; continue }
                "prefix" -> ms += Match.prefix(v)
                "text" -> ms += Match.regexFull(v)
                "text~" -> ms += Match.regexFind(v)
                "type" -> ms += Match.kinds(list().map { Kind.of(it) }.toSet())
                "color" -> ms += Match.colours(list().map { it.toIntOrNull() ?: error("color must be numbers: '$v'") }.toSet())
                "layer" -> ms += Match.layerNames(list().toSet())
                "layerid" -> ms += Match.layerIds(list().map { it.toIntOrNull() ?: error("layerid must be numbers: '$v'") }.toSet())
                "bbox" -> {
                    val n = list().map { it.toDoubleOrNull() ?: error("bbox must be 4 numbers: '$v'") }
                    require(n.size == 4) { "bbox must be x1,y1,x2,y2: '$v'" }
                    ms += Match.bbox(n[0], n[1], n[2], n[3])
                }
            }
            desc += t
        }
        require(ms.isNotEmpty()) { "at least one condition is required\nusage: $SPEC_USAGE" }
        return Spec(name ?: error("name= is required"), visible ?: false, Match.all(ms), desc.joinToString(" "))
    }

    /** CLI / CP の本体。出力先が既にあれば書かない。0 件なら書かずに [NoMatchException]。結果を 1 行で返す */
    fun separateFile(input: File, output: File, spec: Spec): String {
        require(input.isFile) { "input not found: ${input.path}" }
        require(!output.exists()) { "output exists: ${output.path}" }
        val r = separate(input.readBytes(), spec.matcher, spec.layerName, spec.visible, spec.desc)
        output.writeBytes(r.bytes)
        return "ok tfv_separate layer=${spec.layerName} id=${r.layerId} created=${r.created} hidden=${r.flag == 0} matched=${r.matched}" +
            " moved=${r.moved.size} already=${r.already} kinds=${r.movedByKind.mapKeys { it.key.key }}" +
            " from=${r.moved.groupingBy { it.fromLayer }.eachCount()} where=[${spec.desc}] -> ${output.path}"
    }

    /** 旧構文の呼び方(接頭辞) */
    fun separateFile(input: File, output: File, prefix: String, layerName: String, visible: Boolean): String =
        separateFile(input, output, Spec(layerName, visible, Match.prefix(prefix), "prefix=$prefix"))
}
