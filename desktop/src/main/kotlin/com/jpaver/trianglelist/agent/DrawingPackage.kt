package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.charset.Charset

/**
 * 電子納品の図面フォルダ(DRAWINGF = 完成図 / DRAWINGS = 着手前・設計図)を作る。
 *
 * 出力: `<出力先>/<DRAWINGF|DRAWINGS>/` に、SFC(納品用の名前に付け替え) + `DRAWINGF.XML`(Shift_JIS) + `DRAW03.DTD`。
 * 形は、電子納品支援ソフト(DNS2)が書き出した過去の納品(熊本市 2021-2025)と同じ。XML の要素と順序は DRAW03.DTD(2004/06)に従う。
 *
 * ファイル名: `C` + 整理番号1字 + 図面種類2字 + 図面番号3桁 + 改訂1字 + `.SFC`(例 `C0PL001Z`。Z=最終=完成図)。
 * これは過去に市が受理した納品(適用要領基準 土木200406-01)の形。令和7年12月の CAD製図基準 1-5-2 は
 * `図面番号3桁 + ライフサイクル + 整理番号 + 図面種類 + 改訂履歴`(例 `001D0PL1`)と並びが違うので、発注者が新しい形を求める時は [fileName] を差し替える。
 *
 * 納品する SFC は検査(ERROR なし)に通っていること。通らない図面があれば何も書かずに失敗する。出力先が既にあれば上書きしない。
 */
object DrawingPackage {

    data class Drawing(
        val sfc: File,
        /** 図面名(表題欄の図面名)。Shift_JIS(MS932)で書ける文字のみ */
        val name: String,
        /** 図面種類2字: PL=平面図(展開図も) PF=縦断図 CS=横断図 LC=位置図 ... */
        val kind: String,
        /** 図面番号(表題欄の番号)。ファイル名の3桁と XML の図面番号 */
        val number: Int,
        val scale: String = "1/500",
        /** 基準点の緯度・経度(度分秒7桁、例 0324844 / 1304650)。無ければ基準点情報を書かない */
        val latitude: String? = null,
        val longitude: String? = null,
    )

    data class Meta(
        val author: String,
        val software: String = "AICAD",
        /** 納品フォルダ名: DRAWINGF(完成図) / DRAWINGS(着手前・設計) */
        val folder: String = "DRAWINGF",
        val standard: String = "土木200406-01",
        val workKind: String = "001",
        val lifecycle: Char = 'C',
        val organize: Char = '0',
        val revision: Char = 'Z',
        val geodeticSystem: String = "01",
    )

    data class Result(val ok: Boolean, val files: List<String>, val lines: List<String>)

    private val MS932: Charset = Charset.forName("MS932")
    private const val DTD_RESOURCE = "/denshi/DRAW03.DTD"

    fun fileName(d: Drawing, m: Meta): String = "${m.lifecycle}${m.organize}${d.kind}${"%03d".format(d.number)}${m.revision}.SFC"

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** 入力の不備(納品に出せない理由)を返す。空なら問題なし */
    fun problems(drawings: List<Drawing>, m: Meta): List<String> {
        val out = mutableListOf<String>()
        if (drawings.isEmpty()) out += "図面が1つも無い"
        if (m.folder != "DRAWINGF" && m.folder != "DRAWINGS") out += "フォルダ名は DRAWINGF か DRAWINGS: ${m.folder}"
        if (m.lifecycle !in "SDCM") out += "ライフサイクルは S/D/C/M: ${m.lifecycle}"
        if (!(m.organize in '0'..'9' || m.organize in 'A'..'Z')) out += "整理番号は 0-9/A-Z: ${m.organize}"
        if (!(m.revision in '0'..'9' || m.revision in 'A'..'Z')) out += "改訂履歴は 0-9/A-Z(最終=Z): ${m.revision}"
        if (!MS932.newEncoder().canEncode(m.author) || m.author.isBlank()) out += "作成者名が空か Shift_JIS で書けない: ${m.author}"
        val names = HashSet<String>()
        for (d in drawings) {
            val tag = d.sfc.name
            if (!Regex("^[A-Z]{2}$").matches(d.kind)) out += "$tag: 図面種類は英大文字2字: ${d.kind}"
            if (d.number !in 1..999) out += "$tag: 図面番号は 1〜999: ${d.number}"
            if (d.name.isBlank() || !MS932.newEncoder().canEncode(d.name)) out += "$tag: 図面名が空か Shift_JIS で書けない: ${d.name}"
            if (!Regex("^\\d+/\\d+$").matches(d.scale)) out += "$tag: 縮尺は 1/500 の形: ${d.scale}"
            if ((d.latitude == null) != (d.longitude == null)) out += "$tag: 緯度と経度は両方か両方なし"
            if (d.latitude != null && !Regex("^\\d{7}$").matches(d.latitude)) out += "$tag: 緯度は7桁: ${d.latitude}"
            if (d.longitude != null && !Regex("^\\d{7}$").matches(d.longitude)) out += "$tag: 経度は7桁: ${d.longitude}"
            if (!names.add(fileName(d, m))) out += "$tag: 納品用のファイル名が重複: ${fileName(d, m)}"
            if (!d.sfc.isFile) out += "$tag: SFC が無い"
        }
        return out
    }

