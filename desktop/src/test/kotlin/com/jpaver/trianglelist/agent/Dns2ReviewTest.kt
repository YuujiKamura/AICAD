package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.agent.Dns2Review.State
import java.io.File
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 登録台帳: 予定表と DB の突き合わせの状態、予定表どおりの登録(apply)を固定する。
 * 組み立てた DNS2 は Dns2RegisterTest と同じ(フォルダ 104/113 打合せ簿、123 施工計画書、147 週報、145 完成図。名前の無い組み立てなので道筋は「(104)」の形)。
 */
class Dns2ReviewTest {

    private val now = LocalDateTime.of(2026, 11, 3, 18, 0, 0)

    private fun setup(): Triple<File, File, File> {
        val dns2 = Dns2RegisterTest().dns2()
        val proj = Dns2TableTest.tmp()
        return Triple(dns2, proj, File(proj, "予定.tsv"))
    }

    private fun pdf(proj: File, rel: String, body: String = "a") = File(proj, rel).also { it.parentFile.mkdirs(); it.writeText("%PDF-1.4 $body") }

    /** 予定の行を全部「確定」にして書く(確定は未来の日時: 元ファイルの更新が確定より前になる) */
    private val FUTURE = "確定 2099-01-01 00:00"
    private fun confirmAll(text: String) = text.split("\n").joinToString("\n") { l ->
        val c = l.split('\t')
        when { l.isBlank() || l.trimStart().startsWith("#") -> l; c.size == 2 -> "$l\t\t$FUTURE"; c.size == 3 -> "$l\t$FUTURE"; else -> l }
    }
    private fun File.writeConfirmed(t: String) = writeText(confirmAll(t))
    private fun File.appendConfirmed(t: String) = appendText(confirmAll(t))

    private fun states(dns2: File, plan: File?, proj: File, drive: String? = null) =
        Dns2Review.entries(dns2, plan?.let { Dns2Review.parsePlan(it.readText()) }, proj, drive).associate { it.docsName to it.state }

    /** 軸: 操作(名前・名前を空に・フォルダ・外す) × 行(名前あり・なし) × 改行(LF・CRLF)。行番号が変わらず、他の行が変わらず、読み直すと期待どおり */
    @Test
    fun `画面からの予定表の書き換え`() {
        val T = "\t"
        for (nl in listOf("\n", "\r\n")) for (target in listOf(2, 3)) {
            val text = listOf("# 見出し", "(104)${T}a.pdf${T}名前A", "(113)${T}b.pdf", "(147)${T}c.pdf").joinToString(nl) + nl
            val before = Dns2Review.parsePlan(text)
            val item = before.single { it.line == target }
            val ops: List<Pair<String, (String) -> String>> = listOf(
                "名前" to { s -> Dns2Review.planSetName(s, target, "新しい名前") },
                "名前を空に" to { s -> Dns2Review.planSetName(s, target, null) },
                "フォルダ" to { s -> Dns2Review.planSetFolder(s, target, "施工計画書 / その他") },
                "外す" to { s -> Dns2Review.planRemove(s, target, "確定版でない") })
            for ((label, op) in ops) {
                val out = op(text)
                val l = "$label 行$target ${if (nl.length == 2) "CRLF" else "LF"}"
                assertEquals(text.split("\n").size, out.split("\n").size, "$l 行数は変わらない")
                val after = Dns2Review.parsePlan(out)
                assertEquals(before.filter { it.line != target }, after.filter { it.line != target }, "$l 他の行はそのまま")
                val got = after.singleOrNull { it.line == target }
                when (label) {
                    "名前" -> assertEquals(item.copy(name = "新しい名前"), got, l)
                    "名前を空に" -> assertEquals(item.copy(name = null), got, l)
                    "フォルダ" -> assertEquals(item.copy(folder = "施工計画書 / その他"), got, l)
                    "外す" -> { assertNull(got, l); assertTrue(out.split("\n")[target - 1].startsWith("# 外す: 確定版でない"), l) }
                }
                if (nl.length == 2) assertTrue(out.split("\n").dropLast(1).all { it.endsWith("\r") }, "$l CRLF を保つ")
            }
        }
        assertFailsWith<Exception> { Dns2Review.planSetName("# 見出し\n", 1, "x") }
        assertFailsWith<Exception> { Dns2Review.planSetName("(104)\ta.pdf\n", 5, "x") }
        val added = Dns2Review.planAdd("(104)\ta.pdf", "(147)", "週報/c.pdf", "週報")
        assertEquals(listOf(Dns2Review.PlanItem(1, "(104)", "a.pdf", null), Dns2Review.PlanItem(2, "(147)", "週報/c.pdf", "週報")), Dns2Review.parsePlan(added))
        val base = Dns2TableTest.tmp()
        try {
            assertEquals("x/y.pdf", Dns2Review.planPath(base, File(base, "x/y.pdf")))
            assertTrue(Dns2Review.planPath(File(base, "sub"), File(base, "y.pdf")).endsWith("/y.pdf") && Dns2Review.planPath(File(base, "sub"), File(base, "y.pdf")).length > 6, "外なら絶対パス")
        } finally { base.deleteRecursively() }
    }

