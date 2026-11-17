package com.jpaver.trianglelist.agent

import com.google.gson.Gson
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 電子納品の共通規則データ (delivery-rules.json) を読み込み、
 * 文字種 (要領 8-2)・桁数・必須項目・命名規則・ファイルサイズ上限を検証する。
 */
object Disk1Rules {

    private val MS932: Charset = Charset.forName("MS932")
    private val gson = Gson()

    data class RulesConfig(
        val schemaVersion: Int,
        val standards: Standards,
        val fileLimitsBytes: FileLimits,
        val naming: Naming,
        val formats: Formats,
        val photoFieldMaxChars: Int
    ) {
        data class Standards(
            val kumamotoGuideline: String,
            val constXml: String,
            val drawXml: String,
            val photoXml: String,
            val surveyCodeWorld: String,
            val photoMajorCategory: String
        )

        data class FileLimits(
            val photoJpg: Long,
            val drawingSfc: Long,
            val documentPdf: Long
        )

        data class Naming(
            val drawingSfc: String,
            val photoJpg: String,
            val planPdf: String,
            val meetPdf: String
        )

        data class Formats(
            val date: String,
            val constNumberKumamoto: String,
            val addressCode: String,
            val orgCode: String,
            val coord: String,
            val targetKsh: String,
            val orderYear: String
        )
    }

    val config: RulesConfig by lazy {
        val stream = Disk1Rules::class.java.getResourceAsStream("/disk1/delivery-rules.json")
            ?: throw IllegalStateException("規則データが見つかりません: /disk1/delivery-rules.json")
        stream.reader(Charsets.UTF_8).use { reader ->
            gson.fromJson(reader, RulesConfig::class.java)
                ?: throw IllegalStateException("規則データの読み込みに失敗しました: /disk1/delivery-rules.json")
        }
    }

    /**
     * 工事完成図書の電子納品要領(案) H16.6 8-2(1)(2) 準拠の文字判定。
     * PhotoDeliveryRules.cs (IsAllowed) と同一基準:
     * - JIS X 0201 ラテン文字用図形文字 (0x20..0x7E) は許可 (半角カナ不可)
     * - 全角英数字 (０-９, Ａ-Ｚ, ａ-ｚ) は不可
     * - JIS X 0208 (CP932 の 0x81..0x9F / 0xE0..0xEA、ただし NEC 特殊文字 0x87 と IBM 拡張 0xED..0xFC を除く) のみ許可
     */
    fun isAllowedXmlChar(c: Char): Boolean {
        if (c in '\u0020'..'\u007E') return true
        if (c in '０'..'９' || c in 'Ａ'..'Ｚ' || c in 'ａ'..'ｚ') return false
        val encoder = MS932.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val bytes = try {
            val bb = encoder.encode(CharBuffer.wrap(charArrayOf(c)))
            ByteArray(bb.remaining()).also { bb.get(it) }
        } catch (_: Exception) {
            return false
        }
        if (bytes.size != 2) return false
        val lead = bytes[0].toInt() and 0xFF
        val trail = bytes[1].toInt() and 0xFF
        if (lead == 0x87 || lead >= 0xED || (lead in 0xA0..0xDF)) return false
        if (lead !in 0x81..0x9F && lead !in 0xE0..0xEA) return false
        if (trail !in 0x40..0x7E && trail !in 0x80..0xFC) return false
        return String(bytes, MS932) == c.toString()
    }

    /**
     * XML テキストの検査。違反があれば最初の箇所で詳細なエラーメッセージを付けて停止する。
     * 勝手に文字を置換しない。
     */
    fun checkXmlText(location: String, value: String, maxChars: Int? = null): List<String> {
        if (value.isEmpty()) return emptyList()
        val issues = mutableListOf<String>()
        var i = 0
        var halfWidthUnits = 0
        while (i < value.length) {
            val c = value[i]
            if (!isAllowedXmlChar(c)) {
                val cp = if (Character.isHighSurrogate(c) && i + 1 < value.length && Character.isLowSurrogate(value[i + 1])) {
                    val codePoint = Character.toCodePoint(c, value[i + 1])
                    i++
                    codePoint
                } else {
                    c.code
                }
                issues += "$location: 電子納品で使用できない文字 '${String(Character.toChars(cp))}' (U+%04X) が含まれています: \"$value\"".format(cp)
                break
            }
            halfWidthUnits += if (c in '\u0020'..'\u007E') 1 else 2
            i++
        }
        val fullWidthEquiv = (halfWidthUnits + 1) / 2
        if (issues.isEmpty() && maxChars != null && fullWidthEquiv > maxChars) {
            issues += "$location: 最大文字数 $maxChars 桁(全角換算)を超えています ($fullWidthEquiv 桁): \"$value\""
        }
        return issues
    }

