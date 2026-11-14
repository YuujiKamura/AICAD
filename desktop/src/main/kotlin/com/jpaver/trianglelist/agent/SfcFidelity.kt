package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.TfvCodes
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * tfv(正本)と、そこから変換した SFC の「要素が落ちていないか」を件数で突き合わせる(忠実度の件数表)。
 *
 * 2026-11 の方針: 図面変換の完了条件はチェック通過ではなく、原本の要素が落ちていないこと(件数表 + 並べ見)。
 *
 * 突き合わせの段取り:
 * 1. tfv の図形レコードを [TfvDecoder] とは別に数える([census])。非表示レイヤの図形・デコーダが読めない図形もここで見える。
 * 2. [TfvDecoder] で読んだ図形に番号を付け、[DenshiPipeline.convert] と同じ手順(輪郭の余白補正 → 自動修正 → 輪郭への寄せ → SFC 書き出し)を
 *    やり直して([replay])、どの図形がどの段で落ちたか・SFC のどのレイヤ/色/線種/線幅になるかを 1 件ずつ決める。
 * 3. 実際の SFC を独自に読み([readSfc]、SfcParser は線種・線幅を捨て紙外を落とすので使わない)、2 の期待と
 *    図形種別 × レイヤ × 色 × 線種 × 線幅 で比べる。期待より少ない = 説明のつかない欠落(NG)。
 *
 * 判定: NG = 説明のつかない欠落あり。WARN = 非表示以外の理由で落ちた図形(自動修正・読めない)や説明のつかない余分がある。OK = 差は非表示レイヤ分だけ。
 * AICAD 以外(CADWe'll など)が書いた SFC は手順をやり直せないので、tfv の値そのものを期待にする(参考)。
 */
object SfcFidelity {

    /**
     * FILL = tfv の塗り(種別 56 の折れ線に印 0x40000000、[TfvCodes.FILL_FLAG])。横断図(1) の矢印の黒塗り 6 件 = CADWe'll の SFC の fill_area_style_colour 6 件。
     * 種別 57(長さ 72)は塗り・寸法の局所座標で図形ではない(2026-11-13)。
     */
    enum class Kind(val label: String) { LINE("線"), CIRCLE("円"), ARC("円弧"), POLYLINE("折れ線"), TEXT("文字"), FILL("塗り"), OTHER("その他") }

    /** 突き合わせの単位。色・線種・線幅は SXF の番号(文字は線種・線幅 0) */
    data class Key(val kind: Kind, val layer: String, val colour: Int, val lineType: Int, val width: Int) : Comparable<Key> {
        override fun compareTo(other: Key) = compareValuesBy(this, other, { it.kind }, { it.layer }, { it.colour }, { it.lineType }, { it.width })
        fun cells() = "${kind.label} | $layer | ${colour} | ${lineType} | ${width}"
    }

    // ---- SFC を読む ---------------------------------------------------------------------------------

    /** [sfig] = 所属する部分図の名前(sfig_org_feature は直前の要素群を閉じる。無ければ null) */
    data class SfcShape(val id: Int, val featureType: String, val key: Key, val text: String?, val sfig: String? = null,
                        /** CADWe'll の属性の部分図($$ATRU$$、用紙の背景色)の塗りと、その境界(複合曲線と構成要素) */
                        val attribute: Boolean = false)
    data class SfcInventory(val shapes: List<SfcShape>, val layers: List<String>, val producer: String?) {
        val byAicad: Boolean get() = producer == "AICAD"
    }

    private val SHAPE_KINDS = mapOf(
        "line_feature" to Kind.LINE, "circle_feature" to Kind.CIRCLE, "arc_feature" to Kind.ARC,
        "polyline_feature" to Kind.POLYLINE, "text_string_feature" to Kind.TEXT,
    )
    /** 図形として数える「その他」の feature(宣言・レイヤ表・用紙・部分図の置き方は数えない) */
    private val OTHER_DRAWABLE = setOf(
        "point_marker_feature", "ellipse_feature", "ellipse_arc_feature", "spline_feature", "clothoid_feature",
        "externally_defined_symbol_feature", "linear_dim_feature", "curve_dim_feature", "angular_dim_feature", "radius_dim_feature",
        "diameter_dim_feature", "label_feature", "balloon_feature", "externally_defined_hatch_feature", "fill_area_style_colour_feature",
        "fill_area_style_hatching_feature", "fill_area_style_tiles_feature", "composite_curve_org_feature",
    )

    fun readSfc(text: String): SfcInventory {
        val feats = SfcConversionRecord.scan(text)
        val layers = feats.filter { it.second == "layer_feature" }.map { unquote(args(it.third).getOrElse(0) { "" }) }
        fun layerName(raw: String?): String { val n = raw?.let(::unquote)?.toIntOrNull(); return n?.let { layers.getOrNull(it - 1) } ?: "?${raw ?: ""}" }
        val owner = arrayOfNulls<String>(feats.size)
        run { var next: String? = null; for (i in feats.indices.reversed()) { if (feats[i].second == "sfig_org_feature") next = unquote(args(feats[i].third).getOrElse(0) { "" }); owner[i] = next } }
        // 背景色: 属性の部分図に属する externally_defined_hatch と、その直前の複合曲線 1 つ(+ 構成要素)。塗りの境界の複合曲線は同じ範囲に並ぶが対象外
        val attr = BooleanArray(feats.size)
        for (h in feats.indices) {
            if (feats[h].second != "externally_defined_hatch_feature" || owner[h]?.startsWith(ATTR_SFIG) != true) continue
            attr[h] = true
            val c = (h - 1 downTo 0).firstOrNull { feats[it].second == "composite_curve_org_feature" } ?: continue
            if (owner[c] != owner[h]) continue
            attr[c] = true
            var m = c - 1
            while (m >= 0 && feats[m].second != "composite_curve_org_feature" && owner[m] == owner[h] && feats[m].second in COMPOSITE_MEMBERS) { attr[m] = true; m-- }
        }
        val shapes = feats.withIndex().mapNotNull { (i, f) ->
            val (id, type, raw) = f
            val a = args(raw)
            val kind = SHAPE_KINDS[type]
            when {
                kind == Kind.TEXT -> SfcShape(id, type, Key(kind, layerName(a.getOrNull(0)), num(a.getOrNull(1)), 0, 0), unquote(a.getOrElse(3) { "" }), owner[i], attr[i])
                kind != null -> SfcShape(id, type, Key(kind, layerName(a.getOrNull(0)), num(a.getOrNull(1)), num(a.getOrNull(2)), num(a.getOrNull(3))), null, owner[i], attr[i])
                type in OTHER_DRAWABLE -> {
                    val layer = if (type == "composite_curve_org_feature") "-" else layerName(a.getOrNull(0))
                    SfcShape(id, type, otherKey(layer, type), null, owner[i], attr[i])
                }
                else -> null
            }
        }
        // FILE_NAME(名前, 日時, (作成者), (組織), 版, 作成ソフト, 承認) の 6 番目
        val producer = Regex("""FILE_NAME\((.*?)\);""", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)
            ?.let { args(it.replace("\r", "").replace("\n", "")).getOrNull(5)?.let(::unquote) }
        return SfcInventory(shapes, layers, producer)
    }

    private const val ATTR_SFIG = "$$" + "ATRU$$"
    private val COMPOSITE_MEMBERS = setOf("polyline_feature", "arc_feature", "ellipse_arc_feature", "spline_feature", "clothoid_feature", "line_feature")

    internal fun otherKey(layer: String, featureType: String) = Key(Kind.OTHER, "$layer ($featureType)", 0, 0, 0)

    private fun num(s: String?): Int = s?.let(::unquote)?.trim()?.toDoubleOrNull()?.toInt() ?: 0

    /** feature の引数をトップレベルのカンマで分ける(\'..\' と '..' の中、括弧の中は分けない) */
    internal fun args(raw: String): List<String> {
        val out = mutableListOf<String>()
        var quoted = false; var depth = 0; var start = 0; var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length && raw[i + 1] == '\'') { quoted = !quoted; i += 2; continue }
            if (c == '\'') quoted = !quoted
            else if (!quoted) when (c) { '(' -> depth++; ')' -> depth--; ',' -> if (depth == 0) { out += raw.substring(start, i); start = i + 1 } }
            i++
        }
        out += raw.substring(start)
        return out.map { it.trim() }
    }

    internal fun unquote(s: String): String {
        val t = s.trim()
        return when {
            t.startsWith("\\'") && t.endsWith("\\'") && t.length >= 4 -> t.substring(2, t.length - 2)
            t.startsWith("'") && t.endsWith("'") && t.length >= 2 -> t.substring(1, t.length - 1)
            else -> t
        }
    }

    // ---- tfv の図形レコードを数える(TfvDecoder とは別の数え方) -----------------------------------------

    /** tfv の図形レコード 1 件。[kind] が null は図形の形に当てはまらなかったレコード */
    data class TfvRecord(val kind: Kind?, val rawType: String, val layerId: Int, val layer: String, val hidden: Boolean,
                         val colour: Int, val lineType: Int, val width: Int, val text: String?,
                         /** 塗りの直後にある、塗りと同じ頂点の普通の折れ線(塗りの輪郭)。CADWe'll の SFC では複合曲線の構成要素になる */
                         val fillBoundary: Boolean = false,
                         /** 測点ポイント(長さ 32・種別 8)。デコーダは半径 250 の円にする。CADWe'll の SFC では point_marker_feature */
                         val pointMarker: Boolean = false,
                         /** 円・円弧の中心と半径(小数 3 桁)。デコーダの読んだ円・円弧と 1 件ずつ照らす */
                         val geom: String? = null)
    data class TfvCensus(val records: List<TfvRecord>, val source: String) {
        val shapes get() = records.filter { it.kind != null }
        val unclassified get() = records.filter { it.kind == null }
    }

    private val MARKER = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)
    private val MS932: Charset = Charset.forName("MS932")
    private val FONT = "ＭＳ ゴシック".toByteArray(MS932)

    /**
     * tfv の塊を [TfvContainer] で分けて(圧縮は展開して)、図形レコードの印を数える。座標の範囲・書体の有無は見ない
     * (= デコーダが黙って落とす図形もここでは数に入る)。塊の形が読めない tfv だけ、zlib の頭を探して展開する。
     */
    fun census(bytes: ByteArray): TfvCensus {
        val layers = TfvDecoder().layersOf(bytes).associateBy { it.id }
        val container = TfvContainer.read(bytes)
        val buffers: List<ByteArray>; val source: String
        if (container != null) {
            buffers = container.sections.filterNotNull().flatten().map { runCatching { it.payload() }.getOrElse { ByteArray(0) } }
            source = "container"
        } else {
            buffers = bruteInflate(bytes); source = "zlib-scan"
        }
        val out = mutableListOf<TfvRecord>()
        for (buf in buffers) {
            var p = 0
            var lastFill: ByteArray? = null
            while (p <= buf.size - 14) {
                val len = recordLen(buf, p)
                if (len == null) { p++; continue }
                val tval = i32(buf, p + 14); val tt = tval and 0xFF
                val layerId = u16(buf, p + 18)
                val layer = layers[layerId]
                val name = layer?.name ?: "?$layerId"
                val hidden = layer != null && !layer.visible
                // TfvDecoder.decode の when と同じ順で種別を決める(座標は見ない)
                val kind: Kind? = when {
                    len == 32 && tt == 8 -> Kind.CIRCLE
                    len == 32 -> null
                    len == 0x28 -> when (tval) { 24, 32 -> Kind.LINE; 64 -> Kind.CIRCLE; else -> null }
                    len == 0x30 -> Kind.LINE
                    len == 72 -> when (tt) { TfvCodes.TYPE_POLY3 -> if (tval and TfvCodes.FILL_FLAG != 0) Kind.FILL else Kind.POLYLINE; TfvCodes.TYPE_ARC -> Kind.ARC; else -> null }
                    len > 72 && (len - 24) % 16 == 0 && tt != 112 -> { val n = i32(buf, p + 30)
                        if (n == (len - 24) / 16 && n in 2..10000) (if (tval and TfvCodes.FILL_FLAG != 0 && n >= 3) Kind.FILL else Kind.POLYLINE) else null }
                    tt == 112 -> Kind.TEXT
                    else -> null
                }
                val c = buf[p + 22].toInt() and 0xFF; val lt = buf[p + 26].toInt() and 0xFF; val w = buf[p + 28].toInt() and 0xFF
                out += TfvRecord(
                    kind, "len=$len type=$tt", layerId, name, hidden,
                    TfvCodes.COLOUR_TO_SXF[c] ?: 8,
                    if (kind == Kind.TEXT) 0 else TfvCodes.LINETYPE_TO_SXF[lt] ?: 1,
                    if (kind == Kind.TEXT) 0 else TfvCodes.WIDTH_TO_SXF[w] ?: 0,
                    if (kind == Kind.TEXT) textOf(buf, p, len) else null,
                    kind == Kind.POLYLINE && lastFill != null && polyBytes(buf, p, len).contentEquals(lastFill),
                    len == 32 && tt == 8,
                    when {
                        len == 32 && tt == 8 -> geomSig(f64(buf, p + 30), f64(buf, p + 38), 250.0)
                        kind == Kind.CIRCLE || kind == Kind.ARC -> geomSig(f64(buf, p + 30), f64(buf, p + 38), f64(buf, p + 46))
                        else -> null
                    },
                )
                lastFill = if (kind == Kind.FILL) polyBytes(buf, p, len) else null
                p += 14 + len
            }
        }
        return TfvCensus(out, source)
    }

    /** 折れ線レコードの頂点部分(+30 から末尾)。塗りと輪郭の頂点が同じかを比べる用 */
    private fun polyBytes(buf: ByteArray, p: Int, len: Int): ByteArray = buf.copyOfRange(p + 30, p + 14 + len)

    private fun recordLen(buf: ByteArray, p: Int): Int? {
        for (k in MARKER.indices) if (buf[p + k] != MARKER[k]) return null
        if (buf[p + 9] != 0x0F.toByte()) return null
        val len = i32(buf, p + 5)
        if (i32(buf, p + 10) != len || len < 16 || p + 14 + len > buf.size) return null
        return len
    }

    private fun textOf(buf: ByteArray, p: Int, len: Int): String? {
        val s = p + 14; val e = s + len
        var f = -1
        var i = s
        while (i <= e - FONT.size) { if ((FONT.indices).all { buf[i + it] == FONT[it] }) { f = i; break }; i++ }
        if (f < 0) return null
        var nul = f + FONT.size
        while (nul < e && buf[nul] != 0.toByte()) nul++
        val ts = nul + 1; var te = ts
        while (te < e && buf[te] != 0.toByte()) te++
        if (te <= ts) return null
        return String(buf.copyOfRange(ts, te), MS932).removeSuffix("\n").replace("\n", " ")
    }

    private fun bruteInflate(data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < data.size - 2) {
            if (data[pos] == 0x78.toByte() && data[pos + 1] == 0x9C.toByte()) {
                val r = runCatching { TfvContainer.inflate(data.copyOfRange(pos, data.size)) }.getOrNull()
                if (r != null && r.isNotEmpty()) { out += r; pos += 2; continue }
            }
            pos++
        }
        return out
    }

    internal fun geomSig(x: Double, y: Double, r: Double) = "%.3f,%.3f,%.3f".format(java.util.Locale.ROOT, x, y, r)
    private fun f64(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).double
    private fun i32(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
    private fun u16(b: ByteArray, o: Int) = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    // ---- DenshiPipeline.convert の手順をやり直して、図形ごとの行き先を決める --------------------------------

    enum class Fate(val label: String) {
        DUPLICATE("重複図形の削除(自動修正 DrawingNormalize)"),
        FRAME_OUTSIDE("輪郭の外の図形の削除(FrameSnap)"),
        PAPER_OUTSIDE("紙の外の図形の除外(DxfToSfc)"),
        /** 用紙枠(A 判比の閉じた矩形)が無い時、DxfToSfc は図形の密集範囲(0.5%〜99.5% 分位 + 2%)の外を捨てる。輪郭・表題欄が捨てられ得る */
        TRIM_OUTLIER("用紙枠が無く密集範囲の外として除外(DxfToSfc の外れ値除外)"),
        PAPER_EDGE("用紙の端の線・矩形の除去(DxfToSfc)"),
        EMPTY("空の文字・2 点未満の折れ線(DxfToSfc)"),
        EMITTED("SFC へ出力"),
    }

    /** デコードした図形 1 件。[srcKey] は tfv の値(レイヤ名・SXF の色/線種/線幅) */
    data class Source(val id: Int, val srcKey: Key, val text: String?)

    data class Replay(
        val fixFrame: Boolean,
        val sources: Map<Int, Source>,
        val fates: Map<Int, Fate>,
        /** 出力された図形の SFC 側の値(id = [sources] の id) */
        val emitted: Map<Int, SfcShape>,
        /** 自動修正で文字が変わったもの(前 → 後) */
        val textChanges: List<Pair<String, String>>,
    )

    private const val ID_BASE = 1_000_000

    fun replay(parse: DxfParseResult, fixFrame: Boolean, title: String = "fidelity", fileName: String = "fidelity.sfc"): Replay {
        val sources = linkedMapOf<Int, Source>()
        var next = ID_BASE
        fun reg(kind: Kind, layer: String, aci: Int, lt: Int, w: Int, text: String? = null): Int {
            val id = next; next += 10
            sources[id] = Source(id, Key(kind, layer, DxfToSfc.aciToSxf(aci), lt, w), text)
            return id
        }
        var p = parse.copy(
            lines = parse.lines.map { it.copy(sourceId = reg(Kind.LINE, it.layer, it.color, it.lineType, it.lineWidth)) },
            circles = parse.circles.map { it.copy(sourceId = reg(Kind.CIRCLE, it.layer, it.color, it.lineType, it.lineWidth)) },
            arcs = parse.arcs.map { it.copy(sourceId = reg(Kind.ARC, it.layer, it.color, it.lineType, it.lineWidth)) },
            lwPolylines = parse.lwPolylines.map { it.copy(sourceId = reg(Kind.POLYLINE, it.layer, it.color, it.lineType, it.lineWidth)) },
            texts = parse.texts.map { it.copy(sourceId = reg(Kind.TEXT, it.layer, it.color, 0, 0, it.text)) },
            hatches = parse.hatches.map { if (it.solid && !it.displayOnly) it.copy(sourceId = reg(Kind.FILL, it.layer, it.color, it.lineType, it.lineWidth)) else it },
        )
        fun ids(r: DxfParseResult): Set<Int> = (r.lines.map { it.sourceId } + r.circles.map { it.sourceId } + r.arcs.map { it.sourceId } +
            r.lwPolylines.map { it.sourceId } + r.texts.map { it.sourceId } + r.hatches.map { it.sourceId }).filterNotNull().toSet()

        val fates = mutableMapOf<Int, Fate>()
        if (fixFrame) FrameMarginFix.apply(p)?.let { p = it.fixed }
        val beforeNorm = ids(p)
        p = DrawingNormalize.apply(p).fixed
        (beforeNorm - ids(p)).forEach { fates[it] = Fate.DUPLICATE }
        val textChanges = p.texts.mapNotNull { t -> val before = sources[t.sourceId]?.text; if (before != null && before != t.text) before to t.text else null }
        val beforeSnap = ids(p)
        FrameSnap.apply(p, clipLines = fixFrame)?.let { p = it.fixed }
        (beforeSnap - ids(p)).forEach { fates[it] = Fate.FRAME_OUTSIDE }

        val r = DxfToSfc.convert(p, title = title, fileName = fileName)
        val emitted = readSfc(r.sfc).shapes.filter { it.id in sources }.associateBy { it.id }
        emitted.keys.forEach { fates[it] = Fate.EMITTED }
        // DxfToSfc で落ちた図形の理由: 空文字/2 点未満 → 用紙枠の外(1% の余裕) → それ以外は用紙の端
        val sheet = DxfToSfc.findSheet(p)
        fun outside(x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
            val s = sheet ?: return true // 用紙枠が無い時の除外は呼び出し側で TRIM_OUTLIER にする
            val tx = (s[2] - s[0]) * 0.01; val ty = (s[3] - s[1]) * 0.01
            return !(x1 >= s[0] - tx && x0 <= s[2] + tx && y1 >= s[1] - ty && y0 <= s[3] + ty)
        }
        val left = ids(p) - emitted.keys
        val outsideFate = if (sheet == null) Fate.TRIM_OUTLIER else Fate.PAPER_OUTSIDE
        for (l in p.lines) if (l.sourceId in left) fates[l.sourceId!!] = if (outside(minOf(l.x1, l.x2), minOf(l.y1, l.y2), maxOf(l.x1, l.x2), maxOf(l.y1, l.y2))) outsideFate else Fate.PAPER_EDGE
        for (c in p.circles) if (c.sourceId in left) fates[c.sourceId!!] = if (outside(c.centerX - c.radius, c.centerY - c.radius, c.centerX + c.radius, c.centerY + c.radius)) outsideFate else Fate.PAPER_EDGE
        for (a in p.arcs) if (a.sourceId in left) fates[a.sourceId!!] = if (outside(a.centerX - a.radius, a.centerY - a.radius, a.centerX + a.radius, a.centerY + a.radius)) outsideFate else Fate.PAPER_EDGE
        for (q in p.lwPolylines) if (q.sourceId in left) fates[q.sourceId!!] = when {
            q.vertices.size < 2 -> Fate.EMPTY
            outside(q.vertices.minOf { it.first }, q.vertices.minOf { it.second }, q.vertices.maxOf { it.first }, q.vertices.maxOf { it.second }) -> outsideFate
            else -> Fate.PAPER_EDGE
        }
        for (h in p.hatches) if (h.sourceId in left) fates[h.sourceId!!] = when {
            h.vertices.size < 3 -> Fate.EMPTY
            outside(h.vertices.minOf { it.first }, h.vertices.minOf { it.second }, h.vertices.maxOf { it.first }, h.vertices.maxOf { it.second }) -> outsideFate
            else -> Fate.PAPER_EDGE
        }
        for (t in p.texts) if (t.sourceId in left) fates[t.sourceId!!] = if (t.text.isEmpty()) Fate.EMPTY else if (outside(t.x, t.y, t.x, t.y)) outsideFate else Fate.PAPER_EDGE
        return Replay(fixFrame, sources, fates, emitted, textChanges)
    }

    // ---- 突き合わせ ------------------------------------------------------------------------------------

    data class Report(
        /** OK / WARN / NG */
        val status: String,
        val lines: List<String>,
        val mode: String,
        val fixFrame: Boolean?,
        /** tfv の図形レコード(非表示・読めないを含む) */
        val tfvTotal: Int,
        val hiddenByLayer: Map<String, Int>,
        val unreadable: Int,
        val decoded: Int,
        val dropsByFate: Map<Fate, Int>,
        val expected: Int,
        val actual: Int,
        /** 期待より実 SFC が少ない件数(説明のつかない欠落) */
        val missing: Int,
        /** 期待より実 SFC が多い件数(説明のつかない余分) */
        val extra: Int,
        val expectedByKey: Map<Key, Int>,
        val actualByKey: Map<Key, Int>,
        val missingTexts: List<String>,
        val extraTexts: List<String>,
        val hiddenTexts: List<Pair<String, String>>,
    ) {
        fun oneLine(): String = lines.joinToString(" | ")
    }

    fun compare(tfvFile: File, sfcFile: File, fixFrame: Boolean? = null): Report {
        require(tfvFile.isFile) { "tfv がありません: ${tfvFile.path}" }
        require(sfcFile.isFile) { "SFC がありません: ${sfcFile.path}" }
        val bytes = tfvFile.readBytes()
        val decoded = TfvDecoder().decode(bytes).let { d -> d.copy(parse = com.jpaver.trianglelist.pdf.TfvTextStyles.apply(d.parse, com.jpaver.trianglelist.pdf.TfvTextStyles.read(bytes))) }
        val census = census(bytes)
        val inv = readSfc(String(sfcFile.readBytes(), MS932))
        return compare(decoded, census, inv, fixFrame, tfvFile.name, sfcFile.name)
    }

    fun compare(dec: TfvDecoder.Result, census: TfvCensus, inv: SfcInventory, fixFrame: Boolean?, tfvName: String = "tfv", sfcName: String = "sfc"): Report {
        // CADWe'll は用紙の背景色などを属性の部分図($$ATRU$$...)に書く。tfv の図形ではないので突き合わせから外して別に示す
        val attrShapes = if (inv.byAicad) emptyList() else inv.shapes.filter { it.attribute }
        val actualShapes = inv.shapes - attrShapes.toSet()
        val actualByKey = actualShapes.groupingBy { it.key }.eachCount()

        // 手順のやり直し(AICAD の SFC のみ)。fixframe の指定が無ければ、説明のつかない差が少ない方を採る
        val replays = if (inv.byAicad) (if (fixFrame != null) listOf(fixFrame) else listOf(false, true)).map { replay(dec.parse, it) } else emptyList()
        fun diffSize(exp: Map<Key, Int>) = (exp.keys + actualByKey.keys).sumOf { kotlin.math.abs((exp[it] ?: 0) - (actualByKey[it] ?: 0)) }
        val rp = replays.minByOrNull { diffSize(it.emitted.values.groupingBy { s -> s.key }.eachCount()) }
        val replayTie = replays.size == 2 && replays.map { r -> r.emitted.values.groupingBy { it.key }.eachCount() }.distinct().size == 1

        val hiddenRecs = census.shapes.filter { it.hidden }
        val hiddenByLayer = hiddenRecs.groupingBy { it.layer }.eachCount().toSortedMap()
        val sources: Map<Int, Source> = rp?.sources ?: run {
            var id = ID_BASE
            val m = linkedMapOf<Int, Source>()
            fun add(k: Kind, l: String, aci: Int, lt: Int, w: Int, t: String? = null) { m[id] = Source(id, Key(k, l, DxfToSfc.aciToSxf(aci), lt, w), t); id += 10 }
            dec.parse.lines.forEach { add(Kind.LINE, it.layer, it.color, it.lineType, it.lineWidth) }
            dec.parse.circles.forEach { add(Kind.CIRCLE, it.layer, it.color, it.lineType, it.lineWidth) }
            dec.parse.arcs.forEach { add(Kind.ARC, it.layer, it.color, it.lineType, it.lineWidth) }
            dec.parse.lwPolylines.forEach { add(Kind.POLYLINE, it.layer, it.color, it.lineType, it.lineWidth) }
            dec.parse.texts.forEach { add(Kind.TEXT, it.layer, it.color, 0, 0, it.text) }
            dec.parse.hatches.filter { it.solid && !it.displayOnly }.forEach { add(Kind.FILL, it.layer, it.color, it.lineType, it.lineWidth) }
            m
        }

        // 期待: AICAD の SFC = やり直しで出力された図形。
        // それ以外 = tfv のレコードの値そのまま(SFC に同名レイヤがあれば非表示の図形も)。CADWe'll の書き方: 塗り → fill_area_style_colour、
        // 塗りの境界 → composite_curve_org、測点ポイント → point_marker(2026-11-12 の CADWe'll 出力 SFC で確認)
        // 塗り 1 件 = 境界の複合曲線(composite_curve_org) 1 件 + 塗り(fill_area_style_colour) 1 件。複合曲線は tfv の図形ではないので塗りの数だけ期待に足す
        val compositeKey = otherKey("-", "composite_curve_org_feature")
        val expectedShapes: List<Pair<Key, String?>> = if (rp != null) rp.emitted.values.map { it.key to it.text } +
            rp.emitted.values.filter { it.featureType == "fill_area_style_colour_feature" }.map { compositeKey to null }
        else census.shapes.filter { !it.hidden || it.layer in inv.layers }.flatMap { r ->
            when {
                r.kind == Kind.FILL -> listOf(otherKey(r.layer, "fill_area_style_colour_feature") to null, compositeKey to null)
                r.pointMarker -> listOf(otherKey(r.layer, "point_marker_feature") to null)
                else -> listOf(Key(r.kind!!, r.layer, r.colour, r.lineType, r.width) to r.text)
            }
        }
        val expectedByKey = expectedShapes.groupingBy { it.first }.eachCount()

        val keys = (expectedByKey.keys + actualByKey.keys).toSortedSet()
        val missing = keys.sumOf { ((expectedByKey[it] ?: 0) - (actualByKey[it] ?: 0)).coerceAtLeast(0) }
        val extra = keys.sumOf { ((actualByKey[it] ?: 0) - (expectedByKey[it] ?: 0)).coerceAtLeast(0) }

        // 文字の集合
        val expTexts = expectedShapes.mapNotNull { it.second }.groupingBy { it }.eachCount()
        val actTexts = actualShapes.mapNotNull { it.text }.groupingBy { it }.eachCount()
        fun minus(a: Map<String, Int>, b: Map<String, Int>) = a.flatMap { (t, n) -> List((n - (b[t] ?: 0)).coerceAtLeast(0)) { t } }.sorted()
        val missingTexts = minus(expTexts, actTexts)
        val extraTexts = minus(actTexts, expTexts)
        val hiddenTexts = hiddenRecs.filter { it.kind == Kind.TEXT && (rp != null || it.layer !in inv.layers) }.map { it.layer to (it.text ?: "(読めない)") }

        // 件数の流れ(種別ごと)
        val decodedByKind = sources.values.groupingBy { it.srcKey.kind }.eachCount()
        val visibleRawByKind = census.shapes.filter { !it.hidden }.groupingBy { it.kind!! }.eachCount()
        val hiddenByKind = hiddenRecs.groupingBy { it.kind!! }.eachCount()
        // デコーダが読んだ円・円弧のうち、tfv の円・円弧レコードに無いもの(図形でないレコードの誤読)
        val censusGeom = census.shapes.filter { !it.hidden && it.geom != null }.groupingBy { it.kind!! to it.geom!! }.eachCount().toMutableMap()
        data class Phantom(val id: Int, val kind: Kind, val layer: String, val geom: String)
        val phantoms = mutableListOf<Phantom>()
        run {
            val base = ID_BASE + 10 * dec.parse.lines.size
            dec.parse.circles.forEachIndexed { i, c -> val g = geomSig(c.centerX, c.centerY, c.radius); val n = censusGeom[Kind.CIRCLE to g] ?: 0
                if (n > 0) censusGeom[Kind.CIRCLE to g] = n - 1 else phantoms += Phantom(base + 10 * i, Kind.CIRCLE, c.layer, g) }
            val baseA = base + 10 * dec.parse.circles.size
            dec.parse.arcs.forEachIndexed { i, a -> val g = geomSig(a.centerX, a.centerY, a.radius); val n = censusGeom[Kind.ARC to g] ?: 0
                if (n > 0) censusGeom[Kind.ARC to g] = n - 1 else phantoms += Phantom(baseA + 10 * i, Kind.ARC, a.layer, g) }
        }
        val phantomByKind = phantoms.groupingBy { it.kind }.eachCount()
        val unreadableByKind = Kind.entries.associateWith { (visibleRawByKind[it] ?: 0) - (decodedByKind[it] ?: 0) + (phantomByKind[it] ?: 0) }
        val fateByKind: Map<Pair<Kind, Fate>, Int> = rp?.fates?.entries?.groupingBy { sources.getValue(it.key).srcKey.kind to it.value }?.eachCount() ?: emptyMap()
        val dropsByFate = rp?.fates?.values?.filter { it != Fate.EMITTED }?.groupingBy { it }?.eachCount()?.toSortedMap() ?: sortedMapOf()
        val expByKind = expectedByKey.entries.groupBy { it.key.kind }.mapValues { e -> e.value.sumOf { it.value } }
        val actByKind = actualByKey.entries.groupBy { it.key.kind }.mapValues { e -> e.value.sumOf { it.value } }
        val unreadable = unreadableByKind.values.sum()

        // 輪郭・表題欄(基準レイヤ C-TTL / C-TTL-FRAM になる図形)が変換で落ちたら、理由が分かっていても NG(図面として成り立たない)
        val titleDrops = rp?.fates?.filter { (id, f) -> f != Fate.EMITTED && f != Fate.DUPLICATE && DenshiLayerMap.standardLayer(sources.getValue(id).srcKey.layer)?.startsWith("C-TTL") == true }.orEmpty()
        val status = when {
            missing > 0 || missingTexts.isNotEmpty() || titleDrops.isNotEmpty() -> "NG"
            dropsByFate.isNotEmpty() || unreadable != 0 || phantoms.isNotEmpty() || extra > 0 || extraTexts.isNotEmpty() -> "WARN"
            else -> "OK"
        }
        val mode = if (rp != null) "AICAD の手順をやり直して期待を作成(fixframe=" + (if (replayTie) "あり・なしで件数が同じ" else if (rp.fixFrame) "あり" else "なし") + (if (fixFrame == null) "、自動判定" else "") + ")"
        else "参考: AICAD 以外が書いた SFC(作成ソフト=${inv.producer ?: "不明"})。期待は tfv の値そのまま"

        val out = mutableListOf<String>()
        out += "$status $tfvName → $sfcName: tfv図形=${census.shapes.size}(非表示=${hiddenRecs.size} 読めない・未対応=$unreadable) " +
            "誤読=${phantoms.size} 自動修正で除外=${dropsByFate.values.sum()} 期待=${expectedByKey.values.sum()} 実SFC=${actualShapes.size} 原因不明: 欠落=$missing 余分=$extra 文字欠落=${missingTexts.size} 文字余分=${extraTexts.size}"
        out += "方式: $mode"
        if (titleDrops.isNotEmpty()) out += "NG: 輪郭・表題欄の図形 ${titleDrops.size} 件が SFC に出ていない — " +
            titleDrops.entries.groupBy { it.value }.entries.joinToString(" / ") { (f, es) ->
                f.label + ": " + es.groupingBy { "${sources.getValue(it.key).srcKey.kind.label}@${sources.getValue(it.key).srcKey.layer}" }.eachCount().entries.joinToString(", ") { "${it.key}×${it.value}" }
            }
        if (dec.unknownCodes.isNotEmpty()) out += "tfv の表に無いコード(TfvCodes に要追加): ${dec.unknownCodes}"
        out += ""
        out += "## 1. 件数の流れ(種別ごと)"
        val fateCols = Fate.entries.filter { it != Fate.EMITTED }
        out += "種別 | tfv図形 | 非表示(意図した除外) | 読めない・未対応 | デコーダの誤読(tfvに無い図形) | デコード | " + fateCols.joinToString(" | ") { it.label } + " | 期待SFC | 実SFC | 差(実-期待)"
        val kindsShown = Kind.entries.filter { k -> listOf(visibleRawByKind[k], hiddenByKind[k], decodedByKind[k], expByKind[k], actByKind[k]).any { (it ?: 0) != 0 } }
        for (k in kindsShown) {
            val raw = (visibleRawByKind[k] ?: 0) + (hiddenByKind[k] ?: 0)
            out += "${k.label} | $raw | ${hiddenByKind[k] ?: 0} | ${unreadableByKind[k]} | ${phantomByKind[k] ?: 0} | ${decodedByKind[k] ?: 0} | " +
                fateCols.joinToString(" | ") { "${fateByKind[k to it] ?: 0}" } + " | ${expByKind[k] ?: 0} | ${actByKind[k] ?: 0} | ${(actByKind[k] ?: 0) - (expByKind[k] ?: 0)}"
        }
        out += "合計 | ${census.shapes.size} | ${hiddenRecs.size} | $unreadable | ${phantoms.size} | ${sources.size} | " + fateCols.joinToString(" | ") { "${dropsByFate[it] ?: 0}" } +
            " | ${expectedByKey.values.sum()} | ${actualShapes.size} | ${actualShapes.size - expectedByKey.values.sum()}"
        for (ph in phantoms) out += "デコーダの誤読: ${ph.kind.label} レイヤ=${ph.layer} 中心・半径=${ph.geom} は tfv の${ph.kind.label}レコードに無い" +
            (if (rp != null) (if (rp.fates[ph.id] == Fate.EMITTED) "(SFC に出力されている)" else "(SFC には出ない: ${rp.fates[ph.id]?.label})") else "")
        val unreadLines = census.shapes.count { it.kind == Kind.LINE && !it.hidden } - (decodedByKind[Kind.LINE] ?: 0)
        if (unreadLines > 0) out += "読めない線 $unreadLines 件: 座標が tfv の用紙範囲(±1,000,000)の外(TfvDecoder が捨てる)"
        if (attrShapes.isNotEmpty()) out += "(参考) CADWe'll の属性の部分図(背景色など、tfv の図形ではない)は突き合わせから除外: " +
            attrShapes.groupingBy { "${it.sfig}:${it.featureType}" }.eachCount().entries.joinToString(", ") { "${it.key}×${it.value}" }
        val fills = census.shapes.filter { it.kind == Kind.FILL && !it.hidden }
        if (fills.isNotEmpty()) {
            val boundary = census.shapes.count { it.fillBoundary && !it.hidden }
            out += "塗り(種別 56 + 印 0x40000000): ${fills.size} 件 — " + fills.groupingBy { it.layer }.eachCount().entries.joinToString(", ") { "${it.key}×${it.value}" } +
                "。うち輪郭の折れ線(同じ頂点)が続くもの $boundary 件(SFC では複合曲線の構成要素として 1 本)"
        }
        if (census.unclassified.isNotEmpty()) {
            out += "(参考) 図形の形に当てはまらない tfv レコード: " + census.unclassified.groupingBy { "${it.rawType} レイヤ=${it.layer}" }.eachCount().entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ×${it.value}" }
        }

        out += ""
        out += "## 2. 非表示レイヤ(意図した除外)"
        if (hiddenRecs.isEmpty()) out += "なし(非表示レイヤの図形は 0 件。全て SFC の対象)"
        else hiddenRecs.groupBy { it.layer }.toSortedMap().forEach { (l, rs) ->
            out += "$l: ${rs.size} 件(" + rs.groupingBy { it.kind!!.label }.eachCount().entries.joinToString(" ") { "${it.key}${it.value}" } + ")" +
                if (rp == null && l in inv.layers) " ※SFC に同名レイヤがあるので期待に含めた" else ""
        }

        if (rp != null) {
            out += ""
            out += "## 3. 自動修正で落ちた図形(元レイヤ別)"
            val drops = rp.fates.filter { it.value != Fate.EMITTED }
            if (drops.isEmpty()) out += "なし"
            else drops.entries.groupBy { it.value }.toSortedMap().forEach { (f, es) ->
                out += "${f.label}: ${es.size} 件 — " + es.groupingBy { val s = sources.getValue(it.key).srcKey; "${s.kind.label}@${s.layer}" }.eachCount().entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}×${it.value}" }
                es.mapNotNull { sources.getValue(it.key).text }.takeIf { it.isNotEmpty() }?.let { out += "  文字: " + it.joinToString(" / ") }
            }
            if (rp.textChanges.isNotEmpty()) out += "機種依存文字の置換(自動修正、文字は残る): " + rp.textChanges.joinToString(" / ") { "${it.first}→${it.second}" }
        }

        out += ""
        out += "## 4. 図形種別 × レイヤ × 色 × 線種 × 線幅(SFC 側の値で突き合わせ)"
        out += "種別 | レイヤ | 色 | 線種 | 線幅 | 期待 | 実SFC | 差 | 判定"
        for (k in keys) {
            val e = expectedByKey[k] ?: 0; val a = actualByKey[k] ?: 0
            out += "${k.cells()} | $e | $a | ${a - e} | " + when { a < e -> "欠落(原因不明)"; a > e -> "余分(原因不明)"; else -> "一致" }
        }

        out += ""
        out += "## 5. tfv 側(元レイヤ × 色 × 線種 × 線幅 → 行き先)"
        out += "種別 | tfvレイヤ | 色 | 線種 | 線幅 | 件数 | 非表示 | 自動修正で除外 | 出力 | 出力先(SFC レイヤ/色/線幅)"
        val srcRows = sources.values.groupBy { it.srcKey }
        val hidRows = hiddenRecs.groupBy { Key(it.kind!!, it.layer, it.colour, it.lineType, it.width) }
        for (k in (srcRows.keys + hidRows.keys).toSortedSet()) {
            val ss = srcRows[k].orEmpty(); val hs = hidRows[k].orEmpty()
            val emittedHere = ss.mapNotNull { rp?.emitted?.get(it.id) }
            val dropped = if (rp != null) ss.count { rp.fates[it.id] != Fate.EMITTED } else 0
            val dest = emittedHere.groupingBy { "${it.key.layer}/${it.key.colour}/${it.key.width}" }.eachCount().entries.joinToString(" ") { "${it.key}×${it.value}" }
            out += "${k.cells()} | ${ss.size + hs.size} | ${hs.size} | $dropped | ${if (rp != null) emittedHere.size else ss.size} | $dest"
        }

        out += ""
        out += "## 6. 文字の本文(集合の差)"
        // tfv の文字(デコードした文字 + 非表示レイヤの文字)と実 SFC の文字を多重集合で比べ、差を原因ごとに分ける
        val tfvTexts = (sources.values.mapNotNull { it.text } + hiddenRecs.mapNotNull { it.text }).groupingBy { it }.eachCount()
        val sfcTexts = actTexts
        val onlyTfv = minus(tfvTexts, sfcTexts).groupingBy { it }.eachCount().toMutableMap()
        val onlySfc = minus(sfcTexts, tfvTexts).groupingBy { it }.eachCount().toMutableMap()
        fun take(m: MutableMap<String, Int>, t: String): Boolean { val n = m[t] ?: 0; if (n <= 0) return false; m[t] = n - 1; return true }
        val causes = linkedMapOf<String, MutableList<String>>()
        fun note(cause: String, t: String) { causes.getOrPut(cause) { mutableListOf() } += t }
        hiddenTexts.forEach { (l, t) -> if (take(onlyTfv, t)) note("非表示レイヤ[$l](意図した除外)", t) }
        rp?.fates?.forEach { (id, f) -> if (f != Fate.EMITTED) sources.getValue(id).text?.let { if (take(onlyTfv, it)) note(f.label, it) } }
        val replaced = mutableListOf<String>()
        rp?.textChanges?.forEach { (a, b) -> if (take(onlyTfv, a)) { take(onlySfc, b); replaced += "$a→$b" } }
        val unexplainedTfv = onlyTfv.flatMap { (t, n) -> List(n) { t } }.sorted()
        val unexplainedSfc = onlySfc.flatMap { (t, n) -> List(n) { t } }.sorted()
        out += "tfv の文字 ${tfvTexts.values.sum()} 件 / 実SFC の文字 ${sfcTexts.values.sum()} 件"
        out += "tfv にあって SFC に無い文字: ${causes.values.sumOf { it.size } + replaced.size + unexplainedTfv.size} 件"
        causes.forEach { (c, ts) -> out += "  $c: ${ts.size} 件 — " + ts.joinToString(" / ") }
        if (replaced.isNotEmpty()) out += "  機種依存文字の置換(自動修正、SFC には置換後で在る): ${replaced.size} 件 — " + replaced.joinToString(" / ")
        out += "  原因不明: ${unexplainedTfv.size} 件" + if (unexplainedTfv.isEmpty()) "" else " — " + unexplainedTfv.joinToString(" / ")
        out += "SFC にあって tfv に無い文字(原因不明): ${unexplainedSfc.size} 件" + if (unexplainedSfc.isEmpty()) "" else " — " + unexplainedSfc.joinToString(" / ")
        out += "(期待との比較) 期待にあって実SFCに無い文字: ${missingTexts.size} 件" + (if (missingTexts.isEmpty()) "" else " — " + missingTexts.joinToString(" / ")) +
            " / 実SFCにあって期待に無い文字: ${extraTexts.size} 件" + if (extraTexts.isEmpty()) "" else " — " + extraTexts.joinToString(" / ")

        return Report(status, out, mode, rp?.fixFrame, census.shapes.size, hiddenByLayer, unreadable, sources.size, dropsByFate,
            expectedByKey.values.sum(), actualShapes.size, missing, extra, expectedByKey, actualByKey, missingTexts, extraTexts, hiddenTexts)
    }
}
