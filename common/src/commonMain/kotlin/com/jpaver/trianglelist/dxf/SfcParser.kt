package com.jpaver.trianglelist.dxf

/**
 * SFC (ISO-10303-21) ファイル解析クラス
 * SfcWriter の出力に対応した読み込み機能を提供し、DxfParseResult に変換する
 */
class SfcParser {
    fun parse(sfcText: String, strict: Boolean = false): DxfParseResult {
        val validationErrors = validate(sfcText)
        if (strict && validationErrors.isNotEmpty()) {
            throw IllegalArgumentException("SFC Integrity Validation Failed:\n" + validationErrors.joinToString("\n"))
        }

        val lines = mutableListOf<DxfLine>()
        val circles = mutableListOf<DxfCircle>()
        val arcs = mutableListOf<DxfArc>()
        val lwPolylines = mutableListOf<DxfLwPolyline>()
        val texts = mutableListOf<DxfText>()
        val hatches = mutableListOf<DxfHatch>()
        val pointMarkers = mutableListOf<DxfPointMarker>()
        val ellipses = mutableListOf<DxfEllipse>()
        val preservedSfcFeatures = mutableListOf<DxfSfcFeature>()
        val unsupportedSfcFeatureCounts = mutableMapOf<String, Int>()

        var drawingScaleDenominator: Float? = null

        // コマンドは #番号 = コマンド名(引数リスト) の形式
        val commandRegex = Regex("""#\d+\s*=\s*(\w+)\((.*)\)""")

        val hiddenLayers = mutableSetOf<String>()
        var layerSeq = 1
        val locates = mutableMapOf<String, SfigLocate>()
        var sheetWidth: Double? = null
        var sheetHeight: Double? = null

        // Pass 1: レイヤ表示フラグ、ビューポート配置 (sfig_locate)、図面シート (drawing_sheet) の事前収集
        sfcText.lines().forEach { line ->
            val trimmed = line.trim()
            val match = commandRegex.find(trimmed) ?: return@forEach
            val featureName = match.groupValues[1]
            val args = parseArgs(match.groupValues[2])
            if (args.isEmpty()) return@forEach

            when (featureName) {
                "layer_feature" -> {
                    val name = args[0]
                    val vis = if (args.size > 1) args[1] else "1"
                    if (vis == "0") {
                        hiddenLayers.add(layerSeq.toString())
                        hiddenLayers.add(name)
                    }
                    layerSeq++
                }
                "sfig_locate_feature" -> {
                    // parent, name, x, y, rot, sx, sy
                    if (args.size >= 7) {
                        locates[args[1]] = SfigLocate(
                            parent = args[0],
                            x = args[2].toDoubleOrNull() ?: 0.0,
                            y = args[3].toDoubleOrNull() ?: 0.0,
                            rot = args[4].toDoubleOrNull() ?: 0.0,
                            sx = args[5].toDoubleOrNull() ?: 1.0,
                            sy = args[6].toDoubleOrNull() ?: 1.0
                        )
                    }
                }
                "drawing_sheet_feature" -> {
                    // name, flag1, flag2, width, height
                    if (args.size >= 5) {
                        sheetWidth = args[3].toDoubleOrNull()
                        sheetHeight = args[4].toDoubleOrNull()
                    }
                }
                "text_string_feature" -> {
                    if (args.size >= 4) {
                        extractDrawingScale(args[3])?.let {
                            if (drawingScaleDenominator == null) drawingScaleDenominator = it
                        }
                    }
                }
            }
        }

        var currentSfig = "ROOT"

        // Compose nested sfig placements as affine maps. Parent is applied after the child-local map.
        data class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val tx: Double, val ty: Double)
        data class PointTransform(val x: Double, val y: Double, val appliedRotation: Double)
        val identity = Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

        fun affineFor(name: String, visiting: Set<String> = emptySet()): Affine {
            if (name in visiting) return identity
            val loc = locates[name] ?: return identity
            val rad = Math.toRadians(loc.rot)
            val cosT = kotlin.math.cos(rad); val sinT = kotlin.math.sin(rad)
            val local = Affine(cosT * loc.sx, -sinT * loc.sy, sinT * loc.sx, cosT * loc.sy, loc.x, loc.y)
            val parent = loc.parent.takeIf { it.isNotBlank() && it != "0" }?.let { affineFor(it, visiting + name) } ?: identity
            return Affine(
                parent.a * local.a + parent.b * local.c,
                parent.a * local.b + parent.b * local.d,
                parent.c * local.a + parent.d * local.c,
                parent.c * local.b + parent.d * local.d,
                parent.a * local.tx + parent.b * local.ty + parent.tx,
                parent.c * local.tx + parent.d * local.ty + parent.ty
            )
        }

        fun activeAffine(): Affine? {
            val transform = affineFor(currentSfig)
            return transform.takeIf { it.a != 1.0 || it.b != 0.0 || it.c != 0.0 || it.d != 1.0 || it.tx != 0.0 || it.ty != 0.0 }
        }