    /** 軸: 確定(なし / 確定・元はその前 / 確定・その後に元を直した) × 登録(なし / あり・中身同じ / あり・中身違う) */
    @Test
    fun `確定していないものは登録せず 確定後に直された元は止める`() {
        val conf = LocalDateTime.of(2026, 11, 3, 12, 0)
        val zone = java.time.ZoneId.systemDefault()
        fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()
        val confirms = listOf("なし" to null, "前" to conf.plusMinutes(-30), "後" to conf.plusMinutes(30))  // 元ファイルの更新日時
        val regs = listOf("なし", "同じ", "違う")
        val expected = mapOf(
            ("なし" to "なし") to State.DRAFT, ("なし" to "同じ") to State.DRAFT_REGISTERED, ("なし" to "違う") to State.DRAFT_REGISTERED,
            ("前" to "なし") to State.PENDING, ("前" to "同じ") to State.SAME, ("前" to "違う") to State.CHANGED,
            ("後" to "なし") to State.EDITED_AFTER_CONFIRM, ("後" to "同じ") to State.SAME, ("後" to "違う") to State.EDITED_AFTER_CONFIRM)
        for ((cl, mtime) in confirms) for (rg in regs) {
            val (dns2, proj, plan) = setup()
            try {
                val f = pdf(proj, "x.pdf")
                if (rg != "なし") Dns2Register.registerDoc(dns2, 104, f, now = now)
                if (rg == "違う") f.writeText("%PDF-1.4 直した")
                f.setLastModified(ms(mtime ?: conf))
                val confCol = if (cl == "なし") "" else "\t\t確定 2026-11-03 12:00"
                plan.writeText("(104)\tx.pdf$confCol\n")
                val got = Dns2Review.entries(dns2, Dns2Review.parsePlan(plan.readText()), proj, null).single { it.docsName == "x.PDF" }.state
                assertEquals(expected.getValue(cl to rg), got, "確定$cl 登録$rg")
                // 反映: 赤は止まる、作業中の登録は外れる、作業中の未登録は入らない
                val before = snap(dns2)
                if (got.kind == Dns2Review.Kind.ERROR) { assertFailsWith<Exception> { Dns2Review.apply(dns2, plan, null, "G:", now) }; assertEquals(before, snap(dns2)) }
                else if (cl == "なし") {
                    plan.appendText("(145)\tC0PL001Z.SFC\t\t確定 2026-11-03 12:00\n"); File(dns2, "DOCS/C0PL001Z.SFC").writeText("s"); File(proj, "C0PL001Z.SFC").writeText("s")
                    File(proj, "C0PL001Z.SFC").setLastModified(ms(conf.minusHours(1)))
                    Dns2Review.apply(dns2, plan, null, "G:", now)
                    assertTrue(Dns2Table.open(File(dns2, "DB"), "Files").rows().none { it.values["FileName"] == "x.PDF" }, "確定$cl 登録$rg: 作業中は DB に無い")
                    assertTrue(!File(dns2, "DOCS/x.PDF").exists())
                }
            } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
        }
    }

