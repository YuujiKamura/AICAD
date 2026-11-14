package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfArc
import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfEllipse
import com.jpaver.trianglelist.dxf.DxfHatch
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfPointMarker
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.resized
import com.jpaver.trianglelist.dxf.scaled
import com.jpaver.trianglelist.dxf.scaledEntities
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 図形の拡大(DxfScale.kt)が、長さの項目を 1 つも掛け忘れないことを固定する。
 *
 * 図形の実数の項目は下の表で「位置 / 大きさ / そのまま」に分類する。表に無い実数の項目があるとテストが落ちるので、
 * 項目を足した人は分類を決め、DxfScale.kt の関数に足すことになる(2026-11-14 の掛け忘れの再発防止)。
 */
class DxfScaleTest {
    private enum class Kind { POSITION, SIZE, KEEP }

    private val classification: Map<Class<*>, Map<String, Kind>> = mapOf(
        DxfLine::class.java to mapOf("x1" to Kind.POSITION, "y1" to Kind.POSITION, "x2" to Kind.POSITION, "y2" to Kind.POSITION),
        DxfCircle::class.java to mapOf("centerX" to Kind.POSITION, "centerY" to Kind.POSITION, "radius" to Kind.SIZE),
        DxfArc::class.java to mapOf("centerX" to Kind.POSITION, "centerY" to Kind.POSITION, "radius" to Kind.SIZE,
            "startAngle" to Kind.KEEP, "endAngle" to Kind.KEEP),
        DxfLwPolyline::class.java to mapOf("vertices" to Kind.POSITION),
        DxfHatch::class.java to mapOf("vertices" to Kind.POSITION),
        DxfPointMarker::class.java to mapOf("x" to Kind.POSITION, "y" to Kind.POSITION, "rotation" to Kind.KEEP, "scale" to Kind.KEEP),
        DxfEllipse::class.java to mapOf("centerX" to Kind.POSITION, "centerY" to Kind.POSITION, "radiusX" to Kind.SIZE,
            "radiusY" to Kind.SIZE, "rotation" to Kind.KEEP),
        DxfText::class.java to mapOf("x" to Kind.POSITION, "y" to Kind.POSITION, "height" to Kind.SIZE, "rotation" to Kind.KEEP,
            "charWidth" to Kind.SIZE, "charSpacing" to Kind.SIZE),
    )

    private val samples: List<Any> = listOf(
        DxfLine(1.5, 2.5, 3.5, 4.5, color = 3, layer = "L", lineType = 2, lineWidth = 4, sourceId = 9),
        DxfCircle(1.5, 2.5, 3.5, color = 3, layer = "L"),
        DxfArc(1.5, 2.5, 3.5, 30.0, 120.0, color = 3, layer = "L"),
        DxfLwPolyline(listOf(1.5 to 2.5, 3.5 to 4.5, 5.5 to 6.5), isClosed = true, color = 3, layer = "L"),
        DxfHatch(listOf(1.5 to 2.5, 3.5 to 4.5, 5.5 to 6.5), color = 3, layer = "L", solid = true),
        DxfPointMarker(1.5, 2.5, markerCode = 2, rotation = 30.0, scale = 1.25, color = 3, layer = "L"),
        DxfEllipse(1.5, 2.5, 3.5, 4.5, rotation = 30.0, color = 3, layer = "L"),
        DxfText(1.5, 2.5, "白線(実線)", height = 3.5, rotation = 30.0, color = 3, alignH = 1, alignV = 2, layer = "L",
            sourceId = 9, charWidth = 2.75, charSpacing = 0.25, vertical = true),
        DxfText(1.5, 2.5, "NO.22", height = 3.5, charWidth = null, charSpacing = 0.0),
    )

    private val factors = listOf(500.0, 100.0, 1.0, 0.002, 1.2857142857142858)

    private fun isReal(type: Class<*>) =
        type == java.lang.Double.TYPE || type == java.lang.Double::class.java || type == java.lang.Float.TYPE ||
            type == java.lang.Float::class.java || List::class.java.isAssignableFrom(type)

