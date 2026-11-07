package com.jpaver.trianglelist.agent

import com.google.gson.JsonParser
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFails

class OracleMailboxTest {
    private fun temp() = Files.createTempDirectory("oracle-日本語-").toFile()
    private fun submit(root: File, source: File): String {
        OracleMailbox.run(listOf("--oracle-submit", root.path, "a-nouzu-check", "memo", source.path))
        return File(root, "依頼").listFiles()!!.single().name
    }
    private fun claim(root: File): String? = OracleMailbox.run(listOf("--oracle-claim", root.path)).let { if (it == 3) null else File(root,"処理中").listFiles()!!.maxBy { it.name }.name }

    @Test fun lifecycleAxes() {
        for (state in listOf("完了", "失敗", "要人手")) for (withOutput in listOf(false, true)) for (findings in listOf(0, 1, 3)) {
            val root=temp(); val specimens=File(root,"標本集-日本語"); val source=File(root,"入力.SFC").apply { writeText("before-$state-$withOutput-$findings") }
            val id=submit(root,source); assertEquals(id,claim(root))
            val args= mutableListOf("--oracle-result",root.path,id,state,"検査機","memo")
            repeat(findings) { args += listOf("--finding","入力.SFC=画面指摘$it") }
            if(withOutput) { val out=File(root,"入力.SFC").apply { writeText("after") }; args += listOf("--out",out.path) }
            OracleMailbox.run(args)
            OracleMailbox.run(listOf("--oracle-collect",root.path,specimens.path))
            val pair=File(File(specimens,"pairs"),"${id.substring(0,8)}_${id}_入力.SFC")
            assertTrue(File(pair,"before.SFC").isFile); assertEquals(withOutput,File(pair,"after.SFC").exists())
            assertTrue(File(File(root,"受領済"),id).isDirectory)
            val note=File(pair,"note.md").readText(); assertTrue(note.contains(state)); repeat(findings) { assertTrue(note.contains("画面指摘$it")) }
        }
    }
    @Test fun completionMarkersAndDoubleClaim() {
        val root=temp(); val source=File(root,"x.sfc").apply { writeText("x") }; val id=submit(root,source); File(File(File(root,"依頼"),id),".完了").delete()
        assertEquals(3,OracleMailbox.run(listOf("--oracle-claim",root.path)))
        File(File(File(root,"依頼"),id),".完了").writeText("")
        assertEquals(id,claim(root)); assertEquals(3,OracleMailbox.run(listOf("--oracle-claim",root.path)))
    }
    @Test fun everyAllowedKindCanBeSubmittedAndClaimed() {
        for (kind in listOf("a-nouzu-check", "dexpert-register-check", "repo-push")) {
            val root=temp(); val source=File(root,"m.txt").apply { writeText("m") }
            OracleMailbox.run(listOf("--oracle-submit",root.path,kind,"memo",source.path))
            val id=File(root,"依頼").listFiles()!!.single().name
            assertEquals(0, OracleMailbox.run(listOf("--oracle-claim",root.path)), kind)
            assertEquals(id, File(root,"処理中").listFiles()!!.single().name, kind)
        }
    }

    @Test fun rejectsBadKindAndUnsafeJobName() {
        val root=temp(); val source=File(root,"x.sfc").apply { writeText("x") }
        assertFails { OracleMailbox.run(listOf("--oracle-submit",root.path,"wrong","",source.path)) }
        val id=submit(root,source); val jf=File(File(File(root,"依頼"),id),"job.json"); val j=JsonParser.parseString(jf.readText()).asJsonObject
        j.getAsJsonArray("入力")[0].asJsonObject.addProperty("名前","../escape.sfc"); jf.writeText(j.toString())
        assertEquals(3, OracleMailbox.run(listOf("--oracle-claim",root.path)))
    }
    @Test fun refusesHashMismatchAndExistingSpecimen() {
        val root=temp(); val specimens=File(root,"specimens"); val source=File(root,"x.sfc").apply { writeText("original") }; val id=submit(root,source); claim(root)
        val out=File(root,"x.sfc").apply { writeText("after") }; OracleMailbox.run(listOf("--oracle-result",root.path,id,"完了","工具","memo","--out",out.path))
        File(File(File(root,"処理中"),id).resolve("入力/x.sfc").path).writeText("tampered")
        assertFails { OracleMailbox.run(listOf("--oracle-collect",root.path,specimens.path)) }
        File(File(File(root,"処理中"),id).resolve("入力/x.sfc").path).writeText("original")
        OracleMailbox.run(listOf("--oracle-collect",root.path,specimens.path))
        val pair=File(File(specimens,"pairs"),"${id.substring(0,8)}_${id}_x.sfc"); assertTrue(pair.isDirectory)
        val another=submit(root,source); claim(root); val out2=File(root,"x.sfc").apply { writeText("after2") }; OracleMailbox.run(listOf("--oracle-result",root.path,another,"完了","工具","memo","--out",out2.path))
        val desired=File(File(specimens,"pairs"),"${another.take(8)}_${another}_x.sfc"); desired.mkdirs()
        assertFails { OracleMailbox.run(listOf("--oracle-collect",root.path,specimens.path)) }
        assertTrue(desired.isDirectory)
    }
}
