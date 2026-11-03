package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * デキスパートの電子納品支援(DNS2)のデータベース(`DSSnnn/DNS2/DB` の .DAT と .BLB)を読む。読み取り専用。
 *
 * 形式は公開されていない(DBISAM 系と推定)。2026-11-03 に過去の工事(2025 上古閑 = DSS014)の実データで確かめた形:
 * - 表(.DAT): 行の先頭 8 バイトは行の管理情報(+4 に行番号)。先頭 0x80 から 0x300 バイトおきに項目定義。+1 名前の長さ, +2 名前, +0x53 型, +0x55 文字数, +0x57 行内の大きさ, +0x59 行内の位置。
 *   型: 1=文字列(cp932, NUL 終端) 3=長い値(BLOB 参照 8 バイト) 4=真偽 5=短整数 6=整数 7/11=実数・日時(double)。
 *   行は項目定義の直後から(最後の項目の位置 + 大きさ + 1)バイトおき。各項目の直前 1 バイトが値あり(≠0)/空(0)。
 *   **ファイルは本来の長さより 1 バイト短い**(最後の 1 バイトが省かれる)。行数 = (長さ - 行の開始 + 1) / 行の大きさ。
 *   (取り込み前後の差分で確認: Docs 7807→7887 バイト = 80 バイトの行 1 つ。最後の行を読むには 1 バイト補う)
 * - 長い値(.BLB): 512 バイトの区画。行の参照 8 バイト = (区画番号 int, 値の番号 int)。区画の +14 に長さ(4)、+18 から値。
 * - 主な表: `Docs`(DocID, FldID, InfoID, DocType) / `Folders`(FldID, ParentID, Name[BLOB]) / `Files`(FileID, DocID, FileName, SourceFileName) /
 *   `DrawS02`・`DrawF02`(図面情報: 図面名・ライフサイクル・整理番号・番号・改訂・作成者・縮尺 …) / `Plan02` `Meet02` `Othrs02` / `IndexTbl`(表ごとの番号の最大値)。
 *   DocType: 2=発注・変更図面(DRAWINGS), 4=打合せ簿(MEET, Meet02), 5=施工計画書(PLAN), 6=完成図(DRAWINGF), 7=その他(OTHRS, Othrs02。熊本市では週報)。取り込んだファイルの実体は `DNS2/DOCS/<FileName>`。
 *
 * 書き込みは Dns2Table / Dns2Register(この読み手は読むだけ)。削除済みの行は飛ばす。
 */
object Dns2Db {

    data class Field(val name: String, val type: Int, val chars: Int, val size: Int, val off: Int)
    data class Table(val fields: List<Field>, val rows: List<Map<String, Any?>>, val rowSize: Int, val dataStart: Int)

    private val MS932: Charset = Charset.forName("MS932")
    const val FIELD_START = 0x80
    const val FIELD_STRIDE = 0x300
    const val BLOB_BLOCK = 512

    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double

    fun fields(b: ByteArray): List<Field> {
        val out = mutableListOf<Field>()
        var o = FIELD_START
        while (o + 0x5B <= b.size) { // 行が0件の表は最後の項目定義が途中で切れる(実データ DSS017 で確認)
            val ln = b[o + 1].toInt() and 0xFF
            if (ln == 0 || o + 2 + ln > b.size) break
            val nameBytes = b.copyOfRange(o + 2, o + 2 + ln)
            if (!nameBytes.all { it in 33..126 }) break
            out += Field(String(nameBytes, Charsets.US_ASCII), b[o + 0x53].toInt() and 0xFF, u16(b, o + 0x55), u16(b, o + 0x57), u16(b, o + 0x59))
            o += FIELD_STRIDE
        }
        return out
    }

    /** 長い値(.BLB)の読み手。参照は (区画番号, 値の番号) */
    class Blobs(private val b: ByteArray?) {
        fun read(ptr: ByteArray?): String? {
            if (b == null || ptr == null || ptr.size < 8) return null
            val blk = i32(ptr, 0)
            val o = blk * BLOB_BLOCK
            if (blk <= 0 || o + 18 > b.size) return null
            val len = i32(b, o + 14)
            if (len < 0 || len > b.size) return null
            val out = java.io.ByteArrayOutputStream()
            var k = 0
            while (out.size() < len) {
                val start = o + BLOB_BLOCK * k + 18
                if (start >= b.size) break
                val take = minOf(len - out.size(), BLOB_BLOCK - 18, b.size - start)
                out.write(b, start, take)
                k++
            }
            return String(out.toByteArray(), MS932)
        }
    }

