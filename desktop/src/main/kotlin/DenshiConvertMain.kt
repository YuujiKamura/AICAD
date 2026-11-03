import com.jpaver.trianglelist.agent.DenshiPipeline
import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.SfcParser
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
    if (args.isNotEmpty() && args[0] == "--check") {
        var bad = 0
        for (a in args.drop(1)) {
            val o = DenshiPipeline.check(a)
            o.lines.forEach { println(it) }
            if (!o.ok) bad++
        }
        exitProcess(if (bad > 0) 2 else 0)
    }
    if (args.isNotEmpty() && args[0] == "--drawings") { // 図面フォルダ: --drawings <設定ファイル> <出力先フォルダ>
        if (args.size != 3) { System.err.println("usage: --drawings <manifest.txt> <outDir>"); exitProcess(64) }
        val r = com.jpaver.trianglelist.agent.DrawingPackage.fromManifest(File(args[1]), File(args[2]))
        r.lines.forEach { println(it) }
        exitProcess(if (r.ok) 0 else 2)
    }
    val fix = "--fix-frame" in args
    val png = "--png" in args
    val rest = args.filter { it != "--fix-frame" && it != "--png" }
    if (rest.size != 2) { System.err.println("usage: --check <sfc...> | <in.tfv|in.dxf> <out.sfc> [--fix-frame]"); exitProcess(64) }
    val o = DenshiPipeline.convert(rest[0], rest[1], fix)
    o.lines.forEach { println(it) }
    if (png && File(rest[1]).isFile) {
        System.setProperty("java.awt.headless", "true")
        val back = SfcParser().parse(File(rest[1]).readText(Charset.forName("MS932")))
        val panel = AwtCadPanel()
        panel.setBounds(0, 0, 1800, 1272)
        panel.setParseResult(back.copy(texts = back.texts.filter { it.text.isNotEmpty() }))
        val img = BufferedImage(1800, 1272, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().also { g -> panel.paint(g); g.dispose() }
        ImageIO.write(img, "png", File(rest[1].removeSuffix(".sfc").removeSuffix(".SFC") + ".png"))
    }
    exitProcess(if (o.ok) 0 else 2)
}