    @Test
    fun `確定と作業中に戻すは 予定表の 4 つ目の欄を書き換える`() {
        val at = LocalDateTime.of(2026, 11, 4, 9, 5)
        for (src in listOf("(104)\ta.pdf", "(104)\ta.pdf\t名前", "(104)\ta.pdf\t\t確定 2026-11-01 08:00", "(104)\ta.pdf\t名前\t確定 2026-11-01 08:00")) {
            val name = Dns2Review.parsePlan(src).single().name
            val c = Dns2Review.planConfirm(src, 1, at)
            assertEquals(Dns2Review.PlanItem(1, "(104)", "a.pdf", name, at), Dns2Review.parsePlan(c).single(), src)
            val u = Dns2Review.planUnconfirm(c, 1)
            assertEquals(Dns2Review.PlanItem(1, "(104)", "a.pdf", name, null), Dns2Review.parsePlan(u).single(), src)
            assertEquals(Dns2Review.PlanItem(1, "(104)", "a.pdf", "別", at), Dns2Review.parsePlan(Dns2Review.planSetName(c, 1, "別")).single(), "$src 名前を変えても確定は残る")
            assertEquals(at, Dns2Review.parsePlan(Dns2Review.planSetFolder(c, 1, "(113)")).single().confirmed, "$src フォルダを変えても確定は残る")
        }
        assertFailsWith<IllegalArgumentException> { Dns2Review.parsePlan("(104)\ta.pdf\t\t確定 きのう\n") }
    }

