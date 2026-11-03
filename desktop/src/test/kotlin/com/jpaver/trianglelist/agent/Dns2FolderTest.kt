package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.Dns2Review.State
import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 確定フォルダ方式: 確定フォルダに置いたものだけが DB に入る。
 * 組み立てた DNS2 は Dns2RegisterTest と同じ(名前の無い組み立てなのでフォルダの道筋は「(104)」の形)。
 */
class Dns2FolderTest {

    private val now = LocalDateTime.of(2026, 11, 4, 9, 0)
    private val thumb: (File) -> ByteArray = { ByteArray(300) { 9 } }

    private fun setup(): Pair<File, File> = Dns2RegisterTest().dns2() to Dns2TableTest.tmp()
    private fun folders(dns2: File) = Dns2Review.folders(File(dns2, "DB"))
    private fun dir(root: File, dns2: File, fld: Int) = Dns2Review.folderDir(root, folders(dns2).single { it.fldId == fld })
    private fun put(d: File, name: String, body: String = "%PDF-1.4 $name") = File(d, name).also { d.mkdirs(); it.writeText(body) }
    private fun xml(d: File, vararg draws: Triple<String, String, String>) = File(d, "DRAWINGF.XML").also {
        d.mkdirs()
        it.writeBytes(("<?xml version=\"1.0\" encoding=\"Shift_JIS\"?>\n<drawingdata>" + draws.joinToString("") { (f, n, s) ->
            "<図面情報><図面名>$n</図面名><図面ファイル名>$f</図面ファイル名><縮尺>$s</縮尺></図面情報>" } + "</drawingdata>").toByteArray(charset("MS932")))
    }
    private fun states(dns2: File, root: File) = Dns2Review.loadPlan(root, dns2).let { (p, b) -> Dns2Review.entries(dns2, p, b, null) }.associate { it.docsName to it.state }
    private fun snap(d: File) = d.walkTopDown().filter { it.isFile }.associate { it.relativeTo(d).path to it.readBytes().toList() }

    @Test
    fun `フォルダ名に使えない文字は全角にし 種類ごとに分ける`() {
        assertEquals("a／b：c＊d？e＂f＜g＞h｜i＼j", Dns2Review.dirName("a/b:c*d?e\"f<g>h|i\\j"))
        val root = File("R")
        assertEquals(File("R/3_打合せ簿/設計図書の照査確認資料"), Dns2Review.folderDir(root, Dns2Review.Folder(104, 4, "設計図書の照査確認資料")))
        assertEquals(File("R/2_施工計画書/施工計画書/主要資材"), Dns2Review.folderDir(root, Dns2Review.Folder(129, 5, "施工計画書 / 主要資材")))
        assertEquals(File("R/1_完成図/工事完成図"), Dns2Review.folderDir(root, Dns2Review.Folder(145, 6, "工事完成図")))
    }

    @Test
    fun `DRAWINGF_XML から図面名と縮尺を読む`() {
        val d = Dns2TableTest.tmp()
        try {
            xml(d, Triple("C0PL001Z.SFC", "実施平面図", "1/500"), Triple("c0pl004z.sfc", "実施舗装展開図", "1/250"))
            assertEquals(mapOf("C0PL001Z.SFC" to ("実施平面図" to "1/500"), "C0PL004Z.SFC" to ("実施舗装展開図" to "1/250")), Dns2Review.drawingInfo(File(d, "DRAWINGF.XML")))
            assertEquals(emptyMap(), Dns2Review.drawingInfo(File(d, "無い.XML")))
        } finally { d.deleteRecursively() }
    }

