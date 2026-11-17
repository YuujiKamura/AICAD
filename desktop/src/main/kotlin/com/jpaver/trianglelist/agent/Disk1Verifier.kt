package com.jpaver.trianglelist.agent

import org.sqlite.SQLiteConfig
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 書き出した納品データ (Disk1) を元データ (photo.db / DNS2 正本) と突き合わせて検査する。
 * 読み取り専用で動作し、対象フォルダや DB には一切書き込まない。
 */
object Disk1Verifier {

    private val CP932: Charset = Charset.forName("MS932")
    private val BRACKET_PAIRS = mapOf(
        '(' to ')', '（' to '）', '「' to '」', '『' to '』',
        '[' to ']', '【' to '】', '〔' to '〕', '{' to '}', '〈' to '〉', '《' to '》'
    )
    private val BRACKET_CLOSES = BRACKET_PAIRS.entries.associate { (k, v) -> v to k }
    private val NEWLINES_REGEX = Regex("(\r\n|\r|\n)+")
    private val PIC_NAME_REGEX = Regex("^P(\\d{7})\\.JPG$", RegexOption.IGNORE_CASE)

    data class DbPhoto(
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
        val capturedAt: String,
        val md5Hash: String
    )

    data class Result(
        val errors: List<String>,
        val warnings: List<String>,
        val photoCount: Int,
        val sfcCheckedCount: Int,
        val xmlCheckedCount: Int
    ) {
        val ok: Boolean get() = errors.isEmpty()
        fun lines(): List<String> = buildList {
            errors.forEach { add("[ERROR] $it") }
            warnings.forEach { add("[WARN] $it") }
            add("summary: errors=${errors.size} warnings=${warnings.size} photos=$photoCount sfc=$sfcCheckedCount xml=$xmlCheckedCount")
        }
    }

    fun verify(disk1Dir: File, photoDbFile: File, dns2Dir: File? = null): Result {
        require(disk1Dir.isDirectory) { "Disk1 フォルダがありません: ${disk1Dir.path}" }
        require(photoDbFile.isFile) { "photo.db がありません: ${photoDbFile.path}" }
        if (dns2Dir != null) {
            require(dns2Dir.isDirectory) { "DNS2 フォルダがありません: ${dns2Dir.path}" }
        }

        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val dbPhotos = loadDbPhotos(photoDbFile)
        val dbByMd5 = buildDbMd5Map(dbPhotos, errors)

        val xmlFiles = findXmlFiles(disk1Dir)
        val parsedXmls = mutableMapOf<String, org.w3c.dom.Document>()
        for (xmlFile in xmlFiles) {
            val rel = xmlFile.relativeTo(disk1Dir).path.replace('\\', '/')
            val text = decodeCp932Strict(xmlFile, rel, errors) ?: continue
            scanRawTextChars(text, rel, errors)
            val doc = parseXml(text, rel, errors) ?: continue
            parsedXmls[rel.uppercase()] = doc
            // PHOTO.XML の '?' は DB 照合で元値と比較して判定するため、ここでは他 XML の '?' と全 XML の文字形注意を検査
            val checkQuestionMark = !rel.equals("PHOTO/PHOTO.XML", ignoreCase = true)
            inspectXmlElements(doc.documentElement, rel, checkQuestionMark, errors, warnings)
        }

        val photoXmlDoc = parsedXmls["PHOTO/PHOTO.XML"]
        val photoCount = verifyPhotos(disk1Dir, dbPhotos, dbByMd5, photoXmlDoc, errors)
        val sfcCount = verifyDrawings(disk1Dir, dns2Dir, parsedXmls, errors)

        return Result(
            errors = errors,
            warnings = warnings,
            photoCount = photoCount,
            sfcCheckedCount = sfcCount,
            xmlCheckedCount = xmlFiles.size
        )
    }

