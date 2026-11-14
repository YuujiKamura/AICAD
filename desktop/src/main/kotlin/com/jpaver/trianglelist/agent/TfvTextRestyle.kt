package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.TfvContainer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.hypot

/**
 * tfv の文字の「字の幅・文字間隔」を、劣化する前の図面の値に戻す。
 *
 * 経緯(2026-11-14): 完成図面の第1号・第4号・第5号は、旧 AICAD が書いた SFC を CADWe'll で開いて tfv に保存し直した
 * もの。旧 AICAD は横書きの文字範囲幅を推定値で書いていたので、字の幅と間隔が元の値でなくなった(表題欄の工事名の行が
 * 91.8mm → 97.4mm、「路線名」の均等割付が消えて 15.4mm → 10.3mm)。図面にはその後の編集が入っているので丸ごとは
 * 戻せない。文字を 1 つずつ元の図面と突き合わせ、字の幅(+48)と間隔(+56)の 8 バイトずつだけを書き換える。
 *
 * 文字レコードの本体: +16 x、+24 y、+32 角度、+40 文字高、+48 字の幅、+56 文字間隔、+74 bit0 縦書き(TfvDecoder / TfvTextStyles と同じ)。
 * 書き換えるのは +48 と +56 だけ。レコードの長さは変わらないので、ほかのバイトは動かない。
 */
object TfvTextRestyle {
    private val MS932: Charset = Charset.forName("MS932")
    private val FONT_MS_GOTHIC = "ＭＳ ゴシック".toByteArray(MS932)
    private const val T_TEXT = 112

    data class Text(val text: String, val x: Double, val y: Double, val height: Double, val width: Double,
                    val spacing: Double, val vertical: Boolean, val align: Int = 0)

    /** 1 文字ぶんの結果。how: matched(元の図面の同じ文字) / ratio(同じ文字高の多数派の比) / kept(手がかり無し、そのまま) */
    data class Row(val text: String, val height: Double, val oldWidth: Double, val oldSpacing: Double,
                   val newWidth: Double, val newSpacing: Double, val how: String,
                   /** 向きを元に戻す時だけ: 元の図面の文字(位置・縦書き・配置コードを写す) */
                   val direction: Text? = null) {
        val changed get() = direction != null || abs(oldWidth - newWidth) > 1e-9 || abs(oldSpacing - newSpacing) > 1e-9
    }

