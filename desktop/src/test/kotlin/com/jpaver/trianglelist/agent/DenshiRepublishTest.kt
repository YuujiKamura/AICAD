package com.jpaver.trianglelist.agent

import java.io.File
import java.time.LocalDateTime
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 図面の作り直しと差し替え([DenshiRepublish])の各経路。
 *
 * 経路の軸(道具を差し替えて生成、全組): 検査 {合格, 不合格} × 忠実度 {OK, WARN, NG} × デキスパート {閉じている, 起動中} × dry-run {なし, あり} × fix-frame {なし, あり}
 * = 2 × 3 × 2 × 2 × 2 = 48 件。期待: 検査 NG → 「検査」で止まる / 忠実度 NG → 「忠実度」/ dry-run → 書かずに ok / 起動中 → 「デキスパート」/ それ以外 → 完了。
 * 止まった経路は本登録・DNS2 がバイト一致のまま、完了は本登録 = DOCS = 新 SFC(md5)・縮小画像が書き換わり・退避が元と一致。
 * 加えて: 登録の照合 3 種、差し替えの失敗で本登録を戻す、退避の間の起動、引数の読み方、記録するパス、プロセス名、実ファイル(横断図(1))。
 */
class DenshiRepublishTest {

    private val now = LocalDateTime.of(2026, 11, 14, 12, 0, 0)
    private val reg = Dns2RegisterTest()

    private class Env(val root: File, val dns2: File, val target: File, val tfv: File, val backup: File)

    private fun env(): Env {
        val root = Dns2TableTest.tmp()
        val dns2 = reg.dns2().let { d -> File(root, "DNS2").also { d.copyRecursively(it); d.deleteRecursively() } }
        File(dns2, "DOCS/C0PL001Z.SFC").writeText("ISO-10303-21;OLD\n")
        val target = File(root, "本登録/工事完成図/C0PL001Z.SFC").also { it.parentFile.mkdirs(); it.writeText("ISO-10303-21;OLD\n") }
        val tfv = File(root, "作成中/完成図面.tfv").also { it.parentFile.mkdirs(); it.writeBytes(byteArrayOf(1, 2, 3)) }
        return Env(root, dns2, target, tfv, File(root, "backup"))
    }

