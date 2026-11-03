package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfParser
import com.jpaver.trianglelist.dxf.TfvParser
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

    fun load(file: File): DxfParseResult? = when (file.extension.lowercase()) {
        "tfv" -> TfvParser().parse(file)
        "dxf" -> {
            val bytes = file.readBytes()
            val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { String(bytes, Charset.forName("MS932")) }
            DxfParser().parse(text)
        }
        else -> null
    }

    /**
     * tfv / dxf を基準のレイヤ・用紙の SFC にして書き出し、検査する。出力先が既にあれば上書きしない。
     * [fixFrame] なら輪郭の余白が基準に満たない時に内枠と表題欄を動かして直す。
     */
    fun convert(inPath: String, outPath: String, fixFrame: Boolean = false): Outcome {
        val input = File(inPath); val output = File(outPath)
        if (!input.isFile) return Outcome(false, listOf("input not found: $inPath"))
        if (output.exists()) return Outcome(false, listOf("output exists (not overwritten): $outPath"))
        if (!output.name.lowercase().endsWith(".sfc")) return Outcome(false, listOf("output must be .sfc: $outPath"))
        var parsed = load(input) ?: return Outcome(false, listOf("unsupported input (tfv/dxf only): ${input.extension}"))
        val notes = mutableListOf<String>()
        if (fixFrame) {
            val fx = FrameMarginFix.apply(parsed)
            if (fx != null) {
                parsed = fx.fixed
                notes += "frame margin %.1fmm -> %.1fmm (moved=%d outside=%d overlap=%d)".format(fx.oldMarginMm, fx.newMarginMm, fx.moved, fx.bodyOutside, fx.overlap)
            } else {
                notes += "frame margin: nothing to fix"
            }
        }
        val r = DxfToSfc.convert(parsed, title = input.nameWithoutExtension, fileName = output.name)
        if (r.sfc.isEmpty()) return Outcome(false, listOf("no shapes read: $inPath"))
        output.writeBytes(r.sfc.toByteArray(Charset.forName("MS932")))
        notes += "layers=${r.layers} scale=1/${Math.round(1.0 / r.scale)}"
        if (r.unmapped.isNotEmpty()) notes += "unmapped layers (to C-DOC): ${r.unmapped}"
        if (r.skipped.isNotEmpty()) notes += "simplified: ${r.skipped}"
        val c = check(outPath)
        return Outcome(c.ok, notes + c.lines)
    }
}
