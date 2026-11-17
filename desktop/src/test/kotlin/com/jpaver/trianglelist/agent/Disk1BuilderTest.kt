package com.jpaver.trianglelist.agent

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 作り物の小さな案件で Disk1Builder / Disk1Ledger の組み立て・文字種・件数組み合わせを固定する。
 */
class Disk1BuilderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val ms932 = Charset.forName("MS932")

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class PhotoSeed(
        val fileName: String,
        val jpgBytes: ByteArray,
        val category: String = "施工状況写真",
        val workType: String = "舗装工",
        val variety: String = "表層工",
        val detail: String = "アスファルト舗装工",
        val station: String = "No.1～No.2",
        val remarks: String = "舗設状況",
        val measurement: String = "-",
        val capturedAt: String = "2026:10:15 09:00:00",
        val serialNo: Int? = null,
        val deliveryOrder: Int? = null,
        val isXmlExport: Int = 1
    )

    private fun createPhotoDb(dbFile: File, srcDir: File, rows: List<PhotoSeed>, withDeliveryOrderCol: Boolean = true) {
        srcDir.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                val deliveryCol = if (withDeliveryOrderCol) "delivery_order INTEGER," else ""
                st.execute(
                    """
                    CREATE TABLE photos (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        file_name TEXT UNIQUE,
                        src_path TEXT,
                        category TEXT,
                        work_type TEXT,
                        variety TEXT,
                        detail TEXT,
                        station TEXT,
                        remarks TEXT,
                        measurement TEXT,
                        captured_at TEXT,
                        md5_hash TEXT,
                        serial_no INTEGER,
                        $deliveryCol
                        is_xml_export INTEGER DEFAULT 1
                    )
                    """.trimIndent()
                )
            }
            val sql = if (withDeliveryOrderCol) {
                """
                INSERT INTO photos (file_name, src_path, category, work_type, variety, detail,
                                    station, remarks, measurement, captured_at, md5_hash, serial_no, delivery_order, is_xml_export)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            } else {
                """
                INSERT INTO photos (file_name, src_path, category, work_type, variety, detail,
                                    station, remarks, measurement, captured_at, md5_hash, serial_no, is_xml_export)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            }
            conn.prepareStatement(sql).use { ps ->
                for (r in rows) {
                    val f = File(srcDir, r.fileName).apply { writeBytes(r.jpgBytes) }
                    ps.setString(1, r.fileName)
                    ps.setString(2, f.absolutePath)
                    ps.setString(3, r.category)
                    ps.setString(4, r.workType)
                    ps.setString(5, r.variety)
                    ps.setString(6, r.detail)
                    ps.setString(7, r.station)
                    ps.setString(8, r.remarks)
                    ps.setString(9, r.measurement)
                    ps.setString(10, r.capturedAt)
                    ps.setString(11, md5(r.jpgBytes))
                    if (r.serialNo != null) ps.setInt(12, r.serialNo) else ps.setNull(12, java.sql.Types.INTEGER)
                    if (withDeliveryOrderCol) {
                        if (r.deliveryOrder != null) ps.setInt(13, r.deliveryOrder) else ps.setNull(13, java.sql.Types.INTEGER)
                        ps.setInt(14, r.isXmlExport)
                    } else {
                        ps.setInt(13, r.isXmlExport)
                    }
                    ps.executeUpdate()
                }
            }
        }
    }

    private fun sampleProject() = Disk1Ledger.ProjectInfo(
        orderYear = "2026",
        constNumber = "123456789",
        constName = "テスト舗装補修工事(1工区)",
        constField = "道路",
        category = "舗装工事",
        workType = "アスファルト舗装工事",
        method = "アスファルト舗装工",
        addressCode = "43100",
        address = "サンプル市テスト町1丁目",
        startDate = "2026-10-01",
        endDate = "2026-11-30",
        contents = "道路修繕",
        lineRiverName = "テスト路線",
        westLongitude = "1304650",
        eastLongitude = "1304650",
        northLatitude = "0324844",
        southLatitude = "0324844",
        ownerName1 = "熊本県",
        ownerName2 = "熊本市",
        ownerName3 = "テスト課",
        ownerCode = "39504020",
        contractorName = "有限会社テスト建設",
        contractorCode = "43013913"
    )

    @Test
    fun `小さな案件で全6種XMLとDTDとバイナリを組み立てDisk1Verifierがエラー0で通る`() {
        val work = tmp.newFolder("work")
        val srcFiles = File(work, "src").apply { mkdirs() }
        val sfc1 = File(srcFiles, "C0PL0010.SFC").apply { writeBytes("SFC1\r\n".toByteArray()) }
        val sfc2 = File(srcFiles, "C0CS0020.SFC").apply { writeBytes("SFC2\r\n".toByteArray()) }
        val sfcF = File(srcFiles, "C0PL001Z.SFC").apply { writeBytes("SFCZ\r\n".toByteArray()) }
        val pdfPlan = File(srcFiles, "plan.pdf").apply { writeBytes("%PDF-1.4 plan".toByteArray()) }
        val pdfMeet = File(srcFiles, "meet.pdf").apply { writeBytes("%PDF-1.4 meet".toByteArray()) }

        val ledger = Disk1Ledger(
            project = sampleProject(),
            drawings = listOf(
                Disk1Ledger.DrawingEntry(
                    name = "平面図", fileName = "C0PL0010.SFC", sourcePath = sfc1.absolutePath,
                    maker = "テスト建設", softVersion = "AICAD", scale = "1/500", drawNumber = 1,
                    latitude = "0324844", longitude = "1304650"
                ),
                Disk1Ledger.DrawingEntry(
                    name = "横断図(1)", fileName = "C0CS0020.SFC", sourcePath = sfc2.absolutePath,
                    maker = "テスト建設", softVersion = "AICAD", scale = "1/100", drawNumber = 2,
                    latitude = "0324844", longitude = "1304650"
                )
            ),
            drawingf = listOf(
                Disk1Ledger.DrawingEntry(
                    name = "実施平面図", fileName = "C0PL001Z.SFC", sourcePath = sfcF.absolutePath,
                    maker = "テスト建設", softVersion = "AICAD", scale = "1/500", drawNumber = 1,
                    latitude = "0324844", longitude = "1304650"
                )
            ),
            plans = listOf(
                Disk1Ledger.PlanEntry(
                    name = "施工計画書", sourcePath = pdfPlan.absolutePath,
                    originalJpnFileName = "施工計画書.PDF", softVersion = "PDF-XChange"
                )
            ),
            meets = listOf(
                Disk1Ledger.MeetEntry(
                    name = "打合せ簿1", section = "施工管理", issueDate = "2026-10-20", acceptDate = "2026-10-20",
                    sourcePath = pdfMeet.absolutePath, originalJpnFileName = "打合せ簿1.PDF", softVersion = "PDF-XChange"
                )
            )
        )

        val ledgerJson = File(work, "ledger.json")
        Disk1Ledger.saveJson(ledger, ledgerJson)
        val reloaded = Disk1Ledger.loadJson(ledgerJson)
        assertEquals(ledger, reloaded)

        val photoDb = File(work, "photo.db")
        val jpg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val jpg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 4, 5, 6)
        val jpg3 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7, 8, 9)
        val jpgExcluded = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 10, 11, 12)
        createPhotoDb(
            photoDb,
            File(work, "photos"),
            listOf(
                PhotoSeed("A.JPG", jpg1, remarks = "1行目\r\n2行目", measurement = "-", serialNo = 1, deliveryOrder = 1),
                PhotoSeed("B.JPG", jpg2, station = "No.10～No.12", measurement = "185℃", serialNo = 2, deliveryOrder = 2),
                PhotoSeed("C.JPG", jpg3, remarks = "A & B <test>", workType = "", variety = "", detail = "", serialNo = 3, deliveryOrder = 3),
                PhotoSeed("EXCL.JPG", jpgExcluded, isXmlExport = 0)
            )
        )

        val outDir = File(work, "Disk1")
        val summary = Disk1Builder.build(reloaded, photoDb, outDir)
        assertEquals(3, summary.photoCount)
        assertEquals(2, summary.drawingsCount)
        assertEquals(1, summary.drawingfCount)
        assertEquals(1, summary.planCount)
        assertEquals(1, summary.meetCount)

        // DTD の UTF-16LE BOM 確認
        for (dtd in listOf("INDE_C03.DTD", "DRAWINGS/DRAW03.DTD", "DRAWINGF/DRAW03.DTD", "PLAN/PLAN03.DTD", "MEET/MEET03.DTD", "PHOTO/PHOTO04.DTD")) {
            val b = File(outDir, dtd).readBytes()
            assertEquals(0xFF.toByte(), b[0], dtd)
            assertEquals(0xFE.toByte(), b[1], dtd)
        }

        // XML の CRLF とエスケープと改行変換確認
        val photoXml = File(outDir, "PHOTO/PHOTO.XML").readBytes().toString(ms932)
        assertTrue("\r\n" in photoXml)
        assertTrue("<写真タイトル>1行目　2行目</写真タイトル>" in photoXml)
        assertTrue("<写真タイトル>A &amp; B &lt;test&gt;</写真タイトル>" in photoXml)
        assertTrue("<施工管理値>185℃</施工管理値>" in photoXml)
        assertFalse("<施工管理値>-</施工管理値>" in photoXml)
        assertFalse("工種区分予備" in photoXml)

        // コピーファイルの MD5 一致確認
        assertEquals(md5(sfc1.readBytes()), md5(File(outDir, "DRAWINGS/C0PL0010.SFC").readBytes()))
        assertEquals(md5(pdfPlan.readBytes()), md5(File(outDir, "PLAN/ORG/PLA01_01.PDF").readBytes()))
        assertEquals(md5(pdfMeet.readBytes()), md5(File(outDir, "MEET/ORG/M0001_01.PDF").readBytes()))
        assertEquals(md5(jpg1), md5(File(outDir, "PHOTO/PIC/P0000001.JPG").readBytes()))
        assertFalse(File(outDir, "PHOTO/PIC/P0000004.JPG").exists())

        // Disk1Verifier でエラー 0 を確認 (DNS2 なし)
        val verifyRes = Disk1Verifier.verify(outDir, photoDb, null)
        assertTrue(verifyRes.ok, verifyRes.lines().joinToString("\n"))
        assertEquals(0, verifyRes.errors.size)
        assertEquals(3, verifyRes.photoCount)
    }

    @Test
    fun `書類と完成図が0件の組み合わせでは該当フォルダとINDEX_Cタグを出さない`() {
        val work = tmp.newFolder("work_min")
        val sfc = File(work, "C0PL0010.SFC").apply { writeBytes("SFC".toByteArray()) }
        val ledger = Disk1Ledger(
            project = sampleProject(),
            drawings = listOf(
                Disk1Ledger.DrawingEntry(
                    name = "平面図", fileName = "C0PL0010.SFC", sourcePath = sfc.absolutePath,
                    maker = "テスト建設", softVersion = "AICAD", scale = "1/500", drawNumber = 1,
                    latitude = "0324844", longitude = "1304650"
                )
            )
        )
        val photoDb = File(work, "photo.db")
        createPhotoDb(
            photoDb,
            File(work, "photos"),
            listOf(PhotoSeed("A.JPG", byteArrayOf(1, 2, 3), deliveryOrder = 1))
        )

        val outDir = File(work, "Disk1")
        Disk1Builder.build(ledger, photoDb, outDir)

        assertFalse(File(outDir, "DRAWINGF").exists())
        assertFalse(File(outDir, "PLAN").exists())
        assertFalse(File(outDir, "MEET").exists())
        val indexXml = File(outDir, "INDEX_C.XML").readBytes().toString(ms932)
        assertFalse("PLAN" in indexXml)
        assertFalse("MEET" in indexXml)
        assertFalse("DRAWINGF" in indexXml)
        assertTrue(Disk1Verifier.verify(outDir, photoDb, null).ok)
    }

    @Test
    fun `Shift_JISで書けない文字が来たら勝手に置き換えずに場所を示して止まる`() {
        val work = tmp.newFolder("work_badchar")
        val ledger = Disk1Ledger(project = sampleProject())
        val photoDb = File(work, "photo.db")
        // U+301C (波ダッシュ) は MS932 では書けない
        createPhotoDb(
            photoDb,
            File(work, "photos"),
            listOf(PhotoSeed("BAD.JPG", byteArrayOf(1, 2, 3), station = "No.1\u301CNo.2", deliveryOrder = 1))
        )
        val ex = assertFailsWith<IllegalArgumentException> {
            Disk1Builder.build(ledger, photoDb, File(work, "Disk1"))
        }
        assertTrue("P0000001.JPG" in ex.message.orEmpty(), ex.message)
        assertTrue("撮影箇所" in ex.message.orEmpty(), ex.message)
        assertTrue("U+301C" in ex.message.orEmpty(), ex.message)
    }

    @Test
    fun `delivery_orderが無いまたは空のときは止まりprovisionalOrder指定時のみ仮の順で組める`() {
        val work = tmp.newFolder("work_order")
        val ledger = Disk1Ledger(project = sampleProject())
        val dbNoCol = File(work, "no_col.db")
        createPhotoDb(
            dbNoCol,
            File(work, "photos1"),
            listOf(PhotoSeed("A.JPG", byteArrayOf(1, 2, 3), serialNo = 1)),
            withDeliveryOrderCol = false
        )
        val exNoCol = assertFailsWith<IllegalArgumentException> {
            Disk1Builder.build(ledger, dbNoCol, File(work, "out1"))
        }
        assertTrue("delivery_order" in exNoCol.message.orEmpty(), exNoCol.message)

        val dbPartial = File(work, "partial.db")
        createPhotoDb(
            dbPartial,
            File(work, "photos2"),
            listOf(
                PhotoSeed("A.JPG", byteArrayOf(1, 2, 3), serialNo = 1, deliveryOrder = 1),
                PhotoSeed("B.JPG", byteArrayOf(4, 5, 6), serialNo = 2, deliveryOrder = null)
            ),
            withDeliveryOrderCol = true
        )
        val exPartial = assertFailsWith<IllegalArgumentException> {
            Disk1Builder.build(ledger, dbPartial, File(work, "out2"))
        }
        assertTrue("1/2 件" in exPartial.message.orEmpty(), exPartial.message)

        val summary = Disk1Builder.build(ledger, dbPartial, File(work, "out3"), provisionalOrder = true)
        assertTrue("仮の順" in summary.oneLine(), summary.oneLine())
    }

    @Test
    fun `台帳のsoftVersionが空のときは補完せず必須エラーで止まる`() {
        val work = tmp.newFolder("work_nosoft")
        val sfc = File(work, "C0PL0010.SFC").apply { writeBytes("SFC".toByteArray()) }
        val ledger = Disk1Ledger(
            project = sampleProject(),
            drawings = listOf(
                Disk1Ledger.DrawingEntry(
                    name = "平面図", fileName = "C0PL0010.SFC", sourcePath = sfc.absolutePath,
                    maker = "テスト建設", softVersion = "", scale = "1/500", drawNumber = 1,
                    latitude = "0324844", longitude = "1304650"
                )
            )
        )
        val photoDb = File(work, "photo.db")
        createPhotoDb(
            photoDb,
            File(work, "photos"),
            listOf(PhotoSeed("A.JPG", byteArrayOf(1, 2, 3), deliveryOrder = 1))
        )
        val ex = assertFailsWith<IllegalArgumentException> {
            Disk1Builder.build(ledger, photoDb, File(work, "Disk1"))
        }
        assertTrue("図面ファイル作成ソフトウェア名" in ex.message.orEmpty(), ex.message)
        assertTrue("必須項目が空" in ex.message.orEmpty(), ex.message)
    }
}
