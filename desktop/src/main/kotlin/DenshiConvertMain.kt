import com.jpaver.trianglelist.agent.DenshiNohinSfcChecker
import com.jpaver.trianglelist.agent.DxfToSfc
import com.jpaver.trianglelist.agent.Severity
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfParser
import com.jpaver.trianglelist.dxf.TfvParser
import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.SfcParser
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import java.nio.charset.Charset
import kotlin.system.exitProcess

/**
 * 電子納品用変換: `DenshiConvertMain <入力.tfv|.dxf> <出力.sfc>`。
 * 出力先が既にあれば上書きしない。変換後に検査を走らせ、ERROR があれば終了コード 2。
 */
fun main(args: Array<String>) {
    if (args.isNotEmpty() && args[0] == "--check") { // 検査だけ: --check <a.sfc> [b.sfc ...]
        var bad = 0
        for (a in args.drop(1)) {
            val f = DenshiNohinSfcChecker.checkFile(File(a))
            println("== " + File(a).name)
            println(DenshiNohinSfcChecker.report(f))
            if (f.any { it.severity == Severity.ERROR }) bad++
        }
        exitProcess(if (bad > 0) 2 else 0)
    }
    if (args.size != 2) { System.err.println("usage: DenshiConvertMain <in.tfv|in.dxf> <out.sfc>"); exitProcess(64) }
    val input = File(args[0]); val output = File(args[1])
    if (!input.isFile) { System.err.println("入力が無い: $input"); exitProcess(66) }
    if (output.exists()) { System.err.println("出力先が既にある(上書きしない): $output"); exitProcess(73) }
    val parsed: DxfParseResult = when (input.extension.lowercase()) {
        "tfv" -> TfvParser().parse(input)
        "dxf" -> {
            val bytes = input.readBytes()
            val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { String(bytes, Charset.forName("MS932")) }
            DxfParser().parse(text)
        }
        else -> { System.err.println("未対応の拡張子: ${input.extension}"); exitProcess(65) }
    }
    val title = input.nameWithoutExtension
    val r = DxfToSfc.convert(parsed, title = title, fileName = output.name)
    if (r.sfc.isEmpty()) { System.err.println("図形が読めなかった: $input"); exitProcess(1) }
    output.writeBytes(r.sfc.toByteArray(Charset.forName("MS932")))
    println("入力 ${input.name}: 線${parsed.lines.size} 円${parsed.circles.size} 弧${parsed.arcs.size} 折線${parsed.lwPolylines.size} 文字${parsed.texts.size} ハッチ${parsed.hatches.size}")
    println("出力 ${output.name}: レイヤ${r.layers} 縮尺1/${Math.round(1.0 / r.scale)} 輪郭の余白(左,下,右,上)=${r.frameMargins?.joinToString(",") { "%.1f".format(it) }}mm")
    if (r.unmapped.isNotEmpty()) println("対応表に無い元レイヤ(C-DOCへ): ${r.unmapped}")
    if (r.skipped.isNotEmpty()) println("簡略化: ${r.skipped}")
    val findings = DenshiNohinSfcChecker.checkFile(output)
    println(DenshiNohinSfcChecker.report(findings))
    // 書き出した SFC を AICAD 自身の読み込みで読み戻して画像にする（目視用。画面キャプチャに頼らない）
    System.setProperty("java.awt.headless", "true")
    val back = SfcParser().parse(output.readText(Charset.forName("MS932")))
    val panel = AwtCadPanel()
    panel.setBounds(0, 0, 1800, 1272)
    panel.setParseResult(back.copy(texts = back.texts.filter { it.text.isNotEmpty() }))
    val img = BufferedImage(1800, 1272, BufferedImage.TYPE_INT_RGB)
    img.createGraphics().also { g -> panel.paint(g); g.dispose() }
    ImageIO.write(img, "png", File(output.parentFile, output.nameWithoutExtension + ".png"))
    exitProcess(if (findings.any { it.severity == Severity.ERROR }) 2 else 0)
}
