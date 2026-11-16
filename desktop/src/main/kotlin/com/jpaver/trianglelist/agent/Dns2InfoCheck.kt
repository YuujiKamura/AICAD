package com.jpaver.trianglelist.agent

import java.io.File

/**
 * デキスパート電子納品支援の「情報チェック」のうち、図面の基準点情報を DB だけで確かめる(読むだけ)。
 *
 * デキスパートの規則(2026-11-16、DSS017 の情報チェック結果 PDF で確認):
 *   平面図(図面種類 PL)は「測地系」と「基準点情報 緯度・経度」、または「基準点情報 平面直角座標」が要る。
 *   基準点の表(`*_CtrlPts`)に緯度・経度の欠けた行が 1 つでもあると、その図面は緯度・経度・平面直角座標の 5 項目すべてが
 *   「入力しなければなりません」になる(緯度・経度の入った行が別にあっても)。
 *   横断図(CS)は空の行があっても出なかった(同じ DB の横断図(1)(2))。
 * 再確認の条件: デキスパートの版が変わったら、同じ形の DB で情報チェックを掛け直して規則を確かめる。
 */
object Dns2InfoCheck {

    /** 値の無い行を持ってはいけない副の表(表名の後ろ)。平面直角座標(_PlnCrdnt)は空の行があっても通る(発注図の行で確認) */
    val POINT_TABLES = setOf("_CtrlPts")

    /** 基準点が要る図面種類 */
    private val NEEDS_POINT = setOf("PL")

    private val DRAW_TABLES = mapOf(2 to "DrawS02", 6 to "DrawF02")

    data class Problem(val docId: Int, val name: String, val message: String)

    /** InfoID 以外の値がすべて空の行か */
    fun isEmptyRow(values: Map<String, Any?>): Boolean =
        values.filterKeys { it != "InfoID" }.values.all { v -> v == null || (v is String && v.isBlank()) || (v is ByteArray && String(v).isBlank()) }

    private fun filled(v: Any?) = v != null && !(v is String && v.isBlank())

    fun check(db: File): List<Problem> {
        val docs = Dns2Table.open(db, "Docs").rows().map { it.values }
        val kinds = Dns2Table.open(db, "DrawKindInfo").rows().associate { it.values["ID"] as Int to (it.values["DrawKind"] as String?)?.trim() }
        val out = mutableListOf<Problem>()
        for ((type, table) in DRAW_TABLES) {
            if (!File(db, "$table.DAT").isFile) continue
            val infos = Dns2Table.open(db, table).rows().associateBy { it.values["InfoID"] as Int }
            val ctrl = Dns2Table.open(db, table + "_CtrlPts").rows().groupBy { it.values["InfoID"] as Int }
            val plane = Dns2Table.open(db, table + "_PlnCrdnt").rows().groupBy { it.values["InfoID"] as Int }
            for (d in docs.filter { it["DocType"] == type }) {
                val infoId = d["InfoID"] as Int
                val info = infos[infoId]?.values ?: continue
                if (kinds[info["DrawID"] as Int?] !in NEEDS_POINT) continue
                val name = (info["Name"] as String?)?.trim() ?: ""
                val docId = d["DocID"] as Int
                val pts = ctrl[infoId].orEmpty().map { it.values }
                val planes = plane[infoId].orEmpty().map { it.values }.filter { !isEmptyRow(it) }
                val latLonOk = pts.isNotEmpty() && pts.all { filled(it["Latitude"]) && filled(it["Longitude"]) } && filled(info["SurveyCode"])
                val planeOk = planes.isNotEmpty() && planes.all { filled(it["Number"]) && filled(it["X"]) && filled(it["Y"]) }
                if (latLonOk || planeOk) continue
                val why = when {
                    pts.any { !filled(it["Latitude"]) || !filled(it["Longitude"]) } -> "基準点の表に緯度・経度の無い行がある(${pts.count { !filled(it["Latitude"]) || !filled(it["Longitude"]) }} 行)"
                    pts.isEmpty() && planes.isEmpty() -> "基準点(緯度・経度か平面直角座標)が無い"
                    !filled(info["SurveyCode"]) -> "測地系が無い"
                    else -> "平面直角座標の行に欠けがある"
                }
                out += Problem(docId, name, why)
            }
        }
        return out
    }

    /**
     * 図面の基準点の表から、値の無い行を削除済みにする(書く)。どの書類にも使われていない InfoID の行(雛形の 1 番など)は触らない。
     * 戻り値 = 報告の行
     */
    fun dropEmptyPointRows(dns2: File): List<String> {
        val db = File(dns2, "DB")
        val docs = Dns2Table.open(db, "Docs").rows().map { it.values }
        val out = mutableListOf<String>()
        for ((type, table) in DRAW_TABLES) {
            if (!File(db, "$table.DAT").isFile) continue
            val used = docs.filter { it["DocType"] == type }.associate { it["InfoID"] as Int to it["DocID"] as Int }
            for (sub in POINT_TABLES) {
                val t = Dns2Table.open(db, table + sub)
                var n = 0
                for (r in t.rows()) {
                    val docId = used[r.values["InfoID"] as Int] ?: continue
                    if (!isEmptyRow(r.values)) continue
                    t.delete(r.recId); n++
                    out += "空の行を削除: $table$sub recId=${r.recId} (書類 $docId)"
                }
                if (n > 0) t.save()
            }
        }
        if (out.isEmpty()) out += "空の行は無い"
        return out
    }
}