    fun requireXmlText(location: String, value: String, maxChars: Int? = null, required: Boolean = false) {
        if (required && value.isBlank()) {
            throw IllegalArgumentException("$location: 必須項目が空です")
        }
        val issues = checkXmlText(location, value, maxChars)
        if (issues.isNotEmpty()) {
            throw IllegalArgumentException(issues.first())
        }
    }

    fun validatePackage(pkg: Disk1Builder.Disk1Package) {
        val cfg = config
        val dateRegex = Regex(cfg.formats.date)
        val sfcNameRegex = Regex(cfg.naming.drawingSfc)
        val orderYearRegex = Regex(cfg.formats.orderYear)
        val targetKshRegex = Regex(cfg.formats.targetKsh)

        val p = pkg.project
        require(p.mediaNumber >= 1 && p.mediaNumber <= p.mediaTotal) {
            "INDEX_C.XML [基礎情報/メディア番号]: 1 <= mediaNumber(${p.mediaNumber}) <= mediaTotal(${p.mediaTotal}) である必要があります"
        }
        require(orderYearRegex.matches(p.orderYear)) {
            "INDEX_C.XML [工事件名等/発注年度]: 西暦4桁が必要です: \"${p.orderYear}\""
        }
        require(targetKshRegex.matches(p.targetKsh)) {
            "DRAWINGS/DRAWINGF [共通情報/対象工種-数値]: 数字3桁が必要です: \"${p.targetKsh}\""
        }
        require(dateRegex.matches(p.startDate)) {
            "INDEX_C.XML [工事件名等/工期開始日]: YYYY-MM-DD 形式が必要です: \"${p.startDate}\""
        }
        require(dateRegex.matches(p.endDate)) {
            "INDEX_C.XML [工事件名等/工期終了日]: YYYY-MM-DD 形式が必要です: \"${p.endDate}\""
        }
        require(p.startDate <= p.endDate) {
            "INDEX_C.XML [工事件名等/工期]: 開始日(${p.startDate})が終了日(${p.endDate})より後です"
        }

        requireXmlText("INDEX_C.XML [基礎情報/適用要領基準]", p.constStandard, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事番号]", p.constNumber, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事名称]", p.constName, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事実績システムバージョン番号]", p.corinsVersion, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事分野]", p.constField, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事業種]", p.category, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工種-工法型式/工種]", p.workType, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工種-工法型式/工法型式]", p.method, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/住所情報/住所コード]", p.addressCode, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/住所情報/住所]", p.address, required = true)
        requireXmlText("INDEX_C.XML [工事件名等/工事内容]", p.contents, required = true)
        requireXmlText("INDEX_C.XML [場所情報/水系-路線情報/対象水系路線名]", p.lineRiverName, required = true)
        requireXmlText("INDEX_C.XML [場所情報/境界座標情報/西側境界座標経度]", p.westLongitude, required = true)
        requireXmlText("INDEX_C.XML [場所情報/境界座標情報/東側境界座標経度]", p.eastLongitude, required = true)
        requireXmlText("INDEX_C.XML [場所情報/境界座標情報/北側境界座標緯度]", p.northLatitude, required = true)
        requireXmlText("INDEX_C.XML [場所情報/境界座標情報/南側境界座標緯度]", p.southLatitude, required = true)
        requireXmlText("INDEX_C.XML [発注者情報/発注者-大分類]", p.ownerName1, required = true)
        requireXmlText("INDEX_C.XML [発注者情報/発注者-中分類]", p.ownerName2, required = true)
        requireXmlText("INDEX_C.XML [発注者情報/発注者-小分類]", p.ownerName3, required = true)
        requireXmlText("INDEX_C.XML [発注者情報/発注者コード]", p.ownerCode, required = true)
        requireXmlText("INDEX_C.XML [請負者情報/請負者名]", p.contractorName, required = true)
        requireXmlText("INDEX_C.XML [請負者情報/請負者コード]", p.contractorCode, required = true)

        fun checkDrawings(xmlRel: String, items: List<Disk1Builder.DrawingItem>) {
            val seenNames = mutableSetOf<String>()
            items.forEachIndexed { idx, d ->
                val loc = "$xmlRel #${idx + 1} (${d.fileName})"
                require(sfcNameRegex.matches(d.fileName)) {
                    "$loc: 図面ファイル名が CAD製図基準 8.3 形式 (${cfg.naming.drawingSfc}) に合いません: \"${d.fileName}\""
                }
                require(seenNames.add(d.fileName.uppercase())) {
                    "$loc: 図面ファイル名が重複しています: \"${d.fileName}\""
                }
                require(d.sourceFile.isFile) { "$loc: 元ファイルがありません: ${d.sourceFile.path}" }
                require(d.sourceFile.length() <= cfg.fileLimitsBytes.drawingSfc) {
                    "$loc: ファイルサイズが上限 (${cfg.fileLimitsBytes.drawingSfc} bytes) を超えています: ${d.sourceFile.length()}"
                }
                require(d.drawNumber >= 1) { "$loc: 図面番号は 1 以上が必要です: ${d.drawNumber}" }
                requireXmlText("$loc [図面名]", d.name, required = true)
                requireXmlText("$loc [作成者名]", d.maker, required = true)
                requireXmlText("$loc [図面ファイル作成ソフトウェア名]", d.softVersion, required = true)
                requireXmlText("$loc [縮尺]", d.scale, required = true)
                requireXmlText("$loc [基準点情報緯度]", d.latitude, required = true)
                requireXmlText("$loc [基準点情報経度]", d.longitude, required = true)
            }
        }
        checkDrawings("DRAWINGS/DRAWINGS.XML", pkg.drawings)
        checkDrawings("DRAWINGF/DRAWINGF.XML", pkg.drawingf)

        pkg.plans.forEachIndexed { idx, pl ->
            val loc = "PLAN/PLAN.XML #${idx + 1}"
            require(pl.sourceFile.isFile) { "$loc (${pl.name}): 元 PDF がありません: ${pl.sourceFile.path}" }
            require(pl.sourceFile.length() <= cfg.fileLimitsBytes.documentPdf) {
                "$loc (${pl.name}): PDF サイズが上限 (${cfg.fileLimitsBytes.documentPdf} bytes) を超えています: ${pl.sourceFile.length()}"
            }
            requireXmlText("$loc [施工計画書名称]", pl.name, required = true)
            requireXmlText("$loc [施工計画書オリジナルファイル日本語名]", pl.originalJpnFileName, required = false)
            requireXmlText("$loc [施工計画書オリジナルファイル作成ソフトバージョン情報]", pl.softVersion, required = true)
            requireXmlText("$loc [オリジナルファイル内容]", pl.contents, required = true)
        }

        pkg.meets.forEachIndexed { idx, mt ->
            val loc = "MEET/MEET.XML #${idx + 1}"
            require(mt.sourceFile.isFile) { "$loc (${mt.name}): 元 PDF がありません: ${mt.sourceFile.path}" }
            require(mt.sourceFile.length() <= cfg.fileLimitsBytes.documentPdf) {
                "$loc (${mt.name}): PDF サイズが上限 (${cfg.fileLimitsBytes.documentPdf} bytes) を超えています: ${mt.sourceFile.length()}"
            }
            require(dateRegex.matches(mt.issueDate)) { "$loc [発行日付]: YYYY-MM-DD 形式が必要です: \"${mt.issueDate}\"" }
            require(dateRegex.matches(mt.acceptDate)) { "$loc [受理日付]: YYYY-MM-DD 形式が必要です: \"${mt.acceptDate}\"" }
            requireXmlText("$loc [打合せ簿種類]", mt.reportKind, required = true)
            requireXmlText("$loc [打合せ簿名称]", mt.name, required = true)
            requireXmlText("$loc [管理区分]", mt.section, required = false)
            requireXmlText("$loc [作成者]", mt.maker, required = true)
            requireXmlText("$loc [提出先]", mt.present, required = true)
            requireXmlText("$loc [打合せ簿オリジナルファイル日本語名]", mt.originalJpnFileName, required = false)
            requireXmlText("$loc [打合せ簿オリジナルファイル作成ソフトバージョン情報]", mt.softVersion, required = true)
            requireXmlText("$loc [オリジナルファイル内容]", mt.contents, required = true)
        }

        val maxLen = cfg.photoFieldMaxChars
        pkg.photos.forEach { ph ->
            val loc = "PHOTO/PHOTO.XML ${ph.outFileName} (photo.db id=${ph.dbId}, file=${ph.origFileName})"
            require(ph.sourceFile.isFile) { "$loc: 元写真ファイルがありません: ${ph.sourceFile.path}" }
            require(ph.sourceFile.length() <= cfg.fileLimitsBytes.photoJpg) {
                "$loc: 写真ファイルサイズが上限 (${cfg.fileLimitsBytes.photoJpg} bytes) を超えています: ${ph.sourceFile.length()}"
            }
            require(dateRegex.matches(ph.capturedDate)) {
                "$loc [撮影年月日]: YYYY-MM-DD 形式が必要です: \"${ph.capturedDate}\""
            }
            requireXmlText("$loc [写真区分]", ph.category, maxLen, required = true)
            requireXmlText("$loc [工種]", ph.workType, maxLen, required = false)
            requireXmlText("$loc [種別]", ph.variety, maxLen, required = false)
            requireXmlText("$loc [細別]", ph.detail, maxLen, required = false)
            requireXmlText("$loc [写真タイトル]", ph.title, maxLen, required = true)
            requireXmlText("$loc [撮影箇所]", ph.station, maxLen, required = false)
            requireXmlText("$loc [施工管理値]", ph.measurement, maxLen, required = false)
        }
    }
}