    @Test
    fun `バックアップは中身が一致するのを確かめ 同じ名前の先があれば止める`() {
        val (dns2, proj, _) = setup()
        try {
            val dest = Dns2Review.backup(dns2, File(proj, "bk"), now)
            assertEquals(snap(dns2), snap(dest))
            assertFailsWith<Exception> { Dns2Review.backup(dns2, File(proj, "bk"), now) }
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    @Test
    fun `予定表の読み方`() {
        val p = Dns2Review.parsePlan("# 見出し\n\n(104)\ta/b.pdf\n(123)\tc.pdf\t施工計画書  # 後ろの注記\n")
        assertEquals(listOf(Dns2Review.PlanItem(3, "(104)", "a/b.pdf", null), Dns2Review.PlanItem(4, "(123)", "c.pdf", "施工計画書")), p)
        assertFailsWith<Exception> { Dns2Review.parsePlan("(104) a.pdf\n") }
        assertFailsWith<Exception> { Dns2Review.parsePlan("\tc.pdf\n") }
    }

    @Test
    fun `フォルダは道筋か 1 つに決まる最後の名前で特定する`() {
        val fs = listOf(Dns2Review.Folder(1, 5, "施工計画書"), Dns2Review.Folder(2, 5, "施工計画書 / その他"), Dns2Review.Folder(3, 4, "打合せ / その他"),
            Dns2Review.Folder(4, 5, "施工計画書 / 主要資材"))
        assertEquals(2, Dns2Review.resolveFolder(fs, "施工計画書/その他")?.fldId, "道筋(区切りの空白は問わない)")
        assertEquals(4, Dns2Review.resolveFolder(fs, "主要資材")?.fldId, "最後の名前")
        assertEquals(1, Dns2Review.resolveFolder(fs, "施工計画書")?.fldId)
        assertNull(Dns2Review.resolveFolder(fs, "その他"), "2 つあるので決めない")
        assertNull(Dns2Review.resolveFolder(fs, "無い"))
    }

    /** 予定表あり: 予定の有無 × 登録の有無 × 元ファイル(同じ/変わった/無い) × フォルダ(合う/違う/無い) の、意味のある組み合わせ全部 */
    @Test
    fun `予定表と DB の突き合わせの状態`() {
        val (dns2, proj, plan) = setup()
        try {
            // 先に登録しておくもの: same(そのまま) changed(後で元を書き換え) gone(後で元を消す) moved(予定表では別フォルダ) extra(予定表に載せない)
            for (n in listOf("same", "changed", "gone", "moved", "extra", "renamed")) Dns2Register.registerDoc(dns2, 104, pdf(proj, "r/$n.pdf"), now = now)
            File(proj, "r/changed.pdf").writeText("%PDF-1.4 書き換えた")
            File(proj, "r/gone.pdf").delete()
            pdf(proj, "n/pending.pdf"); pdf(proj, "n/dup.pdf"); pdf(proj, "m/dup.pdf"); pdf(proj, "n/nofolder.pdf")
            plan.writeConfirmed(listOf("(104)\tr/same.pdf", "(104)\tr/renamed.pdf\t新しい名前", "(104)\tr/changed.pdf", "(104)\tr/gone.pdf", "(113)\tr/moved.pdf",
                "(123)\tn/pending.pdf", "(104)\tn/missing.pdf", "無いフォルダ\tn/nofolder.pdf", "(104)\tn/dup.pdf", "(147)\tm/dup.pdf").joinToString("\n"))
            assertEquals(mapOf("same.PDF" to State.SAME, "renamed.PDF" to State.RENAME, "changed.PDF" to State.CHANGED, "gone.PDF" to State.SOURCE_GONE, "moved.PDF" to State.WRONG_FOLDER,
                "pending.PDF" to State.PENDING, "missing.PDF" to State.NO_FILE, "nofolder.PDF" to State.NO_FOLDER, "dup.PDF" to State.DUPLICATE,
                "extra.PDF" to State.UNPLANNED, "C0PL001Z.SFC" to State.UNPLANNED), states(dns2, plan, proj))
            val pend = Dns2Review.entries(dns2, Dns2Review.parsePlan(plan.readText()), proj, null).single { it.state == State.PENDING }
            assertEquals(listOf(123, 5, "pending", 6), listOf(pend.fldId, pend.docType, pend.name, pend.planLine))
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    /** 予定表なし: 登録だけを、記録された取り込み元(ドライブを読み替え)と比べる */
    @Test
    fun `予定表なしでは 登録を取り込み元と比べる`() {
        val (dns2, proj, _) = setup()
        try {
            val drive = proj.absolutePath.substring(0, 2) // このPCのドライブ(テストでは同じ)
            for (n in listOf("same", "changed", "gone")) {
                val f = pdf(proj, "$n.pdf")
                Dns2Register.registerDoc(dns2, 104, f, sourcePath = "G:" + f.absolutePath.substring(2), now = now)
            }
            File(proj, "changed.pdf").writeText("%PDF-1.4 書き換えた"); File(proj, "gone.pdf").delete()
            val s = states(dns2, null, proj, drive)
            assertEquals(listOf(State.SAME, State.CHANGED, State.SOURCE_GONE), listOf("same.PDF", "changed.PDF", "gone.PDF").map { s[it] })
            assertEquals(State.SOURCE_GONE, s["C0PL001Z.SFC"], "組み立ての G:\\x は無い")
            assertEquals(State.SOURCE_GONE, states(dns2, null, proj, null)["same.PDF"], "読み替えないと G: は無い")
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    private fun snap(dns2: File) = dns2.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dns2).path to it.readBytes().toList() }

    @Test
    fun `apply は食い違い(赤)が 1 件でもあれば何も書かない`() {
        val (dns2, proj, plan) = setup()
        try {
            pdf(proj, "a.pdf"); File(dns2, "DOCS/C0PL001Z.SFC").writeText("sfc"); File(proj, "C0PL001Z.SFC").writeText("sfc")
            val before = snap(dns2)
            val T = "\t"; val N = "\n"
            for ((label, text) in listOf(
                "ファイルが無い" to "(145)${T}C0PL001Z.SFC$N(104)${T}a.pdf$N(104)${T}none.pdf$N",
                "フォルダが無い" to "(145)${T}C0PL001Z.SFC${N}無い${T}a.pdf$N",
                "重なり" to "(145)${T}C0PL001Z.SFC$N(104)${T}a.pdf$N(147)${T}a.pdf$N",
                "未登録の図面" to "(145)${T}C0PL001Z.SFC$N(145)${T}C0PL004Z.SFC$N")) {
                if (label == "未登録の図面") File(proj, "C0PL004Z.SFC").writeText("sfc4")
                plan.writeConfirmed(text)
                assertFailsWith<Exception>(label) { Dns2Review.apply(dns2, plan, null, "G:", now) }
                assertEquals(before, snap(dns2), label)
            }
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    /** 反映で直る黄の状態(登録・名前・差し替え・移動・削除)を全部まとめて 1 回で揃え、2 回目は何もしない */
    @Test
    fun `apply は予定表どおりに 登録 名前 差し替え 移動 削除 をして揃える`() {
        val (dns2, proj, plan) = setup()
        try {
            val db = File(dns2, "DB")
            File(dns2, "DOCS/C0PL001Z.SFC").writeText("sfc"); File(proj, "C0PL001Z.SFC").writeText("sfc")
            val reg = listOf("rename", "replace", "move", "gone-from-plan", "move-and-replace").associateWith { Dns2Register.registerDoc(dns2, 104, pdf(proj, "$it.pdf"), now = now).docId }
            File(proj, "replace.pdf").writeText("%PDF-1.4 新版"); File(proj, "move-and-replace.pdf").writeText("%PDF-1.4 新版2")
            pdf(proj, "new.pdf")
            plan.writeConfirmed(listOf("(145)\tC0PL001Z.SFC", "(104)\trename.pdf\t照査の資料", "(104)\treplace.pdf", "(113)\tmove.pdf",
                "(113)\tmove-and-replace.pdf", "(147)\tnew.pdf\t週報").joinToString("\n"))
            val lines = Dns2Review.apply(dns2, plan, null, "G:", now)
            assertTrue(lines.any { it.startsWith("削除: 書類 ${reg["gone-from-plan"]}") }, lines.toString())
            val st = Dns2Review.entries(dns2, Dns2Review.parsePlan(plan.readText()), proj, null)
            assertEquals(List(6) { State.SAME }, st.map { it.state }, st.map { it.docsName to it.state }.toString())
            assertEquals("照査の資料", st.single { it.docsName == "rename.PDF" }.name)
            assertEquals("新版", File(dns2, "DOCS/replace.PDF").readText().substringAfter(" "))
            assertEquals(listOf(113, 113), listOf("move.PDF", "move-and-replace.PDF").map { n -> st.single { it.docsName == n }.fldId })
            // 消した書類: 全部の表で削除済み、DOCS のファイルも無い
            val gone = reg.getValue("gone-from-plan")
            assertTrue(Dns2Table.open(db, "Docs").rows(true).single { it.values["DocID"] == gone }.deleted)
            assertTrue(Dns2Table.open(db, "Files").rows(true).filter { it.values["DocID"] == gone }.all { it.deleted })
            assertTrue(!File(dns2, "DOCS/gone-from-plan.PDF").exists())
            assertEquals(st.size, Dns2Table.open(db, "Docs").rows().size - 1, "組み立ての DocID 9(ファイル無し)を除いて予定表と同数")
            val f = Dns2Table.open(db, "Files").rows().single { it.values["FileName"] == "new.PDF" }.values
            assertTrue((f["SourceFileName"] as String).startsWith("G:\\"), "取り込み元はデキスパートの PC のドライブで記録")
            val again = snap(dns2)
            assertEquals(listOf("揃っている(予定表 6 件)"), Dns2Review.apply(dns2, plan, null, "G:", now))
            assertEquals(again, snap(dns2))
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    @Test
    fun `編集は種類の違うフォルダへの移動と 図面の差し替えと 無い書類を止める`() {
        val (dns2, proj, _) = setup()
        try {
            val id = Dns2Register.registerDoc(dns2, 104, pdf(proj, "a.pdf"), now = now).docId
            val before = snap(dns2)
            assertFailsWith<Exception> { Dns2Register.moveDoc(dns2, id, 123, now) }
            assertFailsWith<Exception> { Dns2Register.moveDoc(dns2, id, 999, now) }
            assertFailsWith<Exception> { Dns2Register.replaceFile(dns2, 1, pdf(proj, "b.pdf"), now = now) }
            assertFailsWith<Exception> { Dns2Register.deleteDoc(dns2, 777) }
            assertFailsWith<Exception> { Dns2Register.renameDoc(dns2, 777, "x", now) }
            assertEquals(before, snap(dns2))
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }

    @Test
    fun `台帳の HTML は状態ごとに色分けし 縮小画像と元の場所を載せる`() {
        val (dns2, proj, plan) = setup()
        try {
            pdf(proj, "a&b.pdf")
            plan.writeConfirmed("(104)\ta&b.pdf\n(104)\tnone.pdf\n")
            val html = Dns2Review.html(Dns2Review.entries(dns2, Dns2Review.parsePlan(plan.readText()), proj, null), "台帳", now)
            assertTrue("a&amp;b.PDF" in html && "a&b.PDF" !in html, "名前はエスケープ")
            assertTrue(html.contains("class=\"pend\"") && html.contains("class=\"ng\""))
            assertTrue(html.contains("確定フォルダにあるが、デキスパートにまだ無い 1 件") && html.contains("書いてあるファイルが無い 1 件") && html.contains("確定フォルダに無い(デキスパートにだけある) 1 件"))
            assertTrue(html.contains("→ 反映するとデキスパートに入る") && html.contains("→ 反映するとデキスパートから消える"), "黄には反映した時に起きることを出す")
            assertTrue(html.contains("予定表 1 行目") && html.contains("元: "))
        } finally { dns2.deleteRecursively(); proj.deleteRecursively() }
    }
}