    /** 軸: 置き場所(DSS のフォルダ / DSS に無いフォルダ / 飛ばす名前 / _外した) × 種類(PDF / 図面 XML あり / 図面 XML なし) × DB(未登録 / 登録済み) */
    @Test
    fun `確定フォルダの中身と DB の突き合わせ`() {
        val (dns2, root) = setup()
        try {
            Dns2Review.makeFolderTree(root, folders(dns2))
            val d104 = dir(root, dns2, 104); val d145 = dir(root, dns2, 145)
            assertTrue(d104.isDirectory && d145.isDirectory && dir(root, dns2, 147).isDirectory, "DSS と同じ形のフォルダができる")
            // DB に登録済み: reg.pdf(置く) gone.pdf(置かない)
            Dns2Register.registerDoc(dns2, 104, put(root, "reg.pdf"), now = now); Dns2Register.registerDoc(dns2, 104, put(root, "gone.pdf"), now = now)
            File(root, "reg.pdf").copyTo(File(d104, "reg.pdf")); File(root, "reg.pdf").delete(); File(root, "gone.pdf").delete()
            File(dns2, "DOCS/C0PL001Z.SFC").writeText("sfc1"); put(d145, "C0PL001Z.SFC", "sfc1")   // 組み立ての手本の図面(登録済み)
            put(d104, "new.pdf")
            put(File(root, "どこでもない"), "stray.pdf")
            put(d104, "desktop.ini", "x"); put(d104, "~\$tmp.pdf"); put(File(root, "_外した/20261103"), "old.pdf")
            put(d145, "C0PL004Z.SFC", "sfc4"); put(d145, "C0PL005Z.SFC", "sfc5")
            xml(d145, Triple("C0PL001Z.SFC", "実施平面図", "1/500"), Triple("C0PL004Z.SFC", "実施舗装展開図", "1/500"))
            assertEquals(mapOf("reg.PDF" to State.SAME, "gone.PDF" to State.UNPLANNED, "new.PDF" to State.PENDING, "stray.PDF" to State.NO_FOLDER,
                "C0PL001Z.SFC" to State.RENAME, "C0PL004Z.SFC" to State.PENDING, "C0PL005Z.SFC" to State.NO_DRAWING_INFO), states(dns2, root))
        } finally { dns2.deleteRecursively(); root.deleteRecursively() }
    }

    @Test
    fun `反映すると 置いたものが入り 置いていないものが外れ 図面も DRAWINGF_XML の名前で入る`() {
        val (dns2, root) = setup()
        try {
            Dns2Review.makeFolderTree(root, folders(dns2))
            val d104 = dir(root, dns2, 104); val d145 = dir(root, dns2, 145); val d147 = dir(root, dns2, 147)
            put(d104, "照査報告書.pdf"); put(d147, "週報1012.pdf")
            put(d145, "C0PL004Z.SFC", "sfc4"); xml(d145, Triple("C0PL004Z.SFC", "実施舗装展開図", "1/500"))
            // 組み立ての C0PL001Z は確定フォルダに無い → 外れる。外れても、削除済みの行を手本に C0PL004Z を登録できる
            val lines = Dns2Review.apply(dns2, root, null, "G:", now, thumb)
            assertTrue(lines.any { it.startsWith("削除: 書類 1 ") }, lines.toString())
            assertEquals(mapOf("照査報告書.PDF" to State.SAME, "週報1012.PDF" to State.SAME, "C0PL004Z.SFC" to State.SAME), states(dns2, root))
            val db = File(dns2, "DB")
            val draw = Dns2Table.open(db, "DrawF02").rows().single { it.values["Name"] == "実施舗装展開図" }.values
            assertEquals(listOf("1/500", "004", "4", 1), listOf(draw["Scale"], draw["DrawNumberF"], draw["DrawNumber"], draw["DrawID"]))
            assertContentEquals("\r\n".toByteArray(), draw["ContractorExplanation"] as ByteArray, "削除済みの手本で空になった長い値は空行で埋める")
            val doc = Dns2Table.open(db, "Docs").rows().single { it.values["InfoID"] == draw["InfoID"] }.values
            assertEquals(listOf(145, 6), listOf(doc["FldID"], doc["DocType"]))
            assertContentEquals(thumb(File("x")), Dns2Table.open(db, "Thumb").rows().last().values["ThumbNail"] as ByteArray)
            assertEquals(listOf("揃っている(予定表 3 件)"), Dns2Review.apply(dns2, root, null, "G:", now, thumb))
            // 確定から外す → 反映で DB からも外れる。元のファイルは _外した に残る
            val moved = Dns2Review.folderRemove(root, File(d147, "週報1012.pdf"), now)
            assertTrue(moved.isFile && moved.path.contains("_外した"))
            assertEquals(State.UNPLANNED, states(dns2, root)["週報1012.PDF"])
            Dns2Review.apply(dns2, root, null, "G:", now, thumb)
            assertTrue(!File(dns2, "DOCS/週報1012.PDF").exists())
            assertEquals(null, states(dns2, root)["週報1012.PDF"])
        } finally { dns2.deleteRecursively(); root.deleteRecursively() }
    }

