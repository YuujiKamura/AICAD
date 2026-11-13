package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvLayerTable
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * CADWe'll(.tfv)のレイヤを足し、条件に合う文字だけをそのレイヤへ移す。編集の正本 tfv をそのまま直すための道具。
 *
 * - レイヤ表の形は [TfvLayerTable](2026-11-13 逆解析)。新しいレイヤは同じグループの最後のレイヤを写して、
 *   番号・名前・旗・並びを差し替え、グループの件数と総数を 1 つ増やす。番号は表と図形で使われている最大 + 1。
 * - 文字の移動は図形の本体(`1e 長さ 0f 長さ <本体>`)の層番号(本体 +4 の u16)だけを書き換える。長さは変わらない。
 * - 手を入れた圧縮塊だけ圧縮し直す。他の塊はバイト列のまま写す。
 */
object TfvLayerEditor {

    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)
    private const val T_TEXT = 112

    data class Moved(val text: String, val fromLayer: Int)

    data class Result(
        val bytes: ByteArray,
        val layerId: Int,
        /** レイヤを新しく作ったか(既に同じ名前があれば作らずそれを使う) */
        val created: Boolean,
        val moved: List<Moved>,
    )

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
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

        val nb = name.toByteArray(MS932)
        require(nb.isNotEmpty() && nb.size < 0x100) { "layer name length must be 1..255 bytes" }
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

    /** [predicate] に合う文字の層番号を [layerId] にする。既にそのレイヤの文字は数えない */
    fun moveTextsToLayer(bytes: ByteArray, predicate: (String) -> Boolean, layerId: Int): Pair<ByteArray, List<Moved>> {
        val r = moveTexts(TfvContainer.read(bytes) ?: error("not a readable tfv"), predicate, layerId)
        return r.first.write() to r.second
    }

    private fun moveTexts(c: TfvContainer, predicate: (String) -> Boolean, layerId: Int): Pair<TfvContainer, List<Moved>> {
        val moved = mutableListOf<Moved>()
        val sections = c.sections.map { s -> s?.map { ch ->
            if (!ch.compressed) return@map ch
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@map ch
            var changed: MutableList<TfvContainer.Chunk>? = null
            for (r in records(inner)) {
                val d = inner[r.inner].data
                val t = textOf(d, r.bodyPos, r.len) ?: continue
                val from = u16(d, r.bodyPos + 4)
                if (!predicate(t) || from == layerId) continue
                val list = changed ?: inner.toMutableList().also { changed = it }
                val nd = d.copyOf().also { putU16(it, r.bodyPos + 4, layerId) }
                list[r.inner] = TfvContainer.Chunk(inner[r.inner].tag, inner[r.inner].section, nd)
                moved += Moved(t, from)
            }
            changed?.let { ch.withPayload(TfvContainer.joinChunks(it)) } ?: ch
        } }
        return TfvContainer(c.header, sections) to moved
    }

    /**
     * [prefix] で始まる文字だけを、レイヤ [layerName](無ければ作る。[visible]=false で非表示)へ移す。
     * レイヤは移す文字の元のレイヤと同じグループに作る。何度かけても結果は同じ。
     */
    fun separateTexts(bytes: ByteArray, prefix: String = "GH=", layerName: String = "GH", visible: Boolean = false): Result {
        require(prefix.isNotEmpty()) { "prefix must not be empty" }
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val table = locateTable(c)?.let { TfvLayerTable.parse(it.body) } ?: error("tfv has no readable layer table")
        val byId = table.entries.associateBy { it.id }
        // 移す文字の元のレイヤのグループ(図面のグループ)。見つからなければ addLayer の既定
        val srcGroup = moveTexts(c, { it.startsWith(prefix) }, -1).second.firstNotNullOfOrNull { byId[it.fromLayer]?.group }
        val existing = table.entries.firstOrNull { it.name == layerName && (srcGroup == null || it.group == srcGroup) }
        val (c2, id, created) = if (existing != null) Triple(c, existing.id, false) else addLayerTo(c, layerName, visible, srcGroup)
        val (c3, moved) = moveTexts(c2, { it.startsWith(prefix) }, id)
        return Result(c3.write(), id, created, moved)
    }

    /** CLI / CP の本体。出力先が既にあれば書かない。結果を 1 行で返す */
    fun separateFile(input: File, output: File, prefix: String, layerName: String, visible: Boolean): String {
        require(input.isFile) { "input not found: ${input.path}" }
        require(!output.exists()) { "output exists: ${output.path}" }
        val r = separateTexts(input.readBytes(), prefix, layerName, visible)
        output.writeBytes(r.bytes)
        return "ok tfv_separate layer=$layerName id=${r.layerId} created=${r.created} hidden=${!visible} moved=${r.moved.size}" +
            " from=${r.moved.groupingBy { it.fromLayer }.eachCount()} -> ${output.path}"
    }
}
