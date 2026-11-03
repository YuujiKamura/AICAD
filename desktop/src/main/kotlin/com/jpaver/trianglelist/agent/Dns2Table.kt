package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * デキスパート電子納品支援(DNS2)の表 1 つ(.DAT + .IDX + .BLB)を読み書きする。
 *
 * 2026-11-03 に DSS017 へ正規の取り込みを 1 回行い、前後の差分で確かめた形(DBISAM 系):
 *
 * .DAT
 * - 先頭: +0 更新回数, +0x0D 物理行数+1(次に足す位置。削除済みの枠も数える), +0x11 最後に使った行番号 recId(削除済みの枠は再利用されるので物理行数と別。過去の DSS014 で確認), +0x15 行の大きさ(u16), +0x17 項目数(u16), +0x19 長い値の項目数。
 * - 項目定義は 0x80 から 0x300 おき(Dns2Db.fields)。行は `0x80 + 項目数*0x300 - 1` から行の大きさおき。
 * - 行: +0 削除済み(1)/有効(0), +1 物理位置(1 始まり。削除済みの行では次の空き枠へのつなぎ), +5 行番号 recId。
 *   削除済みの枠はデキスパートが次の行で再利用する(Sys Deleted 索引で探す)。この道具は再利用せず末尾に足す, 項目は「行 + off」に値ありの印、「行 + off + 1」から値。
 *   (以前「ファイルが 1 バイト短い」と見ていたのは、行の先頭 1 バイトの数え違い)
 *
 * .BLB(長い値)
 * - 512 バイトの区画。先頭区画は見出し(+0 更新回数, +0x0D 区画数)。
 * - 値の区画: +0 その値の中の何番目の区画か, +4 次の区画番号(最後は 0), +8 この区画で使う長さ(u16, 最大 494),
 *   +0x0A 値の番号, +0x0E 全体の長さ(最初の区画のみ), +0x12 から中身。行には (最初の区画番号, 値の番号) の 8 バイト。
 *
 * .IDX(索引)
 * - 4096 バイトのページ。ページ 0 は定義: +0 更新回数, +0x09 次の空きページ, +0x0D 副索引の数,
 *   索引の定義は 0x0E + 枠番号*0x78(枠 0 = 主キー, 1..n = 副索引, 31 = 「Sys Deleted」, 32 = 「Sys Text」)。
 *   定義の中: +0 名前の長さ, +1 名前, +0x1F キーの長さ(u16), +0x23 重複不可(1), +0x25 項目の数(u16), +0x36 項目番号(u16, 1 始まり)の並び, +0x56 根のページ。
 *   +0xF86 有効な行の数。ページ 1 は全文索引の除外語。
 * - 葉のページ: +0 = 3, +1 件数(u16), +0x0D から「キー + 物理位置(u32 LE)」が昇順(バイト比較)に並ぶ。
 *   キー: 整数 = 値ありの印 1 + 大端で符号ビット反転。文字列 = 印 1 + 文字数+1 バイト。重複可の索引は最後に recId(大端・符号反転)を足す。
 *   Sys Deleted のキー = 削除済み(1 バイト) + recId。
 *
 * 根が 1 枚の葉に収まっている表だけを扱う(枝分かれした索引は書かない。見つけたら止める)。
 */
class Dns2Table private constructor(val name: String, private val datFile: File, private val idxFile: File, private val blbFile: File) {

    private var dat: ByteArray = datFile.readBytes()
    private var idx: ByteArray = if (idxFile.isFile) idxFile.readBytes() else ByteArray(0)
    private var blb: ByteArray = if (blbFile.isFile) blbFile.readBytes() else ByteArray(0)

    val fields: List<Dns2Db.Field> = Dns2Db.fields(dat).also { require(it.isNotEmpty()) { "$name: 項目定義が読めない" } }
    val rowSize = fields.last().off + fields.last().size + 1
    private val dataStart = Dns2Db.FIELD_START + fields.size * Dns2Db.FIELD_STRIDE - 1

