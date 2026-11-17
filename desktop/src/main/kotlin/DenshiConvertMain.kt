import com.jpaver.trianglelist.agent.DenshiPipeline
import com.jpaver.trianglelist.cadview.AwtCadPanel
import java.awt.image.BufferedImage
import java.io.File
import java.nio.charset.Charset
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * コマンドライン入口(CP と同じ機能): 
 *   DenshiConvertMain --check <a.sfc> [b.sfc ...]
 *   DenshiConvertMain <入力.tfv|.dxf> <出力.sfc> [--fix-frame] [--png]   (--png: 書いた SFC を読み戻して同名 .png に描画。目視用)
 * 終了コード: 0=合格(警告のみ含む) 2=不合格または失敗
 */
fun main(args: Array<String>) {
    if (args.isNotEmpty() && args[0] == "--disk1-verify") {
        val rest = args.drop(1)
        var disk1Path: String? = null
        var photoDbPath: String? = null
        var dns2Path: String? = null
        var i = 0
        while (i < rest.size) {
            when (rest[i]) {
                "--photo-db" -> { photoDbPath = rest.getOrNull(i + 1); i += 2 }
                "--dns2" -> { dns2Path = rest.getOrNull(i + 1); i += 2 }
                else -> {
                    if (rest[i].startsWith("--") || disk1Path != null) {
                        System.err.println("usage: --disk1-verify <Disk1 フォルダ> --photo-db <photo.db> [--dns2 <DNS2>]")
                        exitProcess(64)
                    }
                    disk1Path = rest[i]; i++
                }
            }
        }
        if (disk1Path == null || photoDbPath == null) {
            System.err.println("usage: --disk1-verify <Disk1 フォルダ> --photo-db <photo.db> [--dns2 <DNS2>]")
            exitProcess(64)
        }
        try {
            val result = com.jpaver.trianglelist.agent.Disk1Verifier.verify(
                File(disk1Path),
                File(photoDbPath),
                dns2Path?.let(::File)
            )
            result.lines().forEach { println(it) }
            exitProcess(if (result.ok) 0 else 2)
        } catch (e: Exception) {
            System.err.println("失敗: ${e.message}")
            exitProcess(2)
        }
    }
    if (args.isNotEmpty() && args[0] == "--disk1-ledger-export") {
        val rest = args.drop(1)
        var dssPath: String? = null
        var outPath: String? = null
        var i = 0
        while (i < rest.size) {
            when (rest[i]) {
                "--dss" -> { dssPath = rest.getOrNull(i + 1); i += 2 }
                "--out" -> { outPath = rest.getOrNull(i + 1); i += 2 }
                else -> {
                    System.err.println("usage: --disk1-ledger-export --dss <DSS フォルダ> --out <ledger.json>")
                    exitProcess(64)
                }
            }
        }
        if (dssPath == null || outPath == null) {
            System.err.println("usage: --disk1-ledger-export --dss <DSS フォルダ> --out <ledger.json>")
            exitProcess(64)
        }
        try {
            val ledger = com.jpaver.trianglelist.agent.Disk1Ledger.exportFromDss(File(dssPath))
            val outFile = File(outPath)
            com.jpaver.trianglelist.agent.Disk1Ledger.saveJson(ledger, outFile)
            println("ok out=${outFile.path} drawings=${ledger.drawings.size} drawingf=${ledger.drawingf.size} plans=${ledger.plans.size} meets=${ledger.meets.size}")
            exitProcess(0)
        } catch (e: Exception) {
            System.err.println("失敗: ${e.message}")
            exitProcess(2)
        }
    }
    if (args.isNotEmpty() && args[0] == "--disk1-build") {
        val rest = args.drop(1)
        var ledgerPath: String? = null
        var photoDbPath: String? = null
        var outPath: String? = null
        var provisionalOrder = false
        var i = 0
        while (i < rest.size) {
            when (rest[i]) {
                "--ledger" -> { ledgerPath = rest.getOrNull(i + 1); i += 2 }
                "--photo-db" -> { photoDbPath = rest.getOrNull(i + 1); i += 2 }
                "--out" -> { outPath = rest.getOrNull(i + 1); i += 2 }
                "--provisional-order" -> { provisionalOrder = true; i++ }
                else -> {
                    System.err.println("usage: --disk1-build --ledger <ledger.json> --photo-db <photo.db> --out <Disk1 出力フォルダ> [--provisional-order]")
                    exitProcess(64)
                }
            }
        }
        if (ledgerPath == null || photoDbPath == null || outPath == null) {
            System.err.println("usage: --disk1-build --ledger <ledger.json> --photo-db <photo.db> --out <Disk1 出力フォルダ> [--provisional-order]")
            exitProcess(64)
        }
        try {
            val ledger = com.jpaver.trianglelist.agent.Disk1Ledger.loadJson(File(ledgerPath))
            val summary = com.jpaver.trianglelist.agent.Disk1Builder.build(
                ledger,
                File(photoDbPath),
                File(outPath),
                provisionalOrder = provisionalOrder
            )
            println(summary.oneLine())
            exitProcess(0)
        } catch (e: Exception) {
            System.err.println("失敗: ${e.message}")
            exitProcess(2)
        }
    }
    if (args.isNotEmpty() && args[0] == "--snapshot") {
        try {
            val (code, lines) = com.jpaver.trianglelist.agent.DrawingSnapshots.runCli(args.drop(1))
            lines.forEach { println(it) }
            exitProcess(code)
        } catch (e: IllegalArgumentException) {
            System.err.println(e.message)
            exitProcess(64)
        } catch (e: Exception) {
            System.err.println("失敗: ${e.message}")
            exitProcess(2)
        }
    }
    if (args.isNotEmpty() && args[0] == "--layout-report") {
        if (args.size !in 3..4) { System.err.println("usage: --layout-report <in.tfv|in.sfc> <output-dir> [reference.pdf]"); exitProcess(64) }
        try {
            println(com.jpaver.trianglelist.agent.LayoutReport.run(File(args[1]), File(args[2]), args.getOrNull(3)?.let(::File)).oneLine())
            exitProcess(0)
        } catch (e: Exception) { System.err.println("layout_report: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--tfv-separate") {
        // --tfv-separate <in.tfv> <out.tfv> <prefix> <layerName> [hidden|visible]  (旧構文、CP の tfv_separate と同じ)
        // --tfv-separate <in.tfv> <out.tfv> name=<layer> [hidden|visible] text~=^DL= type=text color=2 layer=D-BGD bbox=x1,y1,x2,y2 ...
        val editor = com.jpaver.trianglelist.agent.TfvLayerEditor
        val spec = if (args.size < 5) null else runCatching { editor.parseSpec(args.drop(3)) }.getOrElse { System.err.println(it.message); null }
        if (spec == null) {
            System.err.println("usage: --tfv-separate <in.tfv> <out.tfv> ${editor.SPEC_USAGE}"); exitProcess(64)
        }
        try {
            println(editor.separateFile(File(args[1]), File(args[2]), spec))
            exitProcess(0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--tfv-station-fix") {
        // --tfv-station-fix <in.tfv> <out.tfv> [--fills-from <元.tfv>] [--move "<文字>|x1,y1,x2,y2(旧線)|x1,y1,x2,y2(新線)"]...
        // 測点の文字を旧測点線から新測点線へ動かして旧線を消し、元の図面で塗りだった折れ線に塗りの印を戻す(TfvStationFix)
        val rest = args.drop(1)
        val files = mutableListOf<String>(); val moves = mutableListOf<com.jpaver.trianglelist.agent.TfvStationFix.StationMove>(); var from: File? = null
        val hatches = mutableListOf<List<Pair<Double, Double>>>(); var like: com.jpaver.trianglelist.agent.TfvStationFix.Seg? = null
        val deletes = mutableListOf<List<Pair<Double, Double>>>()
        val extends = mutableListOf<List<Pair<Double, Double>>>()
        val textDeletes = mutableListOf<Triple<String, Double, Double>>()
        var i = 0
        while (i < rest.size) {
            when (rest[i]) {
                "--fills-from" -> { from = File(rest[i + 1]); i += 2 }
                "--hatch" -> { hatches += com.jpaver.trianglelist.agent.TfvStationFix.parsePts(rest[i + 1]); i += 2 }
                "--extend-hatch" -> { extends += com.jpaver.trianglelist.agent.TfvStationFix.parsePts(rest[i + 1]); i += 2 }
                "--delete-outline" -> { deletes += com.jpaver.trianglelist.agent.TfvStationFix.parsePts(rest[i + 1]); i += 2 }
                "--delete-text" -> {
                    val p = rest[i + 1].split('|'); require(p.size == 2) { "--delete-text \"文字|x,y\"" }
                    val (x, y) = p[1].split(',').map { it.trim().toDouble() }
                    textDeletes += Triple(p[0], x, y); i += 2
                }
                "--hatch-like" -> { like = com.jpaver.trianglelist.agent.TfvStationFix.parseSeg(rest[i + 1]); i += 2 }
                "--move" -> {
                    val p = rest[i + 1].split('|'); require(p.size == 3) { "--move \"文字|旧線|新線\"" }
                    moves += com.jpaver.trianglelist.agent.TfvStationFix.StationMove(p[0],
                        com.jpaver.trianglelist.agent.TfvStationFix.parseSeg(p[1]), com.jpaver.trianglelist.agent.TfvStationFix.parseSeg(p[2])); i += 2
                }
                else -> { files += rest[i]; i++ }
            }
        }
        if (files.size != 2) { System.err.println("usage: --tfv-station-fix <in.tfv> <out.tfv> [--fills-from <orig.tfv>] [--move \"label|old|new\"]... [--hatch \"x,y;x,y;...\" --hatch-like x1,y1,x2,y2] [--delete-outline \"x,y;...\"] [--delete-text \"文字|x,y\"]... [--extend-hatch \"x,y;...\" --hatch-like ...]"); exitProcess(64) }
        try {
            val out = File(files[1])
            require(out.absoluteFile != File(files[0]).absoluteFile) { "出力を入力と同じにしない(元を残す)" }
            val r = com.jpaver.trianglelist.agent.TfvStationFix.fix(File(files[0]).readBytes(), moves, from?.readBytes())
            var bytes = r.bytes
            if (hatches.isNotEmpty()) {
                val (hb, hr) = com.jpaver.trianglelist.agent.TfvStationFix.addHatch(bytes, hatches, like ?: error("--hatch には --hatch-like が要る"))
                bytes = hb
                hr.forEach { println("hatched boundary n=${it.boundaryVertices} added=${it.added} angle=%.4f spacing=%.3f first_id=${it.firstId}".format(it.angleDeg, it.spacing)) }
            }
            if (extends.isNotEmpty()) {
                val er = com.jpaver.trianglelist.agent.TfvStationFix.extendHatch(bytes, extends, like ?: error("--extend-hatch には --hatch-like が要る"))
                bytes = er.bytes
                er.extended.forEachIndexed { n, xs ->
                    println("strip ${n + 1}: extended=${xs.size} gaps=${er.gaps[n].size}")
                    xs.forEach { println("  extend (%.3f, %.3f) -> (%.3f, %.3f)".format(it.fromX, it.fromY, it.toX, it.toY)) }
                    er.gaps[n].forEach { println("  gap (%.3f, %.3f)-(%.3f, %.3f) len=%.1f".format(it.seg.x1, it.seg.y1, it.seg.x2, it.seg.y2, Math.hypot(it.seg.x2 - it.seg.x1, it.seg.y2 - it.seg.y1))) }
                }
            }
            for (d in deletes) { bytes = com.jpaver.trianglelist.agent.TfvStationFix.deleteOutline(bytes, d); println("deleted outline n=${d.size}") }
            for ((t, x, y) in textDeletes) { bytes = com.jpaver.trianglelist.agent.TfvStationFix.deleteText(bytes, t, x, y); println("deleted text \"$t\" (%.3f, %.3f)".format(x, y)) }
            out.writeBytes(bytes)
            r.moved.forEach { println("moved \"${it.label}\" (%.3f, %.3f) -> (%.3f, %.3f), deleted old line id=${it.deletedId}".format(it.fromX, it.fromY, it.toX, it.toY)) }
            r.filled.forEach { println("filled n=${it.vertexCount} open ${it.oldOpenFlag}->0 bbox=(%.1f, %.1f)-(%.1f, %.1f)".format(it.minX, it.minY, it.maxX, it.maxY)) }
            println("ok moved=${r.moved.size} filled=${r.filled.size}")
            exitProcess(0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--tfv-restyle") {
        // --tfv-restyle <現在.tfv> <元.tfv> <出力.tfv> [--report <tsv>]: 文字の字の幅・間隔を元の図面の値に戻す(TfvTextRestyle)
        val rest = args.drop(1)
        val reportAt = rest.indexOf("--report")
        val report = if (reportAt >= 0) rest.getOrNull(reportAt + 1)?.let(::File) else null
        val files = if (reportAt >= 0) rest.take(reportAt) else rest
        if (files.size != 3) { System.err.println("usage: --tfv-restyle <current.tfv> <original.tfv> <out.tfv> [--report <tsv>]"); exitProcess(64) }
        try {
            val out = File(files[2])
            require(out.absoluteFile != File(files[0]).absoluteFile) { "出力を入力と同じにしない(元を残す)" }
            val r = com.jpaver.trianglelist.agent.TfvTextRestyle.restyle(File(files[0]).readBytes(), File(files[1]).readBytes())
            out.writeBytes(r.bytes)
            report?.writeText(com.jpaver.trianglelist.agent.TfvTextRestyle.tsv(r.rows))
            println(r.oneLine())
            exitProcess(0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--tfv-inspect") {
        // --tfv-inspect layers <a.tfv> | texts <a.tfv> [--layer 名] [--match 正規表現] | diff <a.tfv> <b.tfv>  (CP の tfv_inspect と同じ)
        try {
            println(com.jpaver.trianglelist.agent.TfvInspector.run(args.drop(1)))
            exitProcess(0)
        } catch (e: IllegalArgumentException) { System.err.println(e.message); exitProcess(64) }
        catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--pdf") { // 紙(A1 横)の PDF に: --pdf <in.tfv|in.sfc> <out.pdf>  (CP の pdf と同じ)
        if (args.size != 3) { System.err.println("usage: --pdf <in.tfv|in.sfc> <out.pdf>"); exitProcess(64) }
        val r = try { com.jpaver.trianglelist.pdf.DrawingPdfExporter.export(File(args[1]), File(args[2])) }
            catch (e: Exception) { com.jpaver.trianglelist.pdf.DrawingPdfExporter.Result(false, listOf("失敗: ${e.message}")) }
        r.lines.forEach { println(it) }
        exitProcess(if (r.ok) 0 else 2)
    }
    if (args.isNotEmpty() && args[0] == "--inspect-layout") {
        handleInspectLayout(args)
    }
    if (args.isNotEmpty() && args[0] == "--stamp") {
        handleStamp(args)
    }
    if (args.contains("--in-place")) {
        val simplify = "--simplify" in args
        val positional = args.filterNot { it == "--in-place" || it == "--simplify" }
        if (positional.size != 2) { System.err.println("usage: <in.sfc> <out.sfc> --in-place"); exitProcess(64) }
        try {
            val input = File(positional[0]); val output = File(positional[1])
            require(input.isFile && input.extension.equals("sfc", true)) { "入力 SFC がありません" }
            require(input.canonicalFile != output.canonicalFile) { "入力と出力に同じファイルは指定できません" }
            require(!output.exists()) { "出力先が既にあります: ${output.path}" }
            val recordFile = File(output.parentFile ?: File("."), output.name + ".変換記録.json")
            require(!recordFile.exists()) { "変換記録が既にあります: ${recordFile.path}" }
            val charset = Charset.forName("MS932")
            val result = com.jpaver.trianglelist.agent.SfcInPlacePatch.apply(String(input.readBytes(), charset), simplify)
            val beforeFeatures = com.jpaver.trianglelist.agent.SfcConversionRecord.scan(String(input.readBytes(), charset)).groupingBy { it.second }.eachCount().toSortedMap()
            val afterFeatures = com.jpaver.trianglelist.agent.SfcConversionRecord.scan(result.text).groupingBy { it.second }.eachCount().toSortedMap()
            val record = mapOf("input" to input.name, "output" to output.name, "changes" to result.changes,
                "changeCounts" to result.changes.groupingBy { it.kind }.eachCount(), "unchangedLines" to result.unchangedLines,
                "unchangedSourceLines" to result.unchangedLines,
                "featureCountsBefore" to beforeFeatures, "featureCountsAfter" to afterFeatures, "unsupported" to result.unsupported,
                "standards" to listOf(
                    mapOf("name" to "国土交通省 CAD製図基準", "edition" to "令和7年12月", "url" to "https://www.cals-ed.go.jp/cri_point/"),
                    mapOf("name" to "熊本市電子納品運用ガイドライン（土木編）", "edition" to "令和7年4月", "url" to "https://www.city.kumamoto.jp/kiji0032788/3_2788_444688_up_gxn101rp.pdf")
                ))
            val recordText = com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(record) + System.lineSeparator()
            val stagedOutput = File(output.parentFile ?: File("."), output.name + ".tmp")
            val stagedRecord = File(recordFile.parentFile ?: File("."), recordFile.name + ".tmp")
            stagedOutput.writeBytes(result.text.toByteArray(charset))
            stagedRecord.writeText(recordText, Charsets.UTF_8)
            require(stagedOutput.renameTo(output)) { "出力を確定できません: ${output.path}" }
            if (!stagedRecord.renameTo(recordFile)) {
                output.delete()
                throw IllegalStateException("変換記録を確定できません: ${recordFile.path}")
            }
            println("wrote ${output.absolutePath}")
            println("record ${recordFile.absolutePath}")
            println("change_kind\tcount")
            result.changes.groupingBy { it.kind }.eachCount().toSortedMap().forEach { (kind, count) -> println("$kind\t$count") }
            println("unchanged_source_lines\t${result.unchangedLines}")
            if (result.unsupported.isNotEmpty()) {
                println("unfixable_findings\tcount")
                result.unsupported.forEach { (kind, count) -> println("$kind\t$count") }
            }
            exitProcess(0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--sfc-layer-fix") {
        if (args.size < 3) { System.err.println("usage: --sfc-layer-fix <in.sfc> <out.sfc> [--to-c] [--restore-hidden-from <original.sfc>]"); exitProcess(64) }
        try {
            val input = File(args[1]); val output = File(args[2])
            val recordFile = File(output.parentFile ?: File("."), output.name + ".変換記録.json")
            require(input.isFile) { "入力ファイルがありません: ${args[1]}" }
            require(!output.exists()) { "出力先が既にあります: ${args[2]}" }
            require(!recordFile.exists()) { "変換記録が既にあります: ${recordFile.path}" }
            val options = args.drop(3)
            val toC = "--to-c" in options
            val restoreAt = args.indexOf("--restore-hidden-from")
            require(options.count { it == "--to-c" } <= 1 && (restoreAt < 0 || restoreAt == args.lastIndex - 1)) { "オプションの指定が不正です" }
            require(options.all { it == "--to-c" || it == "--restore-hidden-from" || (restoreAt >= 0 && args.indexOf(it) == restoreAt + 1) }) { "不明なオプション" }
            val originalFile = if (restoreAt >= 0) args.getOrNull(restoreAt + 1)?.let { File(it).also { f -> require(f.isFile) { "原本がありません: $it" } } } else null
            val original = originalFile?.readText(Charset.forName("MS932"))
            val result = com.jpaver.trianglelist.agent.SfcLayerFix.apply(input.readText(Charset.forName("MS932")), toC, original, input.name, output.name, originalFile?.name)
            output.writeBytes(result.text.toByteArray(Charset.forName("MS932")))
            val json = com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(result.record)
            recordFile.writeText(json + System.lineSeparator(), Charsets.UTF_8)
            println("wrote ${output.path}")
            println("record ${recordFile.path}")
            exitProcess(0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0].startsWith("--oracle-")) {
        try { val code = com.jpaver.trianglelist.agent.OracleMailbox.run(args.toList()); exitProcess(code) }
        catch (e: Exception) { System.err.println("失敗: ${e.message ?: e.javaClass.simpleName}"); exitProcess(2) }
        exitProcess(0)
    }
    if (args.isNotEmpty() && (args[0] == "--stale-record" || args[0] == "--stale-check")) {
        val force = "--force" in args
        val positional = args.drop(1).filter { it != "--force" }
        if (positional.size != 2) { System.err.println("usage: ${args[0]} <案件フォルダ> <対応表.tsv> [--force]"); exitProcess(64) }
        try {
            val root = File(positional[0]); val tsv = File(positional[1])
            if (args[0] == "--stale-record") {
                val saved = com.jpaver.trianglelist.agent.StaleOutputHashes.record(root, tsv, force)
                println("記録: $saved")
                exitProcess(0)
            }
            val results = com.jpaver.trianglelist.agent.StaleOutputHashes.check(root, tsv)
            results.forEach { println("${it.state}\t${it.mapping.output}\t${it.mapping.note}") }
            exitProcess(if (results.all { it.state == "最新" || it.state == "対象外(.gsheet)" }) 0 else 1)
        } catch (e: Exception) {
            System.err.println("失敗: ${e.message}")
            exitProcess(2)
        }
    }
    if (args.isNotEmpty() && args[0] == "--check") {
        var bad = 0
        for (a in args.drop(1)) {
            val o = DenshiPipeline.check(a)
            o.lines.forEach { println(it) }
            if (!o.ok) bad++
        }
        exitProcess(if (bad > 0) 2 else 0)
    }
    if (args.isNotEmpty() && args[0] == "--sfc-fidelity") { // tfv(正本)と変換した SFC の件数突き合わせ表: --sfc-fidelity <in.tfv> <out.sfc> [fixframe|nofixframe]  終了コード 0=OK/WARN 2=NG
        if (args.size !in 3..4 || (args.size == 4 && args[3] !in setOf("fixframe", "nofixframe"))) {
            System.err.println("usage: --sfc-fidelity <in.tfv> <out.sfc> [fixframe|nofixframe]"); exitProcess(64)
        }
        try {
            val r = com.jpaver.trianglelist.agent.SfcFidelity.compare(File(args[1]), File(args[2]), args.getOrNull(3)?.let { it == "fixframe" })
            r.lines.forEach { println(it) }
            exitProcess(if (r.status == "NG") 2 else 0)
        } catch (e: Exception) { System.err.println("失敗: ${e.message}"); exitProcess(2) }
    }
    if (args.isNotEmpty() && args[0] == "--to-tfv") { // 図面(tfv/dxf/sfc 以外は不可)を CADWe'll の tfv に: --to-tfv <ひな形.tfv> <入力.dxf|.tfv> <出力.tfv> [--normalize]
        if (args.size !in 4..6) { System.err.println("usage: --to-tfv <template.tfv> <in.dxf|in.tfv> <out.tfv> [--normalize] [--keep-template]"); exitProcess(64) }
        val out = File(args[3]); if (out.exists()) { System.err.println("output exists: ${args[3]}"); exitProcess(2) }
        var parsed = DenshiPipeline.load(File(args[2])) ?: run { System.err.println("unsupported input: ${args[2]}"); exitProcess(2) }
        if ("--normalize" in args) {
            com.jpaver.trianglelist.agent.FrameMarginFix.apply(parsed)?.let { parsed = it.fixed }
            parsed = com.jpaver.trianglelist.agent.DrawingNormalize.apply(parsed).fixed
            com.jpaver.trianglelist.agent.FrameSnap.apply(parsed)?.let { parsed = it.fixed }
        }
        val r = com.jpaver.trianglelist.agent.TfvWriter.write(File(args[1]).readBytes(), parsed, keepTemplate = "--keep-template" in args)
        out.writeBytes(r.bytes)
        println("wrote ${out.path}: ${r.written} skipped=${r.skipped} fallbacks=${r.fallbacks}")
        exitProcess(0)
    }
    if (args.isNotEmpty() && (args[0] == "--jisshi-plan1" || args[0] == "--jisshi-marking5")) { // 照査図面から不要朱書きを削除し実施数値を直接書き換え
        val isPlan1 = args[0] == "--jisshi-plan1"
        val png = "--png" in args
        val positional = args.filterNot { it.startsWith("--") }
        if (positional.size != 2) { System.err.println("usage: ${args[0]} <in.sfc> <out.sfc> [--png]"); exitProcess(64) }
        val inFile = File(positional[0]); val outFile = File(positional[1])
        if (!inFile.isFile) { System.err.println("input not found: ${inFile.path}"); exitProcess(2) }
        if (outFile.exists()) { System.err.println("output exists: ${outFile.path}"); exitProcess(2) }
        val rule = if (isPlan1) com.jpaver.trianglelist.agent.JisshiInPlace.defaultPlan1Rule()
                   else com.jpaver.trianglelist.agent.JisshiInPlace.defaultMarking5Rule()
        val srcText = inFile.readText(Charset.forName("MS932"))
        val converted = com.jpaver.trianglelist.agent.JisshiInPlace.applySfc(srcText, rule)
        outFile.writeBytes(converted.toByteArray(Charset.forName("MS932")))
        println("wrote ${outFile.path}")
        if (png) {
            System.setProperty("java.awt.headless", "true")
            val p = DenshiPipeline.load(outFile) ?: error("cannot reload ${outFile.path}")
            val sheet = com.jpaver.trianglelist.agent.DxfToSfc.findSheet(p)
            val k = sheet?.let { (it[2] - it[0]) / 841.0 } ?: 1.0
            val ox = sheet?.get(0) ?: 0.0; val oy = sheet?.get(1) ?: 0.0
            val ppm = 4.0
            val w = (841 * ppm).toInt(); val h = (594 * ppm).toInt()
            val panel = AwtCadPanel(); panel.setBounds(0, 0, w, h); panel.showGuides = false
            panel.setParseResult(p.copy(texts = p.texts.filter { it.text.isNotEmpty() }))
            val scale = ppm / k
            panel.setView(scale, -ox * scale, (oy + 594 * k) * scale)
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { im -> im.createGraphics().also { g -> panel.paint(g); g.dispose() } }
            val pngOut = File(outFile.parentFile ?: File("."), outFile.nameWithoutExtension + ".png")
            ImageIO.write(img, "png", pngOut)
            println("rendered ${pngOut.path} ${img.width}x${img.height}")
        }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--compare") { // 原本と変換後を AICAD ビューワで描き 左=原本 中=変換後 右=差分(赤=原本だけ 青=変換後だけ)を 1 枚に: --compare <原本.sfc> <変換後.sfc> <out.png> [px/mm]
        if (args.size !in 4..5) { System.err.println("usage: --compare <orig.sfc> <conv.sfc> <out.png> [px/mm]"); exitProcess(64) }
        System.setProperty("java.awt.headless", "true")
        val ppm = if (args.size == 5) args[4].toDouble() else 1.0
        fun draw(path: String): BufferedImage {
            val p = DenshiPipeline.load(File(path)) ?: error("cannot load $path")
            val sheet = com.jpaver.trianglelist.agent.DxfToSfc.findSheet(p)
            val k = sheet?.let { (it[2] - it[0]) / 841.0 } ?: 1.0
            val ox = sheet?.get(0) ?: 0.0; val oy = sheet?.get(1) ?: 0.0
            val w = (841 * ppm).toInt(); val h = (594 * ppm).toInt()
            val panel = AwtCadPanel(); panel.setBounds(0, 0, w, h); panel.showGuides = false
            panel.setParseResult(p.copy(texts = p.texts.filter { it.text.isNotEmpty() }))
            val scale = ppm / k
            panel.setView(scale, -ox * scale, (oy + 594 * k) * scale)
            return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img -> img.createGraphics().also { g -> panel.paint(g); g.dispose() } }
        }
        val a = draw(args[1]); val b = draw(args[2])
        val w = a.width; val h = a.height
        val diff = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        var onlyA = 0; var onlyB = 0
        fun dark(c: Int) = ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3 < 200
        for (y in 0 until h) for (x in 0 until w) {
            val da = dark(a.getRGB(x, y)); val db = dark(b.getRGB(x, y))
            diff.setRGB(x, y, when { da && db -> 0x808080; da -> { onlyA++; 0xFF0000 }; db -> { onlyB++; 0x0000FF }; else -> 0xFFFFFF })
        }
        val out = BufferedImage(w * 3, h, BufferedImage.TYPE_INT_RGB)
        out.createGraphics().also { g -> g.drawImage(a, 0, 0, null); g.drawImage(b, w, 0, null); g.drawImage(diff, w * 2, 0, null); g.dispose() }
        ImageIO.write(out, "png", File(args[3]))
        println("wrote ${args[3]} ${out.width}x${out.height} onlyOriginal=$onlyA onlyConverted=$onlyB")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--render") { // 紙の範囲を画像に(目視用): --render <in.tfv|dxf|sfc> <out.png> [x0 y0 x1 y1 (紙mm)] [px/mm]
        if (args.size != 3 && args.size !in 7..8) { System.err.println("usage: --render <in> <out.png> [x0 y0 x1 y1 mm] [px/mm]"); exitProcess(64) }
        System.setProperty("java.awt.headless", "true")
        val inF = File(args[1])
        val p = DenshiPipeline.load(inF) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        val sheet = com.jpaver.trianglelist.agent.DxfToSfc.findSheet(p)
        val k = sheet?.let { (it[2] - it[0]) / 841.0 } ?: 1.0 // モデル / 紙mm
        val ox = sheet?.get(0) ?: 0.0; val oy = sheet?.get(1) ?: 0.0
        val r = if (args.size >= 7) args.slice(3 until 7).map { it.toDouble() } else listOf(0.0, 0.0, 841.0, 594.0)
        val ppm = if (args.size == 8) args[7].toDouble() else 2.0
        val w = ((r[2] - r[0]) * ppm).toInt(); val h = ((r[3] - r[1]) * ppm).toInt()
        val panel = AwtCadPanel()
        panel.setBounds(0, 0, w, h)
        panel.showGuides = false
        panel.setParseResult(p.copy(texts = p.texts.filter { it.text.isNotEmpty() }))
        val scale = ppm / k
        panel.setView(scale, -(ox + r[0] * k) * scale, (oy + r[3] * k) * scale)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().also { g -> panel.paint(g); g.dispose() }
        ImageIO.write(img, "png", File(args[2]))
        println("wrote ${args[2]} ${w}x$h")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--declutter") { // ぶつかる文字を空いている位置へずらして tfv に書き直す: --declutter <in.tfv> <out.tfv> [最大mm]
        if (args.size !in 3..4) { System.err.println("usage: --declutter <in.tfv> <out.tfv> [maxMm]"); exitProcess(64) }
        val inF = File(args[1]); val out = File(args[2])
        if (out.exists()) { System.err.println("output exists: ${args[2]}"); exitProcess(2) }
        val p = DenshiPipeline.load(inF) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        val r = com.jpaver.trianglelist.agent.TextDeclutter.apply(p, maxMm = args.getOrNull(3)?.toDouble() ?: 4.0)
        r.moved.forEach { println("  moved 「${it.before.text}」 %.2f,%.2f mm".format(it.dxMm, it.dyMm)) }
        r.unresolved.forEach { println("  UNRESOLVED 「${it.text}」") }
        val w = com.jpaver.trianglelist.agent.TfvWriter.write(inF.readBytes(), r.fixed)
        out.writeBytes(w.bytes)
        println("moved=${r.moved.size} unresolved=${r.unresolved.size} wrote ${out.path} ${w.written} skipped=${w.skipped} fallbacks=${w.fallbacks}")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--move-region") { // 紙の範囲に丸ごと入る図形を動かして tfv に書く: --move-region <in.tfv> <out.tfv> x0 y0 x1 y1 dx dy (紙mm)
        if (args.size != 9) { System.err.println("usage: --move-region <in.tfv> <out.tfv> x0 y0 x1 y1 dx dy"); exitProcess(64) }
        val inF = File(args[1]); val out = File(args[2])
        if (out.exists()) { System.err.println("output exists: ${args[2]}"); exitProcess(2) }
        val p = DenshiPipeline.load(inF) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        val v = args.slice(3 until 9).map { it.toDouble() }
        val (r, n) = com.jpaver.trianglelist.agent.TextEdit.moveRegion(p, v[0], v[1], v[2], v[3], v[4], v[5])
        val w = com.jpaver.trianglelist.agent.TfvWriter.write(inF.readBytes(), r)
        out.writeBytes(w.bytes)
        println("moved=$n wrote ${out.path} ${w.written} skipped=${w.skipped} fallbacks=${w.fallbacks}")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--find-text") { // 文字を探して紙の位置を出す: --find-text <in> <含む文字列>
        if (args.size != 3) { System.err.println("usage: --find-text <in.tfv|dxf> <substring>"); exitProcess(64) }
        val p = DenshiPipeline.load(File(args[1])) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        com.jpaver.trianglelist.agent.TextEdit.find(p, args[2]).forEach { (t, xy) -> println("「${t.text}」 at %.1f %.1f mm  h=%.1f r=%.2f align=%d,%d".format(xy.first, xy.second, t.height / com.jpaver.trianglelist.agent.TextEdit.k(p), t.rotation, t.alignH, t.alignV)) }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--move-text") { // 文字を 1 つ動かして tfv に書き直す: --move-text <in.tfv> <out.tfv> <文字列> <x mm> <y mm> <dx mm> <dy mm> [--leader]
        if (args.size !in 8..9) { System.err.println("usage: --move-text <in.tfv> <out.tfv> <text> <x> <y> <dx> <dy> [--leader]"); exitProcess(64) }
        val inF = File(args[1]); val out = File(args[2])
        if (out.exists()) { System.err.println("output exists: ${args[2]}"); exitProcess(2) }
        val p = DenshiPipeline.load(inF) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        val r = com.jpaver.trianglelist.agent.TextEdit.move(p, args[3], args[4].toDouble(), args[5].toDouble(), args[6].toDouble(), args[7].toDouble(), leader = "--leader" in args)
            ?: run { System.err.println("text not found: ${args[3]}"); exitProcess(2) }
        val w = com.jpaver.trianglelist.agent.TfvWriter.write(inF.readBytes(), r)
        out.writeBytes(w.bytes)
        println("wrote ${out.path} ${w.written} skipped=${w.skipped} fallbacks=${w.fallbacks}")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--text-overlaps") { // 紙の上で重なる文字の組: --text-overlaps <in.tfv|in.dxf>
        if (args.size != 2) { System.err.println("usage: --text-overlaps <in.tfv|in.dxf>"); exitProcess(64) }
        val p = DenshiPipeline.load(File(args[1])) ?: run { System.err.println("unsupported input"); exitProcess(2) }
        val sheet = com.jpaver.trianglelist.agent.DxfToSfc.findSheet(p)
        val sx = sheet?.let { 841.0 / (it[2] - it[0]) } ?: 1.0
        fun mm(t: com.jpaver.trianglelist.dxf.DxfText) = "(%.0f,%.0f)".format((t.x - (sheet?.get(0) ?: 0.0)) * sx, (t.y - (sheet?.get(1) ?: 0.0)) * sx)
        val pairs = com.jpaver.trianglelist.agent.TextOverlap.find(p)
        println("texts=${p.texts.size} overlapping pairs=${pairs.size} (紙mm, 文字高mm, 角度)")
        pairs.forEach { (a, b) -> println("  「${a.text}」${mm(a)} h=%.1f r=%.0f  ×  「${b.text}」${mm(b)} h=%.1f r=%.0f".format(a.height * sx, a.rotation, b.height * sx, b.rotation)) }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--tfv-align-match") { // tfv の文字の配置コードを、同じ図面の DXF の配置と突き合わせて数える: --tfv-align-match <a.tfv> <a.dxf>
        if (args.size != 3) { System.err.println("usage: --tfv-align-match <a.tfv> <a.dxf>"); exitProcess(64) }
        val r = com.jpaver.trianglelist.dxf.TfvDecoder().decode(File(args[1]))
        val dxf = DenshiPipeline.load(File(args[2])) ?: run { System.err.println("bad dxf"); exitProcess(2) }
        val byText = dxf.texts.groupBy { it.text.trim() }
        val tally = sortedMapOf<Int, MutableMap<Pair<Int, Int>, Int>>()
        val rot = linkedMapOf<String, Int>(); val pos = linkedMapOf<String, Int>()
        r.parse.texts.forEachIndexed { i, t ->
            val code = r.textAlignCodes.getOrNull(i) ?: return@forEachIndexed
            val cands = byText[t.text.trim()] ?: return@forEachIndexed
            // DXF の文字は配置点が違うので、同じ文字列で最も近いものを取る
            val d = cands.minBy { (it.x - t.x) * (it.x - t.x) + (it.y - t.y) * (it.y - t.y) }
            tally.getOrPut(code) { mutableMapOf() }.merge(d.alignH to d.alignV, 1, Int::plus)
            if (t.rotation != 0.0 || d.rotation != 0.0) rot.merge("%.2f -> %.2f".format(d.rotation, t.rotation), 1, Int::plus)
            pos.merge("%s dx=%.0f dy=%.0f".format(code, t.x - d.x, t.y - d.y), 1, Int::plus)
        }
        println("rotation dxf -> tfv: ${rot.entries.take(12)}")
        println("insert offset tfv - dxf: ${pos.entries.sortedByDescending { it.value }.take(12)}")
        tally.forEach { (code, m) -> println("tfv align $code -> dxf (h,v): $m") }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--tfv-diff") { // 2 つの tfv の違いを塊ごとに: --tfv-diff <a.tfv> <b.tfv>
        if (args.size != 3) { System.err.println("usage: --tfv-diff <a.tfv> <b.tfv>"); exitProcess(64) }
        val ca = com.jpaver.trianglelist.dxf.TfvContainer.read(File(args[1]).readBytes()) ?: run { System.err.println("bad a"); exitProcess(2) }
        val cb = com.jpaver.trianglelist.dxf.TfvContainer.read(File(args[2]).readBytes()) ?: run { System.err.println("bad b"); exitProcess(2) }
        fun hex(b: ByteArray, n: Int = 120) = b.take(n).joinToString("") { "%02x".format(it) }
        println("header diff bytes: " + ca.header.indices.filter { ca.header[it] != cb.header[it] }.joinToString(",") { "0x%x".format(it) })
        for (i in 0 until com.jpaver.trianglelist.dxf.TfvContainer.SECTION_COUNT) {
            val sa = ca.sections[i]; val sb = cb.sections[i]
            if (sa == null && sb == null) continue
            if (sa == null || sb == null || sa.size != sb.size) { println("section $i: chunk count ${sa?.size} vs ${sb?.size}"); continue }
            sa.zip(sb).forEachIndexed { k, (x, y) ->
                val px = x.payload(); val py = y.payload()
                if (x.tag == y.tag && px.contentEquals(py)) return@forEachIndexed
                println("section $i chunk $k tag %04x/%04x payload ${px.size} vs ${py.size}".format(x.tag, y.tag))
                val ix = if (x.compressed) com.jpaver.trianglelist.dxf.TfvContainer.innerChunks(px) else null
                val iy = if (y.compressed) com.jpaver.trianglelist.dxf.TfvContainer.innerChunks(py) else null
                if (ix != null && iy != null) {
                    // 先頭から一致する所、末尾から一致する所を除いた真ん中を出す
                    var s = 0; while (s < ix.size && s < iy.size && ix[s].tag == iy[s].tag && ix[s].data.contentEquals(iy[s].data)) s++
                    var e = 0; while (e < ix.size - s && e < iy.size - s && ix[ix.size - 1 - e].tag == iy[iy.size - 1 - e].tag && ix[ix.size - 1 - e].data.contentEquals(iy[iy.size - 1 - e].data)) e++
                    println("  inner: same head $s, same tail $e, a middle ${ix.size - s - e}, b middle ${iy.size - s - e}")
                    ix.subList(s, ix.size - e).take(12).forEach { println("   a %04x %d: %s".format(it.tag, it.data.size, hex(it.data))) }
                    iy.subList(s, iy.size - e).take(12).forEach { println("   b %04x %d: %s".format(it.tag, it.data.size, hex(it.data))) }
                } else {
                    val d = px.indices.firstOrNull { it >= py.size || px[it] != py[it] } ?: px.size
                    println("  first diff at $d: a=${hex(px.copyOfRange(d, minOf(px.size, d + 48)))} b=${hex(py.copyOfRange(minOf(d, py.size), minOf(py.size, d + 48)))}")
                }
            }
        }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--tfv-dump") { // 塊ごとに中身(展開済み)をファイルへ: --tfv-dump <in.tfv> <outDir>  名前は s<区画>_<順>_<種類>.bin
        if (args.size != 3) { System.err.println("usage: --tfv-dump <in.tfv> <outDir>"); exitProcess(64) }
        val c = com.jpaver.trianglelist.dxf.TfvContainer.read(File(args[1]).readBytes()) ?: run { System.err.println("not a readable tfv"); exitProcess(2) }
        val dir = File(args[2]).also { it.mkdirs() }
        c.sections.forEachIndexed { i, s -> s?.forEachIndexed { k, ch ->
            File(dir, "s%02d_%02d_%04x.bin".format(i, k, ch.tag)).writeBytes(ch.payload())
            if (ch.compressed) {
                val inner = com.jpaver.trianglelist.dxf.TfvContainer.innerChunks(ch.payload())
                println("s%02d_%02d inner: ".format(i, k) + (inner?.groupingBy { "%04x".format(it.tag) }?.eachCount()?.toString() ?: "not chunks") +
                    (inner?.let { " rejoin=" + com.jpaver.trianglelist.dxf.TfvContainer.joinChunks(it).contentEquals(ch.payload()) } ?: ""))
                // 図形の種類(0002 の 2 つ目の値)ごとの件数と、最初の 1 件の 0003 の中身
                if (inner != null) {
                    val seen = LinkedHashMap<Int, Int>()
                    inner.forEachIndexed { j, c ->
                        if (c.tag == 2 && c.data.size >= 8 && j + 1 < inner.size) {
                            val ty = java.nio.ByteBuffer.wrap(c.data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4)
                            if (ty !in seen) {
                                val d = inner[j + 1].data
                                println("  type $ty first id=${java.nio.ByteBuffer.wrap(c.data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0)} len=${d.size}: " + d.take(160).joinToString("") { "%02x".format(it) })
                            }
                            seen.merge(ty, 1, Int::plus)
                        }
                    }
                    println("  types: $seen")
                    inner.filter { it.tag == 4 }.take(3).forEach { println("  0004 len=${it.data.size}: " + it.data.take(80).joinToString("") { b -> "%02x".format(b) }) }
                }
            }
        } }
        println("dumped to ${dir.path}")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--tfv-rebuild") { // tfv を分解して組み立て直す(圧縮の塊は展開→圧縮し直し): --tfv-rebuild <in.tfv> <out.tfv>
        if (args.size != 3 && args.size != 5) { System.err.println("usage: --tfv-rebuild <in.tfv> <out.tfv> [--shift-hlines <mm>]"); exitProcess(64) }
        val src = File(args[1]).readBytes()
        val c = com.jpaver.trianglelist.dxf.TfvContainer.read(src) ?: run { System.err.println("not a readable tfv: ${args[1]}"); exitProcess(2) }
        println("same bytes when written unchanged: ${c.write().contentEquals(src)}")
        c.sections.forEachIndexed { i, s -> if (s != null) println("section $i: " + s.joinToString(" ") { "%04x/%d:%d%s".format(it.tag, it.section, it.data.size, if (it.compressed) "z" + it.payload().size else "") }) }
        // 試験用: --shift-hlines <mm> で水平線(種別 24)の Y を全部ずらす。中身を変えた tfv を CADWe'll が開くかの確認用
        val shift = args.indexOf("--shift-hlines").takeIf { it > 0 }?.let { args[it + 1].toDouble() }
        var shifted = 0
        fun edit(p: ByteArray): ByteArray {
            if (shift == null) return p
            val b = java.nio.ByteBuffer.wrap(p).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val mark = byteArrayOf(0x03, 0x00, 0x05, 0x00, 0x1E)
            var i = 0
            while (i <= p.size - 54) {
                if ((0 until 5).all { p[i + it] == mark[it] } && p[i + 9] == 0x0F.toByte() && b.getInt(i + 5) == 0x28 && b.getInt(i + 10) == 0x28 && b.getInt(i + 14) == 24) {
                    b.putDouble(i + 30, b.getDouble(i + 30) + shift); shifted++; i += 14 + 0x28
                } else i++
            }
            return p
        }
        val rebuilt = com.jpaver.trianglelist.dxf.TfvContainer(c.header, c.sections.map { s -> s?.map { if (it.compressed) it.withPayload(edit(it.payload())) else it } })
        val out = File(args[2]); if (out.exists()) { System.err.println("output exists: ${args[2]}"); exitProcess(2) }
        out.writeBytes(rebuilt.write())
        println("wrote ${out.length()} bytes (input ${src.size}) shifted=$shifted")
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--drawings") { // 図面フォルダ: --drawings <設定ファイル> <出力先フォルダ>
        if (args.size != 3) { System.err.println("usage: --drawings <manifest.txt> <outDir>"); exitProcess(64) }
        val r = com.jpaver.trianglelist.agent.DrawingPackage.fromManifest(File(args[1]), File(args[2]))
        r.lines.forEach { println(it) }
        exitProcess(if (r.ok) 0 else 2)
    }
    if (args.isNotEmpty() && args[0] == "--dns2-show") { // 表 1 つの見出し・索引・行(削除済みも): --dns2-show <DB> <表名>
        if (args.size != 3) { System.err.println("usage: --dns2-show <DNS2/DB> <table>"); exitProcess(64) }
        com.jpaver.trianglelist.agent.Dns2Table.open(File(args[1]), args[2]).describe().forEach { println(it) }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--dns2-diff") { // 2 つの DB の違いを表ごとに: --dns2-diff <前の DB> <後の DB>
        if (args.size != 3) { System.err.println("usage: --dns2-diff <before DB> <after DB>"); exitProcess(64) }
        com.jpaver.trianglelist.agent.Dns2Diff.diff(File(args[1]), File(args[2])).forEach { println(it) }
        exitProcess(0)
    }
    // 登録の台帳(読むだけ): --dns2-review <DSSnnn/DNS2> [--plan <確定フォルダか登録予定表>] [--local-drive I:] --out <台帳.html>
    //   予定表と DB を突き合わせ、1 件ずつ状態と縮小画像を HTML に出す。食い違いがあれば終了コード 2。
    if (args.isNotEmpty() && args[0] == "--dns2-review") {
        fun opt(n: String) = args.indexOf(n).takeIf { it > 0 && it + 1 < args.size }?.let { args[it + 1] }
        val dns2 = File(args.getOrNull(1) ?: "")
        val out = opt("--out")?.let(::File)
        if (!File(dns2, "DB").isDirectory || out == null) { System.err.println("usage: --dns2-review <DSSnnn/DNS2> [--plan <tsv>] [--local-drive I:] --out <html>"); exitProcess(64) }
        System.setProperty("java.awt.headless", "true")
        val planFile = opt("--plan")?.let(::File)
        val loaded = planFile?.let { com.jpaver.trianglelist.agent.Dns2Review.loadPlan(it, dns2) }
        val es = com.jpaver.trianglelist.agent.Dns2Review.entries(dns2, loaded?.first, loaded?.second ?: File("."), opt("--local-drive"))
        out.writeText(com.jpaver.trianglelist.agent.Dns2Review.html(es, "電子納品 登録台帳 " + dns2.absoluteFile.parentFile.name))
        es.groupingBy { it.state.label }.eachCount().forEach { (k, v) -> println("$k: $v") }
        es.filter { !it.state.ok }.forEach { println("要確認: ${it.planLine?.let { l -> "$l 行目 " } ?: ""}${it.docsName} ${it.state.label}") }
        // デキスパートの情報チェックと同じ規則で、図面の基準点を確かめる
        val info = com.jpaver.trianglelist.agent.Dns2InfoCheck.check(File(dns2, "DB"))
        println("情報チェック(基準点): " + if (info.isEmpty()) "問題なし" else "${info.size} 件")
        info.forEach { println("要確認: 書類 ${it.docId} ${it.name} ${it.message}") }
        println("台帳: $out")
        exitProcess(if (es.all { it.state.ok } && info.isEmpty()) 0 else 2)
    }
    // デキスパートにだけある書類を仮登録に写す(DB には触らない): --dns2-stage <DSSnnn/DNS2> <登録フォルダ>
    if (args.isNotEmpty() && args[0] == "--dns2-stage") {
        if (args.size != 3) { System.err.println("usage: --dns2-stage <DSSnnn/DNS2> <登録フォルダ>"); exitProcess(64) }
        val dns2 = File(args[1]); val root = File(args[2])
        val R = com.jpaver.trianglelist.agent.Dns2Review
        val fs = R.folders(File(dns2, "DB")); R.makeFolderTree(R.provisional(root), fs); R.makeFolderTree(R.official(root), fs)
        val (plan, base) = R.loadPlan(R.official(root), dns2)
        for (e in R.entries(dns2, plan, base, null).filter { it.state == com.jpaver.trianglelist.agent.Dns2Review.State.UNPLANNED && it.file?.isFile == true && it.fldId != null }) {
            val f = fs.single { it.fldId == e.fldId }
            val dest = File(R.folderDir(R.provisional(root), f), e.file!!.name)
            if (dest.exists()) { println("ある: $dest"); continue }
            println("仮登録へ: " + R.folderKeep(R.provisional(root), e.file!!, f))
        }
        exitProcess(0)
    }
    // 書き込み 2 種。どちらも先に DNS2 フォルダ全体を --backup <フォルダ> へ複製し、中身が一致するのを確かめてから書く。
    //   --dns2-register <DSSnnn/DNS2> --like <手本の DocID> --backup <dir> <file.SFC> <図面名> <縮尺> [取り込み元として記録するパス]
    //   --dns2-set <DSSnnn/DNS2> --backup <dir> <DocID> 項目=値 ...
    //   --dns2-add <DSSnnn/DNS2> --backup <dir> [--drive G:] <FldID> <file.pdf> ...   (PDF などを打合せ簿・施工計画書・その他のフォルダへ。
    //       --drive: 取り込み元として記録するパスのドライブ名を差し替える。デキスパートの PC では同じ Google ドライブが G:)
    //   --dns2-replace <DSSnnn/DNS2> --backup <dir> <DocID> <file.SFC> [取り込み元として記録するパス]   (図面の中身と縮小画像の差し替え。デキスパート起動中は止める)
    // 図面を tfv から作り直して本登録と DNS2 を差し替える(変換→検査→忠実度→PNG→退避→配置→差し替え→md5):
    //   --denshi-republish <in.tfv> <本登録の SFC> --dns2 <DSSnnn/DNS2> --doc <DocID> --backup <dir> [--fix-frame] [--dry-run] [--source <記録するパス>] [--drive G:]
    if (args.isNotEmpty() && args[0] == "--denshi-republish") {
        val o = try { com.jpaver.trianglelist.agent.DenshiRepublish.parseCli(args.drop(1)) }
            catch (e: IllegalArgumentException) { System.err.println(e.message); System.err.println(com.jpaver.trianglelist.agent.DenshiRepublish.CLI_USAGE); exitProcess(64) }
        val r = try { com.jpaver.trianglelist.agent.DenshiRepublish.run(o) }
            catch (e: Exception) { com.jpaver.trianglelist.agent.DenshiRepublish.Result(false, "例外", listOf("失敗: ${e.message}")) }
        r.lines.forEach { println(it) }
        exitProcess(if (r.ok) 0 else 2)
    }
    //   --dns2-drop-empty-points <DSSnnn/DNS2> --backup <dir>   (図面の基準点の表から値の無い行を消す。デキスパート起動中は止める)
    if (args.isNotEmpty() && (args[0] == "--dns2-register" || args[0] == "--dns2-set" || args[0] == "--dns2-add" || args[0] == "--dns2-apply" || args[0] == "--dns2-replace" || args[0] == "--dns2-drop-empty-points")) {
        fun opt(n: String) = args.indexOf(n).takeIf { it > 0 && it + 1 < args.size }?.let { args[it + 1] }
        val dns2 = File(args.getOrNull(1) ?: "")
        val backup = opt("--backup")?.let(::File)
        if (!File(dns2, "DB").isDirectory || backup == null) { System.err.println("usage: ${args[0]} <DSSnnn/DNS2> --backup <dir> ..."); exitProcess(64) }
        val skip = setOf("--like", "--backup", "--drive", "--plan", "--local-drive")
        val rest = args.drop(2).filterIndexed { i, a -> a !in skip && args.drop(2).getOrNull(i - 1) !in skip }
        if (args[0] == "--dns2-replace" || args[0] == "--dns2-drop-empty-points") {
            val running = com.jpaver.trianglelist.agent.DexpertProcess.running()
            if (running.isNotEmpty()) { System.err.println("デキスパートが起動中 $running。閉じてからやり直す"); exitProcess(2) }
            if (args[0] == "--dns2-replace" && (rest.size !in 2..3 || rest[0].toIntOrNull() == null)) { System.err.println("usage: --dns2-replace <DSSnnn/DNS2> --backup <dir> <DocID> <file.SFC> [取り込み元パス]"); exitProcess(64) }
        }
        val dest = try { com.jpaver.trianglelist.agent.Dns2Backup.copy(dns2, backup) } catch (e: Exception) { System.err.println(e.message); exitProcess(2) }
        println("バックアップ: $dest")
        try {
            if (args[0] == "--dns2-drop-empty-points") {
                com.jpaver.trianglelist.agent.Dns2InfoCheck.dropEmptyPointRows(dns2).forEach { println(it) }
                com.jpaver.trianglelist.agent.Dns2InfoCheck.check(File(dns2, "DB")).forEach { println("まだ要確認: 書類 ${it.docId} ${it.name} ${it.message}") }
            } else if (args[0] == "--dns2-replace") {
                val sfc = File(rest[1]).absoluteFile
                com.jpaver.trianglelist.agent.Dns2Register.replaceDrawing(dns2, rest[0].toInt(), sfc, thumbnailJpeg(sfc), rest.getOrNull(2) ?: sfc.path).forEach { println(it) }
            } else if (args[0] == "--dns2-apply") {
                val plan = opt("--plan")?.let(::File) ?: run { System.err.println("--plan <登録予定表> が要る"); exitProcess(64) }
                com.jpaver.trianglelist.agent.Dns2Review.apply(dns2, plan, opt("--local-drive"), opt("--drive"), thumbnail = ::thumbnailJpeg).forEach { println(it) }
            } else if (args[0] == "--dns2-add") {
                val fld = rest[0].toInt()
                val drive = opt("--drive")
                for (p in rest.drop(1)) {
                    val f = File(p).absoluteFile
                    val src = f.path.replace('/', '\\').let { s -> if (drive != null && s.length > 1 && s[1] == ':') drive + s.substring(2) else s }
                    com.jpaver.trianglelist.agent.Dns2Register.registerDoc(dns2, fld, f, sourcePath = src).lines.forEach { println(it) }
                }
            } else if (args[0] == "--dns2-set") {
                val changes = rest.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
                com.jpaver.trianglelist.agent.Dns2Register.setInfo(dns2, rest[0].toInt(), changes).forEach { println(it) }
            } else {
                val like = opt("--like")?.toIntOrNull() ?: run { System.err.println("--like <DocID> が要る"); exitProcess(64) }
                val sfc = File(rest[0])
                val r = com.jpaver.trianglelist.agent.Dns2Register.register(dns2, like, sfc, rest[1], rest[2], thumbnailJpeg(sfc), rest.getOrNull(3) ?: sfc.absolutePath)
                r.lines.forEach { println(it) }
            }
        } catch (e: Exception) { System.err.println("止めた: ${e.message}"); exitProcess(2) }
        exitProcess(0)
    }
    if (args.isNotEmpty() && args[0] == "--dns2") { // 電子納品支援の DB の中身: --dns2 <DSSnnn/DNS2/DB フォルダ> [--table <表名>]
        if (args.size < 2) { System.err.println("usage: --dns2 <DNS2/DB> [--table <name>]"); exitProcess(64) }
        val db = File(args[1])
        val ti = args.indexOf("--table")
        if (ti > 0 && ti + 1 < args.size) {
            val t = com.jpaver.trianglelist.agent.Dns2Db.readTable(File(db, args[ti + 1] + ".DAT"), File(db, args[ti + 1] + ".BLB"))
            if (t == null) { println("表が無い: ${args[ti + 1]}"); exitProcess(2) }
            println("項目 ${t.fields.size} 行 ${t.rows.size} 行の大きさ ${t.rowSize}: " + t.fields.joinToString(", ") { "${it.name}(${it.type})" })
            t.rows.forEach { r -> println(r.filterValues { it != null && it != "" }) }
            exitProcess(0)
        }
        val docs = com.jpaver.trianglelist.agent.Dns2Db.documents(db)
        println("書類 ${docs.size} 件 種類別 ${docs.groupingBy { it.type }.eachCount()}")
        for (d in docs.sortedWith(compareBy({ it.type }, { it.folder }))) {
            println("Doc ${d.docId} 種類=${d.type} [${d.folder}] ${d.info?.get("Name") ?: ""} ${d.files.joinToString { it.first }}")
        }
        exitProcess(0)
    }
    val fix = "--fix-frame" in args
    val png = "--png" in args
    val rest = args.filter { it != "--fix-frame" && it != "--png" }
    if (rest.size != 2) { System.err.println("usage: --check <sfc...> | <in.tfv|in.dxf> <out.sfc> [--fix-frame]"); exitProcess(64) }
    val outputFile = File(rest[1])
    val recordFile = File(outputFile.parentFile ?: File("."), outputFile.name + ".変換記録.json")
    if (fix && recordFile.exists()) { System.err.println("変換記録が既にあります: ${recordFile.path}"); exitProcess(2) }
    val outputExistedBefore = outputFile.exists()
    val o = DenshiPipeline.convert(rest[0], rest[1], fix)
    if (fix) {
        try {
            val record = com.jpaver.trianglelist.agent.SfcConversionRecord.create(
                File(rest[0]), if (!outputExistedBefore && outputFile.isFile) outputFile else null, o.lines
            )
            recordFile.writeText(com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(record) + System.lineSeparator(), Charsets.UTF_8)
            println("record ${recordFile.path}")
        } catch (e: Exception) {
            System.err.println("変換記録を書けません: ${e.message}")
        }
    }
    o.lines.forEach { println(it) }
    if (png && File(rest[1]).isFile) {
        com.jpaver.trianglelist.agent.DrawingImages.png(File(rest[1]), File(rest[1].removeSuffix(".sfc").removeSuffix(".SFC") + ".png"))
    }
    exitProcess(if (o.ok) 0 else 2)
}

/** 電子納品支援の縮小画像: SFC を 200x200 の白地に描いて JPEG にする(手本の取り込みの縮小画像も 200x200 JPEG) */
fun thumbnailJpeg(sfc: File): ByteArray = com.jpaver.trianglelist.agent.DrawingImages.thumbnailJpeg(sfc)

/** --inspect-layout <file.sfc> [--json] の CLI ハンドラ */
private fun handleInspectLayout(args: Array<String>) {
    if (args.size < 2) {
        System.err.println("usage: --inspect-layout <file.sfc> [--json]")
        exitProcess(64)
    }
    val inFile = File(args[1])
    if (!inFile.isFile) {
        System.err.println("ファイルが見つかりません: ${inFile.path}")
        exitProcess(2)
    }
    val layout = com.jpaver.trianglelist.agent.SpatialLayoutInspector.inspect(inFile)
    if ("--json" in args) {
        val json = com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(layout)
        println(json)
    } else {
        val us = java.util.Locale.US
        println("=== 空間レイアウト解析: ${inFile.name} ===")
        println("用紙サイズ: ${layout.paperSize} (${layout.paperWidthMm} x ${layout.paperHeightMm} mm)")
        println("標題欄上辺から求めた作図座標乗数: ${layout.sfcUnitMultiplier} (図面の表記縮尺は確定しません)")
        println("標題欄(タイトル枠): [${String.format(us, "%.1f", layout.titleBoxMm.x0)}, ${String.format(us, "%.1f", layout.titleBoxMm.y0)}] .. [${String.format(us, "%.1f", layout.titleBoxMm.x1)}, ${String.format(us, "%.1f", layout.titleBoxMm.y1)}] mm (幅${String.format(us, "%.1f", layout.titleBoxMm.width)}mm, 高${String.format(us, "%.1f", layout.titleBoxMm.height)}mm)")
        if (layout.mainTitleText != null) {
            println("主図面名: 「${layout.mainTitleText}」 (位置: ${String.format(us, "%.1f", layout.mainTitleBoundsMm?.x0)}mm, ${String.format(us, "%.1f", layout.mainTitleBoundsMm?.y0)}mm)")
        }
        println("利用可能なアンカー:")
        layout.anchors.forEach { (k, a) ->
            println("  - $k: ${a.description} -> (${String.format(us, "%.1f", a.xMm)}mm, ${String.format(us, "%.1f", a.yMm)}mm)")
        }
    }
    exitProcess(0)
}

/** --stamp <in.sfc> <out.sfc> --text <text> [...] の CLI ハンドラ */
private fun handleStamp(args: Array<String>) {
    var text: String? = null
    var anchor = "title-box-top"
    var marginMm: Double = 3.0
    var heightMm: Double = 5.0
    var color = "red"
    var layer = "C-TTL"
    var moveExisting = false
    var matchText: String? = null
    var pngFile: File? = null
    val positional = mutableListOf<String>()

    var i = 1
    while (i < args.size) {
        when (val arg = args[i]) {
            "--text" -> {
                if (i + 1 >= args.size) { System.err.println("--text の値が必要です"); exitProcess(64) }
                text = args[++i]
            }
            "--anchor" -> {
                if (i + 1 >= args.size) { System.err.println("--anchor の値が必要です"); exitProcess(64) }
                anchor = args[++i]
            }
            "--margin-mm" -> {
                if (i + 1 >= args.size) { System.err.println("--margin-mm の値が必要です"); exitProcess(64) }
                val v = args[++i].toDoubleOrNull()
                if (v == null || v < 0.0) { System.err.println("不正な --margin-mm: ${args[i]} (0以上の数値を指定してください)"); exitProcess(64) }
                marginMm = v
            }
            "--height-mm" -> {
                if (i + 1 >= args.size) { System.err.println("--height-mm の値が必要です"); exitProcess(64) }
                val v = args[++i].toDoubleOrNull()
                if (v == null || v <= 0.0) { System.err.println("不正な --height-mm: ${args[i]} (正の数値を指定してください)"); exitProcess(64) }
                heightMm = v
            }
            "--color" -> {
                if (i + 1 >= args.size) { System.err.println("--color の値が必要です"); exitProcess(64) }
                color = args[++i]
            }
            "--layer" -> {
                if (i + 1 >= args.size) { System.err.println("--layer の値が必要です"); exitProcess(64) }
                layer = args[++i]
            }
            "--move-existing" -> moveExisting = true
            "--match-text" -> {
                if (i + 1 >= args.size) { System.err.println("--match-text の値が必要です"); exitProcess(64) }
                matchText = args[++i]
            }
            "--png" -> {
                if (i + 1 >= args.size) { System.err.println("--png の値が必要です"); exitProcess(64) }
                pngFile = File(args[++i])
            }
            else -> {
                if (arg.startsWith("--")) {
                    System.err.println("未知のオプション: $arg")
                    exitProcess(64)
                }
                positional.add(arg)
            }
        }
        i++
    }

    if (text.isNullOrBlank()) {
        System.err.println("--text <文字列> が必要です (空文字は不可)")
        exitProcess(64)
    }
    if (positional.size < 2) {
        System.err.println("usage: --stamp <in.sfc> <out.sfc> --text <text> [--move-existing] [--match-text <元の文字>] [--anchor <title-box-top|title-right|...>] [--margin-mm <mm>] [--height-mm <mm>] [--color <red|yellow|white>] [--layer <layer>] [--png <crop.png>]")
        exitProcess(64)
    }

    val inFile = File(positional[0])
    val outFile = File(positional[1])

    if (!inFile.isFile) {
        System.err.println("入力ファイルが見つかりません: ${inFile.path}")
        exitProcess(2)
    }
    if (inFile.canonicalFile == outFile.canonicalFile) {
        System.err.println("入力と出力に同じファイルは指定できません: ${inFile.path}")
        exitProcess(64)
    }

    val options = com.jpaver.trianglelist.agent.SemanticStamper.StampOptions(
        text = text,
        anchor = anchor,
        marginMm = marginMm,
        heightMm = heightMm,
        colorName = color,
        layer = layer,
        moveExisting = moveExisting,
        matchText = matchText,
        cropPng = pngFile
    )
    val res = com.jpaver.trianglelist.agent.SemanticStamper.stamp(inFile, outFile, options)
    if (!res.success) {
        System.err.println("スタンプ失敗: ${res.message}")
        exitProcess(2)
    }
    println(res.message)
    if (res.cropPngFile != null) {
        println("局所プレビュー生成: ${res.cropPngFile.absolutePath}")
    }
    exitProcess(0)
}
