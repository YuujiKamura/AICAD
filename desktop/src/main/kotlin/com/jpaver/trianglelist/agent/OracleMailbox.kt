package com.jpaver.trianglelist.agent

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** File based handoff to a separate, authoritative CAD checker. */
object OracleMailbox {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val idPattern = Regex("[0-9]{8}-[0-9]{6}-[0-9]{4}")
    private val kinds = setOf("a-nouzu-check", "dexpert-register-check", "repo-push")
    private val states = setOf("完了", "失敗", "要人手")
    private fun safeName(s: String): String {
        require(s.isNotBlank() && s != "." && s != ".." && !s.contains("..") && !s.contains('/') && !s.contains('\\') && !File(s).isAbsolute && !Regex("^[A-Za-z]:").containsMatchIn(s) && s.none { it in "<>:\"|?*" || it.code < 32 }) { "不正な名前: $s" }
        return s
    }
    private fun validId(s: String) { require(idPattern.matches(s)) { "不正な id: $s" } }
    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun bytes(f: File) = f.readBytes()
    private fun writeJson(f: File, v: Any) { f.parentFile.mkdirs(); f.writeText(gson.toJson(v), Charsets.UTF_8) }
    private fun obj(f: File): JsonObject = gson.fromJson(f.readText(Charsets.UTF_8), JsonObject::class.java)
    private fun idDir(root: File, area: String, id: String): File { validId(id); return File(File(root, area), id) }
    private fun completed(d: File) = File(d, ".完了").isFile