        fun normalizeAngle(degrees: Double): Double {
            val value = ((degrees % 360.0) + 360.0) % 360.0
            return if (value == 0.0) 0.0 else value
        }
        fun addAppliedRotation(ownAngle: Double, transform: PointTransform) = normalizeAngle(ownAngle + transform.appliedRotation)
        fun transformBy(px: Double, py: Double, affine: Affine): PointTransform {
            val angle = Math.toDegrees(kotlin.math.atan2(affine.c, affine.a))
            return PointTransform(affine.a * px + affine.b * py + affine.tx, affine.c * px + affine.d * py + affine.ty, angle)
        }

        fun transformPoint(px: Double, py: Double): PointTransform {
            activeAffine()?.let { return transformBy(px, py, it) }
            val sw = sheetWidth
            val sh = sheetHeight
            if (sw != null && sh != null && px in -10.0..(sw + 30.0) && py in -10.0..(sh + 30.0)) {
                return PointTransform(px, py, 0.0)
            }
            if (px < 0.0 && py < -100000.0) {
                val vpLoc = locates["ビューポート1"] ?: locates.values.firstOrNull { it.x != 0.0 && it.y != 0.0 }
                if (vpLoc != null) return PointTransform(px * vpLoc.sx + vpLoc.x, py * vpLoc.sy + vpLoc.y, 0.0)
            }
            val scale = if (drawingScaleDenominator != null && drawingScaleDenominator!! > 0f) 1.0 / drawingScaleDenominator!!.toDouble() else 0.002
            if (px > 1000.0 || py > 1000.0 || px < -1000.0 || py < -1000.0) return PointTransform(px * scale, py * scale, 0.0)
            return PointTransform(px, py, 0.0)
        }
        fun transformAxis(dim: Double, px: Double, py: Double, horizontal: Boolean): Double {
            activeAffine()?.let { return dim * if (horizontal) kotlin.math.hypot(it.a, it.c) else kotlin.math.hypot(it.b, it.d) }
            val sw = sheetWidth
            val sh = sheetHeight
            if (sw != null && sh != null && px in -10.0..(sw + 30.0) && py in -10.0..(sh + 30.0)) return dim
            if (px < 0.0 && py < -100000.0) {
                val vpLoc = locates["ビューポート1"] ?: locates.values.firstOrNull { it.x != 0.0 && it.y != 0.0 }
                if (vpLoc != null) return dim * if (horizontal) vpLoc.sx else vpLoc.sy
            }
            val scale = if (drawingScaleDenominator != null && drawingScaleDenominator!! > 0f) 1.0 / drawingScaleDenominator!!.toDouble() else 0.002
            return if (px > 1000.0 || py > 1000.0 || px < -1000.0 || py < -1000.0) dim * scale else dim
        }

        fun transformDim(dim: Double, px: Double, py: Double): Double {
            activeAffine()?.let { return dim * kotlin.math.hypot(it.b, it.d) }
            val sw = sheetWidth
            val sh = sheetHeight
            if (sw != null && sh != null && px in -10.0..(sw + 30.0) && py in -10.0..(sh + 30.0)) return dim
            if (px < 0.0 && py < -100000.0) {
                val vpLoc = locates["ビューポート1"] ?: locates.values.firstOrNull { it.x != 0.0 && it.y != 0.0 }
                if (vpLoc != null) return dim * vpLoc.sy
            }
            val scale = if (drawingScaleDenominator != null && drawingScaleDenominator!! > 0f) 1.0 / drawingScaleDenominator!!.toDouble() else 0.002
            return if (px > 1000.0 || py > 1000.0 || px < -1000.0 || py < -1000.0) dim * scale else dim
        }

        val sw = sheetWidth
        val sh = sheetHeight
        fun isPointInSheet(px: Double, py: Double): Boolean {
            if (sw == null || sh == null) return true
            return px in -50.0..(sw + 50.0) && py in -50.0..(sh + 50.0)
        }

        // SXF の複合図形は「要素群 → sfig_org_feature(名前)」の順で、sfig_org が直前の要素群を
        // 閉じる。各行の所属部分図 = その行より後ろで最初に現れる sfig_org の名前 (無ければ ROOT)。
        val allLines = sfcText.lines()
        val compositeMembersById = collectCompositeMembers(allLines, commandRegex)
        // fill_area_style_colour_feature の外形の番号 = ファイル中の composite_curve_org_feature の通し番号(1 から)。
        // CADWe'll の SFC(横断図(1) 2026-11-12: 塗り 6 件が '1'〜'6'、背景の Area_control が '7')と山口県の公開 SFC で確認
        val compositeOrder = allLines.mapNotNull { l ->
            val m = commandRegex.find(l.trim()) ?: return@mapNotNull null
            if (m.groupValues[1] == "composite_curve_org_feature") Regex("""#(\d+)\s*=""").find(l)?.groupValues?.get(1)?.toIntOrNull() else null
        }
        val ownerOf = arrayOfNulls<String>(allLines.size)
        run {
            var next = "ROOT"
            for (i in allLines.indices.reversed()) {
                val m = commandRegex.find(allLines[i].trim())
                if (m != null && m.groupValues[1] == "sfig_org_feature") {
                    parseArgs(m.groupValues[2]).firstOrNull()?.let { next = it }
                }
                ownerOf[i] = next
            }
        }

