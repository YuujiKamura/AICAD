package com.jpaver.trianglelist.agent

import org.sqlite.SQLiteConfig
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.sql.DriverManager

/**
 * 案件台帳 JSON と photo.db と SFC/PDF から、電子納品成果品 (Disk1) を自前で組み立てる。
 * 設計書 (design.md) に従い、入力層・ドメインモデル層・規則検証層・書き出し層に分離する。
 * DNS2 や DSS には一切アクセスせず、元ファイルも改変しない。
 */
object Disk1Builder {

    private val MS932: Charset = Charset.forName("MS932")
    private val NEWLINES_REGEX = Regex("(\r\n|\r|\n)+")

    // --- 2. ドメインモデル層 ---

    data class Disk1Package(
        val project: Disk1Ledger.ProjectInfo,
        val drawings: List<DrawingItem>,
        val drawingf: List<DrawingItem>,
        val plans: List<PlanItem>,
        val meets: List<MeetItem>,
        val photos: List<PhotoItem>,
        val usedDeliveryOrderColumn: Boolean
    )

    data class DrawingItem(
        val name: String,
        val fileName: String,
        val sourceFile: File,
        val maker: String,
        val softVersion: String,
        val scale: String,
        val drawNumber: Int,
        val targetKsh: String,
        val surveyCode: String,
        val latitude: String,
        val longitude: String
    )

    data class PlanItem(
        val serial: Int,
        val outFileName: String,
        val name: String,
        val sourceFile: File,
        val originalJpnFileName: String,
        val softVersion: String,
        val contents: String
    )

    data class MeetItem(
        val serial: Int,
        val outFileName: String,
        val reportKind: String,
        val name: String,
        val section: String,
        val maker: String,
        val present: String,
        val issueDate: String,
        val acceptDate: String,
        val sourceFile: File,
        val originalJpnFileName: String,
        val softVersion: String,
        val contents: String
    )

    data class PhotoItem(
        val dbId: Int,
        val serial: Int,
        val outFileName: String,
        val origFileName: String,
        val sourceFile: File,
        val category: String,
        val workType: String,
        val variety: String,
        val detail: String,
        val title: String,
        val station: String,
        val capturedDate: String,
        val measurement: String
    )

    data class BuildSummary(
        val outDir: File,
        val photoCount: Int,
        val drawingsCount: Int,
        val drawingfCount: Int,
        val planCount: Int,
        val meetCount: Int,
        val xmlFiles: List<String>,
        val usedDeliveryOrderColumn: Boolean,
        val provisionalOrder: Boolean
    ) {
        fun oneLine(): String {
            val orderLabel = if (provisionalOrder) "仮の順(serial_no)" else "delivery_order"
            return "ok out=${outDir.path} photos=$photoCount drawings=$drawingsCount drawingf=$drawingfCount plans=$planCount meets=$meetCount xml=${xmlFiles.size} order=$orderLabel"
        }
    }

    fun build(
        ledger: Disk1Ledger,
        photoDbFile: File,
        outDir: File,
        provisionalOrder: Boolean = false
    ): BuildSummary {
        require(photoDbFile.isFile) { "photo.db がありません: ${photoDbFile.path}" }

        // 1. 入力層 → 2. ドメインモデル層
        val pkg = loadPackage(ledger, photoDbFile, provisionalOrder)

        // 3. 規則・検証層
        Disk1Rules.validatePackage(pkg)

        // 4. 書き出し層
        val xmlFiles = writePackage(pkg, outDir)

        return BuildSummary(
            outDir = outDir,
            photoCount = pkg.photos.size,
            drawingsCount = pkg.drawings.size,
            drawingfCount = pkg.drawingf.size,
            planCount = pkg.plans.size,
            meetCount = pkg.meets.size,
            xmlFiles = xmlFiles,
            usedDeliveryOrderColumn = pkg.usedDeliveryOrderColumn,
            provisionalOrder = provisionalOrder
        )
    }

    // --- 1. 入力層 ---

