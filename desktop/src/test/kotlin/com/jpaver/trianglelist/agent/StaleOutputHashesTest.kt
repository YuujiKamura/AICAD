package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StaleOutputHashesTest {
    private fun root() = Files.createTempDirectory("stale案件").toFile()
    private fun mapping(root: File, sourceNames: List<String> = listOf("正本/図面.tfv"), output: String = "登録/図面.pdf"): File {
        sourceNames.forEach { File(root, it).apply { parentFile.mkdirs(); writeText("正本初期") } }
        File(root, output).apply { parentFile.mkdirs(); writeText("出力初期") }
        return File(root, "対応.tsv").apply { writeText("出力\t正本\t備考\n$output\t${sourceNames.joinToString(";")}\t確認\n", Charsets.UTF_8) }
    }

    @Test fun `正本と出力の全状態と記録有無の直積を判定`() {
        val axes = listOf("変更なし", "変更", "無し")
        for (source in axes) for (output in axes) for (recorded in listOf(false, true)) {
            val root = root()
            try {
                val tsv = mapping(root)
                if (recorded) StaleOutputHashes.record(root, tsv)
                if (source == "変更") File(root, "正本/図面.tfv").writeText("正本変更")
                if (source == "無し") File(root, "正本/図面.tfv").delete()
                if (output == "変更") File(root, "登録/図面.pdf").writeText("出力変更")
                if (output == "無し") File(root, "登録/図面.pdf").delete()
                val expected = when {
                    source == "無し" || output == "無し" -> "ファイルなし"
                    !recorded -> "記録なし"
                    source == "変更" && output == "変更" -> "両方変わっている"
                    source == "変更" -> "古い"
                    output == "変更" -> "出力が手で変わっている"
                    else -> "最新"
                }
                assertEquals(expected, StaleOutputHashes.check(root, tsv).single().state, "$source / $output / 記録=$recorded")
            } finally { root.deleteRecursively() }
        }
    }

    @Test fun `複数正本は全一致と一部変更と欠落を判定`() {
        val root = root()
        try {
            val tsv = mapping(root, listOf("a.tfv", "b.xlsx"))
            StaleOutputHashes.record(root, tsv)
            assertEquals("最新", StaleOutputHashes.check(root, tsv).single().state)
            File(root, "b.xlsx").writeText("changed")
            assertEquals("古い", StaleOutputHashes.check(root, tsv).single().state)
            File(root, "b.xlsx").delete()
            assertEquals("ファイルなし", StaleOutputHashes.check(root, tsv).single().state)
        } finally { root.deleteRecursively() }
    }

    @Test fun `TSVのコメント空行列不足とgsheetと日本語パス`() {
        val root = root()
        try {
            val tsv = mapping(root, listOf("原本/図面.tfv"), "登録/成果.pdf")
            tsv.appendText("\n# コメント\n", Charsets.UTF_8)
            StaleOutputHashes.record(root, tsv)
            val before = StaleOutputHashes.check(root, tsv).single()
            File(root, "原本/図面.tfv").setLastModified(1L)
            assertEquals("最新", StaleOutputHashes.check(root, tsv).single().state)
            assertEquals("確認", before.mapping.note)
            tsv.writeText("出力\t正本\t備考\nx.pdf\tone.tfv\n", Charsets.UTF_8)
            assertFailsWith<IllegalArgumentException> { StaleOutputHashes.check(root, tsv) }
            tsv.writeText("出力\t正本\t備考\nabsent.pdf\tcloud.gsheet\tDrive\n", Charsets.UTF_8)
            assertEquals("対象外(.gsheet)", StaleOutputHashes.check(root, tsv).single().state)
        } finally { root.deleteRecursively() }
    }

    @Test fun `既存記録を保護しforce時だけ上書く`() {
        val root = root()
        try {
            val tsv = mapping(root)
            val record = StaleOutputHashes.record(root, tsv)
            val first = record.readText()
            File(root, "正本/図面.tfv").writeText("変更")
            assertFailsWith<IllegalArgumentException> { StaleOutputHashes.record(root, tsv) }
            assertEquals(first, record.readText())
            StaleOutputHashes.record(root, tsv, force = true)
            assertFalse(first == record.readText())
            assertTrue(StaleOutputHashes.check(root, tsv).single().state == "最新")
        } finally { root.deleteRecursively() }
    }
}
