package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfParser
import com.jpaver.trianglelist.dxf.SfcParser
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.File
import java.nio.charset.Charset

/**
 * 電子納品対応の入口。CP コマンド(`denshi_check` / `denshi_convert`)とコマンドラインの両方がここを呼ぶ。
 * 納品物は SFC のみ。編集の正本は CADWe'll の tfv で、AICAD は検査(と、CADWe'll が使えない時の代替変換)を担う。
 */
object DenshiPipeline {

    data class Outcome(val ok: Boolean, val lines: List<String>) {
        /** CP の1行応答用 */
        fun oneLine(): String = (if (ok) "ok " else "ng ") + lines.joinToString(" | ")
    }

    /** SFC を検査する。ERROR が1件でもあれば ok=false。WARN だけなら ok=true。 */
    fun check(path: String): Outcome {
        val f = File(path)
        if (!f.isFile) return Outcome(false, listOf("file not found: $path"))
        val findings = DenshiNohinSfcChecker.checkFile(f)
        val errors = findings.count { it.severity == Severity.ERROR }
        val warns = findings.count { it.severity == Severity.WARN }
        val head = "${f.name}: error=$errors warn=$warns"
        return Outcome(errors == 0, listOf(head) + findings.map { it.toString() })
    }

    /** tfv を読んだ時の補足(非表示で外した図形、表に無かったコード)。DXF では空 */
    data class Loaded(val parse: DxfParseResult, val notes: List<String>)

    fun load(file: File): DxfParseResult? = loadWithNotes(file)?.parse

    fun loadWithNotes(file: File): Loaded? = when (file.extension.lowercase()) {
        "tfv" -> {
            // レイヤ名・表示/非表示・色・線種・線幅を tfv の実際の値で読む(朱書き編集用の TfvParser は推測が入るので使わない)
            val bytes = file.readBytes()
            val r = TfvDecoder().decode(bytes)
            val notes = mutableListOf<String>()
            if (r.hidden.isNotEmpty()) notes += "hidden layers dropped: ${r.hidden}"
            if (r.unknownCodes.isNotEmpty()) notes += "unknown tfv codes (add to TfvCodes): ${r.unknownCodes}"
            // 字の幅・文字間隔・縦書き(TfvDecoder は読まない)を付ける。付けないと縦書きが横書き(direct=1)で書かれる(2026-11-14)
            val styles = com.jpaver.trianglelist.pdf.TfvTextStyles
            Loaded(styles.applyFills(styles.apply(r.parse, styles.read(bytes)), styles.readFills(bytes)), notes)
        }
        "dxf" -> {
            val bytes = file.readBytes()
            val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { String(bytes, Charset.forName("MS932")) }
            Loaded(DxfParser().parse(text), emptyList())
        }
        // 発注者から届いた SFC(変更図面など)を、基準のレイヤ・用紙の SFC に直す入口。SFC は Shift_JIS
        "sfc" -> {
            val text = String(file.readBytes(), Charset.forName("MS932"))
            val parsed = toModelSpace(withLayerNames(SfcParser().parse(text), sfcLayerNames(text)))
            Loaded(com.jpaver.trianglelist.pdf.SfcTextStyles.apply(parsed, text), emptyList())
        }
        else -> null
    }

