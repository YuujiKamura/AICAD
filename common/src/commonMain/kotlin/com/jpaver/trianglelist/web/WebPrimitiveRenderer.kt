package com.jpaver.trianglelist.web

import com.example.trilib.PointXY
import com.jpaver.trianglelist.datamanager.CsvCodec
import com.jpaver.trianglelist.editmodel.Deduction
import com.jpaver.trianglelist.editmodel.DeductionList
import com.jpaver.trianglelist.editmodel.EditList
import com.jpaver.trianglelist.editmodel.CycleShape
import com.jpaver.trianglelist.editmodel.Rectangle
import com.jpaver.trianglelist.editmodel.Triangle
import com.jpaver.trianglelist.editmodel.TriangleList
import com.jpaver.trianglelist.editmodel.isCollide
import com.jpaver.trianglelist.label.DimensionLayout
import com.jpaver.trianglelist.label.DimensionPlacement
import com.jpaver.trianglelist.setDimPath
import com.jpaver.trianglelist.setLengthStr

/**
 * Web 段階1 (insight #60/#61): CSV → 描画プリミティブ JSON。
 */
object WebPrimitiveRenderer {

    const val DEFAULT_TEXT_SIZE = 0.25f
    const val APP_DEFAULT_TEXT_SIZE = 30f

    fun renderCsv(csv: String, scale: Float): String = renderCsv(csv, scale, "", 125f)

    fun renderCsv(
        csv: String,
        scale: Float,
        overridesJson: String = "",
        thresholdAngle: Float = 125f,
        applyCentering: Boolean = true // 未使用だが JS 境界互換のため残す
    ): String {
        val doc = CsvCodec.parse(csv)
        val trilist = CsvCodec.build(doc)
        if (scale != 1f && scale > 0f) trilist.setScale(PointXY(0f, 0f), scale)
        
        val sizeRatio = (doc.textSize?.takeIf { it > 0f } ?: APP_DEFAULT_TEXT_SIZE) / APP_DEFAULT_TEXT_SIZE
        val effScale = if (scale > 0f) scale else 1f
        val textSize = DEFAULT_TEXT_SIZE * sizeRatio * effScale
        val mixed = CsvCodec.buildMixed(doc, trilist, effScale)
        WebOverrides.applyJson(mixed, overridesJson)
        trilist.arrangePointNumbers()
        return render(mixed, textSize, CsvCodec.buildDeductions(doc), effScale, trilist.sokutenListVector, thresholdAngle)
    }

    fun render(trilist: TriangleList, textSize: Float): String {
        val mixed = EditList<CycleShape>()
        for (i in 1..trilist.size()) mixed.add(trilist.getBy(i))
        return render(mixed, textSize, DeductionList(), 1f)
    }

    fun render(
        list: EditList<CycleShape>,
        textSize: Float,
        dedlist: DeductionList = DeductionList(),
        scale: Float = 1f,
        sokutenListVector: Int = 0,
        thresholdAngle: Float = 125f
    ): String {
        val sb = StringBuilder()
        sb.append('[')
        var first = true
        fun item(json: String) {
            if (!first) sb.append(',')
            sb.append(json)
            first = false
        }

        // 段階0: textSize 配布
        list.forEachItem { obj ->
            obj.applyDimTextSize(textSize)
            // 閾値を動的配布 (CycleShape 経由)
            obj.dimThresholdAngle = thresholdAngle
        }

        // 段階1a: 塗り (N 角形を v[0] 起点の扇に分解、Triangle=1 三角・Rectangle=2 三角 統一処理)
        list.forEachItemIndexed { num, obj ->
            val verts = obj.vertices()
            if (verts.size < 3) return@forEachItemIndexed
            for (i in 1 until verts.size - 1) {
                val a = verts[0]; val b = verts[i]; val c = verts[i + 1]
                item(
                    """{"type":"fill","layer":"fill","x1":${a.x},"y1":${a.y},"x2":${b.x},"y2":${b.y},"x3":${c.x},"y3":${c.y},"color":${obj.mycolor},"tri":$num}"""
                )
            }
        }

        // 段階1b: 辺 + 寸法 + 番号サークル + 番号テキスト
        val effScale = if (scale > 0f) scale else 1f
        list.forEachItemIndexed { num, obj ->
            // 辺
            for (side in 0 until obj.sideCount) {
                val ln = obj.getLine(side)
                item(line(ln.left, ln.right, "tri", ""","tri":$num,"side":$side"""))
            }
            // 寸法
            for (spec in obj.emitDimensionSpecs(effScale, sokutenListVector)) {
                item(dimText(spec.text, spec.place, spec.angle, textSize, num, spec.side, spec.h, spec.v))
                if (spec.emitFlag) item(line(spec.place.pointA, spec.place.pointB, "dim"))
            }
            // Rectangle 専用: meta perp 識別子 + guide 線
            if (obj is Rectangle) {
                // 垂線・ガイド・直角マーカーは Rectangle に問い合わせるだけ (描画ロジックを露出させない)
                item("""{"type":"meta","kind":"perp","tri":$num,"perpFrom":"${obj.perpFrom}"}""")
                obj.getGuideLine()?.let { item(line(it.left, it.right, "guide")) }
                val (raA, raB) = obj.getRightAngleMark()
                item(line(raA.left, raA.right, "ra"))
                item(line(raB.left, raB.right, "ra"))
            }
            // 番号位置
            val center = obj.pointNumberAnchor()
            val circleR = textSize * 0.85f
            item("""{"type":"circle","layer":"num","cx":${center.x},"cy":${center.y},"r":$circleR,"tri":$num}""")
            item(text(num.toString(), center, 0.0, textSize, 2, "num", ""","tri":$num"""))

            // 引き出し矢印: 番号位置が図形外なら幾何中心から矢印を引く (kind 不問)。
            // Rectangle は pointNumberAnchor()=centroid() なので必ず内部、矢印は描かれない。
            if (!obj.containsPoint(center)) {
                val pc = obj.centroid()
                val pn = center
                val pnOffsetToC = pn.offset(pc, (circleR * 1.1f).toDouble())
                val arrowTail = pc.offset(pn, pc.lengthTo(pnOffsetToC) * 0.3).rotate(pc, 10.0)
                item(line(pc, pnOffsetToC, "num"))
                item(line(pc, arrowTail, "num"))
            }
        }

        // Deduction overlay
        if (dedlist.size() > 0) {
            val dedModel = dedlist.clone()
            dedModel.scale(PointXY(0f, 0f), effScale, -effScale)
            for (n in 1..dedModel.size()) renderDeduction(dedModel.get(n), textSize, effScale, ::item)
        }

        sb.append(']')
        return sb.toString()
    }

