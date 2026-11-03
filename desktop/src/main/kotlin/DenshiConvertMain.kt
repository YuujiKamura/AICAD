import com.jpaver.trianglelist.agent.DenshiPipeline
import kotlin.system.exitProcess

/**
 * コマンドライン入口(CP と同じ機能): 
 *   DenshiConvertMain --check <a.sfc> [b.sfc ...]
 *   DenshiConvertMain <入力.tfv|.dxf> <出力.sfc> [--fix-frame]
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
    val fix = "--fix-frame" in args
    val rest = args.filter { it != "--fix-frame" }
    if (rest.size != 2) { System.err.println("usage: --check <sfc...> | <in.tfv|in.dxf> <out.sfc> [--fix-frame]"); exitProcess(64) }
    val o = DenshiPipeline.convert(rest[0], rest[1], fix)
    o.lines.forEach { println(it) }
    exitProcess(if (o.ok) 0 else 2)
}