    data class Row(val pos: Int, val recId: Int, val deleted: Boolean, val values: Map<String, Any?>)

    /** 索引の定義 */
    data class Index(val slot: Int, val name: String, val keyLen: Int, val unique: Boolean, val fieldNos: List<Int>, val root: Int)

    init {
        require(u16(dat, 0x15) == rowSize) { "$name: 行の大きさが見出し(${u16(dat, 0x15)})と項目定義($rowSize)で食い違う" }
        require(u16(dat, 0x17) == fields.size) { "$name: 項目数が食い違う" }
        require((dat.size - dataStart) % rowSize == 0) { "$name: 行の途中でファイルが終わっている" }
        require((dat.size - dataStart) / rowSize == i32(dat, 0x0D) - 1) { "$name: 物理行数が見出しと食い違う" }
    }

    val physicalRows get() = i32(dat, 0x0D) - 1
    val nextRecId get() = i32(dat, 0x11) + 1

    // ---- 読む ----

    fun rows(includeDeleted: Boolean = false): List<Row> = (0 until physicalRows).map { readRow(it) }.filter { includeDeleted || !it.deleted }

    private fun rowAt(n: Int) = dataStart + n * rowSize

    private fun readRow(n: Int): Row {
        val r = rowAt(n)
        val values = linkedMapOf<String, Any?>()
        for (f in fields) {
            val has = dat[r + f.off].toInt() != 0
            val p = r + f.off + 1
            values[f.name] = if (!has) null else when (f.type) {
                1 -> { val raw = dat.copyOfRange(p, p + f.size); String(raw, 0, raw.indexOf(0).let { if (it < 0) raw.size else it }, MS932) }
                3 -> blobRead(i32(dat, p), i32(dat, p + 4))
                4 -> dat[p].toInt()
                5 -> le(dat, p, 2).short.toInt()
                6 -> i32(dat, p)
                7, 11 -> le(dat, p, 8).double
                else -> null
            }
        }
        return Row(i32(dat, r + 1), i32(dat, r + 5), dat[r].toInt() == 1, values)
    }

    /** 長い値の中身(バイト)。区画をたどる */
    fun blobRead(block: Int, id: Int): ByteArray? {
        if (block <= 0 || (block + 1) * BLOCK > blb.size) return null
        val len = i32(blb, block * BLOCK + 0x0E)
        val out = java.io.ByteArrayOutputStream()
        var b = block
        var guard = 0
        while (b > 0 && out.size() < len && guard++ < 100000) {
            val o = b * BLOCK
            if (i32(blb, o + 0x0A) != id) error("$name.BLB: 区画 $b の値の番号が ${i32(blb, o + 0x0A)}(期待 $id)")
            out.write(blb, o + 0x12, minOf(u16(blb, o + 8), len - out.size()))
            b = i32(blb, o + 4)
        }
        return out.toByteArray()
    }

    fun indexes(): List<Index> {
        if (idx.isEmpty()) return emptyList()
        val n = idx[0x0D].toInt() and 0xFF
        return (listOf(0) + (1..n) + listOf(SLOT_DELETED)).mapNotNull { s ->
            val d = 0x0E + s * 0x78
            val keyLen = u16(idx, d + 0x1F)
            if (keyLen == 0) return@mapNotNull null
            val nameLen = idx[d].toInt() and 0xFF
            val cnt = u16(idx, d + 0x25)
            Index(s, String(idx, d + 1, nameLen, Charsets.US_ASCII), keyLen, idx[d + 0x23].toInt() == 1,
                (0 until cnt).map { u16(idx, d + 0x36 + it * 2) }, i32(idx, d + 0x56))
        }
    }

