package com.jpaver.trianglelist.agent

import com.google.gson.Gson
import com.jpaver.trianglelist.dxf.TfvContainer
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * 原図(.tfv)の時刻付き控え(スナップショット)管理と、納品前の劣化(欠落)検査。
 *
 * - CLI: `--snapshot save|list|diff|pin|prune`
 * - `--denshi-republish --snapshots <dir> [--accept-loss <reason>]` から呼ばれる。
 */
object DrawingSnapshots {

    const val DEFAULT_MAX_MB = 200.0
    private const val INDEX_FILE = "index.jsonl"
    private const val SETTINGS_FILE = "settings.json"
    private const val TEXT_POS_TOLERANCE = 1e-3
    private const val STYLE_TOLERANCE = 1e-6
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val gson = Gson()

    data class Entry(
        val time: String,
        val originalPath: String,
        val copyName: String,
        val sha256: String,
        val size: Long,
        val label: String? = null,
        val pinned: Boolean = false,
    ) {
        val originalName: String get() = File(originalPath.replace('\\', '/')).name
    }

    private data class Settings(val maxMb: Double = DEFAULT_MAX_MB)

    data class SaveItem(val file: File, val saved: Boolean, val entry: Entry)
    data class SaveResult(val items: List<SaveItem>, val pruned: List<Entry>)

    enum class EntityKind(val label: String) {
        LINE("線"), CIRCLE("円"), ARC("円弧"), POLYLINE("ポリライン"), TEXT("文字"), FILL("塗り")
    }

    data class LayerEntityLoss(val layer: String, val kind: EntityKind, val oldCount: Int, val newCount: Int)

    data class TextStyleLoss(
        val text: String,
        val x: Double,
        val y: Double,
        val oldWidth: Double,
        val newWidth: Double,
        val oldSpacing: Double,
        val newSpacing: Double,
        val oldVertical: Boolean,
        val newVertical: Boolean,
    )

