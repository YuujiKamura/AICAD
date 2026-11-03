package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 空の DNS2 表(.DAT/.IDX/.BLB)をテスト内で組み立て、書き込み(行・索引・長い値)と読み戻しを固定する */
class Dns2TableTest {

    data class F(val name: String, val type: Int, val chars: Int = 0)
    data class Ix(val name: String, val fields: List<String>, val unique: Boolean)

    companion object {
        private fun sizeOf(f: F) = when (f.type) { 1 -> f.chars + 1; 3 -> 8; 4 -> 1; 5 -> 2; 6 -> 4; 7, 11 -> 8; else -> error("type") }
        private fun keySize(f: F) = when (f.type) { 6 -> 5; 5 -> 3; 4 -> 2; 1 -> 1 + sizeOf(f); else -> error("key type") }
        private fun le(b: ByteArray, o: Int, n: Int) = ByteBuffer.wrap(b, o, n).order(ByteOrder.LITTLE_ENDIAN)

        /** 空の表を作る。indexes の先頭が "" なら主キー(枠 0)、他は副索引(枠 1..) */
        fun emptyTable(db: File, name: String, fields: List<F>, indexes: List<Ix>) {
            val offs = mutableListOf<Int>(); var off = 9
            for (f in fields) { offs += off; off += sizeOf(f) + 1 }
            val rowSize = offs.last() + sizeOf(fields.last()) + 1
            val dat = ByteArray(Dns2Db.FIELD_START + fields.size * Dns2Db.FIELD_STRIDE - 1)
            dat[8] = 5; le(dat, 0x0D, 4).putInt(1); le(dat, 0x15, 2).putShort(rowSize.toShort()); le(dat, 0x17, 2).putShort(fields.size.toShort())
            fields.forEachIndexed { i, f ->
                val o = Dns2Db.FIELD_START + i * Dns2Db.FIELD_STRIDE
                dat[o + 1] = f.name.length.toByte(); f.name.toByteArray().copyInto(dat, o + 2)
                dat[o + 0x53] = f.type.toByte()
                le(dat, o + 0x55, 2).putShort(f.chars.toShort()); le(dat, o + 0x57, 2).putShort(sizeOf(f).toShort()); le(dat, o + 0x59, 2).putShort(offs[i].toShort())
            }
            File(db, "$name.DAT").writeBytes(dat)
            val idx = ByteArray(2 * Dns2Table.PAGE)
            idx[8] = 5; le(idx, 0x09, 4).putInt(2)
            val secondaries = indexes.filter { it.name.isNotEmpty() }
            idx[0x0D] = secondaries.size.toByte()
            fun desc(slot: Int, ix: Ix?, keyLen: Int, nm: String) {
                val d = 0x0E + slot * 0x78
                idx[d] = nm.length.toByte(); nm.toByteArray().copyInto(idx, d + 1)
                le(idx, d + 0x1F, 2).putShort(keyLen.toShort())
                if (ix != null) {
                    idx[d + 0x23] = if (ix.unique) 1 else 0
                    le(idx, d + 0x25, 2).putShort(ix.fields.size.toShort())
                    ix.fields.forEachIndexed { k, fn -> le(idx, d + 0x36 + k * 2, 2).putShort((fields.indexOfFirst { it.name == fn } + 1).toShort()) }
                }
            }
            fun keyLen(ix: Ix) = ix.fields.sumOf { fn -> keySize(fields.first { it.name == fn }) } + if (ix.unique) 0 else 4
            indexes.firstOrNull { it.name.isEmpty() }?.let { desc(0, it, keyLen(it), "") }
            secondaries.forEachIndexed { i, ix -> desc(i + 1, ix, keyLen(ix), ix.name) }
            desc(Dns2Table.SLOT_DELETED, null, 5, "Sys Deleted")
            File(db, "$name.IDX").writeBytes(idx)
            val blb = ByteArray(Dns2Table.BLOCK); blb[8] = 5; le(blb, 0x0D, 4).putInt(1)
            File(db, "$name.BLB").writeBytes(blb)
        }

        fun tmp() = File(System.getProperty("java.io.tmpdir"), "dns2t_${System.nanoTime()}").also { it.mkdirs() }

        private fun beFlip(v: Int) = ByteBuffer.allocate(4).putInt(v xor Int.MIN_VALUE).array()
        /** 期待するキー(テスト側で独立に組む) */
        fun intKey(v: Int?) = if (v == null) ByteArray(5) else byteArrayOf(1) + beFlip(v)
        fun strKey(v: String?, size: Int) = if (v == null) ByteArray(1 + size) else byteArrayOf(1) + v.toByteArray(Dns2Table.MS932).copyOf(size)
    }

