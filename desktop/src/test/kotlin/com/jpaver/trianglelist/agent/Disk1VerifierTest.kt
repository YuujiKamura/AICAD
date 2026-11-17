package com.jpaver.trianglelist.agent

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Disk1VerifierTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val cp932 = Charset.forName("MS932")

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class PhotoFixture(
        val serial: Int,
        val fileName: String,
        val jpgBytes: ByteArray,
        val category: String = "施工状況写真",
        val workType: String = "舗装工",
        val variety: String = "表層工",
        val detail: String = "アスファルト舗装工",
        val station: String = "No.1～No.2",
        val remarks: String = "舗設状況",
        val measurement: String = "-",
        val capturedAt: String = "2026:10:15 09:00:00"
    )

    private fun createPhotoDb(dbFile: File, rows: List<PhotoFixture>) {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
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
                        is_xml_export INTEGER DEFAULT 1
                    )
                    """.trimIndent()
                )
            }
            val sql = """
                INSERT INTO photos (file_name, src_path, category, work_type, variety, detail,
                                    station, remarks, measurement, captured_at, md5_hash, is_xml_export)
                VALUES (?, '', ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
            """.trimIndent()
            conn.prepareStatement(sql).use { ps ->
                for (r in rows) {
                    ps.setString(1, r.fileName)
                    ps.setString(2, r.category)
                    ps.setString(3, r.workType)
                    ps.setString(4, r.variety)
                    ps.setString(5, r.detail)
                    ps.setString(6, r.station)
                    ps.setString(7, r.remarks)
                    ps.setString(8, r.measurement)
                    ps.setString(9, r.capturedAt)
                    ps.setString(10, md5(r.jpgBytes))
                    ps.executeUpdate()
                }
            }
        }
    }

    private fun buildValidWorkspace(): Triple<File, File, File> {
        val root = tmp.newFolder("case")
        val disk1 = File(root, "Disk1").apply { mkdirs() }
        val dns2 = File(root, "DNS2").apply { mkdirs() }
        val docs = File(dns2, "DOCS").apply { mkdirs() }

        val jpg1 = "FAKEJPG-1".toByteArray()
        val jpg2 = "FAKEJPG-2".toByteArray()
        val dbRows = listOf(
            PhotoFixture(
                serial = 1,
                fileName = "IMG_001.JPG",
                jpgBytes = jpg1,
                station = "No.1\u301CNo.2", // U+301C in DB -> U+FF5E in XML
                remarks = "舗設状況\r\n全景",
                measurement = "-"
            ),
            PhotoFixture(
                serial = 2,
                fileName = "IMG_002.JPG",
                jpgBytes = jpg2,
                station = "No.3",
                remarks = "温度測定",
                measurement = "到着温度: 実測 165℃"
            )
        )
        val dbFile = File(root, "photo.db")
        createPhotoDb(dbFile, dbRows)

        File(disk1, "INDEX_C.XML").writeBytes(
            """
            <?xml version="1.0" encoding="Shift_JIS"?>
            <constdata DTD_version="03">
              <工事件名等><工事名称>テスト舗装工事(2工区)</工事名称></工事件名等>
            </constdata>
            """.trimIndent().toByteArray(cp932)
        )

        val picDir = File(disk1, "PHOTO/PIC").apply { mkdirs() }
        File(picDir, "P0000001.JPG").writeBytes(jpg1)
        File(picDir, "P0000002.JPG").writeBytes(jpg2)

        File(disk1, "PHOTO/PHOTO.XML").writeBytes(
            """
            <?xml version="1.0" encoding="Shift_JIS"?>
            <photodata DTD_version="04">
              <写真情報>
                <写真ファイル情報>
                  <シリアル番号>1</シリアル番号>
                  <写真ファイル名>P0000001.JPG</写真ファイル名>
                  <メディア番号>1</メディア番号>
                </写真ファイル情報>
                <撮影工種区分>
                  <写真区分>施工状況写真</写真区分>
                  <工種>舗装工</工種>
                  <種別>表層工</種別>
                  <細別>アスファルト舗装工</細別>
                  <写真タイトル>舗設状況　全景</写真タイトル>
                </撮影工種区分>
                <撮影情報>
                  <撮影箇所>No.1～No.2</撮影箇所>
                  <撮影年月日>2026-10-15</撮影年月日>
                </撮影情報>
              </写真情報>
              <写真情報>
                <写真ファイル情報>
                  <シリアル番号>2</シリアル番号>
                  <写真ファイル名>P0000002.JPG</写真ファイル名>
                  <メディア番号>1</メディア番号>
                </写真ファイル情報>
                <撮影工種区分>
                  <写真区分>施工状況写真</写真区分>
                  <工種>舗装工</工種>
                  <種別>表層工</種別>
                  <細別>アスファルト舗装工</細別>
                  <写真タイトル>温度測定</写真タイトル>
                </撮影工種区分>
                <撮影情報>
                  <撮影箇所>No.3</撮影箇所>
                  <撮影年月日>2026-10-15</撮影年月日>
                </撮影情報>
                <施工管理値>到着温度: 実測 165℃</施工管理値>
              </写真情報>
            </photodata>
            """.trimIndent().toByteArray(cp932)
        )

        val sfcBytes = "SFC-CONTENT-1".toByteArray()
        val drawingsDir = File(disk1, "DRAWINGS").apply { mkdirs() }
        File(drawingsDir, "C0PL0010.SFC").writeBytes(sfcBytes)
        File(docs, "C0PL0010.SFC").writeBytes(sfcBytes)
        File(drawingsDir, "DRAWINGS.XML").writeBytes(
            """
            <?xml version="1.0" encoding="Shift_JIS"?>
            <drawingdata DTD_version="03">
              <図面情報><図面ファイル名>C0PL0010.SFC</図面ファイル名></図面情報>
            </drawingdata>
            """.trimIndent().toByteArray(cp932)
        )

        return Triple(disk1, dbFile, dns2)
    }

    @Test
    fun `正常なDisk1はエラー0かつ注意0で合格する`() {
        val (disk1, dbFile, dns2) = buildValidWorkspace()
        val res = Disk1Verifier.verify(disk1, dbFile, dns2)
        assertTrue(res.ok, res.lines().joinToString("\n"))
        assertEquals(0, res.errors.size)
        assertEquals(0, res.warnings.size)
        assertEquals(2, res.photoCount)
        assertEquals(1, res.sfcCheckedCount)
    }

    @Test
    fun `5種類の異常と注意をそれぞれ検出する`() {
        val (disk1, dbFile, dns2) = buildValidWorkspace()

        // 1. PHOTO.XML の値違い (波ダッシュ化け '?') + 5. 文字形注意 (括弧抜け・前後空白・全半角数字混在)
        val photoXml = File(disk1, "PHOTO/PHOTO.XML")
        val origText = photoXml.readText(cp932)
        val mutatedPhotoXml = origText
            .replace("<撮影箇所>No.1～No.2</撮影箇所>", "<撮影箇所>No.1?No.2(黒板訂正</撮影箇所>")
            .replace("<写真タイトル>温度測定</写真タイトル>", "<写真タイトル> 温度測定2回目（１） </写真タイトル>")
        photoXml.writeBytes(mutatedPhotoXml.toByteArray(cp932))

        // 2. 写真ファイルの MD5 不一致
        File(disk1, "PHOTO/PIC/P0000002.JPG").writeBytes("CORRUPTED-JPG".toByteArray())

        // 3. 図面 SFC の MD5 不一致
        File(disk1, "DRAWINGS/C0PL0010.SFC").writeBytes("MODIFIED-SFC".toByteArray())

        // 4. 他 XML の不正 Shift_JIS バイト列
        File(disk1, "INDEX_C.XML").writeBytes(byteArrayOf(0x81.toByte(), 0x00.toByte()))

        val res = Disk1Verifier.verify(disk1, dbFile, dns2)
        assertFalse(res.ok)
        val errText = res.errors.joinToString("\n")
        val warnText = res.warnings.joinToString("\n")

        // 1: PHOTO.XML '?' 化け & タイトルの空白による不一致
        assertTrue(errText.contains("Shift_JIS文字化け"), errText)
        // 2: PIC MD5 不一致
        assertTrue(errText.contains("P0000002.JPG") && errText.contains("一致する MD5 がありません"), errText)
        // 3: 図面 SFC MD5 不一致
        assertTrue(errText.contains("DRAWINGS/C0PL0010.SFC") && errText.contains("MD5 不一致"), errText)
        // 4: INDEX_C.XML Shift_JIS デコードエラー
        assertTrue(errText.contains("INDEX_C.XML") && errText.contains("Shift_JIS(CP932)"), errText)

        // 5: 3種の注意
        assertTrue(warnText.contains("括弧・鉤括弧の対応"), warnText)
        assertTrue(warnText.contains("前後に空白"), warnText)
        assertTrue(warnText.contains("全角と半角の数字が混在"), warnText)
    }

    @Test
    fun `注意のみの場合は終了条件okがtrueになる`() {
        val (disk1, dbFile, dns2) = buildValidWorkspace()
        val indexFile = File(disk1, "INDEX_C.XML")
        val updated = indexFile.readText(cp932).replace("テスト舗装工事(2工区)", " テスト舗装工事(2工区（１） ")
        indexFile.writeBytes(updated.toByteArray(cp932))

        val res = Disk1Verifier.verify(disk1, dbFile, dns2)
        assertTrue(res.ok, res.lines().joinToString("\n"))
        assertEquals(0, res.errors.size)
        assertEquals(3, res.warnings.size)
    }
}
