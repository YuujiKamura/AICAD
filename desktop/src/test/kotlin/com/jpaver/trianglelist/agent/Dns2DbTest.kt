package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** DNS2 の表(.DAT/.BLB)をテスト内で組み立てて、Dns2Db の読み取りを固定する。 */
class Dns2DbTest {
    private val ms932 = Charset.forName("MS932")

    /** 項目: 名前, 型, 文字数(文字列のみ) */
    data class F(val name: String, val type: Int, val chars: Int = 0)

    private fun sizeOf(f: F) = when (f.type) { 1 -> f.chars + 1; 3 -> 8; 4 -> 1; 5 -> 2; 6 -> 4; 7, 11 -> 8; else -> error("type") }

    /** .DAT を作る。値は 文字列/Int/Double/Boolean/ByteArray(BLOB 参照 8)/null */
    private fun dat(fields: List<F>, rows: List<List<Any?>>): ByteArray {
        val offs = mutableListOf<Int>(); var off = 9
        for (f in fields) { offs += off; off += sizeOf(f) + 1 }
        val rowSize = offs.last() + sizeOf(fields.last()) + 1
        val start = Dns2Db.FIELD_START + fields.size * Dns2Db.FIELD_STRIDE
        val b = ByteArray(start + rows.size * rowSize)
        fields.forEachIndexed { i, f ->
            val o = Dns2Db.FIELD_START + i * Dns2Db.FIELD_STRIDE
            b[o + 1] = f.name.length.toByte(); f.name.toByteArray().copyInto(b, o + 2)
            b[o + 0x53] = f.type.toByte()
            ByteBuffer.wrap(b, o + 0x55, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(f.chars.toShort())
            ByteBuffer.wrap(b, o + 0x57, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(sizeOf(f).toShort())
            ByteBuffer.wrap(b, o + 0x59, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(offs[i].toShort())
        }
        rows.forEachIndexed { r, vals ->
            val o = start + r * rowSize
            ByteBuffer.wrap(b, o + 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(r + 1) // +8 は最初の項目の「値あり」印(実データで確認)
            fields.forEachIndexed { i, f ->
                val v = vals[i] ?: return@forEachIndexed
                val p = o + offs[i]
                b[p - 1] = 1
                val bb = ByteBuffer.wrap(b, p, sizeOf(f)).order(ByteOrder.LITTLE_ENDIAN)
                when (v) {
                    is String -> v.toByteArray(ms932).copyInto(b, p)
                    is Int -> if (f.type == 5) bb.putShort(v.toShort()) else bb.putInt(v)
                    is Double -> bb.putDouble(v)
                    is Boolean -> b[p] = if (v) 1 else 0
                    is ByteArray -> v.copyInto(b, p)
                }
            }
        }
        return b.copyOf(b.size - 1) // 実物と同じく最後の 1 バイトを省く(取り込み前後の差分で確認)
    }

    /** .BLB: 区画 0 は見出し、値ごとに区画を割り当てる。戻り値 = ファイルと、値ごとの参照 8 バイト */
    private fun blb(values: List<String>): Pair<ByteArray, List<ByteArray>> {
        val out = java.io.ByteArrayOutputStream(); out.write(ByteArray(Dns2Db.BLOB_BLOCK))
        val ptrs = mutableListOf<ByteArray>()
        var blk = 1
        values.forEachIndexed { i, v ->
            val data = v.toByteArray(ms932)
            val blocks = maxOf(1, (data.size + Dns2Db.BLOB_BLOCK - 19) / (Dns2Db.BLOB_BLOCK - 18))
            var pos = 0
            for (k in 0 until blocks) {
                val block = ByteArray(Dns2Db.BLOB_BLOCK)
                if (k == 0) ByteBuffer.wrap(block, 14, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size)
                val take = minOf(data.size - pos, Dns2Db.BLOB_BLOCK - 18)
                data.copyInto(block, 18, pos, pos + take); pos += take
                out.write(block)
            }
            ptrs += ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(blk).putInt(i + 1).array()
            blk += blocks
        }
        return out.toByteArray() to ptrs
    }

    private fun tmp() = File(System.getProperty("java.io.tmpdir"), "dns2_${System.nanoTime()}").also { it.mkdirs() }

    @Test
    fun `表の項目と行を 型ごと 値あり空の全組合せで読む`() {
        val fields = listOf(F("Id", 6), F("Name", 1, 20), F("Short", 5), F("Flag", 4), F("Date", 11), F("Real", 7))
        val values = listOf<Any?>(42, "図面名", 7, true, 63898187776710.0, 1.5)
        val dir = tmp()
        try {
            for (mask in 0 until (1 shl fields.size)) {
                val row = values.mapIndexed { i, v -> if (mask and (1 shl i) != 0) v else null }
                val f = File(dir, "t$mask.DAT").also { it.writeBytes(dat(fields, listOf(row))) }
                val t = Dns2Db.readTable(f)!!
                assertEquals(fields.map { it.name }, t.fields.map { it.name }, "mask=$mask")
                val r = t.rows.single()
                fields.forEachIndexed { i, fd ->
                    val expect = row[i]?.let { if (it == true) 1 else it }
                    assertEquals(expect, r[fd.name], "mask=$mask field=${fd.name}")
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `長い値は BLB から読む 区画をまたぐ長さも読める`() {
        val dir = tmp()
        try {
            val longText = "長い名前".repeat(200) // 1600 バイト超 = 4 区画
            val (blob, ptrs) = blb(listOf("工事変更図面", longText, ""))
            File(dir, "T.BLB").writeBytes(blob)
            File(dir, "T.DAT").writeBytes(dat(listOf(F("Id", 6), F("Name", 3)), ptrs.mapIndexed { i, p -> listOf(i + 1, p) } + listOf(listOf(9, null))))
            val t = Dns2Db.readTable(File(dir, "T.DAT"), File(dir, "T.BLB"))!!
            assertEquals(listOf("工事変更図面", longText, "", null), t.rows.map { it["Name"] })
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `書類の一覧は 種類 フォルダの道筋 情報の表 取り込んだファイルをつなぐ`() {
        val db = tmp()
        try {
            val (fb, fp) = blb(listOf("工事完成図", "工事変更図面"))
            File(db, "Folders.BLB").writeBytes(fb)
            File(db, "Folders.DAT").writeBytes(dat(listOf(F("FldID", 6), F("ParentID", 6), F("DocType", 6), F("Name", 3)),
                listOf(listOf(100, null, 2, fp[0]), listOf(102, 100, 2, fp[1]))))
            File(db, "Docs.DAT").writeBytes(dat(listOf(F("DocID", 6), F("FldID", 6), F("InfoID", 6), F("DocType", 6)),
                listOf(listOf(88, 102, 3, 2), listOf(14, 999, 23, 5))))
            File(db, "Files.DAT").writeBytes(dat(listOf(F("FileID", 6), F("DocID", 6), F("FileName", 1, 80), F("SourceFileName", 1, 200)),
                listOf(listOf(1, 88, "縦断図.SFC", "G:\\x\\縦断図.sfc"), listOf(2, 14, "施工計画書.PDF", null))))
            File(db, "DrawS02.DAT").writeBytes(dat(listOf(F("InfoID", 6), F("Name", 1, 128), F("LifeCycle", 1, 1), F("DrawNumberF", 1, 3), F("RevisonHistory", 1, 1), F("Scale", 1, 16)),
                listOf(listOf(1, null, null, null, null, null), listOf(3, "縦断図", "C", "001", "Z", "1/500"))))
            val docs = Dns2Db.documents(db)
            val d = docs.first { it.docId == 88 }
            assertEquals(2, d.type)
            assertEquals("工事完成図 / 工事変更図面", d.folder)
            assertEquals(listOf("縦断図.SFC" to "G:\\x\\縦断図.sfc"), d.files)
            assertEquals("縦断図", d.info!!["Name"]); assertEquals("001", d.info!!["DrawNumberF"]); assertEquals("Z", d.info!!["RevisonHistory"])
            val p = docs.first { it.docId == 14 }
            assertEquals(5, p.type); assertEquals("(999)", p.folder); assertNull(p.info) // Plan02 が無い
            assertEquals(listOf("施工計画書.PDF" to null), p.files)
        } finally { db.deleteRecursively() }
    }

    @Test
    fun `行が0件の表は 最後の項目定義が途中で切れていても項目を全部読み 行は0`() {
        val dir = tmp()
        try {
            val fields = listOf(F("DocID", 6), F("FldID", 6), F("Maker", 1, 30), F("Collect", 4))
            val full = dat(fields, emptyList())
            for (cut in listOf(0, 0x100, 0x200, 0x300 - 0x5B)) { // 末尾の切れ方を変える
                val f = File(dir, "e$cut.DAT").also { it.writeBytes(full.copyOf(full.size - cut)) }
                val t = Dns2Db.readTable(f)!!
                assertEquals(fields.map { it.name }, t.fields.map { it.name }, "cut=$cut")
                assertEquals(0, t.rows.size, "cut=$cut")
            }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `表でないファイルや空は null`() {
        val dir = tmp()
        try {
            assertNull(Dns2Db.readTable(File(dir, "none.DAT")))
            assertNull(Dns2Db.readTable(File(dir, "z.DAT").also { it.writeBytes(ByteArray(2000)) }))
        } finally { dir.deleteRecursively() }
    }

    /** 実データ(リポジトリに入れない): 環境変数 DNS2_DB_DIR に 2025 上古閑(DSS014)の DNS2/DB の複製を置いた時だけ */
    @Test
    fun `実データの上古閑 DSS014 の書類が読める`() {
        val db = System.getenv("DNS2_DB_DIR")?.let(::File) ?: return
        val docs = Dns2Db.documents(db)
        // 図面 6 件(最後の行は 1 バイト省かれたファイル末尾にある。以前は読み落として 5 件と数えていた)
        assertEquals(mapOf(2 to 6, 4 to 40, 5 to 6, 7 to 17), docs.groupingBy { it.type }.eachCount())
        assertTrue(docs.any { d -> d.files.any { it.first == "縦断図 (2).SFC" } }, "納品と中身が一致した 縦断図 (2).SFC の書類がある")
        val drawings = docs.filter { it.type == 2 }
        assertTrue(drawings.all { it.folder == "工事変更図面" }, drawings.toString())
        assertEquals(setOf("縦断図", "実施区画線展開図", "実施舗装展開図"), drawings.mapNotNull { it.info?.get("Name") as String? }.toSet())
        assertTrue(drawings.all { it.files.single().first.endsWith(".SFC") })
    }
}