    /** 索引 1 つの中身(キー, 物理位置)を昇順で */
    fun indexEntries(ix: Index): List<Pair<ByteArray, Int>> {
        if (ix.root == 0) return emptyList()
        val p = leaf(ix)
        val es = ix.keyLen + 4
        return (0 until u16(idx, p + 1)).map { k -> val o = p + 0x0D + k * es; idx.copyOfRange(o, o + ix.keyLen) to i32(idx, o + ix.keyLen) }
    }

    /** 見出しの要点(更新回数・次の行番号・物理行数・索引の更新回数・有効行数・長い値の区画数) */
    fun header(): Map<String, Int> = linkedMapOf(
        "DAT更新" to i32(dat, 0), "次の行番号" to nextRecId, "物理行数" to physicalRows,
    ).also { m ->
        if (idx.isNotEmpty()) { m["IDX更新"] = i32(idx, 0); m["IDX空きページ"] = i32(idx, 0x09); m["IDX有効行数"] = i32(idx, 0xF86) }
        if (blb.size >= BLOCK) { m["BLB更新"] = i32(blb, 0); m["BLB区画数"] = i32(blb, 0x0D) }
    }

    /** 人が読む要約。--dns2-show / --dns2-diff 用。1 行 1 事実 */
    fun describe(): List<String> {
        val out = mutableListOf<String>()
        out += "見出し " + header().entries.joinToString(" ") { "${it.key}=${it.value}" }
        for (ix in indexes()) {
            val es = indexEntries(ix)
            out += "索引 ${ix.name.ifEmpty { "主キー" }} 項目=${ix.fieldNos.map { fields[it - 1].name }} 重複不可=${ix.unique} 根=${ix.root} 件数=${es.size}: " +
                es.joinToString(" ") { (k, p) -> k.joinToString("") { "%02x".format(it) } + "@" + p }
        }
        for (r in rows(includeDeleted = true)) {
            out += "行 位置=${r.pos} recId=${r.recId}${if (r.deleted) " 削除済み" else ""} " +
                r.values.filterValues { it != null }.entries.joinToString(", ") { (k, v) -> "$k=" + shortValue(v) }
        }
        return out
    }

    private fun shortValue(v: Any?): String = when (v) {
        is ByteArray -> {
            val s = String(v, MS932)
            if (v.size > 60 || s.any { it.isISOControl() && it != '\r' && it != '\n' }) "<${v.size}バイト>" else s.replace("\r\n", "\\n")
        }
        else -> v.toString()
    }

    // ---- 書く ----

    /**
     * 行を 1 つ足す。値: 文字列 String / 長い値 String(MS932) か ByteArray / 真偽 Boolean か Int / 整数 Int / 実数・日時 Double / 空 null。
     * 載っていない項目は空。索引と長い値も同時に更新する(書き出しは save)。戻り値 = 足した行。
     */
    fun insert(values: Map<String, Any?>): Row {
        val unknown = values.keys - fields.map { it.name }.toSet()
        require(unknown.isEmpty()) { "$name: 無い項目 $unknown" }
        val pos = physicalRows + 1
        val recId = nextRecId
        val row = ByteArray(rowSize)
        row[0] = 0
        put32(row, 1, pos); put32(row, 5, recId)
        for (f in fields) encodeField(row, 0, f, values[f.name])
        // 索引のキーは書き込む前に全部作って確かめる(途中で止まっても中身を壊さない)
        val keys = indexes().map { ix -> ix to keyOf(ix, row, recId) }
        for ((ix, key) in keys) {
            if (ix.unique && indexEntries(ix).any { it.first.contentEquals(key) }) error("$name: 索引 ${ix.name.ifEmpty { "主キー" }} に同じキーがある")
        }
        dat += row
        put32(dat, 0x0D, pos + 1); put32(dat, 0x11, recId)
        for ((ix, key) in keys) insertEntry(ix, key, pos)
        if (idx.isNotEmpty()) put32(idx, 0xF86, i32(idx, 0xF86) + 1)
        dirty = true
        return readRow(pos - 1)
    }