        // Pass 2: エンティティの解析と座標変換
        allLines.forEachIndexed forEach@{ lineIndex, line ->
            currentSfig = ownerOf[lineIndex] ?: "ROOT"
            val trimmed = line.trim()
            val match = commandRegex.find(trimmed) ?: return@forEach
            val featureName = match.groupValues[1]
            val argsStr = match.groupValues[2]

            val args = parseArgs(argsStr)
            if (args.isEmpty()) return@forEach
            val sourceId = Regex("""#(\d+)\s*=""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()

            when (featureName) {
                "line_feature" -> {
                    // 'layer','color','linetype','linewidth','x1','y1','x2','y2'
                    if (args.size >= 8) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val rawX1 = args[4].toDoubleOrNull() ?: 0.0
                        val rawY1 = args[5].toDoubleOrNull() ?: 0.0
                        val rawX2 = args[6].toDoubleOrNull() ?: 0.0
                        val rawY2 = args[7].toDoubleOrNull() ?: 0.0
                        val (x1, y1) = transformPoint(rawX1, rawY1)
                        val (x2, y2) = transformPoint(rawX2, rawY2)
                        val len = kotlin.math.hypot(x2 - x1, y2 - y1)
                        if (sw != null && (!isPointInSheet(x1, y1) || !isPointInSheet(x2, y2) || len > 1050.0)) return@forEach
                        lines.add(DxfLine(x1, y1, x2, y2, color = sfcColorToAci(sfcColor), layer = layer,
                            lineType = args[2].toIntOrNull() ?: 1, lineWidth = args[3].toIntOrNull() ?: 0, sourceId = sourceId))
                    }
                }
                "circle_feature" -> {
                    // 'layer','color','linetype','linewidth','x','y','r'
                    if (args.size >= 7) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val rawCx = args[4].toDoubleOrNull() ?: 0.0
                        val rawCy = args[5].toDoubleOrNull() ?: 0.0
                        val rawR = args[6].toDoubleOrNull() ?: 0.0
                        val (cx, cy) = transformPoint(rawCx, rawCy)
                        val r = transformDim(rawR, rawCx, rawCy)
                        if (sw != null && (!isPointInSheet(cx, cy) || r > 500.0)) return@forEach
                        circles.add(DxfCircle(cx, cy, r, color = sfcColorToAci(sfcColor), layer = layer,
                            lineType = args[2].toIntOrNull() ?: 1, lineWidth = args[3].toIntOrNull() ?: 0, sourceId = sourceId))
                    }
                }
                "arc_feature" -> {
                    // 'layer','color','linetype','linewidth','x','y','r','direction(0=反時計 1=時計)','start','end'
                    if (args.size >= 10) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val rawCx = args[4].toDoubleOrNull() ?: 0.0
                        val rawCy = args[5].toDoubleOrNull() ?: 0.0
                        val rawR = args[6].toDoubleOrNull() ?: 0.0
                        val ccw = args[7] == "0" // 向きの印: 0=反時計回り 1=時計回り (CADWe'll の SXF 出力と tfv の突き合わせで確認 2026-11-03)
                        val a1 = args[8].toDoubleOrNull() ?: 0.0
                        val a2 = args[9].toDoubleOrNull() ?: 0.0
                        val centerTransform = transformPoint(rawCx, rawCy)
                        val (cx, cy) = centerTransform
                        val r = transformDim(rawR, rawCx, rawCy)
                        if (sw != null && (!isPointInSheet(cx, cy) || r > 500.0)) return@forEach
                        // DxfArc は反時計回りの start→end。時計回りは始終を入れ替える
                        val start = addAppliedRotation(a1, centerTransform)
                        val end = addAppliedRotation(a2, centerTransform)
                        arcs.add(DxfArc(cx, cy, r, if (ccw) start else end, if (ccw) end else start, color = sfcColorToAci(sfcColor), layer = layer,
                            lineType = args[2].toIntOrNull() ?: 1, lineWidth = args[3].toIntOrNull() ?: 0, sourceId = sourceId))
                    }
                }
                "polyline_feature" -> {
                    // 'layer','color','linetype','linewidth','count','(x1,x2,...)','(y1,y2,...)'
                    if (args.size >= 7) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val xsStr = args[5].trim().removePrefix("(").removeSuffix(")")
                        val ysStr = args[6].trim().removePrefix("(").removeSuffix(")")
                        val xs = xsStr.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                        val ys = ysStr.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                        val count = minOf(xs.size, ys.size)
                        if (count > 0) {
                            val vertices = (0 until count).map {
                                transformPoint(xs[it], ys[it]).let { point -> point.x to point.y }
                            }
                            if (sw != null && vertices.any { !isPointInSheet(it.first, it.second) }) return@forEach
                            val isClosed = count > 2 &&
                                kotlin.math.abs(vertices.first().first - vertices.last().first) < 1e-3 &&
                                kotlin.math.abs(vertices.first().second - vertices.last().second) < 1e-3
                            lwPolylines.add(DxfLwPolyline(
                                vertices = vertices,
                                isClosed = isClosed,
                                color = sfcColorToAci(sfcColor),
                                layer = layer,
                                lineType = args[2].toIntOrNull() ?: 1,
                                lineWidth = args[3].toIntOrNull() ?: 0,
                                sourceId = sourceId
                            ))
                        }
                    }
                }
                "text_string_feature" -> {
                    // 'layer','color','font','text','x','y','height','width','spacing','angle','slant','align','dir'
                    // SXF: 文字範囲高・文字範囲幅は文字列全体の矩形。縦書き(dir=2)は 高さ = 列の長さ、幅 = 字の幅
                    if (args.size >= 13) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val text = args[3]
                        val rawX = args[4].toDoubleOrNull() ?: 0.0
                        val rawY = args[5].toDoubleOrNull() ?: 0.0
                        val rawHeight = args[6].toDoubleOrNull() ?: 1.0
                        val rawWidth = args[7].toDoubleOrNull() ?: 1.0
                        val rawRotation = args[9].toDoubleOrNull() ?: 0.0
                        val alignTenkey = args[11].toIntOrNull() ?: 2
                        val dir = args[12].toIntOrNull() ?: 1

                        val pointTransform = transformPoint(rawX, rawY)
                        val (x, y) = pointTransform
                        val rotation = addAppliedRotation(rawRotation, pointTransform)
                        val rawSpacing = args[8].toDoubleOrNull() ?: 0.0
                        val vertical = dir == 2
                        val fixedRawHeight = if (vertical && rawWidth > 0.0) {
                            rawWidth
                        } else if (vertical && rawHeight > 500.0 && text.isNotEmpty()) {
                            rawHeight / text.length
                        } else if (rawHeight > 1000.0 && rawWidth in 100.0..500.0) {
                            rawWidth
                        } else {
                            rawHeight
                        }
                        val height = transformDim(fixedRawHeight, rawX, rawY)
                        val (alignH, alignV) = tenkeyToAlign(alignTenkey)

                        if (sw != null && (!isPointInSheet(x, y) || height > 25.0)) return@forEach
                        val weights = text.sumOf { c -> if (c.code in 0x20..0x7E || c.code in 0xFF61..0xFF9F) 0.5 else 1.0 }
                        val rawCharWidth = if (!vertical && weights > 0.0) (rawWidth - rawSpacing * (text.length - 1).coerceAtLeast(0)) / weights else rawWidth
                        texts.add(DxfText(
                            x = x, y = y, text = text, height = height, rotation = rotation,
                            color = sfcColorToAci(sfcColor), alignH = alignH, alignV = alignV, layer = layer, sourceId = sourceId,
                            charWidth = rawCharWidth.takeIf { it > 0.0 }?.let { transformDim(it, rawX, rawY) },
                            charSpacing = transformDim(rawSpacing, rawX, rawY),
                            vertical = vertical,
                        ))
                    }
                }
                "point_marker_feature" -> {
                    // OCF SXF reference book 2011, p.3-19: marker scale is paper-space and ignores sfig scale.
                    if (args.size >= 7) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val marker = transformPoint(args[2].toDoubleOrNull() ?: 0.0, args[3].toDoubleOrNull() ?: 0.0)
                        if (sw != null && !isPointInSheet(marker.x, marker.y)) return@forEach
                        pointMarkers += DxfPointMarker(
                            x = marker.x, y = marker.y, markerCode = args[4].toIntOrNull() ?: return@forEach,
                            rotation = addAppliedRotation(args[5].toDoubleOrNull() ?: 0.0, marker),
                            scale = args[6].toDoubleOrNull() ?: 1.0,
                            color = sfcColorToAci(args[1].toIntOrNull() ?: 1), layer = layer, sourceId = sourceId
                        )
                    }
                }
                "ellipse_feature" -> {
                    if (args.size >= 9) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val rawX = args[4].toDoubleOrNull() ?: 0.0; val rawY = args[5].toDoubleOrNull() ?: 0.0
                        val center = transformPoint(rawX, rawY)
                        if (sw != null && (!isPointInSheet(center.x, center.y))) return@forEach
                        ellipses += DxfEllipse(
                            center.x, center.y,
                            transformAxis(args[6].toDoubleOrNull() ?: 0.0, rawX, rawY, true),
                            transformAxis(args[7].toDoubleOrNull() ?: 0.0, rawX, rawY, false),
                            addAppliedRotation(args[8].toDoubleOrNull() ?: 0.0, center),
                            color = sfcColorToAci(args[1].toIntOrNull() ?: 1), layer = layer,
                            lineType = args[2].toIntOrNull() ?: 1, lineWidth = args[3].toIntOrNull() ?: 0, sourceId = sourceId
                        )
                    }
                }
                "fill_area_style_colour_feature", "fill_area_style_hatching_feature", "fill_area_style_tiles_feature", "composite_curve_org_feature", "externally_defined_hatch_feature", "drawing_attribute_feature" -> {
                    val layer = if (featureName in setOf("composite_curve_org_feature", "drawing_attribute_feature")) null else args[0]
                    if (layer != null && layer in hiddenLayers) return@forEach
                    val colorIndex = when (featureName) {
                        "composite_curve_org_feature" -> 0
                        "fill_area_style_tiles_feature" -> 2
                        else -> 1
                    }
                    var preservedArguments = argsStr
                    if (featureName == "fill_area_style_hatching_feature") {
                        preservedArguments = SfcFeatureArguments.mapHatchPatterns(preservedArguments) { hatchColor, hatchLineType, hatchLineWidth, x, y, spacing, angle ->
                            val point = transformPoint(x, y)
                            listOf(hatchColor.toDouble(), hatchLineType.toDouble(), hatchLineWidth.toDouble(), point.x, point.y, transformDim(spacing, x, y), addAppliedRotation(angle, point))
                        }
                    }
                    if (featureName == "fill_area_style_tiles_feature") {
                        val values = SfcFeatureArguments.values(preservedArguments)
                        val updates = mutableMapOf<Int, String>()
                        val x = values.getOrNull(3)?.toDoubleOrNull()
                        val y = values.getOrNull(4)?.toDoubleOrNull()
                        if (x != null && y != null) {
                            val point = transformPoint(x, y)
                            updates[3] = point.x.toString(); updates[4] = point.y.toString()
                            values.getOrNull(6)?.toDoubleOrNull()?.let { updates[6] = addAppliedRotation(it, point).toString() }
                            values.getOrNull(9)?.toDoubleOrNull()?.let { updates[9] = addAppliedRotation(it, point).toString() }
                        }
                        values.getOrNull(5)?.toDoubleOrNull()?.let { updates[5] = transformDim(it, x ?: 0.0, y ?: 0.0).toString() }
                        preservedArguments = SfcFeatureArguments.replace(preservedArguments, updates)
                    }
                    if (featureName == "linear_dim_feature") {
                        val values = SfcFeatureArguments.values(preservedArguments)
                        val updates = mutableMapOf<Int, String>()
                        val pointIndexes = listOf(4 to 5, 6 to 7, 9 to 10, 11 to 12, 13 to 14, 16 to 17, 18 to 19, 20 to 21, 24 to 25, 29 to 30, 35 to 36)
                        for ((xi, yi) in pointIndexes) {
                            val x = values.getOrNull(xi)?.toDoubleOrNull() ?: continue
                            val y = values.getOrNull(yi)?.toDoubleOrNull() ?: continue
                            val point = transformPoint(x, y)
                            updates[xi] = point.x.toString(); updates[yi] = point.y.toString()
                        }
                        val tx = values.getOrNull(35)?.toDoubleOrNull() ?: 0.0
                        val ty = values.getOrNull(36)?.toDoubleOrNull() ?: 0.0
                        val textPoint = transformPoint(tx, ty)
                        values.getOrNull(40)?.toDoubleOrNull()?.let { updates[40] = addAppliedRotation(it, textPoint).toString() }
                        for (index in 37..39) values.getOrNull(index)?.toDoubleOrNull()?.let { updates[index] = transformDim(it, tx, ty).toString() }
                        preservedArguments = SfcFeatureArguments.replace(preservedArguments, updates)
                    }
                    val effectiveColorIndex = if (featureName == "fill_area_style_tiles_feature") 2 else colorIndex
                    val featureColor = if (featureName in setOf("fill_area_style_hatching_feature", "externally_defined_hatch_feature", "drawing_attribute_feature")) null
                        else args.getOrNull(effectiveColorIndex)?.toIntOrNull()?.let(::sfcColorToAci)
                    preservedSfcFeatures += DxfSfcFeature(
                        sourceId = sourceId ?: return@forEach,
                        featureType = featureName,
                        rawArguments = preservedArguments,
                        layer = layer,
                        color = featureColor,
                        compositeMembers = if (featureName == "composite_curve_org_feature") compositeMembersById[sourceId] ?: emptyList() else emptyList()
                    )
                    if (featureName == "fill_area_style_colour_feature") {
                        // 描画用の写し(displayOnly)。外形の複合曲線の構成要素(読み込み済みの折れ線)の頂点を塗る
                        val outer = args.getOrNull(2)?.toIntOrNull()?.let { compositeOrder.getOrNull(it - 1) }
                        val memberIds = outer?.let { compositeMembersById[it] }?.map { it.sourceId }.orEmpty()
                        val vertices = memberIds.flatMap { mid -> lwPolylines.lastOrNull { it.sourceId == mid }?.vertices.orEmpty() }
                        if (vertices.size >= 3) hatches.add(DxfHatch(vertices, color = featureColor ?: 7, layer = layer ?: "0", displayOnly = true, sourceId = sourceId))
                    }
                }
                "linear_dim_feature" -> {
                    // SXF dimensions are preserved as a feature. The text projection below remains available to the viewer.
                    val layer = args.firstOrNull()
                    if (layer !in hiddenLayers) {
                        val values = SfcFeatureArguments.values(argsStr)
                        val updates = mutableMapOf<Int, String>()
                        val pointIndexes = listOf(4 to 5, 6 to 7, 9 to 10, 11 to 12, 13 to 14, 16 to 17, 18 to 19, 20 to 21, 24 to 25, 29 to 30, 35 to 36)
                        for ((xi, yi) in pointIndexes) {
                            val x = values.getOrNull(xi)?.toDoubleOrNull() ?: continue
                            val y = values.getOrNull(yi)?.toDoubleOrNull() ?: continue
                            val point = transformPoint(x, y)
                            updates[xi] = point.x.toString(); updates[yi] = point.y.toString()
                        }
                        val textX = values.getOrNull(35)?.toDoubleOrNull() ?: 0.0
                        val textY = values.getOrNull(36)?.toDoubleOrNull() ?: 0.0
                        val textPoint = transformPoint(textX, textY)
                        values.getOrNull(40)?.toDoubleOrNull()?.let { updates[40] = addAppliedRotation(it, textPoint).toString() }
                        for (index in 37..39) values.getOrNull(index)?.toDoubleOrNull()?.let { updates[index] = transformDim(it, textX, textY).toString() }
                        val raw = SfcFeatureArguments.replace(argsStr, updates)
                        preservedSfcFeatures += DxfSfcFeature(
                            sourceId = sourceId ?: return@forEach, featureType = featureName, rawArguments = raw,
                            layer = layer, color = args.getOrNull(1)?.toIntOrNull()?.let(::sfcColorToAci)
                        )
                    }
                    // 寸法線フィーチャから寸法テキストを抽出
                    // args[0]=layer, args[1]=color, args[34]=text, args[35]=x, args[36]=y, args[37]=h, args[40]=rot, args[42]=align
                    if (args.size >= 43) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 1
                        val text = args[34]
                        val rawX = args[35].toDoubleOrNull() ?: 0.0
                        val rawY = args[36].toDoubleOrNull() ?: 0.0
                        val rawHeight = args[37].toDoubleOrNull() ?: 1.0
                        val rawRotation = args[40].toDoubleOrNull() ?: 0.0
                        val alignTenkey = args[42].toIntOrNull() ?: 2

                        val pointTransform = transformPoint(rawX, rawY)
                        val (x, y) = pointTransform
                        val rotation = addAppliedRotation(rawRotation, pointTransform)
                        val height = transformDim(rawHeight, rawX, rawY)
                        val (alignH, alignV) = tenkeyToAlign(alignTenkey)

                        if (sw == null || (isPointInSheet(x, y) && height <= 25.0)) {
                            texts.add(DxfText(
                                x = x, y = y, text = text, height = height, rotation = rotation,
                                color = sfcColorToAci(sfcColor), alignH = alignH, alignV = alignV, layer = layer, sourceId = sourceId
                            ))
                        }
                    }
                }
                "face_fill_feature" -> {
                    // 'layer','color','filltype','hatchtype','hatchangle','hatchspacing','points_count',x1,y1,x2,y2,...
                    if (args.size >= 7) {
                        val layer = args[0]
                        if (layer in hiddenLayers) return@forEach
                        val sfcColor = args[1].toIntOrNull() ?: 6
                        val pointsCount = args[6].toIntOrNull() ?: 0
                        val vertices = mutableListOf<Pair<Double, Double>>()
                        if (args.size >= 7 + pointsCount * 2) {
                            for (i in 0 until pointsCount) {
                                val vx = args[7 + i * 2].toDoubleOrNull() ?: 0.0
                                val vy = args[7 + i * 2 + 1].toDoubleOrNull() ?: 0.0
                                transformPoint(vx, vy).let { point -> vertices.add(point.x to point.y) }
                            }
                        }

                        if (sw != null && vertices.none { isPointInSheet(it.first, it.second) }) return@forEach

                        val trueColor = sfcColorToTrueColor(sfcColor)

                        if (vertices.isNotEmpty()) {
                            val uniqueVertices = if (vertices.size > 1 &&
                                kotlin.math.abs(vertices.first().first - vertices.last().first) < 1e-3 &&
                                kotlin.math.abs(vertices.first().second - vertices.last().second) < 1e-3) {
                                vertices.dropLast(1)
                            } else {
                                vertices
                            }

                            hatches.add(DxfHatch(
                                vertices = uniqueVertices,
                                color = sfcColorToAci(sfcColor),
                                layer = layer,
                                trueColor = trueColor
                            ))
                        }
                    }
                }
                else -> if (featureName !in REGENERATED_FEATURES) unsupportedSfcFeatureCounts.merge(featureName, 1, Int::plus)
            }
        }

        val header = if (sheetWidth != null && sheetHeight != null) {
            DxfHeader(
                limMin = Pair(0.0, 0.0),
                limMax = Pair(sheetWidth!!, sheetHeight!!)
            )
        } else null

        return DxfParseResult(
            lines = lines,
            circles = circles,
            arcs = arcs,
            lwPolylines = lwPolylines,
            texts = texts,
            hatches = hatches,
            pointMarkers = pointMarkers,
            ellipses = ellipses,
            preservedSfcFeatures = preservedSfcFeatures,
            unsupportedSfcFeatureCounts = unsupportedSfcFeatureCounts.toSortedMap(),
            header = header,
            drawingScaleDenominator = drawingScaleDenominator,
            validationErrors = validationErrors
        )
    }

    private fun collectCompositeMembers(lines: List<String>, commandRegex: Regex): Map<Int, List<DxfSfcFeatureMember>> {
        val result = mutableMapOf<Int, List<DxfSfcFeatureMember>>()
        val members = mutableListOf<DxfSfcFeatureMember>()
        val memberTypes = setOf("polyline_feature", "arc_feature", "ellipse_arc_feature", "spline_feature", "clothoid_feature")
        for (line in lines) {
            val trimmed = line.trim()
            val match = commandRegex.find(trimmed) ?: continue
            val type = match.groupValues[1]
            val id = Regex("""#(\d+)\s*=""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
            if (type in memberTypes && id != null) {
                val args = parseArgs(match.groupValues[2])
                members += DxfSfcFeatureMember(id, type, match.groupValues[2], args.getOrNull(0), args.getOrNull(1)?.toIntOrNull()?.let(::sfcColorToAci))
            } else if (type == "composite_curve_org_feature" && id != null) {
                result[id] = members.toList()
                members.clear()
            } else {
                // A curve-member run cannot cross a compound-figure boundary or another feature.
                members.clear()
            }
        }
        return result
    }