    private val fields = listOf(F("Id", 6), F("Grp", 6), F("Name", 1, 10), F("Memo", 3), F("Flag", 4), F("At", 11), F("Small", 5))
    private val indexes = listOf(Ix("", listOf("Id"), true), Ix("ByGrp", listOf("Grp"), false), Ix("ByName", listOf("Name"), true))

    private fun cmp(a: ByteArray, b: ByteArray): Int { for (i in a.indices) { val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF); if (d != 0) return d }; return 0 }

    @Test
    fun `行を足すと 値 長い値 索引 見出しが 全組合せで読み戻せる`() {
        val grps = listOf<Int?>(null, Int.MIN_VALUE, -5, 0, 7, Int.MAX_VALUE)
        val names = listOf<String?>(null, "A", "図面", "abcdefghi")       // 文字数 10 = 11 バイト(終端込み)
        val memos = listOf<ByteArray?>(null, ByteArray(0), "\r\n".toByteArray(), ByteArray(494) { it.toByte() }, ByteArray(495) { 7 }, ByteArray(1500) { (it * 3).toByte() })
        val db = tmp()
        try {
            emptyTable(db, "T", fields, indexes)
            // 組合せ: 区分 × 長い値。名前は重複不可なので、空・日本語・上限長を 1 件ずつ、残りは別々の名前
            val combos = grps.flatMap { g -> memos.map { m -> g to m } }
            val t = Dns2Table.open(db, "T")
            val expected = mutableListOf<Map<String, Any?>>()
            combos.forEachIndexed { i, (g, m) ->
                val v = mapOf("Id" to (if (i % 2 == 0) 1000 - i else -i), "Grp" to g, "Name" to (names.getOrNull(i) ?: if (i < names.size) null else "n$i"),
                    "Memo" to m, "Flag" to (i % 3 == 0), "At" to i * 1.5, "Small" to (i - 10))
                t.insert(v); expected += v
            }
            t.save()
            val r = Dns2Table.open(db, "T")
            assertEquals(combos.size, r.physicalRows); assertEquals(combos.size + 1, r.nextRecId)
            val rows = r.rows()
            rows.forEachIndexed { i, row ->
                val e = expected[i]
                assertEquals(i + 1, row.pos); assertEquals(i + 1, row.recId)
                assertEquals(e["Id"], row.values["Id"]); assertEquals(e["Grp"], row.values["Grp"]); assertEquals(e["Name"], row.values["Name"])
                assertEquals(if (e["Flag"] == true) 1 else 0, row.values["Flag"]); assertEquals(e["At"], row.values["At"]); assertEquals(e["Small"], row.values["Small"])
                val m = e["Memo"] as ByteArray?
                if (m == null) assertNull(row.values["Memo"], "i=$i") else assertContentEquals(m, row.values["Memo"] as ByteArray, "i=$i")
            }
            // 索引: 期待キーを独立に組み、昇順・物理位置を照合
            val ix = r.indexes().associateBy { it.name }
            fun check(name: String, keyOf: (Int, Map<String, Any?>) -> ByteArray) {
                val exp = expected.mapIndexed { i, e -> keyOf(i + 1, e) to (i + 1) }.sortedWith { a, b -> cmp(a.first, b.first) }
                val got = r.indexEntries(ix.getValue(name))
                assertEquals(exp.map { it.second }, got.map { it.second }, name)
                exp.zip(got).forEach { (a, b) -> assertContentEquals(a.first, b.first, name) }
            }
            check("") { _, e -> intKey(e["Id"] as Int) }
            check("ByGrp") { rec, e -> intKey(e["Grp"] as Int?) + beFlip(rec) }
            check("ByName") { _, e -> strKey(e["Name"] as String?, 11) }
            check("Sys Deleted") { rec, _ -> byteArrayOf(0) + beFlip(rec) }
            val h = r.header()
            assertEquals(combos.size, h["IDX有効行数"]); assertEquals(1, h["DAT更新"]); assertEquals(1, h["IDX更新"])
            assertEquals(2 + 4, h["IDX空きページ"], "根のページが索引ごとに 1 枚ずつ増える(主・副 2・削除)")
        } finally { db.deleteRecursively() }
    }

    @Test
    fun `重複不可のキーが重なる行は足さず ファイルも変えない`() {
        val db = tmp()
        try {
            emptyTable(db, "T", fields, indexes)
            Dns2Table.open(db, "T").apply { insert(mapOf("Id" to 1, "Name" to "x")); save() }
            val before = listOf("DAT", "IDX", "BLB").map { File(db, "T.$it").readBytes() }
            for (dup in listOf(mapOf("Id" to 1, "Name" to "y"), mapOf("Id" to 2, "Name" to "x"))) {
                val t = Dns2Table.open(db, "T")
                assertFailsWith<IllegalStateException> { t.insert(dup + ("Memo" to "長い値")) }
                t.save()
                assertEquals(1, t.rows().size)
            }
            listOf("DAT", "IDX", "BLB").forEachIndexed { i, e -> assertContentEquals(before[i], File(db, "T.$e").readBytes(), e) }
        } finally { db.deleteRecursively() }
    }

    /** 索引を独立に組み直した期待値と照合する(行の値から) */
    private fun assertIndexes(r: Dns2Table, alive: List<Dns2Table.Row>, deleted: List<Dns2Table.Row>) {
        val ix = r.indexes().associateBy { it.name }
        fun check(name: String, rows: List<Dns2Table.Row>, keyOf: (Dns2Table.Row) -> ByteArray) {
            val exp = rows.map { keyOf(it) to it.pos }.sortedWith { a, b -> cmp(a.first, b.first) }
            val got = r.indexEntries(ix.getValue(name))
            assertEquals(exp.map { it.second }, got.map { it.second }, name)
            exp.zip(got).forEach { (a, b) -> assertContentEquals(a.first, b.first, name) }
        }
        check("", alive) { intKey(it.values["Id"] as Int) }
        check("ByGrp", alive) { intKey(it.values["Grp"] as Int?) + beFlip(it.recId) }
        check("ByName", alive) { strKey(it.values["Name"] as String?, 11) }
        check("Sys Deleted", alive + deleted) { byteArrayOf(if (it.deleted) 1 else 0) + beFlip(it.recId) }
        assertEquals(alive.size, r.header()["IDX有効行数"])
    }

    /** 軸: 書き換える項目(索引の主・副・重複不可の文字列・長い値・ふつう) × 値(別の値・空)。書き換え後に索引を独立に組み直して照合 */
    @Test
    fun `書き換えは索引の項目も長い値もでき 索引が組み直される`() {
        val changes = listOf<Pair<String, Any?>>("Id" to 50, "Grp" to 9, "Grp" to null, "Name" to "新しい名", "Name" to null,
            "Memo" to ByteArray(600) { 3 }, "Memo" to null, "At" to 2.5, "Flag" to true, "Small" to null)
        for ((k, v) in changes) {
            val db = tmp()
            try {
                emptyTable(db, "T", fields, indexes)
                val t = Dns2Table.open(db, "T")
                (1..4).forEach { t.insert(mapOf("Id" to it, "Grp" to it % 2, "Name" to "n$it", "Memo" to "m$it", "At" to 1.0)) }
                t.update(3, mapOf(k to v)); t.save()
                val r = Dns2Table.open(db, "T")
                val rows = r.rows()
                val got = rows.single { it.recId == 3 }.values[k]
                when (v) { is ByteArray -> assertContentEquals(v, got as ByteArray); true -> assertEquals(1, got); else -> assertEquals(v, got, "$k") }
                assertEquals(listOf("m1", "m2", "m4"), rows.filter { it.recId != 3 }.map { String(it.values["Memo"] as ByteArray, Dns2Table.MS932) }, "$k 他の行の長い値は変わらない")
                assertIndexes(r, rows, emptyList())
            } finally { db.deleteRecursively() }
        }
    }

    @Test
    fun `書き換えで重複不可のキーがぶつかる時と 無い項目 無い行は止める`() {
        val db = tmp()
        try {
            emptyTable(db, "T", fields, indexes)
            val t = Dns2Table.open(db, "T")
            t.insert(mapOf("Id" to 1, "Name" to "a")); t.insert(mapOf("Id" to 2, "Name" to "b")); t.save()
            val before = listOf("DAT", "IDX", "BLB").map { File(db, "T.$it").readBytes() }
            val u = Dns2Table.open(db, "T")
            for (bad in listOf(mapOf("Id" to 1), mapOf("Name" to "a"), mapOf("Name" to "a", "Memo" to "長い値"), mapOf("Nope" to 1)))
                assertFailsWith<Exception>(bad.toString()) { u.update(2, bad) }
            assertFailsWith<IllegalStateException> { u.update(99, mapOf("At" to 1.0)) }
            u.save()
            listOf("DAT", "IDX", "BLB").forEachIndexed { i, e -> assertContentEquals(before[i], File(db, "T.$e").readBytes(), e) }
        } finally { db.deleteRecursively() }
    }

    /** 軸: 消す行の組み合わせ(6 行の部分集合すべて、順番は昇順と逆順)。空き行の鎖・索引・長い値・行数を照合 */
    @Test
    fun `行を消すと デキスパートと同じ削除済みの形になる`() {
        val n = 6
        for (mask in 1 until (1 shl n)) for (reverse in listOf(false, true)) {
            val del = (1..n).filter { mask and (1 shl (it - 1)) != 0 }.let { if (reverse) it.reversed() else it }
            val db = tmp()
            try {
                emptyTable(db, "T", fields, indexes)
                val t = Dns2Table.open(db, "T")
                (1..n).forEach { t.insert(mapOf("Id" to it * 10, "Grp" to it % 3, "Name" to "n$it", "Memo" to "m$it", "At" to it.toDouble())) }
                t.save()
                val u = Dns2Table.open(db, "T")
                del.forEach { u.delete(it) }
                u.save()
                val r = Dns2Table.open(db, "T")
                val all = r.rows(includeDeleted = true)
                assertEquals(n, all.size, "物理行数は変わらない")
                val label = "消す $del"
                assertEquals((1..n).filter { it !in del }, r.rows().map { it.recId }, label)
                // 空き行の鎖: 見出し +0x09 = 最後に消した行、各行 +1 = その前に消した行、最初に消した行は 0
                val dat = File(db, "T.DAT").readBytes()
                assertEquals(del.last(), Dns2Table.i32(dat, 0x09), label)
                val links = all.filter { it.deleted }.associate { it.recId to it.pos }
                del.forEachIndexed { i, rec -> assertEquals(if (i == 0) 0 else del[i - 1], links[rec], "$label 行 $rec の次") }
                all.filter { it.deleted }.forEach { assertNull(it.values["Memo"], label); assertEquals(it.recId * 10, it.values["Id"], "$label 長い値以外は残る") }
                // 消した行の位置(+1)は鎖なので、索引の照合は物理位置 = 行番号で
                assertIndexes(r, r.rows(), all.filter { it.deleted }.map { it.copy(pos = it.recId) })
            } finally { db.deleteRecursively() }
        }
    }

    @Test
    fun `長すぎる文字列と 一杯の索引ページは止める`() {
        val db = tmp()
        try {
            emptyTable(db, "T", fields, indexes)
            assertFailsWith<IllegalArgumentException> { Dns2Table.open(db, "T").insert(mapOf("Id" to 1, "Name" to "01234567890")) } // 文字数 10 は 10 バイトまで(+ 終端)
            Dns2Table.open(db, "T").insert(mapOf("Id" to 2, "Name" to "0123456789")).let { assertEquals("0123456789", it.values["Name"]) }
            val big = listOf(F("Id", 6), F("Key", 1, 400))
            emptyTable(db, "B", big, listOf(Ix("", listOf("Key"), true)))
            val t = Dns2Table.open(db, "B")
            val per = (Dns2Table.PAGE - 0x0D) / (1 + 401 + 4)
            for (i in 0 until per) t.insert(mapOf("Id" to i, "Key" to "k%03d".format(i)))
            val e = assertFailsWith<IllegalArgumentException> { t.insert(mapOf("Id" to 999, "Key" to "zzz")) }
            assertTrue("一杯" in e.message!!, e.message)
        } finally { db.deleteRecursively() }
    }

    @Test
    fun `日時は西暦1年1月1日を1日目とするミリ秒 実際の取り込み記録と一致`() {
        assertEquals(6.3929406640974E13, Dns2Table.timestamp(LocalDateTime.of(2026, 11, 3, 16, 30, 40, 974_000_000)))
        assertEquals(6.392940642E13, Dns2Table.timestamp(LocalDateTime.of(2026, 11, 3, 16, 27, 0)))
    }
}