    private fun loadPackage(ledger: Disk1Ledger, photoDbFile: File, provisionalOrder: Boolean): Disk1Package {
        val (photoRows, usedDeliveryOrder) = loadExportPhotos(photoDbFile, provisionalOrder)

        fun toDrawingItem(d: Disk1Ledger.DrawingEntry) = DrawingItem(
            name = d.name,
            fileName = d.fileName,
            sourceFile = File(d.sourcePath),
            maker = d.maker,
            softVersion = d.softVersion,
            scale = d.scale,
            drawNumber = d.drawNumber,
            targetKsh = d.targetKsh.ifBlank { ledger.project.targetKsh },
            surveyCode = d.surveyCode.ifBlank { ledger.project.surveyCode },
            latitude = d.latitude,
            longitude = d.longitude
        )

        val plans = ledger.plans.mapIndexed { idx, pl ->
            val serial = idx + 1
            val src = File(pl.sourcePath)
            val jpn = pl.originalJpnFileName.ifBlank { src.name }
            PlanItem(
                serial = serial,
                outFileName = "PLA%02d_01.PDF".format(serial),
                name = pl.name,
                sourceFile = src,
                originalJpnFileName = jpn,
                softVersion = pl.softVersion,
                contents = pl.contents.ifBlank { pl.name }
            )
        }

        val meets = ledger.meets.mapIndexed { idx, mt ->
            val serial = idx + 1
            val src = File(mt.sourcePath)
            val jpn = mt.originalJpnFileName.ifBlank { src.name }
            MeetItem(
                serial = serial,
                outFileName = "M%04d_01.PDF".format(serial),
                reportKind = mt.reportKind,
                name = mt.name,
                section = mt.section,
                maker = mt.maker,
                present = mt.present,
                issueDate = mt.issueDate,
                acceptDate = mt.acceptDate,
                sourceFile = src,
                originalJpnFileName = jpn,
                softVersion = mt.softVersion,
                contents = mt.contents.ifBlank { mt.name }
            )
        }

        val photos = photoRows.mapIndexed { idx, r ->
            val serial = idx + 1
            PhotoItem(
                dbId = r.id,
                serial = serial,
                outFileName = "P%07d.JPG".format(serial),
                origFileName = r.fileName,
                sourceFile = File(r.srcPath),
                category = r.category,
                workType = r.workType,
                variety = r.variety,
                detail = r.detail,
                title = normalizeRemarks(r.remarks),
                station = r.station,
                capturedDate = normalizeDate(r.capturedAt),
                measurement = if (r.measurement == "-") "" else r.measurement
            )
        }

        return Disk1Package(
            project = ledger.project,
            drawings = ledger.drawings.map(::toDrawingItem),
            drawingf = ledger.drawingf.map(::toDrawingItem),
            plans = plans,
            meets = meets,
            photos = photos,
            usedDeliveryOrderColumn = usedDeliveryOrder
        )
    }

    private data class RawPhotoRow(
        val id: Int,
        val fileName: String,
        val srcPath: String,
        val category: String,
        val workType: String,
        val variety: String,
        val detail: String,
        val station: String,
        val remarks: String,
        val measurement: String,
        val capturedAt: String
    )