    private data class SfigLocate(
        val parent: String,
        val x: Double,
        val y: Double,
        val rot: Double,
        val sx: Double,
        val sy: Double
    )

    private fun parseArgs(argsStr: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuote = false
        var i = 0
        while (i < argsStr.length) {
            val c = argsStr[i]
            if (c == '\\' && i + 1 < argsStr.length && argsStr[i + 1] == '\'') {
                inQuote = !inQuote
                i += 2
                continue
            } else if (c == '\'') {
                inQuote = !inQuote
                i++
                continue
            } else if (c == ',' && !inQuote) {
                tokens.add(current.toString())
                current.clear()
                i++
                continue
            }
            // 引用符の外の空白は区切りの飾りなので捨てる。引用符の中の空白は文字列の一部なので残す
            // (前後の空白を落とすと字数が変わり、文字範囲幅から戻す字の幅と書き出し位置がずれる)。
            if (inQuote || !c.isWhitespace()) current.append(c)
            i++
        }
        tokens.add(current.toString())

        return tokens.map { token ->
            var t = token
            if (t.startsWith("\\'") && t.endsWith("\\'") && t.length >= 4) {
                t = t.substring(2, t.length - 2)
            } else if (t.startsWith("'") && t.endsWith("'") && t.length >= 2) {
                t = t.substring(1, t.length - 1)
            }
            t
        }
    }

