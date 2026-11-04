package com.jpaver.trianglelist.dxf

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TfvContainerTest {

    /** 見出し + 区画(塊の長さの並び)で tfv を組む。空区画は null。圧縮の塊は tag に 0x2000 */
    private fun build(sections: List<List<Pair<Int, ByteArray>>?>): ByteArray {
        val header = ByteArray(TfvContainer.HEADER_SIZE)
        "TFAS".toByteArray().copyInto(header)
        val c = TfvContainer(header, (0 until TfvContainer.SECTION_COUNT).map { i ->
            sections.getOrNull(i)?.map { (tag, d) -> TfvContainer.Chunk(tag, i + 1, d) }
        })
        return c.write()
    }

    @Test
    fun `塊の長さ × 区画の並び × 圧縮 の全組合せで 読んで書けば同じバイト`() {
        val lens = listOf(0, 1, 7, 8, 9, 16, 1000)
        val layouts = listOf(listOf(0), listOf(0, 1), listOf(0, 2), listOf(1, 3, 4))
        var n = 0
        for (len in lens) for (layout in layouts) for (compressed in listOf(false, true)) {
            val data = ByteArray(len) { (it * 7 + len).toByte() }
            val chunk = if (compressed) (0x2001 to TfvContainer.deflate(data)) else (0x0001 to data)
            val secs = (0..layout.max()).map { if (it in layout) listOf(chunk, 0x0002 to byteArrayOf(1, 2, 3)) else null }
            val bytes = build(secs)
            val c = assertNotNull(TfvContainer.read(bytes), "len=$len $layout z=$compressed")
            assertContentEquals(bytes, c.write(), "len=$len $layout z=$compressed")
            val first = c.sections[layout.first()]!!.first()
            assertContentEquals(data, first.payload(), "payload len=$len z=$compressed")
            // 塊は 8 バイト境界
            assertEquals(0, bytes.size % 8)
            n++
        }
        assertEquals(lens.size * layouts.size * 2, n)
    }

    @Test
    fun `中身を差し替えると長さと位置の表が付いてくる`() {
        val bytes = build(listOf(listOf(0x2001 to TfvContainer.deflate(ByteArray(10))), listOf(0x0003 to ByteArray(5))))
        val c = TfvContainer.read(bytes)!!
        val big = ByteArray(5000) { (it % 251).toByte() }
        val edited = TfvContainer(c.header, c.sections.mapIndexed { i, s -> if (i == 0) s!!.map { it.withPayload(big) } else s })
        val back = TfvContainer.read(edited.write())!!
        assertContentEquals(big, back.sections[0]!!.single().payload())
        assertContentEquals(ByteArray(5), back.sections[1]!!.single().payload())
    }

    @Test
    fun `知らない形は読まない`() {
        val good = build(listOf(listOf(0x0001 to ByteArray(3))))
        assertNull(TfvContainer.read(ByteArray(10)), "短い")
        assertNull(TfvContainer.read(good.copyOf().also { it[0] = 'X'.code.toByte() }), "TFAS でない")
        assertNull(TfvContainer.read(good + ByteArray(8)), "後ろに余り")
        assertNull(TfvContainer.read(good.copyOf().also { it[it.size - 1] = 1 }), "詰め物が 0 でない")
        val badLen = good.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(TfvContainer.HEADER_SIZE, 4) }
        assertNull(TfvContainer.read(badLen), "塊の長さが見出しより短い")
    }
}