    private fun loadExportPhotos(photoDbFile: File, provisionalOrder: Boolean): Pair<List<RawPhotoRow>, Boolean> {
        val cfg = SQLiteConfig().apply { setReadOnly(true) }
        val url = "jdbc:sqlite:${photoDbFile.absolutePath}"
        val list = mutableListOf<RawPhotoRow>()
        var hasDeliveryOrder = false
        DriverManager.getConnection(url, cfg.toProperties()).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(photos)").use { rs ->
                    while (rs.next()) {
                        if (rs.getString("name").equals("delivery_order", ignoreCase = true)) {
                            hasDeliveryOrder = true
                            break
                        }
                    }
                }
            }
            if (!provisionalOrder) {
                if (!hasDeliveryOrder) {
                    throw IllegalArgumentException(
                        "photo.db に delivery_order 列がありません (写真帳の並び順が未確定のため停止しました。試しに組み立てる場合は --provisional-order を指定してください)"
                    )
                }
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT COUNT(*) AS total, SUM(CASE WHEN delivery_order IS NULL THEN 1 ELSE 0 END) AS missing FROM photos WHERE is_xml_export = 1"
                    ).use { rs ->
                        if (rs.next()) {
                            val total = rs.getInt("total")
                            val missing = rs.getInt("missing")
                            if (missing > 0) {
                                throw IllegalArgumentException(
                                    "photo.db の delivery_order が空の写真が $missing/$total 件あります (写真帳の並び順が未確定のため停止しました。試しに組み立てる場合は --provisional-order を指定してください)"
                                )
                            }
                        }
                    }
                }
            }
            val useDeliveryOrder = hasDeliveryOrder && !provisionalOrder
            val orderBy = if (useDeliveryOrder) {
                "delivery_order, id"
            } else {
                "COALESCE(serial_no, id), id"
            }
            val sql = """
                SELECT id, file_name, src_path, category, work_type, variety, detail,
                       station, remarks, measurement, captured_at
                FROM photos
                WHERE is_xml_export = 1
                ORDER BY $orderBy
            """.trimIndent()
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        list += RawPhotoRow(
                            id = rs.getInt("id"),
                            fileName = rs.getString("file_name").orEmpty(),
                            srcPath = rs.getString("src_path").orEmpty(),
                            category = rs.getString("category").orEmpty(),
                            workType = rs.getString("work_type").orEmpty(),
                            variety = rs.getString("variety").orEmpty(),
                            detail = rs.getString("detail").orEmpty(),
                            station = rs.getString("station").orEmpty(),
                            remarks = rs.getString("remarks").orEmpty(),
                            measurement = rs.getString("measurement").orEmpty(),
                            capturedAt = rs.getString("captured_at").orEmpty()
                        )
                    }
                }
            }
        }
        return list to (hasDeliveryOrder && !provisionalOrder)
    }

    // --- 4. 書き出し層 ---

    private fun writePackage(pkg: Disk1Package, outDir: File): List<String> {
        outDir.mkdirs()
        val xmlFiles = mutableListOf<String>()

        copyDtd("INDE_C03.DTD", File(outDir, "INDE_C03.DTD"))
        writeCp932Xml(File(outDir, "INDEX_C.XML"), buildIndexXml(pkg), "INDEX_C.XML")
        xmlFiles += "INDEX_C.XML"

        if (pkg.drawings.isNotEmpty()) {
            val dir = File(outDir, "DRAWINGS").apply { mkdirs() }
            copyDtd("DRAW03.DTD", File(dir, "DRAW03.DTD"))
            for (d in pkg.drawings) {
                copyExact(d.sourceFile, File(dir, d.fileName), "DRAWINGS/${d.fileName}")
            }
            writeCp932Xml(File(dir, "DRAWINGS.XML"), buildDrawingsXml(pkg.project, pkg.drawings), "DRAWINGS/DRAWINGS.XML")
            xmlFiles += "DRAWINGS/DRAWINGS.XML"
        }

        if (pkg.drawingf.isNotEmpty()) {
            val dir = File(outDir, "DRAWINGF").apply { mkdirs() }
            copyDtd("DRAW03.DTD", File(dir, "DRAW03.DTD"))
            for (d in pkg.drawingf) {
                copyExact(d.sourceFile, File(dir, d.fileName), "DRAWINGF/${d.fileName}")
            }
            writeCp932Xml(File(dir, "DRAWINGF.XML"), buildDrawingsXml(pkg.project, pkg.drawingf), "DRAWINGF/DRAWINGF.XML")
            xmlFiles += "DRAWINGF/DRAWINGF.XML"
        }

        if (pkg.plans.isNotEmpty()) {
            val dir = File(outDir, "PLAN").apply { mkdirs() }
            val orgDir = File(dir, "ORG").apply { mkdirs() }
            copyDtd("PLAN03.DTD", File(dir, "PLAN03.DTD"))
            for (pl in pkg.plans) {
                copyExact(pl.sourceFile, File(orgDir, pl.outFileName), "PLAN/ORG/${pl.outFileName}")
            }
            writeCp932Xml(File(dir, "PLAN.XML"), buildPlanXml(pkg.plans), "PLAN/PLAN.XML")
            xmlFiles += "PLAN/PLAN.XML"
        }

        if (pkg.meets.isNotEmpty()) {
            val dir = File(outDir, "MEET").apply { mkdirs() }
            val orgDir = File(dir, "ORG").apply { mkdirs() }
            copyDtd("MEET03.DTD", File(dir, "MEET03.DTD"))
            for (mt in pkg.meets) {
                copyExact(mt.sourceFile, File(orgDir, mt.outFileName), "MEET/ORG/${mt.outFileName}")
            }
            writeCp932Xml(File(dir, "MEET.XML"), buildMeetXml(pkg.meets), "MEET/MEET.XML")
            xmlFiles += "MEET/MEET.XML"
        }

        if (pkg.photos.isNotEmpty()) {
            val dir = File(outDir, "PHOTO").apply { mkdirs() }
            val picDir = File(dir, "PIC").apply { mkdirs() }
            File(dir, "DRA").mkdirs()
            copyDtd("PHOTO04.DTD", File(dir, "PHOTO04.DTD"))
            for (ph in pkg.photos) {
                copyExact(ph.sourceFile, File(picDir, ph.outFileName), "PHOTO/PIC/${ph.outFileName}")
            }
            writeCp932Xml(File(dir, "PHOTO.XML"), buildPhotoXml(pkg), "PHOTO/PHOTO.XML")
            xmlFiles += "PHOTO/PHOTO.XML"
        }

        return xmlFiles
    }

    private fun copyDtd(resourceName: String, destFile: File) {
        val stream = Disk1Builder::class.java.getResourceAsStream("/disk1/dtd/$resourceName")
            ?: throw IllegalStateException("DTD リソースが見つかりません: /disk1/dtd/$resourceName")
        destFile.parentFile?.mkdirs()
        stream.use { ins ->
            destFile.outputStream().use { out -> ins.copyTo(out) }
        }
    }

    private fun copyExact(src: File, dst: File, label: String) {
        require(src.isFile) { "$label: 元ファイルがありません: ${src.path}" }
        dst.parentFile?.mkdirs()
        src.inputStream().use { ins ->
            dst.outputStream().use { out -> ins.copyTo(out) }
        }
    }

    private fun writeCp932Xml(file: File, content: String, label: String) {
        val encoder = MS932.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val buf = try {
            encoder.encode(CharBuffer.wrap(content))
        } catch (e: Exception) {
            throw IllegalArgumentException("$label: Shift_JIS(CP932) エンコードに失敗しました: ${e.message}", e)
        }
        val bytes = ByteArray(buf.remaining())
        buf.get(bytes)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    private class XmlWriter(private val indentUnit: String = "\t") {
        private val sb = StringBuilder()
        private var depth = 0

        fun line(raw: String) {
            for (i in 0 until depth) sb.append(indentUnit)
            sb.append(raw).append("\r\n")
        }

        fun open(tag: String, attrs: String = "") {
            line(if (attrs.isEmpty()) "<$tag>" else "<$tag $attrs>")
            depth++
        }

        fun close(tag: String) {
            depth--
            line("</$tag>")
        }

        fun elem(tag: String, text: String) {
            line("<$tag>${escapeXml(text)}</$tag>")
        }

        fun elemIfNotBlank(tag: String, text: String) {
            if (text.isNotBlank()) elem(tag, text)
        }

        override fun toString(): String = sb.toString()

        private fun escapeXml(s: String): String {
            if (s.none { it == '&' || it == '<' || it == '>' }) return s
            val out = StringBuilder(s.length + 8)
            for (ch in s) {
                when (ch) {
                    '&' -> out.append("&amp;")
                    '<' -> out.append("&lt;")
                    '>' -> out.append("&gt;")
                    else -> out.append(ch)
                }
            }
            return out.toString()
        }
    }

    private fun buildIndexXml(pkg: Disk1Package): String = XmlWriter("\t").apply {
        val p = pkg.project
        val std = Disk1Rules.config.standards
        line("""<?xml version="1.0" encoding="Shift_JIS"?>""")
        line("""<!DOCTYPE constdata SYSTEM "INDE_C03.DTD">""")
        open("constdata", """DTD_version="03"""")
        open("基礎情報")
        elem("メディア番号", p.mediaNumber.toString())
        elem("メディア総枚数", p.mediaTotal.toString())
        elem("適用要領基準", p.constStandard.ifBlank { std.constXml })
        if (pkg.drawings.isNotEmpty()) elem("発注図フォルダ名", "DRAWINGS")
        if (pkg.meets.isNotEmpty()) {
            elem("打合せ簿フォルダ名", "MEET")
            elem("打合せ簿オリジナルファイルフォルダ名", "MEET/ORG")
        }
        if (pkg.plans.isNotEmpty()) {
            elem("施工計画書フォルダ名", "PLAN")
            elem("施工計画書オリジナルファイルフォルダ名", "PLAN/ORG")
        }
        if (pkg.drawingf.isNotEmpty()) elem("完成図フォルダ名", "DRAWINGF")
        if (pkg.photos.isNotEmpty()) elem("写真フォルダ名", "PHOTO")
        close("基礎情報")

        open("工事件名等")
        elem("発注年度", p.orderYear)
        elem("工事番号", p.constNumber)
        elem("工事名称", p.constName)
        elem("工事実績システムバージョン番号", p.corinsVersion)
        elem("工事分野", p.constField)
        elem("工事業種", p.category)
        open("工種-工法型式")
        elem("工種", p.workType)
        elem("工法型式", p.method)
        close("工種-工法型式")
        open("住所情報")
        elem("住所コード", p.addressCode)
        elem("住所", p.address)
        close("住所情報")
        elem("工期開始日", p.startDate)
        elem("工期終了日", p.endDate)
        elem("工事内容", p.contents)
        close("工事件名等")

        open("場所情報")
        elem("測地系", p.surveyCode.ifBlank { std.surveyCodeWorld })
        open("水系-路線情報")
        elem("対象水系路線名", p.lineRiverName)
        close("水系-路線情報")
        open("境界座標情報")
        elem("西側境界座標経度", p.westLongitude)
        elem("東側境界座標経度", p.eastLongitude)
        elem("北側境界座標緯度", p.northLatitude)
        elem("南側境界座標緯度", p.southLatitude)
        close("境界座標情報")
        close("場所情報")

        open("発注者情報")
        elem("発注者-大分類", p.ownerName1)
        elem("発注者-中分類", p.ownerName2)
        elem("発注者-小分類", p.ownerName3)
        elem("発注者コード", p.ownerCode)
        close("発注者情報")

        open("請負者情報")
        elem("請負者名", p.contractorName)
        elem("請負者コード", p.contractorCode)
        close("請負者情報")

        close("constdata")
    }.toString()

    private fun buildDrawingsXml(
        project: Disk1Ledger.ProjectInfo,
        entries: List<DrawingItem>
    ): String = XmlWriter("\t").apply {
        val std = Disk1Rules.config.standards
        line("""<?xml version="1.0" encoding="Shift_JIS"?>""")
        line("""<!DOCTYPE drawingdata SYSTEM "DRAW03.DTD">""")
        open("drawingdata", """DTD_version="03"""")
        open("共通情報")
        elem("適用要領基準", project.drawStandard.ifBlank { std.drawXml })
        elem("対象工種-数値", project.targetKsh)
        close("共通情報")
        for (d in entries) {
            open("図面情報")
            elem("図面名", d.name)
            elem("図面ファイル名", d.fileName)
            elem("作成者名", d.maker)
            elem("図面ファイル作成ソフトウェア名", d.softVersion)
            elem("縮尺", d.scale)
            elem("図面番号", d.drawNumber.toString())
            elem("対象工種-数値", d.targetKsh)
            open("基準点情報")
            elem("測地系", d.surveyCode)
            open("緯度経度")
            elem("基準点情報緯度", d.latitude)
            elem("基準点情報経度", d.longitude)
            close("緯度経度")
            close("基準点情報")
            close("図面情報")
        }
        close("drawingdata")
    }.toString()

    private fun buildPlanXml(plans: List<PlanItem>): String = XmlWriter("\t").apply {
        line("""<?xml version="1.0" encoding="Shift_JIS"?>""")
        line("""<!DOCTYPE plandata SYSTEM "PLAN03.DTD">""")
        open("plandata", """DTD_version="03"""")
        for (pl in plans) {
            open("施工計画書情報")
            elem("シリアル番号", pl.serial.toString())
            elem("施工計画書名称", pl.name)
            open("オリジナルファイル情報")
            elem("施工計画書オリジナルファイル名", pl.outFileName)
            elemIfNotBlank("施工計画書オリジナルファイル日本語名", pl.originalJpnFileName)
            elem("施工計画書オリジナルファイル作成ソフトバージョン情報", pl.softVersion)
            elem("オリジナルファイル内容", pl.contents)
            close("オリジナルファイル情報")
            close("施工計画書情報")
        }
        close("plandata")
    }.toString()

    private fun buildMeetXml(meets: List<MeetItem>): String = XmlWriter("\t").apply {
        line("""<?xml version="1.0" encoding="Shift_JIS"?>""")
        line("""<!DOCTYPE meetdata SYSTEM "MEET03.DTD">""")
        open("meetdata", """DTD_version="03"""")
        for (mt in meets) {
            open("打合せ簿情報")
            elem("シリアル番号", mt.serial.toString())
            elem("打合せ簿種類", mt.reportKind)
            elem("打合せ簿名称", mt.name)
            elemIfNotBlank("管理区分", mt.section)
            elem("作成者", mt.maker)
            elem("提出先", mt.present)
            elem("発行日付", mt.issueDate)
            elem("受理日付", mt.acceptDate)
            open("オリジナルファイル情報")
            elem("打合せ簿オリジナルファイル名", mt.outFileName)
            elemIfNotBlank("打合せ簿オリジナルファイル日本語名", mt.originalJpnFileName)
            elem("打合せ簿オリジナルファイル作成ソフトバージョン情報", mt.softVersion)
            elem("オリジナルファイル内容", mt.contents)
            close("オリジナルファイル情報")
            close("打合せ簿情報")
        }
        close("meetdata")
    }.toString()

    private fun buildPhotoXml(pkg: Disk1Package): String = XmlWriter("\t").apply {
        val std = Disk1Rules.config.standards
        line("""<?xml version="1.0" encoding="Shift_JIS"?>""")
        line("""<!DOCTYPE photodata SYSTEM "PHOTO04.DTD">""")
        open("photodata", """DTD_version="04"""")
        open("基礎情報")
        elem("写真フォルダ名", "PHOTO/PIC")
        elem("参考図フォルダ名", "PHOTO/DRA")
        elem("適用要領基準", std.photoXml)
        close("基礎情報")
        for (ph in pkg.photos) {
            open("写真情報")
            open("写真ファイル情報")
            elem("シリアル番号", ph.serial.toString())
            elem("写真ファイル名", ph.outFileName)
            elem("メディア番号", pkg.project.mediaNumber.toString())
            close("写真ファイル情報")
            open("撮影工種区分")
            elem("写真-大分類", std.photoMajorCategory)
            elem("写真区分", ph.category)
            elemIfNotBlank("工種", ph.workType)
            elemIfNotBlank("種別", ph.variety)
            elemIfNotBlank("細別", ph.detail)
            elem("写真タイトル", ph.title)
            close("撮影工種区分")
            open("撮影情報")
            elemIfNotBlank("撮影箇所", ph.station)
            elem("撮影年月日", ph.capturedDate)
            close("撮影情報")
            elemIfNotBlank("施工管理値", ph.measurement)
            close("写真情報")
        }
        close("photodata")
    }.toString()

    private fun normalizeRemarks(s: String): String =
        if (s.isEmpty()) "" else NEWLINES_REGEX.replace(s, "\u3000")

    private fun normalizeDate(s: String): String =
        if (s.length >= 10) s.substring(0, 10).replace(':', '-') else s.replace(':', '-')
}