    private fun sfcColorToAci(sfcColor: Int): Int {
        return when (sfcColor) {
            2 -> 1  // 赤 (SFC 2 -> ACI 1)
            3 -> 3  // 緑 (SFC 3 -> ACI 3)
            4 -> 5  // 青 (SFC 4 -> ACI 5)
            5 -> 2  // 黄 (SFC 5 -> ACI 2)
            6 -> 6  // ピンク (SFC 6 -> ACI 6)
            7 -> 4  // 水色 (SFC 7 -> ACI 4)
            8 -> 7  // 白 (SFC 8 -> ACI 7)
            else -> 7
        }
    }

    private fun sfcColorToTrueColor(sfcColor: Int): Int? {
        return when (sfcColor) {
            6 -> 16769517 // HATCH_RED
            2 -> 16770756 // HATCH_ORANGE
            5 -> 16777180 // HATCH_YELLOW
            3 -> 14482130 // HATCH_GREEN
            7 -> 14939391 // HATCH_BLUE
            else -> null
        }
    }

    private fun tenkeyToAlign(tenkey: Int): Pair<Int, Int> {
        return when (tenkey) {
            1 -> Pair(0, 1) // 左下
            2 -> Pair(1, 1) // 中下
            3 -> Pair(2, 1) // 右下
            4 -> Pair(0, 2) // 左中
            5 -> Pair(1, 2) // 中中
            6 -> Pair(2, 2) // 右中
            7 -> Pair(0, 3) // 左上
            8 -> Pair(1, 3) // 中上
            9 -> Pair(2, 3) // 右上
            else -> Pair(0, 0)
        }
    }

