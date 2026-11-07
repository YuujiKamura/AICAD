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

        // 部分図 (sfig) の配置が恒等でなければ、用紙内外の推測より先に必ずその配置で変換する。
        // 拡大縮小だけの配置 (原点・回転 0、例: trianglelist 出力の 'ﾍﾞｰｽ' 0.01 倍、
        // 照査図の '基準座標系:1/100') を飛ばすと、用紙内に見える点だけ未変換で残り図が崩れる。
        fun activeLocate(): SfigLocate? = locates[currentSfig]?.takeIf {
            it.x != 0.0 || it.y != 0.0 || it.rot != 0.0 || it.sx != 1.0 || it.sy != 1.0
        }

        data class PointTransform(val x: Double, val y: Double, val appliedRotation: Double)

        fun normalizeAngle(degrees: Double): Double {
            val value = ((degrees % 360.0) + 360.0) % 360.0
            return if (value == 0.0) 0.0 else value
        }
        fun addAppliedRotation(ownAngle: Double, transform: PointTransform) = normalizeAngle(ownAngle + transform.appliedRotation)
        fun applyLocate(px: Double, py: Double, loc: SfigLocate): PointTransform {
            val rad = Math.toRadians(loc.rot)
            val lx = px * loc.sx
            val ly = py * loc.sy
            val cosT = kotlin.math.cos(rad)
            val sinT = kotlin.math.sin(rad)
            return PointTransform(lx * cosT - ly * sinT + loc.x, lx * sinT + ly * cosT + loc.y, loc.rot)
        }

        fun transformPoint(px: Double, py: Double): PointTransform {
            activeLocate()?.let { loc -> return applyLocate(px, py, loc) }
            val sw = sheetWidth
            val sh = sheetHeight
            if (sw != null && sh != null && px in -10.0..(sw + 30.0) && py in -10.0..(sh + 30.0)) {
                return PointTransform(px, py, 0.0)
            }
            val loc = locates[currentSfig]
            if (loc != null && (loc.x != 0.0 || loc.y != 0.0 || loc.rot != 0.0)) return applyLocate(px, py, loc)
            if (px < 0.0 && py < -100000.0) {
                val vpLoc = locates["ビューポート1"] ?: locates.values.firstOrNull { it.x != 0.0 && it.y != 0.0 }
                if (vpLoc != null) return PointTransform(px * vpLoc.sx + vpLoc.x, py * vpLoc.sy + vpLoc.y, 0.0)
            }
            val scale = if (drawingScaleDenominator != null && drawingScaleDenominator!! > 0f) 1.0 / drawingScaleDenominator!!.toDouble() else 0.002
            if (px > 1000.0 || py > 1000.0 || px < -1000.0 || py < -1000.0) return PointTransform(px * scale, py * scale, 0.0)
            return PointTransform(px, py, 0.0)
        }
        fun transformDim(dim: Double, px: Double, py: Double): Double {
            activeLocate()?.let { return dim * it.sy }
            val sw = sheetWidth
            val sh = sheetHeight
            if (sw != null && sh != null) {
                if (px in -10.0..(sw + 30.0) && py in -10.0..(sh + 30.0)) {
                    return dim
                }
            }
            val loc = locates[currentSfig]
            if (loc != null && (loc.x != 0.0 || loc.y != 0.0)) {
                return dim * loc.sy
            }
            if (px < 0.0 && py < -100000.0) {
                val vpLoc = locates["ビューポート1"] ?: locates.values.firstOrNull { it.x != 0.0 && it.y != 0.0 }
                if (vpLoc != null) return dim * vpLoc.sy
            }
            val scale = if (drawingScaleDenominator != null && drawingScaleDenominator!! > 0f) {
                1.0 / drawingScaleDenominator!!.toDouble()
            } else {
                0.002
            }
            if (px > 1000.0 || py > 1000.0 || px < -1000.0 || py < -1000.0) {
                return dim * scale
            }
            return dim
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
                        lines.add(DxfLine(x1, y1, x2, y2, color = sfcColorToAci(sfcColor), layer = layer))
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
                        circles.add(DxfCircle(cx, cy, r, color = sfcColorToAci(sfcColor), layer = layer))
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
                        arcs.add(DxfArc(cx, cy, r, if (ccw) start else end, if (ccw) end else start, color = sfcColorToAci(sfcColor), layer = layer))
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
                                layer = layer
                            ))
                        }
                    }
                }
                "text_string_feature" -> {
                    // 'layer','color','font','text','x','y','height','width','slant','angle','spacing','align','dir'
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
                        val fixedRawHeight = if (dir == 2 && rawHeight > 500.0 && text.isNotEmpty()) {
                            rawHeight / text.length
                        } else if (rawHeight > 1000.0 && rawWidth in 100.0..500.0) {
                            rawWidth
                        } else {
                            rawHeight
                        }
                        val height = transformDim(fixedRawHeight, rawX, rawY)
                        val (alignH, alignV) = tenkeyToAlign(alignTenkey)

                        if (sw != null && (!isPointInSheet(x, y) || height > 25.0)) return@forEach
                        texts.add(DxfText(
                            x = x, y = y, text = text, height = height, rotation = rotation,
                            color = sfcColorToAci(sfcColor), alignH = alignH, alignV = alignV, layer = layer
                        ))
                    }
                }
                "linear_dim_feature" -> {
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
                                color = sfcColorToAci(sfcColor), alignH = alignH, alignV = alignV, layer = layer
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
            header = header,
            drawingScaleDenominator = drawingScaleDenominator,
            validationErrors = validationErrors
        )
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
                tokens.add(current.toString().trim())
                current.clear()
                i++
                continue
            }
            current.append(c)
            i++
        }
        tokens.add(current.toString().trim())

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
}
