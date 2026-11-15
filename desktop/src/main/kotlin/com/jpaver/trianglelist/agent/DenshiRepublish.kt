package com.jpaver.trianglelist.agent

import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * DNS2 フォルダ全体の退避(書き込みの前に必ず)。丸ごと複製し、全ファイルのバイトが一致するのを確かめる。
 * `--dns2-register` などの `--backup` と `denshi_republish` が使う。
 */
object Dns2Backup {
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    /** [dns2] を `[dir]/DNS2_<日時>` へ複製して、その場所を返す。一致しなければ止める(複製は残す) */
    fun copy(dns2: File, dir: File, now: LocalDateTime = LocalDateTime.now()): File {
        var dest = File(dir, "DNS2_" + now.format(STAMP))
        var n = 1
        while (dest.exists()) dest = File(dir, "DNS2_" + now.format(STAMP) + "_" + n++)
        dns2.copyRecursively(dest)
        val bad = dns2.walkTopDown().filter { it.isFile }.count { f -> val c = File(dest, f.relativeTo(dns2).path); !c.isFile || !c.readBytes().contentEquals(f.readBytes()) }
        check(bad == 0) { "バックアップが一致しない($bad 件)。書かずに止める: $dest" }
        return dest
    }
}

/**
 * デキスパート(電子納品支援)が起動中か。起動中に DB を書くと、デキスパートの保存で上書きされたり DB が食い違う。
 * プロセス名は検査便の見張り(construction-skills/a-nouzu-drawing-check/scripts/anz-watch.ps1、anz-watch-prompt-dexpert.md)と同じ
 * DSSWin(基本部)・DNSWin(電子納品支援)・DNSLauncher。
 * 注意: 見えるのはこの PC のプロセスだけ。DNS2 は Google ドライブで別 PC と共有なので、別 PC で開いているかは分からない。
 */
object DexpertProcess {
    val NAMES = listOf("DSSWin", "DNSWin", "DNSLauncher")

    /** 起動中の、名前が [NAMES] のどれかのプロセス名(拡張子なし) */
    fun running(): List<String> {
        val names = mutableSetOf<String>()
        ProcessHandle.allProcesses().forEach { p -> p.info().command().ifPresent { names += File(it).name } }
        if (System.getProperty("os.name").startsWith("Windows", true)) runCatching {
            // 権限の違うプロセスは command() が空になるので tasklist でも見る
            val pr = ProcessBuilder("tasklist", "/FO", "CSV", "/NH").redirectErrorStream(true).start()
            pr.inputStream.bufferedReader(Charsets.ISO_8859_1).readLines().forEach { l -> l.split("\",\"").firstOrNull()?.trim('"')?.let { names += it } }
            pr.waitFor()
        }
        return match(names)
    }

    /** プロセス名(`DNSWin.exe` など)の中から、デキスパートのものを返す */
    fun match(processNames: Collection<String>): List<String> =
        processNames.map { if (it.endsWith(".exe", true)) it.dropLast(4) else it }
            .filter { n -> NAMES.any { it.equals(n, true) } }.distinct().sorted()
}

/**
 * 図面を tfv から作り直して、本登録とデキスパート(DNS2)の両方を差し替える(縮小画像も)。
 *
 * 順に: 変換 → 検査(error があれば止める)→ 忠実度(NG なら止める)→ 目視用 PNG → [書き込みの前に] 登録の照合・デキスパート起動中なら止める
 * → 旧 SFC(本登録・DOCS)と DNS2 全体を退避 → 本登録へ配置 → [Dns2Register.replaceDrawing] → 本登録と DOCS の md5 一致確認。
 * 途中の作業ファイル(新 SFC・PNG・旧 SFC・DNS2 の複製)は `<backup>/republish_<日時>_<名前>/` に置く。
 * dry-run は配置・退避・DB 書き込みをしない(作業フォルダへの変換と PNG は作る)。
 */
object DenshiRepublish {

