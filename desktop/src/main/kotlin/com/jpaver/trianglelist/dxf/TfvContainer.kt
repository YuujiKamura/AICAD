package com.jpaver.trianglelist.dxf

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * CADWe'll(.tfv)の入れ物を分解・組み立てする。tfv を書き出すための土台。
 *
 * 構造(2026-11-04、実施 第5号 tfv の逆解析。公開仕様は無い):
 * - 0x00 'TFAS'、0x40..0x4F は図面パスワード用の値(書き換えると CADWe'll が図面パスワードを求める。中身の検証値ではない)。
 * - 0x58 から [SECTION_COUNT] 組の (開始, 終了) 位置の表。使わない区画は (-1, -1)。区画はファイル上で隙間なく並ぶ。
 * - 区画の中身は塊の並び: 長さ(u32、見出し8バイト込み) 種類(u16) 区画番号(u16) 中身。塊は8バイト境界に並び、詰め物は0。種類の 0x2000 が立つ塊は zlib 圧縮。
 * 書く時は 0..[HEADER_SIZE] をそのまま写し、区画を並べ直して位置の表だけ直す。
 */
class TfvContainer(val header: ByteArray, val sections: List<List<Chunk>?>) {

    class Chunk(val tag: Int, val section: Int, val data: ByteArray) {
        val compressed: Boolean get() = (tag and COMPRESSED) != 0
        /** 圧縮の塊は展開した中身、それ以外はそのまま */
        fun payload(): ByteArray = if (compressed) inflate(data) else data
        /** 中身を差し替えた塊。圧縮の塊は圧縮し直す */
        fun withPayload(p: ByteArray): Chunk = Chunk(tag, section, if (compressed) deflate(p) else p)
    }

    fun write(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header)
        val table = ByteBuffer.wrap(header.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        var pos = header.size
        val body = ByteArrayOutputStream()
        sections.forEachIndexed { i, chunks ->
            val o = TABLE + i * 8
            if (chunks == null) { table.putInt(o, -1); table.putInt(o + 4, -1); return@forEachIndexed }
            val start = pos
            for (c in chunks) {
                val len = 8 + c.data.size
                val h = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(len).putShort(c.tag.toShort()).putShort(c.section.toShort())
                body.write(h.array()); body.write(c.data)
                val pad = align(len) - len
                body.write(ByteArray(pad))
                pos += len + pad
            }
            table.putInt(o, start); table.putInt(o + 4, pos)
        }
        return table.array() + body.toByteArray()
    }

    companion object {
        const val HEADER_SIZE = 0x148
        const val TABLE = 0x58
        const val SECTION_COUNT = (HEADER_SIZE - TABLE) / 8
        const val COMPRESSED = 0x2000

        /** 塊は 8 バイト境界に並ぶ(長さは見出し 8 バイトを含み、詰め物は含まない) */
        fun align(len: Int) = (len + 7) / 8 * 8

        /** tfv でなければ、または区画が塊でぴったり割り切れなければ null(知らない形は書かない) */
        fun read(bytes: ByteArray): TfvContainer? {
            if (bytes.size < HEADER_SIZE || String(bytes, 0, 4, Charsets.US_ASCII) != "TFAS") return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var expect = HEADER_SIZE
            val sections = (0 until SECTION_COUNT).map { i ->
                val s = bb.getInt(TABLE + i * 8); val e = bb.getInt(TABLE + i * 8 + 4)
                if (s == -1 && e == -1) return@map null
                if (s != expect || e < s || e > bytes.size) return null
                val chunks = mutableListOf<Chunk>()
                var p = s
                while (p < e) {
                    if (p + 8 > e) return null
                    val len = bb.getInt(p); val tag = bb.getShort(p + 4).toInt() and 0xFFFF; val sec = bb.getShort(p + 6).toInt() and 0xFFFF
                    if (len < 8 || p + len > e) return null
                    chunks += Chunk(tag, sec, bytes.copyOfRange(p + 8, p + len))
                    // 詰め物(8 バイト境界まで)は 0 であること。違えば知らない形として読まない
                    for (k in p + len until minOf(p + align(len), e)) if (bytes[k] != 0.toByte()) return null
                    p += align(len)
                }
                expect = e
                chunks
            }
            if (expect != bytes.size) return null
            return TfvContainer(bytes.copyOfRange(0, HEADER_SIZE), sections)
        }

        /**
         * 圧縮塊を展開した中身も同じ形の塊の並び(長さは見出し8バイト込み)。ただし詰め物は無い。
         * ぴったり割り切れなければ null。
         */
        fun innerChunks(p: ByteArray, section: Int? = null): List<Chunk>? {
            val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
            val out = mutableListOf<Chunk>()
            var i = 0
            while (i < p.size) {
                if (i + 8 > p.size) return null
                val len = bb.getInt(i)
                if (len < 8 || i + len > p.size) return null
                val sec = bb.getShort(i + 6).toInt() and 0xFFFF
                if (section != null && sec != section) return null
                out += Chunk(bb.getShort(i + 4).toInt() and 0xFFFF, sec, p.copyOfRange(i + 8, i + len))
                i += len
            }
            return out
        }

        fun joinChunks(cs: List<Chunk>): ByteArray {
            val out = ByteArrayOutputStream()
            for (c in cs) {
                out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(8 + c.data.size).putShort(c.tag.toShort()).putShort(c.section.toShort()).array())
                out.write(c.data)
            }
            return out.toByteArray()
        }

        fun inflate(d: ByteArray): ByteArray {
            val inf = Inflater(); inf.setInput(d)
            val out = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
            try { while (!inf.finished()) { val n = inf.inflate(buf); if (n == 0 && inf.needsInput()) break; out.write(buf, 0, n) } } finally { inf.end() }
            return out.toByteArray()
        }

        fun deflate(d: ByteArray): ByteArray {
            val def = Deflater(Deflater.DEFAULT_COMPRESSION); def.setInput(d); def.finish()
            val out = ByteArrayOutputStream(); val buf = ByteArray(1 shl 16)
            try { while (!def.finished()) { val n = def.deflate(buf); out.write(buf, 0, n) } } finally { def.end() }
            return out.toByteArray()
        }
    }
}