    private fun aliveRow(recId: Int) = (0 until physicalRows).firstOrNull { val r = rowAt(it); i32(dat, r + 5) == recId && dat[r].toInt() == 0 } ?: error("$name: 行 $recId が無い")

    /** 行の今の中身(相対位置 0 から)。索引のキーを作るのに使う */
    private fun rowBytes(n: Int) = dat.copyOfRange(rowAt(n), rowAt(n) + rowSize)

    /**
     * 有効な行の項目を書き換える。索引の項目(フォルダ・並び等)も、長い値(名前等)も書ける。
     * 長い値は新しい区画に書き、古い区画は使わないまま残す。重複不可の索引にぶつかる時は書かずに止める。
     */
    fun update(recId: Int, changes: Map<String, Any?>) {
        val n = aliveRow(recId)
        for (k in changes.keys) require(fields.any { it.name == k }) { "$name: 無い項目 $k" }
        val before = rowBytes(n)
        val after = before.copyOf()
        // 長い値以外を先に組み立てて索引を確かめ、長い値(BLB に足す)は確かめた後に書く
        for ((k, v) in changes) { val f = fields.first { it.name == k }; if (f.type != 3) encodeField(after, 0, f, v) }
        val ixs = indexes().filter { it.slot != SLOT_DELETED }
        val moves = ixs.map { ix -> Triple(ix, keyOf(ix, before, recId), keyOf(ix, after, recId)) }.filter { !it.second.contentEquals(it.third) }
        for ((ix, _, nk) in moves) if (ix.unique && indexEntries(ix).any { it.first.contentEquals(nk) }) error("$name: 索引 ${ix.name.ifEmpty { "主キー" }} に同じキーがある")
        for ((k, v) in changes) { val f = fields.first { it.name == k }; if (f.type == 3) encodeField(after, 0, f, v) }
        after.copyInto(dat, rowAt(n))
        for ((ix, ok, nk) in moves) { removeEntry(ix, ok, n + 1); insertEntry(ix, nk, n + 1) }
        dirty = true
    }

    /**
     * 行を消す(デキスパートの削除と同じ形。DSS014 の削除済みの行で確認):
     * 先頭 1 バイト=1、+1 に空き行の鎖の次(DAT 見出し +0x09 が鎖の先頭)、長い値は空に、索引から外し、Sys Deleted のキーを [1]+行番号に。
     * 古い長い値の区画は使わないまま残す。
     */
    fun delete(recId: Int) {
        val n = aliveRow(recId)
        val r = rowAt(n)
        val keys = indexes().map { ix -> ix to keyOf(ix, rowBytes(n), recId) }
        for ((ix, key) in keys) removeEntry(ix, key, n + 1)
        for (f in fields) if (f.type == 3) java.util.Arrays.fill(dat, r + f.off, r + f.off + 1 + f.size, 0)
        dat[r] = 1
        put32(dat, r + 1, i32(dat, 0x09))
        put32(dat, 0x09, n + 1)
        indexes().firstOrNull { it.slot == SLOT_DELETED }?.let { insertEntry(it, keyOf(it, rowBytes(n), recId), n + 1) }
        if (idx.isNotEmpty()) put32(idx, 0xF86, i32(idx, 0xF86) - 1)
        dirty = true
    }

    private var dirty = false

    fun save() {
        if (!dirty) return
        put32(dat, 0, i32(dat, 0) + 1)
        if (idx.isNotEmpty()) put32(idx, 0, i32(idx, 0) + 1)
        if (blbChanged) put32(blb, 0, i32(blb, 0) + 1)
        datFile.writeBytes(dat)
        if (idx.isNotEmpty()) idxFile.writeBytes(idx)
        if (blbChanged) blbFile.writeBytes(blb)
        dirty = false; blbChanged = false
    }

    // ---- 内部 ----

    private var blbChanged = false

