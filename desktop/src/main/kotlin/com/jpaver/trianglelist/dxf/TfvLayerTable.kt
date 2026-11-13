package com.jpaver.trianglelist.dxf

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * tfv のレイヤ表(区画 1 の圧縮塊の中、塊の種類 0x1001)を構造どおりに読む。
 *
 * 2026-11-13 逆解析(熊本空港線の tfv 17 枚で確認):
 * - 中身の先頭 8 バイト = u32 1、u32 **レイヤの総数**(全グループの件数の和。17 枚すべてで一致)。
 * - 続きは記号の木: 05=開く 0a=閉じる 0f=長さ(u32)付きの値 1e=u32 19=u16 14=u8。
 * - 根の子に、レイヤグループが `( 19 グループ番号 1e 件数 <レイヤ×件数> ( 1e n ... ) )` で 16 個並ぶ。
 *   グループ 0 は組み込みの 3 つ(通常/ラスタ/補助線)、図面のレイヤはグループ 14 に入る。
 * - レイヤ 1 件 = `( 0f[番号(u16) 0 (0x80|グループ)] ( 0f[0x11 | (名前長+1)<<12] 14 グループ 1e 名前長 0f 名前 ) ( 14 旗 ... ) ( 1e 並び ) 1e 0 )`。
 *   旗 3=表示 1=補助 0=非表示。並び = (グループ<<28) | 表示順(1 始まり)。
 * - **図形の層番号はレイヤ 1 件の番号欄の値**で、表の順番ではない(横断図(2) は番号が表の順に並んでいない)。
 * - グループの後ろに別の表(通り芯 などの名前、番号は別系統)が続く。そちらは図形の層番号と無関係なので読まない。
 * - 別の場所にレイヤ数や次の番号を持つ欄は無い(横断図(1)(2) の 14 件/15 件の差で、総数欄以外に差が無いことを確認)。
 */
object TfvLayerTable {
    const val TAG = 0x1001
    private val MS932: Charset = Charset.forName("MS932")

    /** 位置はすべてレイヤ表の中身(塊 0x1001 の data)の先頭からのバイト位置 */
    data class Entry(
        val id: Int, val name: String, val flag: Int, val group: Int, val seq: Int,
        val start: Int, val end: Int,
        val idPos: Int, val sizePos: Int, val lenPos: Int, val nameTokStart: Int, val nameTokEnd: Int, val flagPos: Int, val seqPos: Int,
    )

    data class Group(val index: Int, val count: Int, val countPos: Int, val entries: List<Entry>)

    data class Table(val total: Int, val groups: List<Group>) {
        val entries: List<Entry> get() = groups.flatMap { it.entries }
    }

    private sealed class Tok(val start: Int, val end: Int)
    private class Node(start: Int, end: Int, val kids: List<Tok>) : Tok(start, end)
    private class Blob(start: Int, end: Int, val data: ByteArray) : Tok(start, end)
    private class I32(start: Int, end: Int, val v: Int) : Tok(start, end)
    private class U16(start: Int, end: Int, val v: Int) : Tok(start, end)
    private class U8(start: Int, end: Int, val v: Int) : Tok(start, end)

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    /** 記号の木にする。知らない記号・はみ出しは null */
    private fun tokens(b: ByteArray, from: Int): List<Tok>? {
        val stack = ArrayDeque<Pair<Int, MutableList<Tok>>>()
        var cur = mutableListOf<Tok>()
        var i = from
        while (i < b.size) {
            val s = i
            when (b[i].toInt() and 0xFF) {
                0x05 -> { stack.addLast(s to cur); cur = mutableListOf(); i++ }
                0x0A -> {
                    val (os, parent) = stack.removeLastOrNull() ?: return null
                    parent += Node(os, i + 1, cur); cur = parent; i++
                }
                0x0F -> { if (i + 5 > b.size) return null; val n = i32(b, i + 1); if (n < 0 || i + 5 + n > b.size) return null; cur += Blob(s, i + 5 + n, b.copyOfRange(i + 5, i + 5 + n)); i += 5 + n }
                0x1E -> { if (i + 5 > b.size) return null; cur += I32(s, i + 5, i32(b, i + 1)); i += 5 }
                0x19 -> { if (i + 3 > b.size) return null; cur += U16(s, i + 3, u16(b, i + 1)); i += 3 }
                0x14 -> { if (i + 2 > b.size) return null; cur += U8(s, i + 2, b[i + 1].toInt() and 0xFF); i += 2 }
                0x00 -> { if (stack.isNotEmpty()) return null; i++ } // 末尾の詰め物
                else -> return null
            }
        }
        return if (stack.isEmpty()) cur else null
    }

    private fun entry(n: Tok, group: Int): Entry? {
        if (n !is Node || n.kids.size != 5) return null
        val idB = n.kids[0] as? Blob ?: return null
        val nameN = n.kids[1] as? Node ?: return null
        val attrN = n.kids[2] as? Node ?: return null
        val seqN = n.kids[3] as? Node ?: return null
        if (idB.data.size != 4 || (idB.data[3].toInt() and 0x80) == 0) return null
        if (nameN.kids.size != 4) return null
        val size = nameN.kids[0] as? Blob ?: return null
        val len = nameN.kids[2] as? I32 ?: return null
        val name = nameN.kids[3] as? Blob ?: return null
        if (size.data.size != 4 || name.data.size != len.v) return null
        val flag = attrN.kids.firstOrNull() as? U8 ?: return null
        val seq = seqN.kids.singleOrNull() as? I32 ?: return null
        return Entry(
            id = u16(idB.data, 0), name = String(name.data, MS932), flag = flag.v, group = group, seq = seq.v,
            start = n.start, end = n.end,
            idPos = idB.start + 5, sizePos = size.start + 5, lenPos = len.start + 1, nameTokStart = name.start, nameTokEnd = name.end,
            flagPos = flag.start + 1, seqPos = seq.start + 1,
        )
    }

    /** 塊 0x1001 の中身を読む。形が合わなければ null(知らない形は読まない・書かない) */
    fun parse(body: ByteArray): Table? {
        if (body.size < 8) return null
        val total = i32(body, 4)
        val top = tokens(body, 8) ?: return null
        val root = top.firstOrNull() as? Node ?: return null
        val groups = mutableListOf<Group>()
        for (k in root.kids) {
            if (k !is Node || k.kids.size < 2) continue
            val g = k.kids[0] as? U16 ?: continue
            val cnt = k.kids[1] as? I32 ?: continue
            if (k.kids.size < 2 + cnt.v) return null
            val es = (0 until cnt.v).map { entry(k.kids[2 + it], g.v) ?: return null }
            groups += Group(g.v, cnt.v, cnt.start + 1, es)
        }
        if (groups.isEmpty() || groups.sumOf { it.count } != total) return null
        return Table(total, groups)
    }
}