    class Result(val bytes: ByteArray, val rows: List<Row>) {
        val matched get() = rows.count { it.how == "matched" }
        val byRatio get() = rows.count { it.how == "ratio" }
        val kept get() = rows.count { it.how == "kept" }
        val redirected get() = rows.count { it.direction != null }
        val changed get() = rows.count { it.changed }
        fun oneLine() = "texts=${rows.size} matched=$matched ratio=$byRatio kept=$kept redirected=$redirected changed=$changed"
    }

    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double
    private fun putF64(b: ByteArray, o: Int, v: Double) { ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v) }

    /** 図形の本体の位置(塊の種類 3、`1e 長さ 0f 長さ <本体>`)。文字でなければ null */
    private fun textBody(d: ByteArray): Pair<Int, Int>? {
        if (d.size < 10 || d[0] != 0x1E.toByte() || d[5] != 0x0F.toByte()) return null
        val len = i32(d, 1)
        if (i32(d, 6) != len || len < 80 || 10 + len > d.size) return null
        if ((i32(d, 10) and 0xFF) != T_TEXT) return null
        return 10 to len
    }

    private fun readText(d: ByteArray, p: Int, len: Int): Text? {
        val end = p + len
        var f = -1
        var i = p
        while (i <= end - FONT_MS_GOTHIC.size) { if (FONT_MS_GOTHIC.indices.all { d[i + it] == FONT_MS_GOTHIC[it] }) { f = i; break }; i++ }
        if (f < p + 76) return null
        var nul = f + FONT_MS_GOTHIC.size
        while (nul < end && d[nul] != 0.toByte()) nul++
        if (nul >= end) return null
        var te = nul + 1
        while (te < end && d[te] != 0.toByte()) te++
        if (te <= nul + 1) return null
        val s = String(d, nul + 1, te - nul - 1, MS932).removeSuffix("\n").replace("\n", " ")
        return Text(s, f64(d, p + 16), f64(d, p + 24), f64(d, p + 40), f64(d, p + 48), f64(d, p + 56), (d[p + 74].toInt() and 1) != 0,
            d[f - 1].toInt() and 0xFF)
    }

    /** 旧 AICAD の SFC が持っていた字の幅の推定値(文字高に対する比)。CADWe'll がこれを tfv に保存した */
    const val DEGRADED_RATIO = 1.0607

    /** 劣化した文字の印: 字の幅が文字高の [DEGRADED_RATIO] 倍(±0.5%)で、間隔が 0 */
    fun degraded(t: Text) = t.height > 0.0 && abs(t.width / t.height - DEGRADED_RATIO) <= 0.005 && abs(t.spacing) <= 1e-9

    /** 向きを戻す時に、元の文字を探す範囲(文字高の何倍まで離れていてよいか) */
    const val DIRECTION_REACH = 12.0

    private fun alignPos(d: ByteArray, p: Int, len: Int): Int {
        val end = p + len
        var i = p
        while (i <= end - FONT_MS_GOTHIC.size) { if (FONT_MS_GOTHIC.indices.all { d[i + it] == FONT_MS_GOTHIC[it] }) return i - 1; i++ }
        error("文字レコードに書体名が無い")
    }

    /** 図面の文字を、ファイルの中の並び順で */
    fun texts(bytes: ByteArray): List<Text> {
        val c = TfvContainer.read(bytes) ?: error("not a readable tfv")
        val out = mutableListOf<Text>()
        c.sections.forEach { s -> s?.forEach { ch ->
            if (!ch.compressed) return@forEach
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@forEach
            for (x in inner) {
                if (x.tag != 3) continue
                val (p, len) = textBody(x.data) ?: continue
                readText(x.data, p, len)?.let { out += it }
            }
        } }
        return out
    }

    /** 突き合わせの鍵: 旧 AICAD が置き換えた文字(Ⅱ→2、半角カナ→全角 など)と前後の空白の違いを吸収する */
    fun key(s: String) = DenshiTextChars.normalize(s).filterNot { it == ' ' || it == '　' }

    private fun r6(v: Double) = Math.round(v * 1e6) / 1e6

    /**
     * [current] の各文字の字の幅・間隔を決める。
     * 1. 元の図面に同じ文字列(鍵が同じ)・同じ向きの文字があれば、いちばん近い位置のものを 1 対 1 で当て、
     *    「字の幅/文字高」「間隔/文字高」の比を今の文字高に掛ける(文字高が基準値に寄せられていても比は保つ)。
     * 2. 無ければ、対応が付いた文字のうち同じ文字高で最も多い比を当てる。
     * 3. それも無ければ変えない。
     */
    fun plan(current: List<Text>, original: List<Text>): List<Row> {
        val pool = original.withIndex().groupBy { key(it.value.text) to it.value.vertical }.mapValues { it.value.toMutableList() }
        val assigned = arrayOfNulls<Text>(current.size)
        // 候補の少ない鍵から、近い順に 1 対 1 で当てる
        for ((k, idx) in current.withIndex().groupBy { key(it.value.text) to it.value.vertical }) {
            val cands = pool[k] ?: continue
            val pairs = idx.flatMap { c -> cands.map { o -> Triple(c.index, o, hypot(c.value.x - o.value.x, c.value.y - o.value.y)) } }.sortedBy { it.third }
            val usedC = HashSet<Int>(); val usedO = HashSet<Int>()
            for ((ci, o, _) in pairs) {
                if (ci in usedC || o.index in usedO) continue
                usedC += ci; usedO += o.index; assigned[ci] = o.value
            }
            // 元の図面より数が多い時(同じ文字を足した)は、同じ鍵の元の文字の比をそのまま使う
            for (c in idx) if (assigned[c.index] == null) assigned[c.index] = cands.minByOrNull { hypot(c.value.x - it.value.x, c.value.y - it.value.y) }?.value
        }
        // 向きが元と違う文字(縦書きが SFC 経由で横書きになった): 同じ文字列・同じ文字高で、向きだけ違う元の文字が
        // 近く([DIRECTION_REACH] × 文字高 以内)にあれば、それを当てて向きごと戻す。
        val redirect = arrayOfNulls<Text>(current.size)
        val usedOriginal = HashSet<Int>()
        current.forEachIndexed { i, c ->
            if (assigned[i] != null) return@forEachIndexed
            val o = pool[key(c.text) to !c.vertical]?.filter { it.index !in usedOriginal && abs(it.value.height - c.height) <= 1e-6 * maxOf(1.0, c.height) &&
                hypot(c.x - it.value.x, c.y - it.value.y) <= DIRECTION_REACH * c.height }?.minByOrNull { hypot(c.x - it.value.x, c.y - it.value.y) } ?: return@forEachIndexed
            usedOriginal += o.index; assigned[i] = o.value; redirect[i] = o.value
        }
        fun ratios(c: Text, o: Text) = (o.width / o.height) to (o.spacing / o.height)
        val byHeight = HashMap<Double, MutableMap<Pair<Double, Double>, Int>>()
        current.forEachIndexed { i, c ->
            val o = assigned[i] ?: return@forEachIndexed
            if (o.height <= 0.0 || c.vertical || redirect[i] != null) return@forEachIndexed
            val (rw, rs) = ratios(c, o)
            byHeight.getOrPut(r6(c.height)) { HashMap() }.merge(r6(rw) to r6(rs), 1, Int::plus)
        }
        return current.mapIndexed { i, c ->
            val o = assigned[i]
            if (o != null && o.height > 0.0) {
                val (rw, rs) = ratios(c, o)
                Row(c.text, c.height, c.width, c.spacing, rw * c.height, rs * c.height, "matched", redirect[i])
            } else {
                // 元の図面に無い文字は、劣化の印(字の幅が文字高の DEGRADED_RATIO 倍・間隔 0)がある時だけ直す。
                // 劣化の後で足した文字(「完成図面」など)は書いた人の様式のまま残す。直すと字の幅が文字の枠を越え、
                // CADWe'll が折り返す(2026-11-14 に第1号の「完成図面」を 3500 → 4025 にして折り返させた)。
                val best = if (c.vertical || !degraded(c)) null else byHeight[r6(c.height)]?.maxByOrNull { it.value }?.key
                if (best != null) Row(c.text, c.height, c.width, c.spacing, best.first * c.height, best.second * c.height, "ratio")
                else Row(c.text, c.height, c.width, c.spacing, c.width, c.spacing, "kept")
            }
        }
    }

    /** [current] の字の幅・間隔を [original] に合わせて書き換えた tfv と、文字ごとの結果 */
    fun restyle(current: ByteArray, original: ByteArray): Result {
        val rows = plan(texts(current), texts(original))
        val c = TfvContainer.read(current) ?: error("not a readable tfv")
        var n = 0
        val sections = c.sections.map { s -> s?.map { ch ->
            if (!ch.compressed) return@map ch
            val inner = TfvContainer.innerChunks(ch.payload()) ?: return@map ch
            var changed: MutableList<TfvContainer.Chunk>? = null
            inner.forEachIndexed { j, x ->
                if (x.tag != 3) return@forEachIndexed
                val (p, len) = textBody(x.data) ?: return@forEachIndexed
                if (readText(x.data, p, len) == null) return@forEachIndexed
                val row = rows[n++]
                if (!row.changed) return@forEachIndexed
                val nd = x.data.copyOf().also { putF64(it, p + 48, row.newWidth); putF64(it, p + 56, row.newSpacing) }
                row.direction?.let { o -> // 位置・縦書きの印・配置コードを元の文字から写す
                    putF64(nd, p + 16, o.x); putF64(nd, p + 24, o.y)
                    nd[p + 74] = ((nd[p + 74].toInt() and 1.inv()) or (if (o.vertical) 1 else 0)).toByte()
                    nd[alignPos(nd, p, len)] = o.align.toByte()
                }
                (changed ?: inner.toMutableList().also { changed = it })[j] = TfvContainer.Chunk(x.tag, x.section, nd)
            }
            changed?.let { ch.withPayload(TfvContainer.joinChunks(it)) } ?: ch
        } }
        check(n == rows.size) { "文字の数が合わない: 書き換え $n / 計画 ${rows.size}" }
        return Result(if (rows.none { it.changed }) current else TfvContainer(c.header, sections).write(), rows)
    }

    fun tsv(rows: List<Row>) = buildString {
        append("how\ttext\theight\told_width\told_spacing\tnew_width\tnew_spacing\n")
        for (r in rows) append("${r.how}\t${r.text}\t${r.height}\t${r.oldWidth}\t${r.oldSpacing}\t${r.newWidth}\t${r.newSpacing}\n")
    }
}