    data class Options(
        val tfv: File, val target: File, val dns2: File, val docId: Int, val backup: File,
        val fixFrame: Boolean = false, val dryRun: Boolean = false,
        /** Files.SourceFileName に書くパス。null なら [drive] か、登録済みの記録のドライブ名を引き継ぐ */
        val sourcePath: String? = null, val drive: String? = null,
        /** 指定時は変換前に最新の控えと劣化検査を行い、差し替え成功後に控えを保存する */
        val snapshots: File? = null, val acceptLoss: String? = null,
    )

    /** [stage] = 止まった所(または "完了" / "dry-run")。ok=false なら本登録・DB は書いていない(書いた後の失敗は本登録を元に戻す) */
    data class Result(val ok: Boolean, val stage: String, val lines: List<String>) {
        fun oneLine(): String = (if (ok) "ok " else "ng ") + lines.joinToString(" | ")
    }

    /** 外の道具(テストで差し替える)。既定は本物 */
    class Tools(
        val convert: (tfv: File, out: File, fixFrame: Boolean) -> DenshiPipeline.Outcome = { i, o, f -> DenshiPipeline.convert(i.path, o.path, f) },
        val check: (sfc: File) -> DenshiPipeline.Outcome = { DenshiPipeline.check(it.path) },
        /** (状態 OK/WARN/NG, 1 行要約) */
        val fidelity: (tfv: File, sfc: File, fixFrame: Boolean) -> Pair<String, String> = { t, s, f -> SfcFidelity.compare(t, s, f).let { it.status to "期待=${it.expected} 実=${it.actual} 欠落=${it.missing} 余分=${it.extra}" } },
        val png: (sfc: File, out: File) -> Unit = DrawingImages::png,
        val thumbnail: (sfc: File) -> ByteArray = DrawingImages::thumbnailJpeg,
        val dexpertRunning: () -> List<String> = DexpertProcess::running,
        val replace: (dns2: File, docId: Int, sfc: File, thumb: ByteArray, source: String, now: LocalDateTime) -> List<String> =
            { d, id, s, t, src, n -> Dns2Register.replaceDrawing(d, id, s, t, src, n) },
        val now: () -> LocalDateTime = LocalDateTime::now,
    )

    fun md5(f: File): String = MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /** 記録する取り込み元パス。明示 > ドライブ名の差し替え > 登録済みの記録と同じ道筋ならそのドライブ名を引き継ぐ > そのまま */
    internal fun sourcePath(o: Options, recorded: String?): String {
        o.sourcePath?.let { return it }
        val abs = o.target.absoluteFile.path.replace('/', '\\')
        fun tail(s: String) = if (s.length > 1 && s[1] == ':') s.substring(2) else s
        o.drive?.let { return it.trimEnd('\\') + tail(abs) }
        if (recorded != null && recorded.length > 1 && recorded[1] == ':' && tail(recorded).equals(tail(abs), true)) return recorded.substring(0, 2) + tail(abs)
        return abs
    }