    @Test
    fun `移す 残す と 赤があれば何も書かない`() {
        val (dns2, root) = setup()
        try {
            Dns2Review.makeFolderTree(root, folders(dns2))
            val fs = folders(dns2)
            val d104 = dir(root, dns2, 104)
            File(dns2, "DOCS/C0PL001Z.SFC").writeText("sfc1")
            // DB にだけある図面を「残す」と、DOCS の実物が確定フォルダに写る
            val kept = Dns2Review.folderKeep(root, File(dns2, "DOCS/C0PL001Z.SFC"), fs.single { it.fldId == 145 })
            assertEquals("sfc1", kept.readText())
            assertFailsWith<Exception> { Dns2Review.folderKeep(root, File(dns2, "DOCS/C0PL001Z.SFC"), fs.single { it.fldId == 145 }) }
            // 移す
            val f = put(d104, "a.pdf")
            val m = Dns2Review.folderMove(root, f, fs.single { it.fldId == 113 })
            assertTrue(m.isFile && !f.exists())
            put(d104, "a.pdf"); assertFailsWith<Exception> { Dns2Review.folderMove(root, File(d104, "a.pdf"), fs.single { it.fldId == 113 }) }
            // 赤(DSS に無いフォルダ・図面名なし)があると反映は何も書かない
            File(d104, "a.pdf").delete()
            put(File(root, "どこでもない"), "stray.pdf")
            val before = snap(dns2)
            assertFailsWith<IllegalArgumentException> { Dns2Review.apply(dns2, root, null, "G:", now, thumb) }
            assertEquals(before, snap(dns2))
            File(root, "どこでもない/stray.pdf").delete()
            put(dir(root, dns2, 145), "C0PL005Z.SFC", "s5")
            assertFailsWith<IllegalArgumentException> { Dns2Review.apply(dns2, root, null, "G:", now, thumb) }
            assertEquals(before, snap(dns2))
            // 縮小画像を作る手段なしで図面は入れない
            xml(dir(root, dns2, 145), Triple("C0PL005Z.SFC", "区画線", "1/500"))
            assertFailsWith<IllegalStateException> { Dns2Review.apply(dns2, root, null, "G:", now, null) }
            assertEquals(before, snap(dns2))
        } finally { dns2.deleteRecursively(); root.deleteRecursively() }
    }

    @Test
    fun `仮登録と本登録の間の移動は場所を保ち 図面には DRAWINGF_XML を連れていく`() {
        val (dns2, root) = setup()
        try {
            val fs = folders(dns2)
            val prov = Dns2Review.provisional(root); val offi = Dns2Review.official(root)
            Dns2Review.makeFolderTree(prov, fs); Dns2Review.makeFolderTree(offi, fs)
            val p145 = Dns2Review.folderDir(prov, fs.single { it.fldId == 145 })
            val sfc = put(p145, "C0PL004Z.SFC", "s4"); xml(p145, Triple("C0PL004Z.SFC", "展開図", "1/500"))
            val moved = Dns2Review.moveBetween(prov, offi, sfc)
            assertEquals(File(Dns2Review.folderDir(offi, fs.single { it.fldId == 145 }), "C0PL004Z.SFC"), moved)
            assertTrue(!sfc.exists() && File(moved.parentFile, "DRAWINGF.XML").isFile, "図面名・縮尺の XML も本登録側に")
            assertEquals(State.PENDING, states(dns2, offi)["C0PL004Z.SFC"], "本登録に入れば同期対象(XML から図面名が読める)")
            val back = Dns2Review.moveBetween(offi, prov, moved)
            assertEquals(sfc, back)
            put(Dns2Review.folderDir(offi, fs.single { it.fldId == 145 }), "C0PL004Z.SFC", "別")
            assertFailsWith<Exception> { Dns2Review.moveBetween(prov, offi, back) }
            assertTrue(back.isFile, "移せない時は元のまま")
            // 仮登録の中身はデキスパートと比べない(一覧に出すだけ)
            assertEquals(listOf("1_完成図/(145)/C0PL004Z.SFC"), Dns2Review.provisionalItems(root, fs).map { it.path })
        } finally { dns2.deleteRecursively(); root.deleteRecursively() }
    }
}