    fun run(a: List<String>): Int = when (a[0]) {
        "--oracle-submit" -> { submit(a); 0 }
        "--oracle-claim" -> claim(a)
        "--oracle-result" -> { result(a); 0 }
        "--oracle-collect" -> { collect(a); 0 }
        "--oracle-status" -> { status(a); 0 }
        else -> error("unknown oracle command: ${a[0]}")
    }
    private fun submit(a: List<String>) {
        require(a.size >= 5) { "usage: --oracle-submit <root> <kind> <memo> <file...>" }
        val root=File(a[1]); val kind=a[2]; require(kind in kinds) { "不正な種別" }
        val sources=a.drop(4).map { File(it).canonicalFile to safeName(File(it).name) }
        require(sources.map { it.second }.distinct().size == sources.size) { "入力ファイル名が重複" }
        val stamp=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")); var id:String; var dir:File
        do { id="$stamp-%04d".format((UUID.randomUUID().hashCode().ushr(1))%10000); dir=idDir(root,"依頼",id) } while(dir.exists())
        val inDir=File(dir,"入力"); inDir.mkdirs()
        val items=sources.map { (src,name) -> require(src.isFile) { "入力がありません: $src" }; val b=bytes(src); File(inDir,name).writeBytes(b); mapOf("名前" to name,"sha256" to hash(b)) }
        writeJson(File(dir,"job.json"), mapOf("id" to id,"種別" to kind,"依頼日時" to Instant.now().toString(),"依頼PC" to (System.getenv("COMPUTERNAME") ?: "不明"),"入力" to items,"メモ" to a[3]))
        File(dir,".完了").writeText("", Charsets.UTF_8); println(id)
    }
    private fun claim(a: List<String>): Int {
        require(a.size==2) { "usage: --oracle-claim <root>" }; val root=File(a[1]); val from=File(root,"依頼"); val to=File(root,"処理中"); to.mkdirs()
        val candidates=from.listFiles()?.filter { it.isDirectory && idPattern.matches(it.name) && completed(it) }?.sortedBy { it.name } ?: emptyList()
        for (d in candidates) { val dst=File(to,d.name); try { val j=obj(File(d,"job.json")); require(j.get("id").asString==d.name && j.get("種別").asString in kinds); j.getAsJsonArray("入力").forEach { x -> val o=x.asJsonObject; val n=safeName(o.get("名前").asString); val b=bytes(File(File(d,"入力"),n)); require(hash(b)==o.get("sha256").asString) }; Files.move(d.toPath(),dst.toPath()); println(d.name); return 0 } catch (_: Exception) { } }
        return 3
    }
    private fun result(a: List<String>) {
        require(a.size>=6) { "usage: --oracle-result <root> <id> <state> <tool> <memo> [--finding file=text] [--out file] [--screen png]" }
        val root=File(a[1]); val id=a[2]; validId(id); require(a[3] in states) { "不正な状態" }
        val jobDir=idDir(root,"処理中",id); require(jobDir.isDirectory && completed(jobDir)) { "依頼が処理中にありません" }
        val job=obj(File(jobDir,"job.json")); val inputs=job.getAsJsonArray("入力").associate { safeName(it.asJsonObject.get("名前").asString) to it.asJsonObject.get("sha256").asString }
        val findings=mutableListOf<Map<String,String>>(); val outs=mutableListOf<Map<String,String>>(); val screens=mutableListOf<String>()
        val resultDir=idDir(root,"結果",id); require(!resultDir.exists()) { "結果が既にあります" }; val outDir=File(resultDir,"出力"); val screenDir=File(resultDir,"画面")
        var i=6
        while(i<a.size) { when(a[i]) {
            "--finding" -> { val v=a.getOrNull(++i) ?: error("--finding value required"); val n=safeName(v.substringBefore('=')); require('=' in v); findings+=mapOf("ファイル" to n,"文言" to v.substringAfter('=')) }
            "--out" -> { val p=a.getOrNull(++i) ?: error("--out file required"); val src=File(p); val n=safeName(src.name); require(src.isFile); val b=bytes(src); File(outDir,n).apply { parentFile.mkdirs(); writeBytes(b) }; outs+=mapOf("名前" to n,"sha256" to hash(b),"元のsha256" to (inputs[n] ?: "不明")) }
            "--screen" -> { val p=a.getOrNull(++i) ?: error("--screen png required"); val src=File(p); val n=safeName(src.name); require(src.isFile); File(screenDir,n).apply { parentFile.mkdirs(); writeBytes(bytes(src)) }; screens+=n }
            else -> error("不明な引数: ${a[i]}")
        }; i++ }
        writeJson(File(resultDir,"result.json"), mapOf("id" to id,"状態" to a[3],"実施PC" to (System.getenv("COMPUTERNAME") ?: "不明"),"実施日時" to Instant.now().toString(),"ツール" to a[4],"指摘" to findings,"出力" to outs,"画面記録" to screens,"メモ" to a[5]))
        File(resultDir,".完了").writeText("", Charsets.UTF_8); File(jobDir,"済").writeText("",Charsets.UTF_8); println("完了 $id")
    }
    private fun collect(a: List<String>) {
        require(a.size==3) { "usage: --oracle-collect <root> <specimens>" }; val root=File(a[1]); val specimens=File(a[2]); val done=File(root,"結果").listFiles()?.filter { it.isDirectory && idPattern.matches(it.name) && completed(it) }?.sortedBy { it.name } ?: emptyList()
        var count=0
        for (d in done) {
            val id=d.name; val jobDir=idDir(root,"処理中",id); val jobFile=File(jobDir,"job.json"); val resFile=File(d,"result.json"); require(jobFile.isFile) { "依頼が見つかりません: $id" }
            val job=obj(jobFile); val res=obj(resFile); require(res.get("id")?.asString==id && job.get("id")?.asString==id)
            val inputs=job.getAsJsonArray("入力").associate { safeName(it.asJsonObject.get("名前").asString) to it.asJsonObject.get("sha256").asString }
            val outputs=res.getAsJsonArray("出力").associate { it.asJsonObject.get("名前").asString to it.asJsonObject.get("sha256").asString }
            val inDir=File(jobDir,"入力"); val outDir=File(d,"出力")
            val inputData=inputs.mapValues { (n,h) -> val f=File(inDir,n); require(f.isFile); bytes(f).also { require(hash(it)==h) { "ハッシュ不一致: " + id + "/" + n } } }
            val outputData=outputs.mapValues { (n,h) -> val f=File(outDir,n); require(f.isFile); bytes(f).also { require(hash(it)==h) { "ハッシュ不一致: " + id + "/" + n } } }
            val names=inputs.keys.sorted()
            val pairs=names.map { n -> val name=id.substring(0,8)+"_"+id+"_"+n; safeName(name); File(File(specimens,"pairs"),name) }
            require(pairs.distinct().size==pairs.size && pairs.none { it.exists() }) { "標本が既にあります: " + id }
            val entries=names.mapIndexed { ix,n -> val dest=pairs[ix]; dest.mkdirs(); File(dest,"before."+n.substringAfterLast(".","")).writeBytes(inputData.getValue(n)); outputData[n]?.let { File(dest,"after."+n.substringAfterLast(".","")).writeBytes(it) }; dest to n }
            val note=buildString { appendLine("id: $id"); appendLine("依頼日時: ${job.get("依頼日時").asString}"); appendLine("実施日時: ${res.get("実施日時")?.asString ?: "不明"}"); appendLine("実施PC: ${res.get("実施PC")?.asString ?: "不明"}"); appendLine("ツール: ${res.get("ツール")?.asString ?: "不明"}"); appendLine("状態: ${res.get("状態")?.asString ?: "不明"}"); inputs.forEach { (n,h) -> appendLine("入力 $n sha256: $h"); outputs[n]?.let { appendLine("出力 $n sha256: $it") } }; res.getAsJsonArray("指摘")?.forEach { f -> appendLine("指摘 ${f.asJsonObject.get("ファイル").asString}: ${f.asJsonObject.get("文言").asString}") } }
            entries.forEach { (dest,_) -> File(dest,"note.md").writeText(note,Charsets.UTF_8) }
            val received=idDir(root,"受領済",id); received.parentFile.mkdirs(); Files.move(d.toPath(),received.toPath()); count++
        }
        println("取り込み $count 件")
    }
    private fun status(a: List<String>) {
        require(a.size==2) { "usage: --oracle-status <root>" }; val root=File(a[1]); for(area in listOf("依頼","処理中","結果","受領済")) { val dirs=File(root,area).listFiles()?.filter { it.isDirectory } ?: emptyList(); println("$area: ${dirs.size} 件"); dirs.filterNot(::completed).forEach { println("  同期待ち/途中: ${area}/${it.name}") } }
    }
}