    private fun extractDrawingScale(text: String): Float? {
        val regex = Regex("^\\s*1/(\\d+(?:\\.\\d+)?)(?:\\s|\\(|$)")
        val m = regex.find(text) ?: return null
        val denom = m.groupValues[1].toFloatOrNull()
        if (denom != null && denom > 0f) return denom
        return null
    }

    /**
     * SFC文字列の構造・構文・ハンドル健全性を機械検査する。重大破損があればエラーメッセージ一覧を返す。
     */
    fun validate(content: String): List<String> {
        val errors = mutableListOf<String>()

        // 1. 必須セクションマーカーの検査
        val requiredSections = listOf("ISO-10303-21;", "HEADER;", "ENDSEC;", "DATA;", "ENDSEC;", "END-ISO-10303-21;")
        for (sec in requiredSections) {
            if (!content.contains(sec)) {
                errors.add("Missing required section marker: '$sec'")
            }
        }

        // 2. SXFコメントブロックの整合性 (/*SXF and SXF*/)
        val sxfOpens = Regex("""/\*SXF[3]?""").findAll(content).count()
        val sxfCloses = Regex("""SXF[3]?\*/""").findAll(content).count()
        if (sxfOpens != sxfCloses) {
            errors.add("SXF comment block count mismatch: open=$sxfOpens, close=$sxfCloses")
        }

        // 3. エンティティID（ハンドル）の抽出と重複検査
        val lines = content.lines()
        val idMatches = mutableListOf<Triple<Int, Int, String>>() // (id, lineNumber, lineText)
        for ((idx, line) in lines.withIndex()) {
            val m = Regex("""^\s*#(\d+)\s*=""").find(line)
            if (m != null) {
                val eid = m.groupValues[1].toIntOrNull()
                if (eid != null) {
                    idMatches.add(Triple(eid, idx + 1, line))
                }
            }
        }

        if (idMatches.isEmpty()) {
            errors.add("No entity definitions (#ID =) found in SFC content")
        } else {
            val seen = HashSet<Int>()
            val duplicates = mutableSetOf<Int>()
            for ((eid, _, _) in idMatches) {
                if (!seen.add(eid)) {
                    duplicates.add(eid)
                }
            }
            if (duplicates.isNotEmpty()) {
                errors.add("Duplicate entity IDs (handles) found: $duplicates")
            }
        }

        // 4. 図面属性ヘッダー破壊の防止検査 (CADWELLハングの最重要防御)
        for (i in idMatches.indices) {
            val (_, _, line) = idMatches[i]
            if (line.contains("drawing_attribute_feature")) {
                if (i + 1 < idMatches.size) {
                    val (nextEid, nextLineNo, nextLine) = idMatches[i + 1]
                    if (nextLine.contains("text_string_feature")) {
                        errors.add(
                            "CRITICAL CORRUPTION at line $nextLineNo (#$nextEid): text_string_feature immediately follows drawing_attribute_feature! " +
                            "(Attribute header block destroyed by misplaced text)"
                        )
                    }
                }
            }
        }

        return errors
    }