    /** DRAWINGF.XML / DRAWINGS.XML の本文(Shift_JIS で書く前の文字列)。DRAW03.DTD の順序に従う */
    fun xml(drawings: List<Drawing>, m: Meta): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"Shift_JIS\"?>\r\n")
        sb.append("<!DOCTYPE drawingdata SYSTEM \"DRAW03.DTD\">\r\n")
        sb.append("<drawingdata DTD_version=\"03\">\r\n")
        sb.append("\t<共通情報>\r\n\t\t<適用要領基準>${esc(m.standard)}</適用要領基準>\r\n\t\t<対象工種-数値>${esc(m.workKind)}</対象工種-数値>\r\n\t</共通情報>\r\n")
        for (d in drawings) {
            sb.append("\t<図面情報>\r\n")
            sb.append("\t\t<図面名>${esc(d.name)}</図面名>\r\n")
            sb.append("\t\t<図面ファイル名>${fileName(d, m)}</図面ファイル名>\r\n")
            sb.append("\t\t<作成者名>${esc(m.author)}</作成者名>\r\n")
            sb.append("\t\t<図面ファイル作成ソフトウェア名>${esc(m.software)}</図面ファイル作成ソフトウェア名>\r\n")
            sb.append("\t\t<縮尺>${d.scale}</縮尺>\r\n")
            sb.append("\t\t<図面番号>${d.number}</図面番号>\r\n")
            sb.append("\t\t<対象工種-数値>${esc(m.workKind)}</対象工種-数値>\r\n")
            if (d.latitude != null && d.longitude != null) {
                sb.append("\t\t<基準点情報>\r\n\t\t\t<測地系>${m.geodeticSystem}</測地系>\r\n\t\t\t<緯度経度>\r\n")
                sb.append("\t\t\t\t<基準点情報緯度>${d.latitude}</基準点情報緯度>\r\n\t\t\t\t<基準点情報経度>${d.longitude}</基準点情報経度>\r\n")
                sb.append("\t\t\t</緯度経度>\r\n\t\t</基準点情報>\r\n")
            }
            sb.append("\t</図面情報>\r\n")
        }
        sb.append("</drawingdata>\r\n")
        return sb.toString()
    }

    fun build(outDir: File, drawings: List<Drawing>, m: Meta): Result {
        val target = File(outDir, m.folder)
        if (target.exists()) return Result(false, emptyList(), listOf("出力先が既にある(上書きしない): ${target.path}"))
        val p = problems(drawings, m)
        if (p.isNotEmpty()) return Result(false, emptyList(), p)
        // 納品する SFC は検査に通っていること(通らないものは納品に入れない)
        val bad = drawings.mapNotNull { d ->
            val c = DenshiPipeline.check(d.sfc.path)
            if (c.ok) null else "${d.sfc.name}: 検査に通らない: ${c.lines.drop(1).take(3).joinToString(" / ")}"
        }
        if (bad.isNotEmpty()) return Result(false, emptyList(), bad)
        val dtd = DrawingPackage::class.java.getResourceAsStream(DTD_RESOURCE)?.use { it.readBytes() }
            ?: return Result(false, emptyList(), listOf("DRAW03.DTD が同梱されていない"))
        if (!target.mkdirs()) return Result(false, emptyList(), listOf("フォルダを作れない: ${target.path}"))
        val written = mutableListOf<String>()
        for (d in drawings) {
            val name = fileName(d, m)
            File(target, name).writeBytes(d.sfc.readBytes())
            written += name
        }
        val xmlName = m.folder + ".XML"
        File(target, xmlName).writeBytes(xml(drawings, m).toByteArray(MS932))
        File(target, "DRAW03.DTD").writeBytes(dtd)
        written += listOf(xmlName, "DRAW03.DTD")
        return Result(true, written, listOf("${target.path}: ${drawings.size}図面 + $xmlName + DRAW03.DTD"))
    }

    /**
     * 設定ファイル(UTF-8)から作る。1行1項目、`#` 始まりは注釈。
     * ```
     * author=株式会社サンプル建設
     * software=AICAD
     * folder=DRAWINGF
     * latitude=0324844
     * longitude=1304650
     * drawing=<SFC のパス><TAB><図面名><TAB><図面種類><TAB><図面番号><TAB><縮尺>
     * ```
     */
    fun fromManifest(manifest: File, outDir: File): Result {
        if (!manifest.isFile) return Result(false, emptyList(), listOf("設定ファイルが無い: ${manifest.path}"))
        val kv = mutableMapOf<String, String>()
        val rows = mutableListOf<List<String>>()
        for ((i, raw) in manifest.readLines(Charsets.UTF_8).withIndex()) {
            val line = raw.trimEnd('\r')
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq < 0) return Result(false, emptyList(), listOf("${i + 1}行目: = が無い"))
            val key = line.substring(0, eq).trim(); val value = line.substring(eq + 1)
            if (key == "drawing") rows += value.split('\t') else kv[key] = value.trim()
        }
        val author = kv["author"] ?: return Result(false, emptyList(), listOf("author= が無い"))
        val meta = Meta(
            author = author, software = kv["software"] ?: "AICAD", folder = kv["folder"] ?: "DRAWINGF",
            standard = kv["standard"] ?: "土木200406-01", workKind = kv["workKind"] ?: "001",
        )
        val drawings = rows.mapIndexed { i, c ->
            if (c.size < 4) return Result(false, emptyList(), listOf("drawing の ${i + 1} 行目: 項目が足りない(SFC, 図面名, 種類, 番号[, 縮尺])"))
            Drawing(File(c[0].trim()), c[1].trim(), c[2].trim(), c[3].trim().toIntOrNull() ?: return Result(false, emptyList(), listOf("drawing の ${i + 1} 行目: 図面番号が数字でない: ${c[3]}")),
                c.getOrNull(4)?.trim()?.ifEmpty { null } ?: "1/500", kv["latitude"], kv["longitude"])
        }
        return build(outDir, drawings, meta)
    }
}
