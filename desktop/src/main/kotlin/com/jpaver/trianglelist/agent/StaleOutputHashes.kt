package com.jpaver.trianglelist.agent

import com.google.gson.GsonBuilder
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** 内容ハッシュで電子納品出力と正本の対応を記録・照合する。 */
object StaleOutputHashes {
    private const val RECORD_PATH = "電子納品_登録/出力ハッシュ.json"
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    data class Mapping(val output: String, val sources: List<String>, val note: String)
    data class Entry(val output: String, val outputHash: String, val sources: Map<String, String>)
    data class Record(val entries: List<Entry>)
    data class Result(val mapping: Mapping, val state: String)

    fun parseTsv(file: File): List<Mapping> {
        val lines = file.readLines(Charsets.UTF_8)
        require(lines.isNotEmpty() && lines.first().removePrefix("\uFEFF") == "出力\t正本\t備考") { "対応表のヘッダは 出力<TAB>正本<TAB>備考 が必要です" }
        return lines.drop(1).mapIndexedNotNull { index, line ->
            val row = index + 2
            if (line.isBlank() || line.startsWith("#")) return@mapIndexedNotNull null
            val cols = line.split('\t')
            require(cols.size >= 3 && cols[0].isNotBlank() && cols[1].isNotBlank()) { "対応表 $row 行目: 出力・正本・備考の 3 列が必要です" }
            val sources = cols[1].split(';').map(String::trim)
            require(sources.all(String::isNotEmpty)) { "対応表 $row 行目: 正本が空です" }
            Mapping(cols[0].trim(), sources, cols[2])
        }
    }

    private fun path(root: File, relative: String): File {
        val base = root.canonicalFile.toPath()
        val resolved = base.resolve(relative.replace('\\', File.separatorChar)).normalize()
        require(resolved.startsWith(base)) { "案件フォルダ外のパスは指定できません: $relative" }
        return resolved.toFile()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun isGsheet(m: Mapping) = m.sources.any { it.substringAfterLast('.', "").equals("gsheet", true) }

    fun record(root: File, tsv: File, force: Boolean = false): File {
        val target = File(root, RECORD_PATH)
        require(!target.exists() || force) { "記録が既にあります(--force で上書き): $target" }
        val mappings = parseTsv(tsv)
        val cache = HashMap<String, String>()
        fun hash(rel: String): String {
            val file = path(root, rel)
            require(file.isFile) { "ファイルがありません: $rel" }
            return cache.getOrPut(file.canonicalPath) { sha256(file) }
        }
        val entries = mappings.filterNot(::isGsheet).map { m ->
            val sources = linkedMapOf<String, String>()
            m.sources.forEach { sources[it] = hash(it) }
            Entry(m.output, hash(m.output), sources)
        }
        target.parentFile.mkdirs()
        target.writeText(gson.toJson(Record(entries)), Charsets.UTF_8)
        return target
    }

    fun check(root: File, tsv: File): List<Result> {
        val mappings = parseTsv(tsv)
        val target = File(root, RECORD_PATH)
        val record = if (target.isFile) gson.fromJson(target.readText(Charsets.UTF_8), Record::class.java) else Record(emptyList())
        val byOutput = record.entries.orEmpty().associateBy { it.output }
        val cache = HashMap<String, String>()
        fun hash(rel: String): String? {
            val file = path(root, rel)
            if (!file.isFile) return null
            return cache.getOrPut(file.canonicalPath) { sha256(file) }
        }
        return mappings.map { m ->
            if (isGsheet(m)) return@map Result(m, "対象外(.gsheet)")
            val outputNow = hash(m.output)
            val sourceNow = m.sources.map { hash(it) }
            val saved = byOutput[m.output]
            val state = when {
                outputNow == null || sourceNow.any { it == null } -> "ファイルなし"
                saved == null -> "記録なし"
                else -> {
                    val sourceSame = m.sources.indices.all { saved.sources[m.sources[it]] == sourceNow[it] }
                    val outputSame = saved.outputHash == outputNow
                    when {
                        sourceSame && outputSame -> "最新"
                        !sourceSame && outputSame -> "古い"
                        sourceSame && !outputSame -> "出力が手で変わっている"
                        else -> "両方変わっている"
                    }
                }
            }
            Result(m, state)
        }
    }
}