    private fun encodeField(b: ByteArray, r: Int, f: Dns2Db.Field, v: Any?) {
        val p = r + f.off + 1
        java.util.Arrays.fill(b, p, p + f.size, 0)
        if (v == null) { b[r + f.off] = 0; return }
        b[r + f.off] = 1
        when (f.type) {
            1 -> { val s = (v as String).toByteArray(MS932); require(s.size < f.size) { "$name.${f.name}: 長すぎる(${s.size} バイト, 上限 ${f.size - 1})" }; s.copyInto(b, p) }
            3 -> { val data = when (v) { is ByteArray -> v; is String -> v.toByteArray(MS932); else -> error("$name.${f.name}: 長い値の型 ${v::class}") }
                   val (blk, id) = blobWrite(data); put32(b, p, blk); put32(b, p + 4, id) }
            4 -> b[p] = when (v) { is Boolean -> if (v) 1 else 0; is Int -> v.toByte(); else -> error("$name.${f.name}: 真偽の型") }
            5 -> le(b, p, 2).putShort((v as Int).toShort())
            6 -> put32(b, p, v as Int)
            7, 11 -> le(b, p, 8).putDouble((v as Number).toDouble())
            else -> error("$name.${f.name}: 型 ${f.type} は書けない")
        }
    }

    private fun blobWrite(data: ByteArray): Pair<Int, Int> {
        require(blb.size >= BLOCK && blb.size % BLOCK == 0) { "$name.BLB が無いか壊れている" }
        var maxId = 0
        for (b in 1 until blb.size / BLOCK) maxId = maxOf(maxId, i32(blb, b * BLOCK + 0x0A))
        val id = maxId + 1
        val first = blb.size / BLOCK
        val n = maxOf(1, (data.size + PAYLOAD - 1) / PAYLOAD)
        val add = ByteArray(n * BLOCK)
        for (k in 0 until n) {
            val o = k * BLOCK
            val take = minOf(PAYLOAD, data.size - k * PAYLOAD)
            put32(add, o, k)
            put32(add, o + 4, if (k == n - 1) 0 else first + k + 1)
            le(add, o + 8, 2).putShort(take.toShort())
            put32(add, o + 0x0A, id)
            if (k == 0) put32(add, o + 0x0E, data.size)
            data.copyInto(add, o + 0x12, k * PAYLOAD, k * PAYLOAD + take)
        }
        blb += add
        put32(blb, 0x0D, blb.size / BLOCK)
        blbChanged = true
        return first to id
    }

    private fun keyOf(ix: Index, row: ByteArray, recId: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        if (ix.slot == SLOT_DELETED) {
            out.write(row[0].toInt())
        } else for (no in ix.fieldNos) {
            val f = fields[no - 1]
            val has = row[f.off].toInt() != 0
            val p = f.off + 1
            out.write(if (has) 1 else 0)
            when (f.type) {
                6 -> out.write(if (has) beFlip(i32(row, p)) else ByteArray(4))
                5 -> { val v = le(row, p, 2).short.toInt(); out.write(if (has) byteArrayOf(((v shr 8) xor 0x80).toByte(), v.toByte()) else ByteArray(2)) }
                4 -> out.write(if (has) row[p].toInt() else 0)
                1 -> out.write(row, p, f.size)
                else -> error("$name: 索引の項目 ${f.name} の型 ${f.type} は扱えない")
            }
        }
        if (!ix.unique || ix.slot == SLOT_DELETED) out.write(beFlip(recId))
        val k = out.toByteArray()
        require(k.size == ix.keyLen) { "$name: 索引 ${ix.name.ifEmpty { "主キー" }} のキーの長さ ${k.size} が定義 ${ix.keyLen} と違う(形式の読み違い)" }
        return k
    }

    /** 根の葉ページの位置。1 枚の葉でなければ止める */
    private fun leaf(ix: Index): Int {
        val p = ix.root * PAGE
        require(p + PAGE <= idx.size) { "$name: 索引 ${ix.name} の根 ${ix.root} がファイルの外" }
        require(idx[p].toInt() == 3 && (3 until 0x0D).all { idx[p + it].toInt() == 0 }) {
            "$name: 索引 ${ix.name.ifEmpty { "主キー" }} が 1 枚の葉ではない(枝分かれした索引は書かない)"
        }
        return p
    }

