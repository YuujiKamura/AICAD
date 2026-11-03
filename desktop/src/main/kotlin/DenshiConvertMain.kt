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