    /**
     * SfcParser は座標・文字高・半径を「紙の上の mm」(複合図形の縮尺を掛けた後)で返す。DxfToSfc は tfv/dxf と同じ「モデルの mm」
     * (紙 = モデル × 縮尺)を受け取るので、縮尺の分母を掛けて戻す。掛けないと縮尺を二重に掛けて、図面全体が縮尺の分母倍に縮む
     * (2026-11-06 変更図面でデキスパートが表示した小ささ)。分母が無い時は変えない。
     */
    internal fun toModelSpace(p: DxfParseResult): DxfParseResult {
        val d = p.drawingScaleDenominator?.toDouble()?.takeIf { it > 0.0 && it != 1.0 } ?: return p
        fun v(l: List<Pair<Double, Double>>) = l.map { it.first * d to it.second * d }
        return p.copy(
            lines = p.lines.map { it.copy(x1 = it.x1 * d, y1 = it.y1 * d, x2 = it.x2 * d, y2 = it.y2 * d) },
            circles = p.circles.map { it.copy(centerX = it.centerX * d, centerY = it.centerY * d, radius = it.radius * d) },
            arcs = p.arcs.map { it.copy(centerX = it.centerX * d, centerY = it.centerY * d, radius = it.radius * d) },
            lwPolylines = p.lwPolylines.map { it.copy(vertices = v(it.vertices)) },
            texts = p.texts.map { it.copy(x = it.x * d, y = it.y * d, height = it.height * d) },
            hatches = p.hatches.map { it.copy(vertices = v(it.vertices)) },
            pointMarkers = p.pointMarkers.map { it.copy(x = it.x * d, y = it.y * d) },
            ellipses = p.ellipses.map { it.copy(centerX = it.centerX * d, centerY = it.centerY * d, radiusX = it.radiusX * d, radiusY = it.radiusY * d) },
            preservedSfcFeatures = p.preservedSfcFeatures.map { feature ->
                val values = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(feature.rawArguments)
                val updates = mutableMapOf<Int, String>()
                if (feature.featureType == "linear_dim_feature") {
                    for (index in listOf(4, 5, 6, 7, 9, 10, 11, 12, 13, 14, 16, 17, 18, 19, 20, 21, 24, 25, 29, 30, 35, 36, 37, 38, 39)) {
                        values.getOrNull(index)?.toDoubleOrNull()?.let { updates[index] = (it * d).toString() }
                    }
                }
                var raw = com.jpaver.trianglelist.dxf.SfcFeatureArguments.replace(feature.rawArguments, updates)
                when (feature.featureType) {
                    "fill_area_style_hatching_feature" -> raw = com.jpaver.trianglelist.dxf.SfcFeatureArguments.mapHatchPatterns(raw) { color, lineType, lineWidth, x, y, spacing, angle ->
                        listOf(color.toDouble(), lineType.toDouble(), lineWidth.toDouble(), x * d, y * d, spacing * d, angle)
                    }
                    "fill_area_style_tiles_feature" -> {
                        val tileValues = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(raw)
                        val tileUpdates = mutableMapOf<Int, String>()
                        for (index in listOf(3, 4, 5)) tileValues.getOrNull(index)?.toDoubleOrNull()?.let { tileUpdates[index] = (it * d).toString() }
                        raw = com.jpaver.trianglelist.dxf.SfcFeatureArguments.replace(raw, tileUpdates)
                    }
                }
                feature.copy(rawArguments = raw)
            },
        )
    }

    /** SFC のレイヤ表(layer_feature)のレイヤ名を、現れる順に返す。図形のレイヤ番号は 1 から始まるこの順番 */
    internal fun sfcLayerNames(sfcText: String): List<String> {
        val re = Regex("""#\d+\s*=\s*layer_feature\(\s*\\*'([^'\\]*)""")
        return sfcText.lineSequence().mapNotNull { re.find(it.trim())?.groupValues?.get(1) }.toList()
    }

    /** SfcParser は図形のレイヤを番号で返すので、レイヤ表の名前に置き換える(名前が基準レイヤへの対応の手がかり) */
    internal fun withLayerNames(p: DxfParseResult, names: List<String>): DxfParseResult {
        fun name(l: String): String = l.toIntOrNull()?.let { names.getOrNull(it - 1) } ?: l
        return p.copy(
            lines = p.lines.map { it.copy(layer = name(it.layer)) },
            circles = p.circles.map { it.copy(layer = name(it.layer)) },
            arcs = p.arcs.map { it.copy(layer = name(it.layer)) },
            lwPolylines = p.lwPolylines.map { it.copy(layer = name(it.layer)) },
            texts = p.texts.map { it.copy(layer = name(it.layer)) },
            hatches = p.hatches.map { it.copy(layer = name(it.layer)) },
            pointMarkers = p.pointMarkers.map { it.copy(layer = name(it.layer)) },
            ellipses = p.ellipses.map { it.copy(layer = name(it.layer)) },
            preservedSfcFeatures = p.preservedSfcFeatures.map { feature ->
                feature.copy(
                    layer = feature.layer?.let(::name),
                    compositeMembers = feature.compositeMembers.map { it.copy(layer = it.layer?.let(::name)) }
                )
            },
        )
    }