    fun readTable(dat: File, blb: File? = null): Table? {
        if (!dat.isFile) return null
        val b = dat.readBytes() + ByteArray(1) // 省かれている最後の 1 バイトを補う
        val fs = fields(b)
        if (fs.isEmpty()) return null
        val start = FIELD_START + fs.size * FIELD_STRIDE
        val size = fs.last().off + fs.last().size + 1
        val blobs = Blobs(blb?.takeIf { it.isFile }?.readBytes())
        val rows = mutableListOf<Map<String, Any?>>()
        var o = start
        while (o + size <= b.size) {
            if (b[o - 1].toInt() == 1) { o += size; continue } // 行の先頭 1 バイト(= ここでの o-1)が 1 なら削除済み(Dns2Table 参照)
            val row = linkedMapOf<String, Any?>()
            for (f in fs) {
                val has = b[o + f.off - 1].toInt() != 0
                row[f.name] = if (!has) null else when (f.type) {
                    1 -> { val raw = b.copyOfRange(o + f.off, o + f.off + f.size); String(raw, 0, raw.indexOf(0).let { if (it < 0) raw.size else it }, MS932) }
                    3 -> blobs.read(b.copyOfRange(o + f.off, o + f.off + 8))
                    4 -> b[o + f.off].toInt()
                    5 -> ByteBuffer.wrap(b, o + f.off, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                    6 -> i32(b, o + f.off)
                    7, 11 -> f64(b, o + f.off)
                    else -> null
                }
            }
            rows += row
            o += size
        }
        return Table(fs, rows, size, start)
    }

    data class Doc(val docId: Int, val type: Int, val folder: String, val infoId: Int?, val files: List<Pair<String, String?>>, val info: Map<String, Any?>?)

    /** DocType → その種類の情報の表。上古閑(DSS014)で確認できた分のみ(6=完成図 DrawF02 は 2026-11-03 の DSS017 への取り込みで確認) */
    val INFO_TABLE = mapOf(2 to "DrawS02", 4 to "Meet02", 5 to "Plan02", 6 to "DrawF02", 7 to "Othrs02")

    /** 書類の一覧(種類・フォルダの道筋・情報の表の行・取り込んだファイル)。DB フォルダ = `DSSnnn/DNS2/DB` */
    /** フォルダの道筋(FldID → 「施工計画書 / 主要資材」)。種類の一番上(ParentID 2〜7)は行が無いので含まない */
    fun folderPaths(db: File): Map<Int, String> {
        val folders = readTable(File(db, "Folders.DAT"), File(db, "Folders.BLB"))?.rows?.associateBy { it["FldID"] as Int } ?: emptyMap()
        fun path(fid: Int): String {
            val names = mutableListOf<String>(); var id: Int? = fid; val seen = HashSet<Int>()
            while (id != null && id in folders && seen.add(id)) { val f = folders.getValue(id); names += (f["Name"] as String?)?.trim() ?: "($id)"; id = f["ParentID"] as Int? }
            return if (names.isEmpty()) "($fid)" else names.reversed().joinToString(" / ")
        }
        return folders.keys.associateWith { path(it) }
    }

    fun documents(db: File): List<Doc> {
        fun t(name: String) = readTable(File(db, "$name.DAT"), File(db, "$name.BLB"))
        val paths = folderPaths(db)
        fun path(fid: Int) = paths[fid] ?: "($fid)"
        val files = t("Files")?.rows?.groupBy { it["DocID"] as Int? } ?: emptyMap()
        val infoCache = HashMap<String, Map<Int, Map<String, Any?>>>()
        fun info(type: Int, id: Int?): Map<String, Any?>? {
            val name = INFO_TABLE[type] ?: return null
            val tbl = infoCache.getOrPut(name) { t(name)?.rows?.filter { it["InfoID"] != null }?.associateBy { it["InfoID"] as Int } ?: emptyMap() }
            return id?.let { tbl[it] }
        }
        return (t("Docs")?.rows ?: emptyList()).map { d ->
            val type = d["DocType"] as Int? ?: -1
            val fid = d["FldID"] as Int? ?: -1
            val infoId = d["InfoID"] as Int?
            Doc(d["DocID"] as Int? ?: -1, type, path(fid), infoId,
                files[d["DocID"] as Int?].orEmpty().map { (it["FileName"] as String? ?: "") to it["SourceFileName"] as String? }, info(type, infoId))
        }
    }
}