    private fun loadDbPhotos(photoDbFile: File): List<DbPhoto> {
        val cfg = SQLiteConfig().apply { setReadOnly(true) }
        val url = "jdbc:sqlite:${photoDbFile.absolutePath}"
        val list = mutableListOf<DbPhoto>()
        DriverManager.getConnection(url, cfg.toProperties()).use { conn ->
            val sql = """
                SELECT id, file_name, src_path, category, work_type, variety, detail,
                       station, remarks, measurement, captured_at, md5_hash
                FROM photos
                WHERE is_xml_export = 1
                ORDER BY id
            """.trimIndent()
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        list += DbPhoto(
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
                            capturedAt = rs.getString("captured_at").orEmpty(),
                            md5Hash = rs.getString("md5_hash").orEmpty()
                        )
                    }
                }
            }
        }
        return list
    }

    private fun buildDbMd5Map(dbPhotos: List<DbPhoto>, errors: MutableList<String>): Map<String, DbPhoto> {
        val map = linkedMapOf<String, DbPhoto>()
        for (p in dbPhotos) {
            val md5 = when {
                p.md5Hash.isNotBlank() -> p.md5Hash.trim().lowercase()
                p.srcPath.isNotBlank() && File(p.srcPath).isFile -> md5Hex(File(p.srcPath))
                else -> {
                    errors += "photo.db id=${p.id} (${p.fileName}): md5_hash も src_path も取得できません"
                    continue
                }
            }
            if (md5 in map) {
                errors += "photo.db に重複 MD5 があります: $md5 (${map[md5]?.fileName} と ${p.fileName})"
            } else {
                map[md5] = p
            }
        }
        return map
    }

    private fun findXmlFiles(disk1Dir: File): List<File> =
        disk1Dir.walkTopDown()
            .filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
            .sortedBy { it.relativeTo(disk1Dir).path.lowercase() }
            .toList()

    private fun decodeCp932Strict(file: File, rel: String, errors: MutableList<String>): String? {
        val bytes = file.readBytes()
        val decoder = CP932.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            errors += "$rel: Shift_JIS(CP932) として読めないバイト列があります (${e.message})"
            null
        }
    }

    private fun scanRawTextChars(text: String, rel: String, errors: MutableList<String>) {
        if ('\uFFFD' in text) {
            errors += "$rel: 置換文字 U+FFFD が含まれています"
        }
    }

    private fun parseXml(text: String, rel: String, errors: MutableList<String>): org.w3c.dom.Document? {
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
        } catch (e: Exception) {
            errors += "$rel: XML パース失敗 (${e.message})"
            null
        }
    }

    private fun inspectXmlElements(
        root: Element,
        rel: String,
        checkQuestionMark: Boolean,
        errors: MutableList<String>,
        warnings: MutableList<String>
    ) {
        fun walk(el: Element, path: String) {
            val children = el.childNodes
            val hasElementChild = (0 until children.length).any { children.item(it).nodeType == Node.ELEMENT_NODE }
            if (!hasElementChild) {
                val text = el.textContent ?: ""
                if (text.isNotEmpty()) {
                    if (checkQuestionMark && '?' in text) {
                        errors += "$rel [$path]: '?' が含まれています: \"$text\""
                    }
                    checkTextShapeWarnings(rel, path, text, warnings)
                }
            } else {
                for (i in 0 until children.length) {
                    val child = children.item(i)
                    if (child.nodeType == Node.ELEMENT_NODE) {
                        walk(child as Element, "$path/${child.nodeName}")
                    }
                }
            }
        }
        walk(root, root.nodeName)
    }

    internal fun checkTextShapeWarnings(
        rel: String,
        path: String,
        text: String,
        warnings: MutableList<String>
    ) {
        if (text.isBlank()) return
        if (!hasBalancedBrackets(text)) {
            warnings += "$rel [$path]: 括弧・鉤括弧の対応がとれていません: \"$text\""
        }
        if (text.first().isWhitespace() || text.last().isWhitespace() ||
            text.startsWith('\u3000') || text.endsWith('\u3000')
        ) {
            warnings += "$rel [$path]: 前後に空白があります: \"$text\""
        }
        val hasHalfDigit = text.any { it in '0'..'9' }
        val hasFullDigit = text.any { it in '０'..'９' }
        if (hasHalfDigit && hasFullDigit) {
            warnings += "$rel [$path]: 全角と半角の数字が混在しています: \"$text\""
        }
    }

    internal fun hasBalancedBrackets(s: String): Boolean {
        val stack = ArrayDeque<Char>()
        for (ch in s) {
            when {
                ch in BRACKET_PAIRS -> stack.addLast(ch)
                ch in BRACKET_CLOSES -> {
                    if (stack.isEmpty() || stack.last() != BRACKET_CLOSES[ch]) return false
                    stack.removeLast()
                }
            }
        }
        return stack.isEmpty()
    }

    private fun verifyPhotos(
        disk1Dir: File,
        dbPhotos: List<DbPhoto>,
        dbByMd5: Map<String, DbPhoto>,
        photoXmlDoc: org.w3c.dom.Document?,
        errors: MutableList<String>
    ): Int {
        val picDir = File(disk1Dir, "PHOTO/PIC")
        if (!picDir.isDirectory) {
            errors += "PHOTO/PIC フォルダがありません"
            return 0
        }
        if (photoXmlDoc == null) {
            errors += "PHOTO/PHOTO.XML が読み込めないため写真照合をスキップしました"
            return 0
        }

        val picFiles = picDir.listFiles { f -> f.isFile && f.extension.equals("jpg", ignoreCase = true) }
            ?.sortedBy { it.name.uppercase() }
            .orEmpty()

        // 1. PIC 連番・枚数チェック
        val picByName = linkedMapOf<String, File>()
        val picSerials = mutableSetOf<Int>()
        for (f in picFiles) {
            val upper = f.name.uppercase()
            picByName[upper] = f
            val m = PIC_NAME_REGEX.matchEntire(f.name)
            if (m == null) {
                errors += "PHOTO/PIC/${f.name}: ファイル名が P0000001.JPG 形式ではありません"
            } else {
                val serial = m.groupValues[1].toInt()
                if (!picSerials.add(serial)) {
                    errors += "PHOTO/PIC/${f.name}: 連番 $serial が重複しています"
                }
            }
        }
        if (picFiles.size != dbPhotos.size) {
            errors += "写真枚数不一致: PHOTO/PIC=${picFiles.size}枚 vs photo.db(is_xml_export=1)=${dbPhotos.size}枚"
        }
        val expectedCount = maxOf(picFiles.size, dbPhotos.size)
        for (s in 1..expectedCount) {
            if (s !in picSerials && picFiles.isNotEmpty()) {
                errors += "PHOTO/PIC: 連番 P%07d.JPG が抜けています".format(s)
            }
        }

        // 2. PIC MD5 を並列計算して photo.db と照合
        val picMd5s = computeMd5Batch(picFiles)
        val matchedDbMd5s = mutableSetOf<String>()
        for (f in picFiles) {
            val md5 = picMd5s[f.name.uppercase()] ?: continue
            val db = dbByMd5[md5]
            if (db == null) {
                errors += "PHOTO/PIC/${f.name}: photo.db に一致する MD5 がありません (md5=$md5)"
            } else {
                matchedDbMd5s += md5
            }
        }
        for ((md5, db) in dbByMd5) {
            if (md5 !in matchedDbMd5s) {
                errors += "photo.db id=${db.id} (${db.fileName}): PHOTO/PIC に該当ファイルがありません (md5=$md5)"
            }
        }

        // 3. PHOTO.XML 各 <写真情報> と photo.db の全項目照合
        val photoNodes = photoXmlDoc.getElementsByTagName("写真情報")
        if (photoNodes.length != dbPhotos.size) {
            errors += "PHOTO.XML <写真情報> 件数不一致: XML=${photoNodes.length}件 vs photo.db=${dbPhotos.size}件"
        }
        val xmlSerials = mutableSetOf<Int>()
        for (i in 0 until photoNodes.length) {
            val info = photoNodes.item(i) as Element
            val serialStr = childText(info, "写真ファイル情報", "シリアル番号")
            val fileName = childText(info, "写真ファイル情報", "写真ファイル名")
            val serial = serialStr.toIntOrNull()
            if (serial == null) {
                errors += "PHOTO.XML #${i + 1}: シリアル番号が不正です: \"$serialStr\""
            } else {
                if (!xmlSerials.add(serial)) {
                    errors += "PHOTO.XML: シリアル番号 $serial が重複しています"
                }
                val expectedFileName = "P%07d.JPG".format(serial)
                if (!fileName.equals(expectedFileName, ignoreCase = true)) {
                    errors += "PHOTO.XML #$serial: 写真ファイル名 \"$fileName\" != \"$expectedFileName\""
                }
            }
            val key = fileName.uppercase()
            if (key !in picByName) {
                errors += "PHOTO.XML $fileName: PHOTO/PIC/$fileName が存在しません"
                continue
            }
            val md5 = picMd5s[key] ?: continue
            val db = dbByMd5[md5] ?: continue

            comparePhotoField(fileName, "写真区分", childText(info, "撮影工種区分", "写真区分"), db.category, errors)
            comparePhotoField(fileName, "工種", childText(info, "撮影工種区分", "工種"), db.workType, errors)
            comparePhotoField(fileName, "種別", childText(info, "撮影工種区分", "種別"), db.variety, errors)
            comparePhotoField(fileName, "細別", childText(info, "撮影工種区分", "細別"), db.detail, errors)
            comparePhotoField(
                fileName,
                "写真タイトル",
                childText(info, "撮影工種区分", "写真タイトル"),
                normalizeRemarks(db.remarks),
                errors
            )
            comparePhotoField(
                fileName,
                "撮影箇所",
                childText(info, "撮影情報", "撮影箇所"),
                normalizeForCp932(db.station),
                errors
            )
            comparePhotoField(
                fileName,
                "撮影年月日",
                childText(info, "撮影情報", "撮影年月日"),
                normalizeDate(db.capturedAt),
                errors
            )
            comparePhotoField(
                fileName,
                "施工管理値",
                childText(info, "施工管理値"),
                if (db.measurement == "-") "" else db.measurement,
                errors
            )
        }
        for (s in 1..photoNodes.length) {
            if (s !in xmlSerials) {
                errors += "PHOTO.XML: シリアル番号 $s が抜けています"
            }
        }
        return picFiles.size
    }

    private fun comparePhotoField(
        fileName: String,
        fieldName: String,
        xmlVal: String,
        expectedVal: String,
        errors: MutableList<String>
    ) {
        val hasNewQuestion = '?' in xmlVal && '?' !in expectedVal
        val roundTripOk = canEncodeCp932(expectedVal)
        if (xmlVal != expectedVal || hasNewQuestion || !roundTripOk) {
            val reason = when {
                hasNewQuestion -> " (元データにない '?' — Shift_JIS文字化け)"
                !roundTripOk -> " (Shift_JIS往復不可文字あり)"
                else -> ""
            }
            errors += "PHOTO.XML $fileName [$fieldName]: 不一致$reason xml=\"$xmlVal\" db=\"$expectedVal\""
        }
    }

    private fun verifyDrawings(
        disk1Dir: File,
        dns2Dir: File?,
        parsedXmls: Map<String, org.w3c.dom.Document>,
        errors: MutableList<String>
    ): Int {
        val docsDir = dns2Dir?.let { d ->
            val sub = File(d, "DOCS")
            if (sub.isDirectory) sub else d
        }
        var checked = 0
        for (folderName in listOf("DRAWINGS", "DRAWINGF")) {
            val dir = File(disk1Dir, folderName)
            if (!dir.isDirectory) continue
            val sfcs = dir.listFiles { f -> f.isFile && f.extension.equals("sfc", ignoreCase = true) }
                ?.sortedBy { it.name.uppercase() }
                .orEmpty()

            val sfcNamesUpper = sfcs.map { it.name.uppercase() }.toSet()
            val xmlDoc = parsedXmls["$folderName/$folderName.XML"]
            if (xmlDoc != null) {
                val nodes = xmlDoc.getElementsByTagName("図面ファイル名")
                for (i in 0 until nodes.length) {
                    val name = nodes.item(i).textContent?.trim().orEmpty()
                    if (name.isNotEmpty() && name.uppercase() !in sfcNamesUpper) {
                        errors += "$folderName/$folderName.XML: 図面ファイル \"$name\" が $folderName フォルダにありません"
                    }
                }
            }

            if (docsDir != null) {
                val srcFilesByUpper = docsDir.listFiles { f -> f.isFile }
                    ?.associateBy { it.name.uppercase() }
                    .orEmpty()
                for (sfc in sfcs) {
                    checked++
                    val src = srcFilesByUpper[sfc.name.uppercase()]
                    if (src == null) {
                        errors += "$folderName/${sfc.name}: 正本が ${docsDir.path} にありません"
                        continue
                    }
                    val diskMd5 = md5Hex(sfc)
                    val srcMd5 = md5Hex(src)
                    if (diskMd5 != srcMd5) {
                        errors += "$folderName/${sfc.name}: MD5 不一致 (disk1=$diskMd5 src=$srcMd5)"
                    }
                }
            } else {
                checked += sfcs.size
            }
        }
        return checked
    }

    internal fun normalizeRemarks(s: String): String =
        if (s.isEmpty()) "" else NEWLINES_REGEX.replace(s, "\u3000")

    internal fun normalizeForCp932(s: String): String =
        s.replace('\u301C', '\uFF5E').replace('\u2212', '\uFF0D')

    internal fun normalizeDate(s: String): String =
        if (s.length >= 10) s.substring(0, 10).replace(':', '-') else s.replace(':', '-')

    internal fun canEncodeCp932(s: String): Boolean {
        if (s.isEmpty()) return true
        val encoder = CP932.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            encoder.encode(CharBuffer.wrap(s))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun childText(root: Element, vararg tagPath: String): String {
        var cur: Element = root
        for (tag in tagPath) {
            val nl = cur.childNodes
            var found: Element? = null
            for (i in 0 until nl.length) {
                val n = nl.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && n.nodeName == tag) {
                    found = n as Element
                    break
                }
            }
            if (found == null) return ""
            cur = found
        }
        return cur.textContent ?: ""
    }

    private fun computeMd5Batch(files: List<File>): Map<String, String> {
        if (files.isEmpty()) return emptyMap()
        val threads = minOf(8, files.size)
        val pool = Executors.newFixedThreadPool(threads)
        return try {
            val futures = files.map { f ->
                pool.submit<Pair<String, String>> { f.name.uppercase() to md5Hex(f) }
            }
            futures.associate { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    internal fun md5Hex(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(65536)
        file.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