    private fun insertEntry(ix: Index, key: ByteArray, pos: Int) {
        var root = ix.root
        if (root == 0) {
            root = i32(idx, 0x09)
            idx += ByteArray(PAGE)
            require(idx.size == (root + 1) * PAGE) { "$name.IDX: 空きページの位置が合わない" }
            idx[root * PAGE] = 3
            put32(idx, 0x09, root + 1)
            put32(idx, 0x0E + ix.slot * 0x78 + 0x56, root)
        }
        val p = leaf(ix.copy(root = root))
        val es = ix.keyLen + 4
        val n = u16(idx, p + 1)
        require(0x0D + (n + 1) * es <= PAGE) { "$name: 索引 ${ix.name} のページが一杯(枝分かれは書かない)" }
        var at = n
        for (k in 0 until n) if (compare(key, idx, p + 0x0D + k * es) < 0) { at = k; break }
        val from = p + 0x0D + at * es
        System.arraycopy(idx, from, idx, from + es, (n - at) * es)
        key.copyInto(idx, from)
        put32(idx, from + ix.keyLen, pos)
        le(idx, p + 1, 2).putShort((n + 1).toShort())
    }

    private fun removeEntry(ix: Index, key: ByteArray, pos: Int) {
        val p = leaf(ix)
        val es = ix.keyLen + 4
        val n = u16(idx, p + 1)
        val at = (0 until n).firstOrNull { k -> val o = p + 0x0D + k * es; compare(key, idx, o) == 0 && i32(idx, o + ix.keyLen) == pos }
            ?: error("$name: 索引 ${ix.name.ifEmpty { "主キー" }} に行 $pos のキーが無い(形式の読み違い)")
        val from = p + 0x0D + at * es
        System.arraycopy(idx, from + es, idx, from, (n - at - 1) * es)
        java.util.Arrays.fill(idx, p + 0x0D + (n - 1) * es, p + 0x0D + n * es, 0)
        le(idx, p + 1, 2).putShort((n - 1).toShort())
    }

    private fun compare(a: ByteArray, b: ByteArray, o: Int): Int {
        for (i in a.indices) { val d = (a[i].toInt() and 0xFF) - (b[o + i].toInt() and 0xFF); if (d != 0) return d }
        return 0
    }

    companion object {
        const val BLOCK = 512
        const val PAYLOAD = BLOCK - 0x12
        const val PAGE = 4096
        const val SLOT_DELETED = 31
        val MS932: Charset = Charset.forName("MS932")

        fun open(db: File, name: String) = Dns2Table(name, File(db, "$name.DAT"), File(db, "$name.IDX"), File(db, "$name.BLB")).also {
            require(File(db, "$name.DAT").isFile) { "表が無い: $name" }
        }

        private fun le(b: ByteArray, o: Int, n: Int) = ByteBuffer.wrap(b, o, n).order(ByteOrder.LITTLE_ENDIAN)
        internal fun u16(b: ByteArray, o: Int) = le(b, o, 2).short.toInt() and 0xFFFF
        internal fun i32(b: ByteArray, o: Int) = le(b, o, 4).int
        internal fun put32(b: ByteArray, o: Int, v: Int) { le(b, o, 4).putInt(v) }
        internal fun beFlip(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v xor Int.MIN_VALUE).array()

        /** 日時(西暦 1 年 1 月 1 日を 1 日目とするミリ秒, 現地時刻)。取り込み記録 16:30:40.974 = 6.3929406640974E13 で確認 */
        fun timestamp(t: LocalDateTime): Double {
            val base = LocalDateTime.of(1, 1, 1, 0, 0)
            return (ChronoUnit.MILLIS.between(base, t) + 86_400_000L).toDouble()
        }
    }
}
