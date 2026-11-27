package testsupport

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.Properties

/**
 * 実データ(現場の図面など、リポジトリに入れないファイル)の置き場所を、中立なキーで引く。
 *
 * キー(例 `site-a`)→ 絶対パスの対応は、次の順で探す:
 * 1. 環境変数 `AICAD_DATA_<KEY>`(キーを大文字にし `-` を `_` に。例 `AICAD_DATA_SITE_A`)
 * 2. リポジトリ直下の `local-data.properties`(git 管理外。`local-data.properties.example` を写して書く)
 *
 * どちらにも無ければ「未設定」。実データを使うテストは [require] で前提を確かめ、
 * 未設定・ファイルが無いときは失敗ではなくスキップにする。
 */
object LocalData {
    private const val FILE_NAME = "local-data.properties"

    private val props: Properties by lazy {
        val p = Properties()
        findPropertiesFile()?.reader(Charsets.UTF_8)?.use { p.load(it) }
        p
    }

    /** user.dir から親へたどって `local-data.properties` を探す(Gradle のテストは desktop/ で動く) */
    private fun findPropertiesFile(): File? {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null) {
            val f = File(d, FILE_NAME)
            if (f.isFile) return f
            d = d.parentFile
        }
        return null
    }

    private fun envName(key: String) = "AICAD_DATA_" + key.uppercase().replace('-', '_').replace('.', '_')

    /** キーに対応する値(パスまたはファイル名)。未設定なら null */
    fun value(key: String): String? =
        System.getenv(envName(key))?.takeIf { it.isNotBlank() }
            ?: props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }

    /** キーに対応するルート。未設定なら null */
    fun root(key: String): File? = value(key)?.let { File(it) }

    /**
     * キーのルートから [relative] をたどった File。未設定なら必ず存在しないパスを返す
     * (呼び出し側の `exists()`/`isFile` 判定がそのまま「無い」になる)。
     */
    fun file(key: String, relative: String = ""): File {
        val r = root(key) ?: File(System.getProperty("java.io.tmpdir"), "aicad-local-data-unconfigured/$key")
        return if (relative.isEmpty()) r else File(r, relative)
    }

    /** [file] が存在することを前提にする。無ければテストをスキップする(失敗にはしない) */
    fun require(key: String, relative: String = ""): File = file(key, relative).also { require(it) }

    /** [f] が存在することを前提にする。無ければテストをスキップする */
    fun require(f: File): File {
        assumeTrue("実データが無い環境ではスキップ (AICAD_DATA_<KEY> か $FILE_NAME で設定): ${f.path}", f.exists())
        return f
    }
}