    private fun snapshot(dir: File) = dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readBytes().toList() }

    private class Calls { var convertFix: Boolean? = null; var fidelityFix: Boolean? = null; var convert = 0; var png = 0; var dex = 0 }

    private val thumb = ByteArray(321) { (it % 7).toByte() }

    private fun tools(c: Calls, checkOk: Boolean = true, fidelity: String = "OK", dexpert: (Int) -> Boolean = { false },
                      replace: ((File, Int, File, ByteArray, String, LocalDateTime) -> List<String>)? = null) = DenshiRepublish.Tools(
        convert = { _, out, f -> c.convert++; c.convertFix = f; out.writeText("ISO-10303-21;NEW fix=$f\n"); DenshiPipeline.Outcome(true, listOf("ok")) },
        check = { s -> DenshiPipeline.Outcome(checkOk, listOf("${s.name}: error=${if (checkOk) 0 else 1} warn=0") + (if (checkOk) emptyList() else listOf("[E1-LAYER] ERROR x"))) },
        fidelity = { _, _, f -> c.fidelityFix = f; fidelity to "期待=1 実=1" },
        png = { _, out -> c.png++; out.writeBytes(byteArrayOf(9)) },
        thumbnail = { thumb },
        dexpertRunning = { c.dex++; if (dexpert(c.dex)) listOf("DNSWin") else emptyList() },
        replace = replace ?: { d, id, s, t, src, n -> Dns2Register.replaceDrawing(d, id, s, t, src, n) },
        now = { now },
    )

    private fun opts(e: Env, fix: Boolean = false, dry: Boolean = false, doc: Int = 1, target: File = e.target) =
        DenshiRepublish.Options(e.tfv, target, e.dns2, doc, e.backup, fix, dry, sourcePath = "G:\\本登録\\C0PL001Z.SFC")

    @Test
    fun `経路 全組 検査 x 忠実度 x デキスパート x dry-run x fix-frame`() {
        var n = 0
        for (checkOk in listOf(true, false)) for (fid in listOf("OK", "WARN", "NG")) for (dex in listOf(false, true)) for (dry in listOf(false, true)) for (fix in listOf(false, true)) {
            val label = "check=$checkOk fid=$fid dex=$dex dry=$dry fix=$fix"
            val e = env(); val c = Calls()
            try {
                val dnsBefore = snapshot(e.dns2); val targetBefore = e.target.readBytes()
                val r = DenshiRepublish.run(opts(e, fix, dry), tools(c, checkOk, fid, { dex }))
                val expected = when {
                    !checkOk -> "検査"; fid == "NG" -> "忠実度"; dry -> "dry-run"; dex -> "デキスパート"; else -> "完了"
                }
                assertEquals(expected, r.stage, "$label ${r.lines}")
                assertEquals(expected == "完了" || expected == "dry-run", r.ok, label)
                assertEquals(fix, c.convertFix, "$label fix-frame は変換に渡る")
                if (checkOk) assertEquals(fix, c.fidelityFix, "$label fix-frame は忠実度に渡る")
                assertEquals(if (expected in setOf("dry-run", "デキスパート", "完了")) 1 else 0, c.png, "$label PNG")
                val backups = e.backup.walkTopDown().filter { it.isDirectory && it.name.startsWith("DNS2_") }.toList()
                if (expected == "完了") {
                    val m = DenshiRepublish.md5(e.target)
                    assertEquals("ISO-10303-21;NEW fix=$fix\n", e.target.readText(), label)
                    assertEquals(m, DenshiRepublish.md5(File(e.dns2, "DOCS/C0PL001Z.SFC")), label)
                    assertTrue(r.lines.any { it.startsWith("md5: 一致 $m") }, label)
                    val t = Dns2Table.open(File(e.dns2, "DB"), "Thumb").rows().single { it.values["ThumbID"] == 2 }.values["ThumbNail"] as ByteArray
                    assertContentEquals(thumb, t, label)
                    assertEquals("G:\\本登録\\C0PL001Z.SFC", Dns2Table.open(File(e.dns2, "DB"), "Files").rows().single { it.values["DocID"] == 1 }.values["SourceFileName"], label)
                    assertEquals(1, backups.size, label)
                    assertEquals(dnsBefore, snapshot(backups.single()), "$label 退避は書く前の DNS2 と一致")
                    val old = backups.single().parentFile.resolve("old")
                    assertContentEquals(targetBefore, File(old, "本登録_C0PL001Z.SFC").readBytes(), label)
                    assertEquals("ISO-10303-21;OLD\n", File(old, "DOCS_C0PL001Z.SFC").readText(), label)
                } else {
                    assertEquals(dnsBefore, snapshot(e.dns2), "$label DNS2 は書かない")
                    assertContentEquals(targetBefore, e.target.readBytes(), "$label 本登録は書かない")
                    assertTrue(backups.isEmpty(), "$label 退避もしない")
                }
                if (dry && dex && checkOk && fid != "NG") assertTrue(r.lines.any { it.startsWith("注意: デキスパートが起動中") }, label)
                if (expected == "検査") assertTrue(r.lines.last().contains("E1-LAYER"), label)
                n++
            } finally { e.root.deleteRecursively() }
        }
        assertEquals(48, n)
    }

    @Test
    fun `登録の照合で止まる時は 変換もせず何も書かない`() {
        val cases = listOf<Pair<String, (Env) -> DenshiRepublish.Options>>(
            "書類が無い" to { e -> opts(e, doc = 77) },
            "図面ではない" to { e -> opts(e, doc = 9) },
            "ファイル名が違う(取り違え)" to { e -> opts(e, target = File(e.target.parentFile, "C0PL004Z.SFC")) },
        )
        for ((label, o) in cases) {
            val e = env(); val c = Calls()
            try {
                val before = snapshot(e.root)
                val r = DenshiRepublish.run(o(e), tools(c))
                assertEquals("登録の照合", r.stage, "$label ${r.lines}")
                assertEquals(0, c.convert, label)
                assertEquals(before, snapshot(e.root), label)
            } finally { e.root.deleteRecursively() }
        }
    }

    @Test
    fun `DNS2 の差し替えが失敗したら 本登録を元に戻す`() {
        val e = env(); val c = Calls()
        try {
            val before = e.target.readBytes()
            val r = DenshiRepublish.run(opts(e), tools(c, replace = { _, _, _, _, _, _ -> error("書けない") }))
            assertEquals("DNS2 差し替え", r.stage)
            assertFalse(r.ok)
            assertContentEquals(before, e.target.readBytes())
            assertTrue(r.lines.last().contains("本登録は元に戻した"))
        } finally { e.root.deleteRecursively() }
    }

    @Test
    fun `退避の間にデキスパートが起動したら 書かずに止める`() {
        val e = env(); val c = Calls()
        try {
            val dnsBefore = snapshot(e.dns2); val before = e.target.readBytes()
            val r = DenshiRepublish.run(opts(e), tools(c, dexpert = { it >= 2 }))
            assertEquals("デキスパート", r.stage)
            assertEquals(dnsBefore, snapshot(e.dns2)); assertContentEquals(before, e.target.readBytes())
        } finally { e.root.deleteRecursively() }
    }

    @Test
    fun `引数の読み方 コマンドラインと CP`() {
        val o = DenshiRepublish.parseCli(listOf("a.tfv", "b/C0CS002Z.SFC", "--dns2", "D", "--doc", "61", "--backup", "K", "--fix-frame", "--dry-run", "--drive", "G:", "--snapshots", "S", "--accept-loss", "合意済み"))
        assertEquals(listOf("a.tfv", "C0CS002Z.SFC", "D", "61", "K", "true", "true", "G:", "S", "合意済み"),
            listOf(o.tfv.path, o.target.name, o.dns2.path, o.docId.toString(), o.backup.path, o.fixFrame.toString(), o.dryRun.toString(), o.drive, o.snapshots?.path, o.acceptLoss))
        val d = DenshiRepublish.parseCli(listOf("--doc", "62", "x.tfv", "y.sfc", "--dns2", "D", "--backup", "K"))
        assertEquals(listOf(false, false, 62, null, null), listOf(d.fixFrame, d.dryRun, d.docId, d.snapshots, d.acceptLoss))
        for (bad in listOf(listOf("a.tfv", "--dns2", "D", "--doc", "1", "--backup", "K"), listOf("a", "b", "--doc", "x", "--dns2", "D", "--backup", "K"),
                listOf("a", "b", "--dns2", "D", "--backup", "K"), listOf("a", "b", "--dns2", "D", "--doc", "1", "--backup", "K", "--force"), listOf("a", "b", "--dns2")))
            assertFailsWith<IllegalArgumentException>(bad.toString()) { DenshiRepublish.parseCli(bad) }

        val p = DenshiRepublish.parseCp("I:/a b/横断図 (1).tfv => I:/本 登録/C0CS002Z.SFC => I:/DSS017/DNS2 => 61 => C:/bk dir fixframe dryrun")
        assertEquals(listOf("I:/a b/横断図 (1).tfv", "I:/本 登録/C0CS002Z.SFC", "I:/DSS017/DNS2", "61", "C:/bk dir", "true", "true"),
            listOf(p.tfv.path.replace('\\', '/'), p.target.path.replace('\\', '/'), p.dns2.path.replace('\\', '/'), p.docId.toString(), p.backup.path.replace('\\', '/'), p.fixFrame.toString(), p.dryRun.toString()))
        val q = DenshiRepublish.parseCp("a.tfv => b.sfc => D => 3 => K dryrun")
        assertEquals(listOf(false, true), listOf(q.fixFrame, q.dryRun))
        assertFailsWith<IllegalArgumentException> { DenshiRepublish.parseCp("a.tfv => b.sfc => D => x => K") }
        assertFailsWith<IllegalArgumentException> { DenshiRepublish.parseCp("a.tfv => b.sfc => D") }
    }

    @Test
    fun `snapshots 劣化があれば変換前に止め accept-loss で通し 差し替え後に控えを保存する`() {
        val e = env()
        try {
            val snaps = File(e.root, "snapshots")
            val rect = listOf(10.0 to 10.0, 20.0 to 10.0, 20.0 to 20.0, 10.0 to 20.0)
            val goodTfv = DrawingSnapshotsTest.makeTfv(
                DrawingSnapshotsTest.Spec(polylines = listOf(13 to TfvTextRestyle.Polyline(rect, 0))),
            )
            val badTfv = DrawingSnapshotsTest.makeTfv(
                DrawingSnapshotsTest.Spec(polylines = listOf(13 to TfvTextRestyle.Polyline(rect, 1))),
            )

            // 1. 初回(控えなし)で本番差し替え → 完了後に "republish C0PL001Z.SFC" ラベルで控えが保存される
            e.tfv.writeBytes(goodTfv)
            val c1 = Calls()
            val r1 = DenshiRepublish.run(opts(e).copy(snapshots = snaps), tools(c1))
            assertEquals("完了", r1.stage, r1.lines.joinToString("\n"))
            assertTrue(r1.ok)
            val saved1 = DrawingSnapshots.list(snaps)
            assertEquals(1, saved1.size)
            assertEquals("republish C0PL001Z.SFC", saved1.single().label)

            // 2. 劣化した tfv (閉ポリライン 1->0) を --snapshots 付きで渡すと、変換前に「劣化検査」で止まり何も書かない
            e.tfv.writeBytes(badTfv)
            val dnsBefore = snapshot(e.dns2)
            val targetBefore = e.target.readBytes()
            val c2 = Calls()
            val r2 = DenshiRepublish.run(opts(e).copy(snapshots = snaps), tools(c2))
            assertEquals("劣化検査", r2.stage, r2.lines.joinToString("\n"))
            assertFalse(r2.ok)
            assertEquals(0, c2.convert, "変換すら走らない")
            assertEquals(dnsBefore, snapshot(e.dns2))
            assertContentEquals(targetBefore, e.target.readBytes())
            assertEquals(1, DrawingSnapshots.list(snaps).size, "止まった時は控えを増やさない")

            // 3. --snapshots 無しなら従来通りそのまま通る
            val c3 = Calls()
            val r3 = DenshiRepublish.run(opts(e, dry = true), tools(c3))
            assertEquals("dry-run", r3.stage)
            assertTrue(r3.ok)
            assertEquals(1, c3.convert)

            // 4. --accept-loss "<理由>" があれば結果行に理由を出して通し、本番差し替え後に新しい控えも保存する
            val c4 = Calls()
            val tLater = now.plusMinutes(5)
            val r4 = DenshiRepublish.run(
                opts(e).copy(snapshots = snaps, acceptLoss = "意図した開ポリライン化"),
                tools(c4).let {
                    DenshiRepublish.Tools(
                        convert = it.convert, check = it.check, fidelity = it.fidelity, png = it.png,
                        thumbnail = it.thumbnail, dexpertRunning = it.dexpertRunning, replace = it.replace,
                        now = { tLater },
                    )
                },
            )
            assertEquals("完了", r4.stage, r4.lines.joinToString("\n"))
            assertTrue(r4.ok)
            assertTrue(r4.lines.any { it.contains("劣化承認: 意図した開ポリライン化") }, r4.lines.joinToString("\n"))
            val saved4 = DrawingSnapshots.list(snaps)
            assertEquals(2, saved4.size)
            assertEquals("republish C0PL001Z.SFC", saved4.last().label)
        } finally {
            e.root.deleteRecursively()
        }
    }

    @Test
    fun `記録する取り込み元 明示 ドライブ差し替え 記録のドライブを引き継ぐ そのまま`() {
        val t = File("I:/マイドライブ/本登録/C0CS002Z.SFC").absoluteFile
        val base = DenshiRepublish.Options(File("a.tfv"), t, File("D"), 1, File("K"))
        assertEquals("X:\\y.SFC", DenshiRepublish.sourcePath(base.copy(sourcePath = "X:\\y.SFC"), "G:\\q"))
        assertEquals("G:\\マイドライブ\\本登録\\C0CS002Z.SFC", DenshiRepublish.sourcePath(base.copy(drive = "G:"), null))
        assertEquals("G:\\マイドライブ\\本登録\\C0CS002Z.SFC", DenshiRepublish.sourcePath(base, "G:\\マイドライブ\\本登録\\C0CS002Z.SFC"), "同じ道筋なら記録のドライブ名")
        assertEquals("I:\\マイドライブ\\本登録\\C0CS002Z.SFC", DenshiRepublish.sourcePath(base, "G:\\別\\C0CS002Z.SFC"), "道筋が違えばそのまま")
        assertEquals("I:\\マイドライブ\\本登録\\C0CS002Z.SFC", DenshiRepublish.sourcePath(base, null))
    }

    @Test
    fun `デキスパートのプロセス名`() {
        assertEquals(listOf("DNSWin", "DSSWin"), DexpertProcess.match(listOf("DNSWin.exe", "explorer.exe", "DSSWIN.EXE".let { "DSSWin.EXE" }, "java")))
        assertEquals(listOf("DNSLauncher"), DexpertProcess.match(listOf("dnslauncher.exe")).map { n -> DexpertProcess.NAMES.first { it.equals(n, true) } })
        assertTrue(DexpertProcess.match(listOf("DSSWinX.exe", "Civil.exe", "ANOTE_Run.exe")).isEmpty())
        // この PC で呼べる(結果は環境次第。例外にならないこと)
        DexpertProcess.running()
    }

    @Test
    fun `退避は丸ごと複製して一致を確かめ 同じ時刻でも別の場所に置く`() {
        val e = env()
        try {
            val a = Dns2Backup.copy(e.dns2, e.backup, now); val b = Dns2Backup.copy(e.dns2, e.backup, now)
            assertTrue(a != b)
            assertEquals(snapshot(e.dns2), snapshot(a)); assertEquals(snapshot(e.dns2), snapshot(b))
        } finally { e.root.deleteRecursively() }
    }

    /** 実ファイル: 案件の横断図(1) tfv から本物の道具で作り直し、組み立てた DNS2(書類 1)へ差し替える。tfv が無い環境では飛ばす */
    @Test
    fun `実ファイル 横断図(1) 本物の道具で 完了し 縮小画像は 200x200 の JPEG`() {
        val dir = File(System.getenv("AICAD_FIDELITY_DIR")
            ?: "I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中")
        val tfv = File(dir, "完成図面_横断図（1）.tfv")
        if (!tfv.isFile) { println("skip: $tfv が無い"); return }
        val e = env()
        try {
            val r = DenshiRepublish.run(DenshiRepublish.Options(tfv, e.target, e.dns2, 1, e.backup), DenshiRepublish.Tools(dexpertRunning = { emptyList() }, now = { now }))
            assertEquals("完了", r.stage, r.lines.joinToString("\n"))
            assertEquals(DenshiRepublish.md5(e.target), DenshiRepublish.md5(File(e.dns2, "DOCS/C0PL001Z.SFC")))
            val jpg = Dns2Table.open(File(e.dns2, "DB"), "Thumb").rows().single { it.values["ThumbID"] == 2 }.values["ThumbNail"] as ByteArray
            val img = ImageIO.read(jpg.inputStream())
            assertEquals(200 to 200, img.width to img.height)
            assertTrue(e.target.readText(charset("MS932")).startsWith("ISO-10303-21;"))
            val png = File(r.lines.single { it.startsWith("画像: ") }.removePrefix("画像: "))
            assertEquals(1800, ImageIO.read(png).width)
        } finally { e.root.deleteRecursively() }
    }
}
