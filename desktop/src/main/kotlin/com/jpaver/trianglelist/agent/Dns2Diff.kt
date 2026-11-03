package com.jpaver.trianglelist.agent

import java.io.File

/**
 * 電子納品支援(DNS2)の DB フォルダ 2 つの違いを、表ごとに「消えた行(-)・増えた行(+)」で出す。
 * 正規の取り込みの前後を比べて、書き込みが何をするかを確かめるための道具(バイトの 16 進ダンプを読み比べない)。
 */
object Dns2Diff {

    fun diff(before: File, after: File): List<String> {
        val out = mutableListOf<String>()
        val names: Set<String> = (before.list().orEmpty().toList() + after.list().orEmpty().toList()).toSortedSet()
        val tables = names.filter { it.endsWith(".DAT", true) }.map { it.dropLast(4) }.toSortedSet()
        for (t in tables) {
            val changed = listOf("DAT", "IDX", "BLB").any { ext -> !sameFile(File(before, "$t.$ext"), File(after, "$t.$ext")) }
            if (!changed) continue
            val a = describe(before, t)
            val b = describe(after, t)
            out += "## $t"
            val bs = b.toSet(); val asSet = a.toSet()
            a.filter { it !in bs }.forEach { out += "- $it" }
            b.filter { it !in asSet }.forEach { out += "+ $it" }
        }
        for (n in names) {
            if (n.substringAfterLast('.').uppercase() in setOf("DAT", "IDX", "BLB")) continue
            val x = File(before, n); val y = File(after, n)
            if (x.isDirectory || y.isDirectory) continue
            if (!sameFile(x, y)) out += "## ファイル $n ${if (x.isFile) x.length() else "なし"} → ${if (y.isFile) y.length() else "なし"}"
        }
        return out
    }

    private fun describe(db: File, t: String): List<String> =
        if (!File(db, "$t.DAT").isFile) listOf("(無い)")
        else runCatching { Dns2Table.open(db, t).describe() }.getOrElse { listOf("(読めない: ${it.message})") }

    private fun sameFile(a: File, b: File) = a.isFile == b.isFile && (!a.isFile || (a.length() == b.length() && a.readBytes().contentEquals(b.readBytes())))
}