    fun run(o: Options, tools: Tools = Tools()): Result {
        val lines = mutableListOf<String>()
        fun stop(stage: String, msg: String) = Result(false, stage, lines + "止めた($stage): $msg")
        val now = tools.now()
        if (!o.tfv.isFile) return stop("入力", "tfv が無い: ${o.tfv}")
        if (!o.target.name.endsWith(".sfc", true)) return stop("入力", "本登録のパスが .SFC ではない: ${o.target}")
        if (!File(o.dns2, "DB").isDirectory || !File(o.dns2, "DOCS").isDirectory) return stop("入力", "DNS2 フォルダではない: ${o.dns2}")

        // 登録の照合(読むだけ): 図面か、ファイル名が本登録と同じか
        val target = try { Dns2Register.drawingTarget(o.dns2, o.docId) } catch (e: Exception) { return stop("登録の照合", e.message ?: e.toString()) }
        if (!target.fileName.equals(o.target.name, true)) return stop("登録の照合", "書類 ${o.docId} のファイルは ${target.fileName}、本登録は ${o.target.name}(取り違え)")
        lines += "登録: 書類 ${o.docId} ${target.fileName}(${target.infoName}) 縮小画像 ${target.thumbId ?: "なし"}"

        if (o.snapshots != null) {
            val prev = DrawingSnapshots.newestCopyFile(o.snapshots, o.tfv)
            if (prev != null) {
                val (entry, copyFile) = prev
                val loss = DrawingSnapshots.checkLoss(copyFile.readBytes(), o.tfv.readBytes())
                lines += loss.lines()
                if (loss.hasLoss) {
                    if (o.acceptLoss.isNullOrBlank()) {
                        return stop("劣化検査", "${entry.copyName} と比べて劣化: ${loss.summary()}")
                    }
                    lines += "劣化承認: ${o.acceptLoss} (${entry.copyName}: ${loss.summary()})"
                }
            } else {
                lines += "劣化検査: 初回(控えなし)"
            }
        }

        val work = File(o.backup, "republish_" + now.format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + "_" + target.fileName.substringBeforeLast('.'))
            .let { w -> var d = w; var n = 1; while (d.exists()) d = File(w.path + "_" + n++); d }
        val newDir = File(work, "new").also { it.mkdirs() }
        val newSfc = File(newDir, target.fileName.uppercase().let { it.substringBeforeLast('.') + ".SFC" })

        // 1. 変換
        val conv = tools.convert(o.tfv, newSfc, o.fixFrame)
        if (!newSfc.isFile) return stop("変換", conv.lines.joinToString(" / "))
        lines += "変換: ${o.tfv.name} → $newSfc${if (o.fixFrame) " (fix-frame)" else ""}"
        // 2. 検査
        val chk = tools.check(newSfc)
        lines += "検査: " + chk.lines.joinToString(" / ")
        if (!chk.ok) return stop("検査", chk.lines.drop(1).filter { "ERROR" in it }.joinToString(" / ").ifEmpty { chk.lines.joinToString(" / ") })
        // 3. 忠実度
        val (fs, fl) = try { tools.fidelity(o.tfv, newSfc, o.fixFrame) } catch (e: Exception) { "NG" to "突き合わせできない: ${e.message}" }
        lines += "忠実度: $fs $fl"
        if (fs == "NG") return stop("忠実度", fl)
        // 4. 目視用 PNG
        val png = File(newDir, newSfc.nameWithoutExtension + ".png")
        tools.png(newSfc, png)
        lines += "画像: $png"
        val thumb = tools.thumbnail(newSfc)
        File(newDir, newSfc.nameWithoutExtension + "_thumb.jpg").writeBytes(thumb)
        lines += "縮小画像: ${thumb.size} バイト"
        val source = sourcePath(o, target.sourceFileName)

        val running = tools.dexpertRunning()
        if (o.dryRun) {
            if (running.isNotEmpty()) lines += "注意: デキスパートが起動中 $running(本番はここで止まる)"
            lines += "dry-run: 本登録 ${o.target} と DNS2 書類 ${o.docId} は書かない(取り込み元として記録する予定: $source)"
            return Result(true, "dry-run", lines)
        }
        // 5. 書き込みの前: デキスパート
        if (running.isNotEmpty()) return stop("デキスパート", "起動中 $running。閉じてからやり直す")

        // 6. 退避
        val oldDir = File(work, "old").also { it.mkdirs() }
        if (o.target.isFile) o.target.copyTo(File(oldDir, "本登録_" + o.target.name))
        File(o.dns2, "DOCS/" + target.fileName).copyTo(File(oldDir, "DOCS_" + target.fileName))
        val bk = try { Dns2Backup.copy(o.dns2, work, now) } catch (e: Exception) { return stop("退避", e.message ?: e.toString()) }
        lines += "退避: 旧 SFC → $oldDir、DNS2 → $bk"
        if (tools.dexpertRunning().isNotEmpty()) return stop("デキスパート", "退避の間に起動した。閉じてからやり直す")

        // 7. 本登録へ配置 → 8. DNS2 を差し替え(失敗したら本登録を戻す)
        val oldTarget = File(oldDir, "本登録_" + o.target.name)
        o.target.absoluteFile.parentFile?.mkdirs()
        newSfc.copyTo(o.target, overwrite = true)
        lines += "配置: ${o.target}"
        try {
            lines += tools.replace(o.dns2, o.docId, o.target, thumb, source, now)
        } catch (e: Exception) {
            if (oldTarget.isFile) oldTarget.copyTo(o.target, overwrite = true) else o.target.delete()
            return stop("DNS2 差し替え", "${e.message}(本登録は元に戻した。DNS2 は $bk から戻せる)")
        }
        // 9. md5
        val docs = File(o.dns2, "DOCS/" + target.fileName)
        val m = listOf(newSfc, o.target, docs).map(::md5)
        if (m.distinct().size != 1) return Result(false, "md5", lines + "md5 不一致: 新=${m[0]} 本登録=${m[1]} DOCS=${m[2]}(DNS2 は $bk から戻せる)")
        lines += "md5: 一致 ${m[0]}(新 SFC・本登録・DOCS)"
        if (o.snapshots != null) {
            val saved = DrawingSnapshots.save(o.snapshots, listOf(o.tfv), label = "republish ${o.target.name}", now = now)
            val item = saved.items.single()
            lines += "控え: ${if (item.saved) "保存" else "変更なし"} ${item.entry.copyName} (republish ${o.target.name})"
        }
        return Result(true, "完了", lines)
    }