    private fun renderDeduction(ded: Deduction, textSize: Float, scale: Float, item: (String) -> Unit) {
        val infoStrLength = ded.infoStr.length * textSize + 0.3f
        val point = ded.point
        val pointFlag = ded.pointFlag
        val tag = ""","ded":${ded.num}"""

        item(line(point, pointFlag, "ded", tag))
        if (point.x <= pointFlag.x) {
            item(dedTextAndLine(ded.infoStr, pointFlag, pointFlag.plus((infoStrLength).toDouble(), 0.0), textSize, tag))
        } else {
            item(dedTextAndLine(ded.infoStr, pointFlag.plus((-ded.getInfo().length * textSize).toDouble(), 0.0), pointFlag, textSize, tag))
        }

        if (ded.type == "Circle") {
            item("""{"type":"circle","layer":"ded","cx":${point.x},"cy":${point.y},"r":${ded.lengthX / 2 * scale}$tag}""")
        }
        if (ded.type == "Box") {
            ded.shapeAngle = -ded.shapeAngle
            ded.setBox(scale.toDouble())
            item(line(ded.pLTop, ded.pLBtm, "ded", tag))
            item(line(ded.pLTop, ded.pRTop, "ded", tag))
            item(line(ded.pRTop, ded.pRBtm, "ded", tag))
            item(line(ded.pLBtm, ded.pRBtm, "ded", tag))
        }
    }

    private fun dedTextAndLine(st: String, p1: PointXY, p2: PointXY, textSize: Float, tag: String = ""): String =
        text(st, p1.plus(textSize.toDouble(), textSize.toDouble() * 0.2), 0.0, textSize, 1, "ded", ""","alignH":0$tag""") +
            "," + line(p1, p2, "ded", tag)

    private fun line(p1: PointXY, p2: PointXY, layer: String, extra: String = ""): String =
        """{"type":"line","layer":"$layer","x1":${p1.x},"y1":${p1.y},"x2":${p2.x},"y2":${p2.y}$extra}"""

    private fun dimText(str: String, place: DimensionPlacement, angle: Double, textSize: Float, tri: Int, side: Int, h: Int, v: Int): String =
        text(str, place.dimpoint, angle, textSize, place.verticalDxf, "dim", ""","tri":$tri,"side":$side,"h":$h,"v":$v""")

    private fun text(str: String, p: PointXY, angle: Double, size: Float, align: Int, layer: String, extra: String = ""): String =
        """{"type":"text","layer":"$layer","text":"${escapeJson(str)}","x":${p.x},"y":${p.y},"angle":$angle,"size":$size,"align":$align$extra}"""

    private fun escapeJson(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u" + c.code.toString(16).padStart(4, '0')) else sb.append(c)
            }
        }
        return sb.toString()
    }
}