    data class LossReport(
        val oldClosedPolylines: Int,
        val newClosedPolylines: Int,
        val entityLosses: List<LayerEntityLoss>,
        val textLosses: List<TextStyleLoss>,
        val notes: List<String>,
    ) {
        val closedPolylinesLost: Boolean get() = newClosedPolylines < oldClosedPolylines
        val hasLoss: Boolean get() = closedPolylinesLost || entityLosses.isNotEmpty() || textLosses.isNotEmpty()

        fun lines(): List<String> {
            val out = mutableListOf<String>()
            val status = if (hasLoss) "LOSS" else "OK"
            out += "loss_check status=$status closed_polylines=$oldClosedPolylines->$newClosedPolylines" +
                " entity_losses=${entityLosses.size} text_style_losses=${textLosses.size} notes=${notes.size}"
            if (closedPolylinesLost) {
                out += "loss closed_polylines: $oldClosedPolylines -> $newClosedPolylines (${newClosedPolylines - oldClosedPolylines})"
            }
            for (e in entityLosses) {
                out += "loss entity layer=${e.layer} kind=${e.kind.label}: ${e.oldCount} -> ${e.newCount} (${e.newCount - e.oldCount})"
            }
            for (t in textLosses) {
                val changes = mutableListOf<String>()
                if (abs(t.oldWidth - t.newWidth) > STYLE_TOLERANCE) changes += "width=${fmt(t.oldWidth)}->${fmt(t.newWidth)}"
                if (abs(t.oldSpacing - t.newSpacing) > STYLE_TOLERANCE) changes += "spacing=${fmt(t.oldSpacing)}->${fmt(t.newSpacing)}"
                if (t.oldVertical != t.newVertical) {
                    val od = if (t.oldVertical) "縦" else "横"
                    val nd = if (t.newVertical) "縦" else "横"
                    changes += "direction=$od->$nd"
                }
                out += "loss text \"${t.text}\" (${fmt(t.x)},${fmt(t.y)}): ${changes.joinToString(" ")}"
            }
            for (n in notes) out += "note $n"
            return out
        }

        fun summary(): String {
            val parts = mutableListOf<String>()
            if (closedPolylinesLost) parts += "閉ポリライン $oldClosedPolylines->$newClosedPolylines"
            if (entityLosses.isNotEmpty()) {
                val preview = entityLosses.take(4).joinToString(", ") { "${it.layer}:${it.kind.label} ${it.oldCount}->${it.newCount}" }
                parts += "図形減少 ${entityLosses.size}件($preview${if (entityLosses.size > 4) ", ..." else ""})"
            }
            if (textLosses.isNotEmpty()) parts += "文字様式変化 ${textLosses.size}件"
            return if (parts.isEmpty()) "劣化なし" else parts.joinToString(" / ")
        }
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.3f", v)

    private fun normPath(f: File): String = runCatching { f.canonicalFile.path }.getOrElse { f.absoluteFile.path }.replace('\\', '/')

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun readIndex(storeDir: File): List<Entry> {
        val f = File(storeDir, INDEX_FILE)
        if (!f.isFile) return emptyList()
        return f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { gson.fromJson(it, Entry::class.java) }
    }

    private fun writeIndex(storeDir: File, entries: List<Entry>) {
        storeDir.mkdirs()
        val f = File(storeDir, INDEX_FILE)
        val text = entries.joinToString("\n") { gson.toJson(it) } + (if (entries.isNotEmpty()) "\n" else "")
        f.writeText(text, Charsets.UTF_8)
    }

    fun maxMb(storeDir: File): Double {
        val f = File(storeDir, SETTINGS_FILE)
        if (!f.isFile) return DEFAULT_MAX_MB
        return runCatching { gson.fromJson(f.readText(Charsets.UTF_8), Settings::class.java)?.maxMb ?: DEFAULT_MAX_MB }
            .getOrDefault(DEFAULT_MAX_MB)
    }

    private fun saveMaxMb(storeDir: File, maxMb: Double) {
        storeDir.mkdirs()
        File(storeDir, SETTINGS_FILE).writeText(gson.toJson(Settings(maxMb)) + "\n", Charsets.UTF_8)
    }

    /** 指定ファイルの最新の控えを探す(完全パス一致を優先し、無ければファイル名で一致) */
    fun newestFor(entries: List<Entry>, file: File): Entry? {
        val targetPath = normPath(file)
        entries.lastOrNull { it.originalPath == targetPath }?.let { return it }
        val name = file.name
        return entries.lastOrNull { it.originalName == name }
    }

    fun newestCopyFile(storeDir: File, file: File): Pair<Entry, File>? {
        val e = newestFor(readIndex(storeDir), file) ?: return null
        val f = File(storeDir, e.copyName)
        return if (f.isFile) e to f else null
    }

    /**
     * ファイルを控えとして保存する。最新の控えと SHA-256 が同じなら複製しない。
     * 保存後にストアの上限(既定 200 MB)で `prune` を走らせる。
     */
    fun save(
        storeDir: File,
        files: List<File>,
        label: String? = null,
        now: LocalDateTime = LocalDateTime.now(),
    ): SaveResult {
        require(files.isNotEmpty()) { "保存するファイルが指定されていません" }
        files.forEach { require(it.isFile) { "ファイルがありません: $it" } }
        storeDir.mkdirs()
        if (!File(storeDir, SETTINGS_FILE).isFile) saveMaxMb(storeDir, DEFAULT_MAX_MB)

        val entries = readIndex(storeDir).toMutableList()
        val stamp = now.format(STAMP)
        val items = mutableListOf<SaveItem>()

        for (file in files) {
            val origPath = normPath(file)
            val hash = sha256(file)
            val latest = entries.lastOrNull { it.originalPath == origPath }
            if (latest != null && latest.sha256 == hash && File(storeDir, latest.copyName).isFile) {
                items += SaveItem(file, saved = false, entry = latest)
                continue
            }
            var copyName = "${stamp}_${file.name}"
            var seq = 2
            while (File(storeDir, copyName).exists()) {
                copyName = "${stamp}_${seq++}_${file.name}"
            }
            val dest = File(storeDir, copyName)
            file.copyTo(dest, overwrite = false)
            val entry = Entry(
                time = stamp,
                originalPath = origPath,
                copyName = copyName,
                sha256 = hash,
                size = dest.length(),
                label = label,
                pinned = false,
            )
            entries += entry
            items += SaveItem(file, saved = true, entry = entry)
        }
        writeIndex(storeDir, entries)
        val pruned = prune(storeDir)
        return SaveResult(items, pruned)
    }

    /** 控えの一覧。`fileName` があれば該当する元ファイルのみ返す */
    fun list(storeDir: File, fileName: String? = null): List<Entry> {
        val all = readIndex(storeDir)
        if (fileName == null) return all
        val norm = fileName.replace('\\', '/')
        val targetName = File(norm).name
        return all.filter { it.originalName == targetName || it.originalPath == norm || it.originalPath.endsWith("/$norm") }
    }

    /** 指定ファイルの最新の控えを永久保存(pinned)にし、ラベルを付ける */
    fun pin(storeDir: File, file: File, label: String): Entry {
        require(label.isNotBlank()) { "--label <text> が必要です" }
        val entries = readIndex(storeDir).toMutableList()
        val target = newestFor(entries, file) ?: throw IllegalArgumentException("控えがありません: $file")
        val idx = entries.indexOfLast { it.copyName == target.copyName }
        val updated = target.copy(label = label, pinned = true)
        entries[idx] = updated
        writeIndex(storeDir, entries)
        return updated
    }

    /**
     * ストアの合計サイズが上限以下になるまで、古い未ピンかつ「各ファイルの最新ではない」控えから順に消す。
     * ピン留めされた控えと、各元ファイルの最新の控えは上限を超えても絶対に消さない。
     */
    fun prune(storeDir: File, maxMb: Double? = null): List<Entry> {
        if (maxMb != null) {
            require(maxMb >= 0.0 && !maxMb.isNaN()) { "不正な --max-mb: $maxMb" }
            saveMaxMb(storeDir, maxMb)
        }
        val limitMb = maxMb ?: maxMb(storeDir)
        val limitBytes = (limitMb * 1024.0 * 1024.0).roundToLong()
        val entries = readIndex(storeDir).toMutableList()
        if (entries.isEmpty()) return emptyList()

        // 各 originalPath の最新の控えは保護する
        val newestCopyNames = entries.groupBy { it.originalPath }.values.map { it.last().copyName }.toSet()
        var totalBytes = entries.sumOf { e -> File(storeDir, e.copyName).takeIf { it.isFile }?.length() ?: e.size }
        val deleted = mutableListOf<Entry>()

        val itr = entries.iterator()
        while (totalBytes > limitBytes && itr.hasNext()) {
            val e = itr.next()
            if (e.pinned || e.copyName in newestCopyNames) continue
            val f = File(storeDir, e.copyName)
            val sz = if (f.isFile) f.length() else e.size
            if (f.isFile) f.delete()
            totalBytes -= sz
            deleted += e
            itr.remove()
        }
        if (deleted.isNotEmpty()) writeIndex(storeDir, entries)
        return deleted
    }

    /**
     * 2つの tfv(oldBytes, newBytes)を比較し、劣化(欠落)のみを検出する純粋関数。
     * - 閉ポリラインの総数減少
     * - レイヤごとの図形種別(線・円・円弧・ポリライン・文字・塗り)の件数減少
     * - 両方に存在する文字(同じ文字列・位置が 1e-3 以内)の字幅・字間・縦横の向きの変化
     * - レイヤの表示/非表示の変化は note として記録(loss にはしない)
     */
    fun checkLoss(oldBytes: ByteArray, newBytes: ByteArray): LossReport {
        require(TfvContainer.read(oldBytes) != null) { "old is not a readable tfv" }
        require(TfvContainer.read(newBytes) != null) { "new is not a readable tfv" }

        // 1. 閉ポリライン数 (openFlag == 0 が閉)
        val oldClosed = TfvTextRestyle.polylines(oldBytes).count { it.openFlag == 0 }
        val newClosed = TfvTextRestyle.polylines(newBytes).count { it.openFlag == 0 }

        // 2. レイヤ別・種別別の図形件数 (塗り hatches も含む)
        val oldSnap = TfvInspector.snapshot(oldBytes)
        val newSnap = TfvInspector.snapshot(newBytes)
        val oldCounts = layerEntityCounts(oldBytes, oldSnap)
        val newCounts = layerEntityCounts(newBytes, newSnap)

        val entityLosses = mutableListOf<LayerEntityLoss>()
        for ((layerKey, oldMap) in oldCounts) {
            val newMap = newCounts[layerKey].orEmpty()
            for (kind in EntityKind.entries) {
                val oc = oldMap[kind] ?: 0
                val nc = newMap[kind] ?: 0
                if (nc < oc) {
                    entityLosses += LayerEntityLoss(layerKey, kind, oc, nc)
                }
            }
        }

        // 3. 両方に存在する文字(同じ文字列、座標の距離 <= 1e-3)の字幅・間隔・向きの変化
        val oldTexts = TfvTextRestyle.texts(oldBytes)
        val newTexts = TfvTextRestyle.texts(newBytes)
        val textLosses = mutableListOf<TextStyleLoss>()
        val newByString = newTexts.withIndex().groupBy { it.value.text }
        val usedO = HashSet<Int>()
        val usedN = HashSet<Int>()

        for ((str, oldGroup) in oldTexts.withIndex().groupBy { it.value.text }) {
            val newGroup = newByString[str] ?: continue
            val pairs = mutableListOf<Triple<IndexedValue<TfvTextRestyle.Text>, IndexedValue<TfvTextRestyle.Text>, Double>>()
            for (o in oldGroup) for (n in newGroup) {
                val d = hypot(o.value.x - n.value.x, o.value.y - n.value.y)
                if (d <= TEXT_POS_TOLERANCE) pairs += Triple(o, n, d)
            }
            pairs.sortBy { it.third }
            for ((o, n, _) in pairs) {
                if (o.index in usedO || n.index in usedN) continue
                usedO += o.index
                usedN += n.index
                val ot = o.value
                val nt = n.value
                val widthChanged = abs(ot.width - nt.width) > STYLE_TOLERANCE
                val spacingChanged = abs(ot.spacing - nt.spacing) > STYLE_TOLERANCE
                val dirChanged = ot.vertical != nt.vertical
                if (widthChanged || spacingChanged || dirChanged) {
                    textLosses += TextStyleLoss(
                        text = ot.text,
                        x = ot.x,
                        y = ot.y,
                        oldWidth = ot.width,
                        newWidth = nt.width,
                        oldSpacing = ot.spacing,
                        newSpacing = nt.spacing,
                        oldVertical = ot.vertical,
                        newVertical = nt.vertical,
                    )
                }
            }
        }

        // 4. レイヤの表示/非表示の変化は note (loss ではない)
        val diff = TfvInspector.diff(oldSnap, newSnap)
        val notes = diff.flagChanges.map { (layerKey, flags) ->
            "layer_flag $layerKey ${TfvInspector.flagLabel(flags.first)}(旗${flags.first}) -> ${TfvInspector.flagLabel(flags.second)}(旗${flags.second})"
        }

        return LossReport(oldClosed, newClosed, entityLosses, textLosses, notes)
    }

    private fun layerEntityCounts(bytes: ByteArray, snap: TfvInspector.Snapshot): Map<String, Map<EntityKind, Int>> {
        val p = TfvDecoder(includeHidden = true, layerIdAsName = true).decode(bytes).parse
        fun keyOf(rawLayer: String): String {
            val id = rawLayer.removePrefix("#").toIntOrNull() ?: return rawLayer
            return snap.keyOf(id)
        }
        val out = LinkedHashMap<String, MutableMap<EntityKind, Int>>()
        for (l in snap.layers) out.getOrPut(snap.key(l)) { mutableMapOf() }
        fun add(rawLayer: String, k: EntityKind) {
            out.getOrPut(keyOf(rawLayer)) { mutableMapOf() }.merge(k, 1, Int::plus)
        }
        p.lines.forEach { add(it.layer, EntityKind.LINE) }
        p.circles.forEach { add(it.layer, EntityKind.CIRCLE) }
        p.arcs.forEach { add(it.layer, EntityKind.ARC) }
        p.lwPolylines.forEach { add(it.layer, EntityKind.POLYLINE) }
        p.texts.forEach { add(it.layer, EntityKind.TEXT) }
        p.hatches.forEach { add(it.layer, EntityKind.FILL) }
        return out
    }

    data class DiffResult(val entry: Entry, val loss: LossReport, val inspectorDiff: String) {
        fun lines(): List<String> =
            listOf("snapshot_diff copy=${entry.copyName} time=${entry.time} sha256=${entry.sha256}") +
                loss.lines() +
                inspectorDiff.lines()
    }

    /** 現在のファイルと最新の控えを突き合わせる(loss check + TfvInspector diff) */
    fun diff(storeDir: File, file: File): DiffResult {
        require(file.isFile) { "ファイルがありません: $file" }
        val (entry, copyFile) = newestCopyFile(storeDir, file)
            ?: throw IllegalArgumentException("控えがありません: $file")
        val oldBytes = copyFile.readBytes()
        val newBytes = file.readBytes()
        val loss = checkLoss(oldBytes, newBytes)
        val inspectorDiff = TfvInspector.diffReport(TfvInspector.snapshot(oldBytes), TfvInspector.snapshot(newBytes))
        return DiffResult(entry, loss, inspectorDiff)
    }

    const val USAGE = "usage:\n" +
        "  --snapshot save  <store dir> <file...> [--label <text>]\n" +
        "  --snapshot list  <store dir> [<file name>]\n" +
        "  --snapshot diff  <store dir> <file>\n" +
        "  --snapshot pin   <store dir> <file> --label <text>\n" +
        "  --snapshot prune <store dir> --max-mb <n>"

    /** CLI 入口(`--snapshot` の後ろの引数を受け取り、表示行と終了コード 0/2/64 を返す) */
    fun runCli(args: List<String>): Pair<Int, List<String>> {
        val sub = args.firstOrNull() ?: throw IllegalArgumentException(USAGE)
        return when (sub) {
            "save" -> {
                val rest = args.drop(1)
                val labelIdx = rest.indexOf("--label")
                val label = if (labelIdx >= 0) {
                    require(labelIdx + 1 < rest.size) { "--label の値が必要です" }
                    rest[labelIdx + 1]
                } else null
                val positional = rest.filterIndexed { i, _ -> i != labelIdx && (labelIdx < 0 || i != labelIdx + 1) }
                require(positional.size >= 2) { USAGE }
                val storeDir = File(positional[0])
                val files = positional.drop(1).map(::File)
                val res = save(storeDir, files, label)
                val lines = mutableListOf<String>()
                for (item in res.items) {
                    val state = if (item.saved) "saved" else "unchanged"
                    lines += "$state\t${item.entry.copyName}\t${item.entry.sha256}\t${item.entry.size}\t${item.entry.label ?: ""}"
                }
                for (p in res.pruned) {
                    lines += "pruned\t${p.copyName}\t${p.size}"
                }
                0 to lines
            }
            "list" -> {
                require(args.size in 2..3) { USAGE }
                val storeDir = File(args[1])
                val entries = list(storeDir, args.getOrNull(2))
                val lines = entries.map { e ->
                    val pinMark = if (e.pinned) "pinned" else "-"
                    "${e.time}\t${e.copyName}\t${e.size}\t$pinMark\t${e.label ?: ""}\t${e.originalPath}"
                }
                0 to lines
            }
            "diff" -> {
                require(args.size == 3) { USAGE }
                val d = diff(File(args[1]), File(args[2]))
                (if (d.loss.hasLoss) 2 else 0) to d.lines()
            }
            "pin" -> {
                val rest = args.drop(1)
                val labelIdx = rest.indexOf("--label")
                require(labelIdx >= 0 && labelIdx + 1 < rest.size) { USAGE }
                val label = rest[labelIdx + 1]
                val positional = rest.filterIndexed { i, _ -> i != labelIdx && i != labelIdx + 1 }
                require(positional.size == 2) { USAGE }
                val e = pin(File(positional[0]), File(positional[1]), label)
                0 to listOf("pinned\t${e.copyName}\t${e.label}")
            }
            "prune" -> {
                val rest = args.drop(1)
                val maxIdx = rest.indexOf("--max-mb")
                require(maxIdx >= 0 && maxIdx + 1 < rest.size) { USAGE }
                val maxMb = rest[maxIdx + 1].toDoubleOrNull() ?: throw IllegalArgumentException("--max-mb の値が数値ではありません: ${rest[maxIdx + 1]}")
                val positional = rest.filterIndexed { i, _ -> i != maxIdx && i != maxIdx + 1 }
                require(positional.size == 1) { USAGE }
                val storeDir = File(positional[0])
                val deleted = prune(storeDir, maxMb)
                val remaining = readIndex(storeDir)
                val totalBytes = remaining.sumOf { File(storeDir, it.copyName).takeIf(File::isFile)?.length() ?: it.size }
                val lines = deleted.map { "pruned\t${it.copyName}\t${it.size}" } +
                    "prune done: deleted=${deleted.size} remaining=${remaining.size} bytes=$totalBytes max_mb=$maxMb"
                0 to lines
            }
            else -> throw IllegalArgumentException(USAGE)
        }
    }
}