    companion object {
        /** SXF elements regenerated by the normalized writer; all other feature types must parse or be reported. */
        private val REGENERATED_FEATURES = setOf(
            "pre_defined_colour_feature", "user_defined_colour_feature", "pre_defined_font_feature", "user_defined_font_feature",
            "width_feature", "text_font_feature", "layer_feature", "sfig_locate_feature", "sfig_org_feature", "drawing_sheet_feature"
        )

        /** Feature names defined by SXF 3.1, with explicit parse/preserve/unsupported disposition. */
        val SXF_FEATURE_POLICIES: Map<String, String> = mapOf(
            "point_marker_feature" to "parsed and rewritten",
            "line_feature" to "parsed and rewritten",
            "polyline_feature" to "parsed and rewritten",
            "circle_feature" to "parsed and rewritten",
            "arc_feature" to "parsed and rewritten",
            "ellipse_feature" to "parsed and rewritten",
            "ellipse_arc_feature" to "unsupported: ellipse-arc representation is not implemented",
            "text_string_feature" to "parsed and rewritten",
            "spline_feature" to "unsupported: spline representation is not implemented",
            "clothoid_feature" to "unsupported: clothoid representation is not implemented",
            "sfig_locate_feature" to "regenerated in normalized base coordinates",
            "externally_defined_symbol_feature" to "unsupported: symbol geometry is not implemented",
            "linear_dim_feature" to "preserved as native feature",
            "curve_dim_feature" to "unsupported: curve-dimension representation is not implemented",
            "angular_dim_feature" to "unsupported: angular-dimension representation is not implemented",
            "radius_dim_feature" to "unsupported: radius-dimension representation is not implemented",
            "diameter_dim_feature" to "unsupported: diameter-dimension representation is not implemented",
            "label_feature" to "unsupported: label representation is not implemented",
            "balloon_feature" to "unsupported: balloon representation is not implemented",
            "externally_defined_hatch_feature" to "preserved as native feature",
            "face_fill_feature" to "parsed as polygon hatch and rewritten",
            "fill_area_style_colour_feature" to "preserved as native feature",
            "fill_area_style_hatching_feature" to "preserved as native feature",
            "fill_area_style_tiles_feature" to "preserved as native feature",
            "composite_curve_org_feature" to "preserved with source feature IDs and order",
            "layer_feature" to "regenerated with normalized layer names",
            "drawing_attribute_feature" to "preserved as native feature",
            "drawing_sheet_feature" to "regenerated as normalized A1 sheet",
            "sfig_org_feature" to "regenerated as normalized base group",
            "pre_defined_colour_feature" to "regenerated from emitted entities",
            "user_defined_colour_feature" to "unsupported: custom colour definition is not implemented",
            "pre_defined_font_feature" to "regenerated from emitted entities",
            "user_defined_font_feature" to "unsupported: custom font definition is not implemented",
            "width_feature" to "regenerated from emitted entities",
            "text_font_feature" to "regenerated from emitted entities"
        )
    }

}