    private fun fieldsOf(c: Class<*>) = c.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }

    private fun scaleAny(o: Any, k: Double): Any = when (o) {
        is DxfLine -> o.scaled(k)
        is DxfCircle -> o.scaled(k)
        is DxfArc -> o.scaled(k)
        is DxfLwPolyline -> o.scaled(k)
        is DxfHatch -> o.scaled(k)
        is DxfPointMarker -> o.scaled(k)
        is DxfEllipse -> o.scaled(k)
        is DxfText -> o.scaled(k)
        else -> fail("拡大の関数が無い図形: ${o.javaClass.simpleName}")
    }

    private fun close(a: Double, b: Double) = abs(a - b) <= 1e-9 * maxOf(1.0, abs(a), abs(b))

    private fun assertField(where: String, kind: Kind, k: Double, before: Any?, after: Any?) {
        val f = if (kind == Kind.KEEP) 1.0 else k
        when (before) {
            null -> assertEquals(null, after, where)
            is Double -> assertTrue(close(before * f, after as Double), "$where: $before → $after (×$f のはず)")
            is List<*> -> {
                val a = after as List<*>
                assertEquals(before.size, a.size, where)
                before.zip(a).forEach { (p, q) ->
                    p as Pair<*, *>; q as Pair<*, *>
                    assertTrue(close(p.first as Double * f, q.first as Double) && close(p.second as Double * f, q.second as Double), "$where: $p → $q (×$f のはず)")
                }
            }
            else -> fail("$where: 型 ${before.javaClass} の比べ方が無い")
        }
    }

    /** 実数の項目は全部、分類表に載っていること(足した項目の掛け忘れを、足した時点で落とす) */
    @Test
    fun everyRealFieldIsClassified() {
        val entityLists = fieldsOf(DxfParseResult::class.java).filter { List::class.java.isAssignableFrom(it.type) }.map { it.name }.toSet()
        for (name in listOf("lines", "circles", "arcs", "lwPolylines", "texts", "hatches", "pointMarkers", "ellipses")) {
            assertTrue(name in entityLists, "DxfParseResult.$name が無い")
        }
        for ((c, table) in classification) {
            val real = fieldsOf(c).filter { isReal(it.type) }.map { it.name }.toSet()
            assertEquals(real, table.keys, "${c.simpleName}: 実数の項目と分類表が合わない(DxfScale.kt と分類表の両方に足す)")
        }
    }

    /** scaled(k): 位置と大きさは k 倍、それ以外は元のまま。図形の種類 × 倍率の全組合せ */
    @Test
    fun scaledMultipliesEveryPositionAndSize() {
        for (sample in samples) for (k in factors) {
            val after = scaleAny(sample, k)
            val table = classification.getValue(sample.javaClass)
            for (f in fieldsOf(sample.javaClass)) {
                val where = "${sample.javaClass.simpleName}.${f.name} ×$k"
                val kind = table[f.name]
                if (kind == null) assertEquals(f.get(sample), f.get(after), where) else assertField(where, kind, k, f.get(sample), f.get(after))
            }
        }
    }

    /** resized(k): 文字の大きさだけ k 倍、位置と向きは元のまま。文字の見本 × 倍率の全組合せ */
    @Test
    fun resizedMultipliesOnlyTextSize() {
        val table = classification.getValue(DxfText::class.java)
        for (sample in samples.filterIsInstance<DxfText>()) for (k in factors) {
            val after = sample.resized(k)
            for (f in fieldsOf(DxfText::class.java)) {
                val where = "DxfText.${f.name} resized ×$k"
                when (table[f.name]) {
                    Kind.SIZE -> assertField(where, Kind.SIZE, k, f.get(sample), f.get(after))
                    else -> assertEquals(f.get(sample), f.get(after), where)
                }
            }
        }
    }

    /** 図面全体の拡大: どの種類の図形も 1 つずつ入れて、全部が同じ関数で拡大されること */
    @Test
    fun scaledEntitiesCoversEveryEntityList() {
        val p = DxfParseResult(
            lines = samples.filterIsInstance<DxfLine>(), circles = samples.filterIsInstance<DxfCircle>(),
            arcs = samples.filterIsInstance<DxfArc>(), lwPolylines = samples.filterIsInstance<DxfLwPolyline>(),
            texts = samples.filterIsInstance<DxfText>(), hatches = samples.filterIsInstance<DxfHatch>(),
            pointMarkers = samples.filterIsInstance<DxfPointMarker>(), ellipses = samples.filterIsInstance<DxfEllipse>(),
        )
        for (k in factors) {
            val q = p.scaledEntities(k)
            val before = p.lines + p.circles + p.arcs + p.lwPolylines + p.texts + p.hatches + p.pointMarkers + p.ellipses
            val after = q.lines + q.circles + q.arcs + q.lwPolylines + q.texts + q.hatches + q.pointMarkers + q.ellipses
            assertEquals(samples.size, before.size, "見本に無い種類の図形がある")
            assertEquals(before.map { scaleAny(it, k) }, after, "scaledEntities ×$k")
        }
    }
}
