package com.jpaver.trianglelist.agent

import com.google.gson.GsonBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * デキスパートに依存しない案件台帳 (JSON) のデータ構造と、DNS2/CRNS からの 1 回限りのエクスポート。
 * エクスポート後はこの JSON と photo.db と SFC/PDF だけで Disk1 を組み立てられる。
 */
data class Disk1Ledger(
    val schemaVersion: Int = 1,
    val project: ProjectInfo,
    val drawings: List<DrawingEntry> = emptyList(),
    val drawingf: List<DrawingEntry> = emptyList(),
    val plans: List<PlanEntry> = emptyList(),
    val meets: List<MeetEntry> = emptyList()
) {
    data class ProjectInfo(
        val mediaNumber: Int = 1,
        val mediaTotal: Int = 1,
        val constStandard: String = "土木200406-01",
        val drawStandard: String = "土木200406-01",
        val targetKsh: String = "001",
        val orderYear: String = "",
        val constNumber: String = "",
        val constName: String = "",
        val corinsVersion: String = "6.0",
        val constField: String = "",
        val category: String = "",
        val workType: String = "",
        val method: String = "",
        val addressCode: String = "",
        val address: String = "",
        val startDate: String = "",
        val endDate: String = "",
        val contents: String = "",
        val surveyCode: String = "01",
        val lineRiverName: String = "",
        val westLongitude: String = "",
        val eastLongitude: String = "",
        val northLatitude: String = "",
        val southLatitude: String = "",
        val ownerName1: String = "",
        val ownerName2: String = "",
        val ownerName3: String = "",
        val ownerCode: String = "",
        val contractorName: String = "",
        val contractorCode: String = ""
    )

    data class DrawingEntry(
        val name: String,
        val fileName: String,
        val sourcePath: String,
        val maker: String = "",
        val softVersion: String = "",
        val scale: String = "",
        val drawNumber: Int = 1,
        val targetKsh: String = "001",
        val surveyCode: String = "01",
        val latitude: String = "",
        val longitude: String = ""
    )

    data class PlanEntry(
        val name: String,
        val sourcePath: String,
        val originalJpnFileName: String = "",
        val softVersion: String = "",
        val contents: String = name
    )

    data class MeetEntry(
        val reportKind: String = "提出",
        val name: String,
        val section: String = "",
        val maker: String = "請負者:現場代理人",
        val present: String = "発注者",
        val issueDate: String = "",
        val acceptDate: String = "",
        val sourcePath: String,
        val originalJpnFileName: String = "",
        val softVersion: String = "",
        val contents: String = name
    )

    companion object {
        private val CP932: Charset = Charset.forName("MS932")
        private val gson = GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create()

        fun saveJson(ledger: Disk1Ledger, outFile: File) {
            outFile.parentFile?.mkdirs()
            outFile.writeText(gson.toJson(ledger) + "\n", Charsets.UTF_8)
        }

        fun loadJson(file: File): Disk1Ledger {
            require(file.isFile) { "案件台帳 JSON がありません: ${file.path}" }
            return gson.fromJson(file.readText(Charsets.UTF_8), Disk1Ledger::class.java)
                ?: throw IllegalArgumentException("案件台帳 JSON の読み込みに失敗しました: ${file.path}")
        }

        /**
         * DSS フォルダ (DNS2/ と CRNS/CRNS.tin を含む) から読み取り専用で案件台帳を取り出す。
         */
        fun exportFromDss(dssDir: File): Disk1Ledger {
            require(dssDir.isDirectory) { "DSS フォルダがありません: ${dssDir.path}" }
            val dns2Dir = File(dssDir, "DNS2")
            require(dns2Dir.isDirectory) { "DNS2 フォルダがありません: ${dns2Dir.path}" }
            val dbDir = File(dns2Dir, "DB")
            val docsDir = File(dns2Dir, "DOCS")
            val crnsFile = File(dssDir, "CRNS/CRNS.tin")

            val kojInfo = parseTinSections(File(dns2Dir, "KojInfo.tin"))
            val kojSet = parseTinSections(File(dns2Dir, "KojSet.tin"))
            val crns = if (crnsFile.isFile) parseTinSections(crnsFile) else emptyMap()

            fun ki(sec: String, key: String): String = kojInfo[sec]?.get(key).orEmpty()
            fun ks(sec: String, key: String): String = kojSet[sec]?.get(key).orEmpty()
            fun cr(sec: String, key: String): String = crns[sec]?.get(key).orEmpty()

            val corinsVerRaw = ks("CORINS", "CORINSVersion2").ifBlank { "6" }
            val corinsVer = if ('.' in corinsVerRaw) corinsVerRaw else "$corinsVerRaw.0"

            val constNameRaw = cr("CORINS DATA", "KojNam").ifBlank { ki("ConstData", "ConstName") }
            val project = ProjectInfo(
                mediaNumber = 1,
                mediaTotal = 1,
                constStandard = ks("BookInfo", "ConstStr").ifBlank { "土木200406-01" },
                drawStandard = ks("BookInfo", "DrawStr").ifBlank { "土木200406-01" },
                targetKsh = "001",
                orderYear = ki("ConstData", "OrderYear"),
                constNumber = ki("ConstData", "ConstNumber"),
                constName = normalizeBracketsAndDigits(constNameRaw),
                corinsVersion = corinsVer,
                constField = ki("ConstData", "ConstField").ifBlank { cr("CORINS DATA", "KojBun") },
                category = ki("ConstData", "Category").ifBlank { cr("CORINS DATA", "KojGyo") },
                workType = stripQuotedPrefix(ki("WorkItemInfo_1", "Kousyu")).ifBlank { cr("0", "KshNam") },
                method = stripQuotedPrefix(ki("WorkItemInfo_1", "Method")).ifBlank { cr("0", "KhoKat") },
                addressCode = stripQuotedPrefix(ki("AddressInfo_1", "AddrCode")),
                address = stripQuotedPrefix(ki("AddressInfo_1", "Address")),
                startDate = formatYyyymmdd(cr("CORINS DATA", "KokStD")),
                endDate = formatYyyymmdd(cr("CORINS DATA", "KokEdD")),
                contents = ki("ConstData", "Contents"),
                surveyCode = "01",
                lineRiverName = cr("CORINS DATA", "RsnSui"),
                westLongitude = ki("BoundlyCoordinate", "WestLongitude"),
                eastLongitude = ki("BoundlyCoordinate", "EastLongitude"),
                northLatitude = ki("BoundlyCoordinate", "NorthLatitude"),
                southLatitude = ki("BoundlyCoordinate", "SouthLatitude"),
                ownerName1 = ki("OwnerInfo", "OwnerName1"),
                ownerName2 = ki("OwnerInfo", "OwnerName2"),
                ownerName3 = ki("OwnerInfo", "OwnerName3"),
                ownerCode = ki("OwnerInfo", "OwnerCode"),
                contractorName = cr("CORINS DATA", "UkeNam"),
                contractorCode = ki("ConstructorInfo", "ContractorCode")
            )

            fun readTbl(name: String) = Dns2Db.readTable(File(dbDir, "$name.DAT"), File(dbDir, "$name.BLB"))
            val docsRows = readTbl("Docs")?.rows.orEmpty()
            val filesByDocId = readTbl("Files")?.rows.orEmpty().groupBy { it["DocID"] as? Int }
            val fileInfoById = readTbl("FileInfo")?.rows.orEmpty()
                .filter { it["InfoID"] != null }
                .associateBy { it["InfoID"] as Int }

            val drawSRows = readTbl("DrawS02")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }
            val drawSCtrl = readTbl("DrawS02_CtrlPts")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }
            val drawFRows = readTbl("DrawF02")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }
            val drawFCtrl = readTbl("DrawF02_CtrlPts")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }
            val planRows = readTbl("Plan02")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }
            val meetRows = readTbl("Meet02")?.rows.orEmpty().filter { it["InfoID"] != null }.associateBy { it["InfoID"] as Int }

            fun resolveDocFile(docId: Int): Pair<Map<String, Any?>?, Map<String, Any?>?> {
                val f = filesByDocId[docId]?.minByOrNull { (it["SortOrder"] as? Int) ?: Int.MAX_VALUE }
                val fiId = f?.get("InfoID") as? Int
                return f to fiId?.let { fileInfoById[it] }
            }

            fun str(m: Map<String, Any?>?, key: String): String =
                (m?.get(key) as? String)?.trim().orEmpty()

            val drawings = mutableListOf<DrawingEntry>()
            val drawingf = mutableListOf<DrawingEntry>()
            val plans = mutableListOf<PlanEntry>()
            val meets = mutableListOf<MeetEntry>()

            for (doc in docsRows.sortedBy { (it["InfoID"] as? Int) ?: Int.MAX_VALUE }) {
                val docId = doc["DocID"] as? Int ?: continue
                val docType = doc["DocType"] as? Int ?: continue
                val infoId = doc["InfoID"] as? Int ?: continue
                val (fileRow, fileInfoRow) = resolveDocFile(docId)
                val fileName = str(fileRow, "FileName")
                val srcPath = File(docsDir, fileName).path.replace('\\', '/')

                when (docType) {
                    2 -> {
                        val info = drawSRows[infoId] ?: continue
                        val ctrl = drawSCtrl[infoId]
                        drawings += DrawingEntry(
                            name = normalizeBracketsOnly(str(info, "Name")),
                            fileName = fileName,
                            sourcePath = srcPath,
                            maker = str(info, "Maker"),
                            softVersion = str(info, "SoftVersion"),
                            scale = str(info, "Scale"),
                            drawNumber = str(info, "DrawNumber").toIntOrNull()
                                ?: str(info, "DrawNumberF").toIntOrNull() ?: 1,
                            targetKsh = str(info, "TargetKsh").ifBlank { "001" },
                            surveyCode = str(info, "SurveyCode").ifBlank { "01" },
                            latitude = str(ctrl, "Latitude").ifBlank { project.northLatitude },
                            longitude = str(ctrl, "Longitude").ifBlank { project.westLongitude }
                        )
                    }
                    6 -> {
                        val info = drawFRows[infoId] ?: continue
                        val ctrl = drawFCtrl[infoId]
                        drawingf += DrawingEntry(
                            name = normalizeBracketsOnly(str(info, "Name")),
                            fileName = fileName,
                            sourcePath = srcPath,
                            maker = str(info, "Maker"),
                            softVersion = str(info, "SoftVersion"),
                            scale = str(info, "Scale"),
                            drawNumber = str(info, "DrawNumber").toIntOrNull()
                                ?: str(info, "DrawNumberF").toIntOrNull() ?: 1,
                            targetKsh = str(info, "TargetKsh").ifBlank { "001" },
                            surveyCode = str(info, "SurveyCode").ifBlank { "01" },
                            latitude = str(ctrl, "Latitude").ifBlank { project.northLatitude },
                            longitude = str(ctrl, "Longitude").ifBlank { project.westLongitude }
                        )
                    }
                    5 -> {
                        val info = planRows[infoId] ?: continue
                        val name = str(info, "Name")
                        val jpnName = str(fileInfoRow, "FileNameJPN").ifBlank { fileName }
                        plans += PlanEntry(
                            name = name,
                            sourcePath = srcPath,
                            originalJpnFileName = jpnName,
                            softVersion = str(fileInfoRow, "SoftVersion"),
                            contents = str(fileInfoRow, "Contents").ifBlank { name }
                        )
                    }
                    4 -> {
                        val info = meetRows[infoId] ?: continue
                        val name = str(info, "Name")
                        val jpnName = str(fileInfoRow, "FileNameJPN").ifBlank { fileName }
                        meets += MeetEntry(
                            reportKind = str(info, "Kind").ifBlank { "提出" },
                            name = name,
                            section = str(info, "Section").ifBlank { "施工管理" },
                            maker = str(info, "Maker").ifBlank { "請負者:現場代理人" },
                            present = str(info, "Present").ifBlank { "発注者" },
                            issueDate = str(info, "IssueDate"),
                            acceptDate = str(info, "AcceptDate"),
                            sourcePath = srcPath,
                            originalJpnFileName = jpnName,
                            softVersion = str(fileInfoRow, "SoftVersion"),
                            contents = str(fileInfoRow, "Contents").ifBlank { name }
                        )
                    }
                }
            }

            return Disk1Ledger(
                schemaVersion = 1,
                project = project,
                drawings = drawings,
                drawingf = drawingf,
                plans = plans,
                meets = meets
            )
        }

        internal fun decodeTinLines(file: File): List<String> {
            require(file.isFile) { ".tin ファイルがありません: ${file.path}" }
            val raw = file.readBytes()
            if (raw.size < 5) return emptyList()
            val count = ByteBuffer.wrap(raw, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            var pos = 5
            val lines = ArrayList<String>(count.coerceAtLeast(0))
            for (i in 0 until count) {
                if (pos + 4 > raw.size) break
                val len = ByteBuffer.wrap(raw, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                pos += 4
                if (len < 0 || pos + len > raw.size) break
                val dec = ByteArray(len)
                for (j in 0 until len) {
                    val b = raw[pos + j].toInt() and 0xFF
                    dec[j] = (((b shl 2) or (b ushr 6)) and 0xFF).toByte()
                }
                pos += len
                val end = dec.indexOf(0).let { if (it < 0) dec.size else it }
                lines += String(dec, 0, end, CP932)
            }
            return lines
        }

        internal fun parseTinSections(file: File): Map<String, Map<String, String>> {
            val result = linkedMapOf<String, MutableMap<String, String>>()
            var currentSection = ""
            for (rawLine in decodeTinLines(file)) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    currentSection = line.substring(1, line.length - 1)
                    result.getOrPut(currentSection) { linkedMapOf() }
                } else {
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        val k = line.substring(0, eq).trim()
                        val v = line.substring(eq + 1).trim()
                        result.getOrPut(currentSection) { linkedMapOf() }[k] = v
                    }
                }
            }
            return result
        }

        private fun stripQuotedPrefix(s: String): String {
            val m = Regex("""^\d+\s+"(.*)"$""").matchEntire(s.trim())
            return m?.groupValues?.get(1) ?: s.trim()
        }

        private fun formatYyyymmdd(s: String): String {
            val t = s.trim()
            return if (t.length == 8 && t.all { it.isDigit() }) {
                "${t.substring(0, 4)}-${t.substring(4, 6)}-${t.substring(6, 8)}"
            } else t
        }

        private fun normalizeBracketsOnly(s: String): String =
            s.replace('（', '(').replace('）', ')')

        private fun normalizeBracketsAndDigits(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s) {
                sb.append(
                    when (ch) {
                        '（' -> '('
                        '）' -> ')'
                        in '０'..'９' -> ('0' + (ch - '０'))
                        else -> ch
                    }
                )
            }
            return sb.toString()
        }
    }
}
