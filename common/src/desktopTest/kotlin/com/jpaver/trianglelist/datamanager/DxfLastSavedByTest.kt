package com.jpaver.trianglelist.datamanager

import kotlin.test.Test
import kotlin.test.assertEquals

class DxfLastSavedByTest {
    /** DWGPROPS COOKIE の グループコード 8(最終保存者)の値 */
    private fun lastSavedBy(): String {
        val lines = StringBuilder().also { DxfObject().dxfobject(it) }.lines()
        val cookie = lines.indexOfFirst { it == "DWGPROPS COOKIE" }
        val i = (cookie until lines.size).first { lines[it].trim() == "8" }
        return lines[i + 1]
    }

    private fun withCompany(v: String?, body: () -> Unit) {
        val old = System.getProperty("aicad.company")
        if (v == null) System.clearProperty("aicad.company") else System.setProperty("aicad.company", v)
        try { body() } finally { if (old == null) System.clearProperty("aicad.company") else System.setProperty("aicad.company", old) }
    }

    @Test
    fun `aicad_company を設定すれば その名前が最終保存者に入る 改行以降は捨てる`() {
        withCompany("サンプル建設") { assertEquals("サンプル建設", lastSavedBy()) }
        withCompany("サンプル建設\n2行目") { assertEquals("サンプル建設", lastSavedBy()) }
    }

    @Test
    fun `未設定なら空`() {
        if (System.getenv("AICAD_COMPANY") != null) return // 環境変数で設定済みの PC では確かめない
        withCompany(null) { assertEquals("", lastSavedBy()) }
    }
}