    const val CLI_USAGE = "usage: --denshi-republish <in.tfv> <本登録の SFC> --dns2 <DSSnnn/DNS2> --doc <DocID> --backup <dir> [--fix-frame] [--dry-run] [--source <記録する取り込み元>] [--drive G:] [--snapshots <dir>] [--accept-loss <理由>]"
    const val CP_USAGE = "usage: denshi_republish <in.tfv> => <本登録の SFC> => <DSSnnn/DNS2> => <DocID> => <backup> [fixframe] [dryrun]"

    /** コマンドライン(先頭の --denshi-republish は除いた残り)を読む */
    fun parseCli(args: List<String>): Options {
        val valued = setOf("--dns2", "--doc", "--backup", "--source", "--drive", "--snapshots", "--accept-loss")
        val flags = setOf("--fix-frame", "--dry-run")
        val opt = mutableMapOf<String, String>(); val pos = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a in valued -> { require(i + 1 < args.size) { "$a の値が要る" }; opt[a] = args[i + 1]; i += 2; continue }
                a in flags -> opt[a] = ""
                a.startsWith("--") -> throw IllegalArgumentException("不明なオプション $a")
                else -> pos += a
            }
            i++
        }
        require(pos.size == 2) { "入力 tfv と本登録の SFC の 2 つが要る" }
        val doc = opt["--doc"]?.toIntOrNull() ?: throw IllegalArgumentException("--doc <DocID> が要る")
        return Options(File(pos[0]), File(pos[1]), File(opt["--dns2"] ?: throw IllegalArgumentException("--dns2 が要る")), doc,
            File(opt["--backup"] ?: throw IllegalArgumentException("--backup が要る")), "--fix-frame" in opt, "--dry-run" in opt, opt["--source"], opt["--drive"],
            opt["--snapshots"]?.let(::File), opt["--accept-loss"])
    }

    /** CP の 1 行(先頭の `denshi_republish ` は除いた残り)を読む。パスに空白があってもよいように ` => ` で区切る */
    fun parseCp(rest: String): Options {
        var s = rest.trim(); var fix = false; var dry = false
        while (true) {
            when {
                s.endsWith(" fixframe") -> { fix = true; s = s.removeSuffix(" fixframe").trimEnd() }
                s.endsWith(" dryrun") -> { dry = true; s = s.removeSuffix(" dryrun").trimEnd() }
                else -> break
            }
        }
        val p = s.split(" => ").map { it.trim() }
        require(p.size == 5) { CP_USAGE }
        return Options(File(p[0]), File(p[1]), File(p[2]), p[3].toIntOrNull() ?: throw IllegalArgumentException("DocID が数ではない: ${p[3]}"), File(p[4]), fix, dry)
    }
}
