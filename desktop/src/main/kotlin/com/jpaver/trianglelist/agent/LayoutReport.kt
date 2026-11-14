package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.cadview.DrawnText
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.pdf.TfvTextStyles
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.awt.image.BufferedImage
import java.io.File
import java.awt.geom.Point2D
import java.awt.geom.Area
import java.awt.Shape
import java.awt.geom.PathIterator
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.hypot

/** The panel records the glyph geometry during painting. Coordinates here have Y down. */
object LayoutReport {
    data class Rect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        val width get() = right - left
        val height get() = bottom - top
        val cx get() = (left + right) / 2
        val cy get() = (top + bottom) / 2
        fun contains(b: Rect, e: Double = 0.0) =
            b.left >= left - e && b.right <= right + e && b.top >= top - e && b.bottom <= bottom + e
        fun intersection(b: Rect) =
            (minOf(right, b.right) - maxOf(left, b.left)).coerceAtLeast(0.0) *
                (minOf(bottom, b.bottom) - maxOf(top, b.top)).coerceAtLeast(0.0)
    }
    data class Finding(val kind: String, val indices: List<Int>, val detail: String)
    data class Summary(val texts: Int, val overlaps: Int, val overflow: Int, val wrongDirection: Int,
                       val referenceDeviation: Int, val crops: Int) {
        fun oneLine() = "texts=$texts overlaps=$overlaps overflow=$overflow wrong_direction=$wrongDirection reference_deviation=$referenceDeviation crops=$crops"
    }
    data class Analysis(val summary: Summary, val findings: List<Finding>)
    data class ReferenceText(val content: String, val x: Double, val y: Double, val extent: Double)

    fun bounds(r: DrawnText) = Rect(r.corners.minOf { it.x }, r.corners.minOf { it.y },
        r.corners.maxOf { it.x }, r.corners.maxOf { it.y })

    private fun polygonArea(p: List<Point2D.Double>): Double = abs(p.indices.sumOf { i ->
        val a = p[i]; val b = p[(i+1)%p.size]; a.x*b.y-b.x*a.y
    }) / 2

    private fun inkArea(shape: Shape): Double {
        val b = shape.bounds2D
        val iterator = shape.getPathIterator(null, minOf(b.width,b.height).coerceAtLeast(1.0)/50.0)
        val v = DoubleArray(6)
        var sx = 0.0; var sy = 0.0; var px = 0.0; var py = 0.0; var sum = 0.0
        while (!iterator.isDone) {
            when (iterator.currentSegment(v)) {
                PathIterator.SEG_MOVETO -> { sx = v[0]; sy = v[1]; px = sx; py = sy }
                PathIterator.SEG_LINETO -> { sum += px*v[1]-v[0]*py; px = v[0]; py = v[1] }
                PathIterator.SEG_CLOSE -> { sum += px*sy-sx*py; px = sx; py = sy }
            }
            iterator.next()
        }
        return abs(sum)/2
    }

    /** Convex quadrilateral clipping avoids false hits between rotated text's axis-aligned boxes. */
    private fun intersectionArea(a: List<Point2D.Double>, b: List<Point2D.Double>): Double {
        if (a.size < 3 || b.size < 3) return 0.0
        var result = a.toList()
        val sign = if (b.indices.sumOf { i -> b[i].x*b[(i+1)%b.size].y-b[(i+1)%b.size].x*b[i].y } >= 0) 1 else -1
        for (i in b.indices) {
            val start = b[i]; val end = b[(i+1)%b.size]
            fun side(p: Point2D.Double) = sign*((end.x-start.x)*(p.y-start.y)-(end.y-start.y)*(p.x-start.x))
            val input = result; result = emptyList()
            if (input.isEmpty()) break
            val out = mutableListOf<Point2D.Double>()
            var previous = input.last()
            for (current in input) {
                val ps = side(previous); val cs = side(current)
                if ((ps < 0) != (cs < 0)) {
                    val t = ps/(ps-cs)
                    out += Point2D.Double(previous.x+t*(current.x-previous.x), previous.y+t*(current.y-previous.y))
                }
                if (cs >= 0) out += current
                previous = current
            }
            result = out
        }
        return if (result.size < 3) 0.0 else polygonArea(result)
    }

    private fun glyphOverlapRatio(a: DrawnText, b: DrawnText): Double = a.glyphs.maxOfOrNull { ga ->
        b.glyphs.maxOfOrNull { gb ->
            if (ga.outline != null && gb.outline != null) {
                val intersection = Area(ga.outline).apply { intersect(Area(gb.outline)) }
                val small = minOf(inkArea(ga.outline),inkArea(gb.outline))
                if (!intersection.isEmpty && small > 0) inkArea(intersection)/small else 0.0
            } else {
                val area = intersectionArea(ga.corners, gb.corners)
                val small = minOf(polygonArea(ga.corners), polygonArea(gb.corners))
                if (small > 0) area/small else 0.0
            }
        } ?: 0.0
    } ?: 0.0

    /** Pure core for unit tests. Only source directions actually present in the file are checked. */
    fun analyze(records: List<DrawnText>, model: DxfParseResult, sourceDirections: Map<Int, Boolean>,
                sheet: DoubleArray?, reference: List<ReferenceText> = emptyList()): Analysis {
        val boxes = records.map(::bounds)
        val findings = mutableListOf<Finding>()
        for (i in records.indices) for (j in i + 1 until records.size) {
            val a = boxes[i]; val b = boxes[j]
            val smaller = minOf(a.width * a.height, b.width * b.height)
            if (smaller > 0 && a.intersection(b) > smaller * .01) {
                val ratio = glyphOverlapRatio(records[i],records[j])
                if (ratio > .15) findings += Finding("overlap", listOf(i, j),
                    "${records[i].content} / ${records[j].content} ink=${"%.1f".format(ratio*100)}%")
            }
        }
        val rulings = titleRulings(model, sheet)
        records.forEachIndexed { i, r ->
            val b = boxes[i]
            val cell = cellAt(b.cx, b.cy, rulings)
            // 文字の輪郭が罫線を越えたらはみ出し。許すのは計算の誤差ぶん(紙の上で 0.05mm)だけ。
            // 以前は 0.5mm か文字高の 8% まで許していて、罫線に 0.35mm 掛かった表題欄の行を見逃した(2026-11-14)。
            val epsilon = sheet?.let { (it[2]-it[0])/841.0*.05 } ?: 0.0
            if (cell != null && !cell.contains(b, epsilon))
                findings += Finding("overflow", listOf(i), "${r.content}: cell=$cell actual=$b")
            sourceDirections[r.index]?.let { expected ->
                if (expected != r.vertical)
                    findings += Finding("wrong_direction", listOf(i), "${r.content}: source=$expected drawn=${r.vertical}")
            }
        }
        if (reference.isNotEmpty() && sheet != null) {
            val k = (sheet[2] - sheet[0]) / 841.0
            val used = mutableSetOf<Int>()
            records.forEachIndexed { i, r ->
                val target = r.content.filterNot(Char::isWhitespace)
                if (target.isEmpty()) return@forEachIndexed
                val b = boxes[i]
                val px = (b.cx - sheet[0]) / k; val py = (sheet[3] + b.cy) / k
                val match = reference.withIndex()
                    .filter { it.index !in used && it.value.content.filterNot(Char::isWhitespace) == target }
                    .minByOrNull { hypot(it.value.x - px, it.value.y - py) }
                if (match == null)
                    findings += Finding("reference_deviation", listOf(i), "${r.content}: PDFに同じ文字列がない")
                else {
                    used += match.index
                    val d = hypot(match.value.x - px, match.value.y - py)
                    val extent = maxOf(b.width, b.height) / k
                    if (d > 4 || abs(extent - match.value.extent) > maxOf(2.0, match.value.extent * .3))
                        findings += Finding("reference_deviation", listOf(i),
                            "${r.content}: 位置差=${"%.2f".format(d)}mm 描画寸法=${"%.2f".format(extent)}mm PDF寸法=${"%.2f".format(match.value.extent)}mm")
                }
            }
        }
        fun count(kind: String) = findings.count { it.kind == kind }
        return Analysis(Summary(records.size, count("overlap"), count("overflow"),
            count("wrong_direction"), count("reference_deviation"), 0), findings)
    }

    /** Restrict cell detection to axis-aligned ruling segments in the lower right title block. */
    private fun titleRulings(model: DxfParseResult, sheet: DoubleArray?): List<Pair<Boolean, DoubleArray>> {
        if (sheet == null) return emptyList()
        val w = sheet[2] - sheet[0]; val h = sheet[3] - sheet[1]
        val minX = sheet[0] + .80 * w; val maxY = sheet[1] + .25 * h
        val tolerance = w / 841.0 * .25; val minLength = w / 841.0 * 8
        // 罫線は線分だけでなく折れ線(矩形で描いた枠・表題欄の外周)にもある。線分だけ見ると外周の辺が
        // 見つからず、外周に接するセルが「セル無し」になって、はみ出しを見逃す(2026-11-14 に 2.9mm を見逃した)。
        val polySegments = model.lwPolylines.flatMap { p ->
            val v = if (p.isClosed && p.vertices.size > 2) p.vertices + p.vertices.first() else p.vertices
            v.zipWithNext { a, b -> com.jpaver.trianglelist.dxf.DxfLine(a.first, a.second, b.first, b.second) }
        }
        return (model.lines + polySegments).mapNotNull { l ->
            val y1 = -l.y1; val y2 = -l.y2
            if (abs(l.x1 - l.x2) < tolerance && abs(y1-y2) > minLength &&
                l.x1 > minX && minOf(l.y1,l.y2) < maxY)
                true to doubleArrayOf((l.x1+l.x2)/2, minOf(y1,y2), maxOf(y1,y2))
            else if (abs(y1-y2) < tolerance && abs(l.x1-l.x2) > minLength &&
                maxOf(l.x1,l.x2) > minX && l.y1 < maxY)
                false to doubleArrayOf((y1+y2)/2, minOf(l.x1,l.x2), maxOf(l.x1,l.x2))
            else null
        }
    }
    private fun cellAt(x: Double, y: Double, lines: List<Pair<Boolean, DoubleArray>>): Rect? {
        val vs = lines.filter { it.first && y in it.second[1]..it.second[2] }.map { it.second[0] }
        val hs = lines.filter { !it.first && x in it.second[1]..it.second[2] }.map { it.second[0] }
        return Rect(vs.filter { it < x }.maxOrNull() ?: return null,
            hs.filter { it < y }.maxOrNull() ?: return null,
            vs.filter { it > x }.minOrNull() ?: return null,
            hs.filter { it > y }.minOrNull() ?: return null)
    }

    /** Locate each CAD string in the PDF's glyph stream, including strings embedded in longer PDF runs. */
    fun readReference(pdf: File, targets: Collection<String>): List<ReferenceText> {
        val chars = mutableListOf<Pair<Char, TextPosition>>()
        Loader.loadPDF(pdf).use { doc ->
            object : PDFTextStripper() {
                override fun processTextPosition(text: TextPosition) {
                    text.unicode.forEach { c -> if (!c.isWhitespace()) chars += c to text }
                    super.processTextPosition(text)
                }
            }.getText(doc)
        }
        val result = mutableListOf<ReferenceText>()
        val stream = chars.joinToString("") { it.first.toString() }
        val k = 72.0 / 25.4
        for (raw in targets) {
            val target = raw.filterNot(Char::isWhitespace)
            if (target.isEmpty()) continue
            var from = 0
            while (true) {
                val at = stream.indexOf(target, from)
                if (at < 0) break
                val positions = chars.subList(at, at + target.length).map { it.second }
                val x0 = positions.minOf { it.x.toDouble() }
                val x1 = positions.maxOf { (it.x + it.width).toDouble() }
                val y0 = positions.minOf { (it.y - it.height).toDouble() }
                val y1 = positions.maxOf { it.y.toDouble() }
                result += ReferenceText(raw, (x0+x1)/2/k, (y0+y1)/2/k, maxOf(x1-x0,y1-y0)/k)
                from = at + 1
            }
        }
        return result.distinct()
    }

    private fun sourceDirections(input: File, model: DxfParseResult): Map<Int, Boolean> =
        when (input.extension.lowercase()) {
            "tfv" -> {
                val styles = TfvTextStyles.read(input.readBytes()).groupBy { Triple(it.x,it.y,it.text) }
                model.texts.mapIndexedNotNull { i,t ->
                    styles[Triple(t.x,t.y,t.text)]?.firstOrNull()?.let { i to it.vertical }
                }.toMap()
            }
            "sfc" -> {
                val dirs = Regex("""#(\d+)\s*=\s*text_string_feature\(([^\r\n]*)\)""")
                    .findAll(input.readText(charset("MS932"))).mapNotNull { m ->
                        val id = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                        val values = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(m.groupValues[2])
                        id to (values.getOrNull(12)?.toIntOrNull() == 2)
                    }.toMap()
                model.texts.mapIndexedNotNull { i,t -> t.sourceId?.let { dirs[it] }?.let { i to it } }.toMap()
            }
            else -> emptyMap()
        }

    fun run(input: File, output: File, referencePdf: File? = null): Summary {
        require(input.isFile) { "input not found: $input" }
        val model = DenshiPipeline.load(input) ?: error("unsupported input: $input")
        val tfvRecordNumbers = if (input.extension.equals("tfv",true)) {
            val byKey = TfvTextStyles.read(input.readBytes()).groupBy { Triple(it.x,it.y,it.text) }
                .mapValues { (_,styles) -> ArrayDeque(styles.mapNotNull { it.recordNumber }) }
            model.texts.mapIndexedNotNull { i,t ->
                byKey[Triple(t.x,t.y,t.text)]?.removeFirstOrNull()?.let { i to it }
            }.toMap()
        } else emptyMap()
        output.mkdirs()
        output.listFiles()?.filter { it.isFile && Regex("text_[0-9]{4}\\.png").matches(it.name) }?.forEach { it.delete() }
        val sheet = DxfToSfc.findSheet(model)
        val k = sheet?.let { (it[2]-it[0])/841.0 } ?: 1.0
        val ox = sheet?.get(0) ?: 0.0; val upper = sheet?.get(3) ?: 594.0
        val ppm = 2.0; val width = 1682; val height = 1188
        val records = mutableListOf<DrawnText>()
        val panel = AwtCadPanel().apply {
            setBounds(0,0,width,height); showGuides = false; textRecorder = records
            setParseResult(model); setView(ppm/k, -ox*ppm/k, upper*ppm/k)
        }
        val image = BufferedImage(width,height,BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { g -> try { panel.paint(g) } finally { g.dispose() } }
        ImageIO.write(image,"png",File(output,"whole.png"))
        val reference = referencePdf?.let { readReference(it, records.map { r -> r.content }.distinct()) } ?: emptyList()
        if (referencePdf != null) File(output,"reference_text.tsv").writeText(reference.joinToString("\n") {
            "${it.content}\t${it.x}\t${it.y}\t${it.extent}"
        },Charsets.UTF_8)
        val analysis = analyze(records,model,sourceDirections(input,model),sheet,reference)
        File(output,"drawn_text.tsv").writeText((listOf(
            "model_index\tsource_record_or_model_index\tcontent\tlayer\tcolor\tvertical\theight_paper_mm\tleft_mm\ttop_mm\tright_mm\tbottom_mm") +
            records.mapIndexed { i,r ->
                val b = bounds(r)
                "$i\t${r.sourceId ?: tfvRecordNumbers[i] ?: i}\t${r.content}\t${r.layer}\t${r.color}\t${r.vertical}\t${r.height/k}\t${(b.left-ox)/k}\t${(b.top+upper)/k}\t${(b.right-ox)/k}\t${(b.bottom+upper)/k}"
            }).joinToString("\n"),Charsets.UTF_8)
        val indices = analysis.findings.flatMap { it.indices }.distinct().take(100)
        val lines = mutableListOf("# ${input.name}","","参照PDF: ${referencePdf?.absolutePath ?: "なし"}","",
            "| 項目 | 件数 |","|---|---:|",
            "| 描画した文字 | ${records.size} |","| 文字同士の重なり | ${analysis.summary.overlaps} |",
            "| 表題欄セルからのはみ出し | ${analysis.summary.overflow} |",
            "| 元データと向き違い | ${analysis.summary.wrongDirection} |",
            "| PDFとの位置・大きさのずれ | ${analysis.summary.referenceDeviation} |","","## 疑い箇所","")
        for (i in indices) {
            val b = bounds(records[i])
            val cropW = 700; val cropH = 420
            val zoom = minOf(8.0/k, cropW/(b.width*1.5).coerceAtLeast(1.0), cropH/(b.height*1.5).coerceAtLeast(1.0))
            panel.textRecorder = null
            panel.setBounds(0,0,cropW,cropH)
            panel.setView(zoom,cropW/2.0-b.cx*zoom,cropH/2.0-b.cy*zoom)
            val crop = BufferedImage(cropW,cropH,BufferedImage.TYPE_INT_RGB)
            crop.createGraphics().let { g -> try { panel.paint(g) } finally { g.dispose() } }
            val name = "text_${i.toString().padStart(4,'0')}.png"
            ImageIO.write(crop,"png",File(output,name))
            lines += "- #$i ${records[i].content} — $name"
        }
        lines += listOf("","## 詳細","") + analysis.findings.map { "- ${it.kind} #${it.indices.joinToString(",#")}: ${it.detail}" }
        File(output,"report.md").writeText(lines.joinToString("\n"),Charsets.UTF_8)
        return analysis.summary.copy(crops=indices.size)
    }
}