    /**
     * tfv / dxf を基準のレイヤ・用紙の SFC にして書き出し、検査する。出力先が既にあれば上書きしない。
     * [fixFrame] なら輪郭の余白が基準に満たない時に内枠と表題欄を動かして直す。
     * 輪郭から 0.1mm 以内のはみ出し(座標誤差)は常に輪郭上へ戻す([FrameSnap])。
     */
    fun convert(inPath: String, outPath: String, fixFrame: Boolean = false): Outcome {
        val input = File(inPath); val output = File(outPath)
        if (!input.isFile) return Outcome(false, listOf("input not found: $inPath"))
        if (output.exists()) return Outcome(false, listOf("output exists (not overwritten): $outPath"))
        if (!output.name.lowercase().endsWith(".sfc")) return Outcome(false, listOf("output must be .sfc: $outPath"))
        val loaded = loadWithNotes(input) ?: return Outcome(false, listOf("unsupported input (tfv/dxf/sfc only): ${input.extension}"))
        var parsed = loaded.parse
        if (parsed.unsupportedSfcFeatureCounts.isNotEmpty()) {
            return Outcome(false, parsed.unsupportedSfcFeatureCounts.map { (feature, count) -> "unsupported feature: $feature ×$count" })
        }
        val notes = mutableListOf<String>()
        notes += loaded.notes
        if (fixFrame) {
            val fx = FrameMarginFix.apply(parsed)
            if (fx != null) {
                parsed = fx.fixed
                notes += "frame margin %.1fmm -> %.1fmm (moved=%d outside=%d overlap=%d)".format(fx.oldMarginMm, fx.newMarginMm, fx.moved, fx.bodyOutside, fx.overlap)
            } else {
                notes += "frame margin: nothing to fix"
            }
        }
        DrawingNormalize.apply(parsed).let { d ->
            parsed = d.fixed
            if (d.textHeights + d.duplicateLines + d.duplicateVertices + d.textChars > 0)
                notes += "normalize: textHeights=%d duplicateLines=%d duplicateVertices=%d textChars=%d".format(d.textHeights, d.duplicateLines, d.duplicateVertices, d.textChars)
        }
        FrameSnap.apply(parsed, clipLines = fixFrame)?.let { s ->
            parsed = s.fixed
            if (s.snapped > 0 || s.outside > 0 || s.removed > 0 || s.clipped > 0) notes += "frame snap: snapped=%d clipped=%d removed=%d outside=%d".format(s.snapped, s.clipped, s.removed, s.outside)
        }
        val r = DxfToSfc.convert(parsed, title = input.nameWithoutExtension, fileName = output.name)
        if (r.sfc.isEmpty()) return Outcome(false, listOf("no shapes read: $inPath"))
        // 輪郭・表題欄が紙外/密集範囲の外として落ちた図面は図面として成り立たない。書かずに ERROR(2026-11-13 第1・5号で WARN のまま ok を返していた)
        if (r.droppedTitle.isNotEmpty()) return Outcome(false, notes + listOf(
            "[E6-TITLE-DROPPED] ERROR 輪郭・表題欄の図形が変換で落ちる(書き出さない): ${r.droppedTitle} simplified: ${r.skipped}"))
        output.writeBytes(r.sfc.toByteArray(Charset.forName("MS932")))
        notes += "layers=${r.layers} scale=1/${Math.round(1.0 / r.scale)}"
        if (r.unmapped.isNotEmpty()) notes += "unmapped layers (to C-DOC): ${r.unmapped}"
        if (r.skipped.isNotEmpty()) notes += "simplified: ${r.skipped}"
        val c = check(outPath)
        return Outcome(c.ok, notes + c.lines)
    }
}
