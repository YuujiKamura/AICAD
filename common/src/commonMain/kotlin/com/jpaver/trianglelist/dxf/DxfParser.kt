package com.jpaver.trianglelist.dxf

/**
 * DXFファイル解析クラス
 * Android版DxfFileWriterの出力に対応した読み込み機能を提供
 */
class DxfParser {

    /**
     * DXFテキストを解析してDxfParseResultを返す
     */
    fun parse(dxfText: String): DxfParseResult {
        try {
            // 巨大エンティティを事前除去してから解析
            val lines = dxfText.lineSequence()
            val iterator = lines.iterator()

            val baseResult = parseDxfContent(iterator)
            val drawingScale = extractDrawingScale(baseResult.texts)
            return baseResult.copy(drawingScaleDenominator = drawingScale)

        } catch (e: Exception) {
            // エラーが発生した場合は空の結果を返す
            return DxfParseResult()
        }
    }

    /**
     * TEXT 群から「1/50 (A3)」「1/600 (A3)」等の縮尺表記を抽出して分母を返す。
     * trianglelist 出力 DXF には DrawingFileWriter.writeDrawingFrame が
     * 必ずこの形式で埋め込むため、ファイル名 hint や DIMSCALE 系の壊れた
     * variable に頼らずに確実に縮尺が取れる。
     */
    private fun extractDrawingScale(texts: List<DxfText>): Float? {
        // 「1/50 (A3)」「1/100」「1/600 (A4)」等の形を受け入れる。
        // 行末 / 空白 / 「(」が 1/N の後に続けばマッチ、非縮尺の数字混じり (例「面積 1.5 m2」) は弾く。
        val regex = Regex("^\\s*1/(\\d+(?:\\.\\d+)?)(?:\\s|\\(|$)")
        for (text in texts) {
            val m = regex.find(text.text) ?: continue
            val denom = m.groupValues[1].toFloatOrNull()
            if (denom != null && denom > 0f) return denom
        }
        return null
    }

    /**
     * 先読み可能なイテレータ
     */
    class PeekableIterator<T>(private val iterator: Iterator<T>) : Iterator<T> {
        private var peeked: T? = null
        private var hasPeeked = false

        fun peek(): T? {
            if (!hasPeeked && iterator.hasNext()) {
                peeked = iterator.next()
                hasPeeked = true
            }
            return peeked
        }

        override fun hasNext(): Boolean = hasPeeked || iterator.hasNext()

        override fun next(): T {
            return if (hasPeeked) {
                hasPeeked = false
                peeked!!
            } else {
                iterator.next()
            }
        }
    }
    
    /**
     * DXFコンテンツの解析メイン処理
     */
    private fun parseDxfContent(iterator: Iterator<String>): DxfParseResult {
        val peekableIterator = PeekableIterator(iterator)
        var currentSection: String? = null
        var header: DxfHeader? = null
        val lines = mutableListOf<DxfLine>()
        val circles = mutableListOf<DxfCircle>()
        val arcs = mutableListOf<DxfArc>()
        val lwPolylines = mutableListOf<DxfLwPolyline>()
        val texts = mutableListOf<DxfText>()
        val hatches = mutableListOf<DxfHatch>()

        val layersByHandle = mutableMapOf<String, String>()
        val frozenHandles = mutableMapOf<Int, List<String>>()
        val layouts = mutableListOf<DxfLayout>()
        val viewports = mutableListOf<DxfViewport>()
        val images = mutableListOf<DxfImage>()
        val imageDefs = mutableMapOf<String, String>()
        var paperBlock: Boolean = false
        var currentBlockName: String? = null
        val blockBases = mutableMapOf<String, Pair<Double, Double>>()
        val blockEntities = mutableMapOf<String, MutableList<Any>>()
        data class PendingInsert(
            val name: String, val x: Double, val y: Double,
            val sx: Double, val sy: Double, val rot: Double,
            val paper: Boolean, val owner: String?
        )
        val pendingInserts = mutableListOf<PendingInsert>()

        while (peekableIterator.hasNext()) {
            val (code, value) = readGroupCodePair(peekableIterator) ?: continue
            when (code) {
                0 -> when {
                    value == "SECTION" -> currentSection = readSectionName(peekableIterator)
                    value == "ENDSEC" -> {
                        currentSection = null
                        paperBlock = false
                    }
                    currentSection == "TABLES" && value == "LAYER" -> {
                        val layer = readRecord(peekableIterator).toMap()
                        val handle = layer[5]
                        val name = layer[2]
                        if (handle != null && name != null) layersByHandle[handle.uppercase()] = name.lowercase()
                    }
                    currentSection == "BLOCKS" && value == "BLOCK" -> {
                        val bFields = readRecord(peekableIterator)
                        val bName = bFields.firstOrNull { it.first == 2 }?.second ?: ""
                        paperBlock = bName.startsWith("*Paper_Space", ignoreCase = true)
                        if (!paperBlock && bName.isNotBlank() && !bName.startsWith("*Model_Space", ignoreCase = true)) {
                            currentBlockName = bName
                            val bx = bFields.firstOrNull { it.first == 10 }?.second?.toDoubleOrNull() ?: 0.0
                            val by = bFields.firstOrNull { it.first == 20 }?.second?.toDoubleOrNull() ?: 0.0
                            blockBases[bName] = bx to by
                        } else {
                            currentBlockName = null
                        }
                    }
                    currentSection == "BLOCKS" && value == "ENDBLK" -> {
                        paperBlock = false
                        currentBlockName = null
                    }
                    currentSection == "OBJECTS" && value == "LAYOUT" ->
                        parseDxfLayout(readRecord(peekableIterator))?.let(layouts::add)
                    currentSection == "OBJECTS" && value == "IMAGEDEF" ->
                        parseImageDef(readRecord(peekableIterator))?.let { (h, p) -> imageDefs[h] = p }
                    currentSection == "ENTITIES" || paperBlock || currentBlockName != null -> {
                        if (value !in entityTypes) {
                            skipEntity(peekableIterator)
                            continue
                        }
                        val fields = readRecord(peekableIterator)
                        val common = fields.takeWhile { (key, field) ->
                            key != 100 || field == "AcDbEntity"
                        }
                        val paper = common.firstOrNull { it.first == 67 }?.second == "1" || paperBlock
                        val owner = entityOwner(common)
                        val blkTarget = currentBlockName?.let { blockEntities.getOrPut(it) { mutableListOf() } }
                        when (value) {
                            "TEXT" -> parseTextEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else texts.add(ent)
                            }
                            "LINE" -> parseLineEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else lines.add(ent)
                            }
                            "CIRCLE" -> parseCircleEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else circles.add(ent)
                            }
                            "ARC" -> parseArcEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else arcs.add(ent)
                            }
                            "LWPOLYLINE" -> parseLwPolylineEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else lwPolylines.add(ent)
                            }
                            "HATCH" -> parseHatchEntity(fields)?.let {
                                val ent = it.copy(paperSpace = paper, ownerHandle = owner)
                                if (blkTarget != null) blkTarget.add(ent) else hatches.add(ent)
                            }
                            "INSERT" -> if (blkTarget == null) {
                                val bName = fields.firstOrNull { it.first == 2 }?.second
                                if (!bName.isNullOrBlank()) {
                                    pendingInserts.add(
                                        PendingInsert(
                                            name = bName,
                                            x = fields.firstOrNull { it.first == 10 }?.second?.toDoubleOrNull() ?: 0.0,
                                            y = fields.firstOrNull { it.first == 20 }?.second?.toDoubleOrNull() ?: 0.0,
                                            sx = fields.firstOrNull { it.first == 41 }?.second?.toDoubleOrNull() ?: 1.0,
                                            sy = fields.firstOrNull { it.first == 42 }?.second?.toDoubleOrNull() ?: 1.0,
                                            rot = fields.firstOrNull { it.first == 50 }?.second?.toDoubleOrNull() ?: 0.0,
                                            paper = paper,
                                            owner = owner
                                        )
                                    )
                                }
                            }
                            "VIEWPORT" -> if (blkTarget == null) parseDxfViewport(fields.toMap(), paper, owner)?.let { viewport ->
                                frozenHandles[viewports.size] = fields.filter { it.first == 331 }.map { it.second }
                                viewports.add(viewport)
                            }
                            "IMAGE" -> if (blkTarget == null) parseImageEntity(fields)?.let { images.add(it.copy(paperSpace = paper, ownerHandle = owner)) }
                        }
                    }
                }
                9 -> {
                    // ヘッダー変数（$で始まる）
                    if (currentSection == "HEADER" && value.startsWith("$")) {
                        if (header == null) header = DxfHeader()
                        header = parseHeaderVariable(peekableIterator, header, value)
                    }
                }
            }
        }
        
        for (ins in pendingInserts) {
            val ents = blockEntities[ins.name] ?: continue
            val (bx, by) = blockBases[ins.name] ?: (0.0 to 0.0)
            val rad = ins.rot * kotlin.math.PI / 180.0
            val ca = kotlin.math.cos(rad)
            val sa = kotlin.math.sin(rad)
            fun xf(px: Double, py: Double): Pair<Double, Double> {
                val dx = (px - bx) * ins.sx
                val dy = (py - by) * ins.sy
                return (ins.x + dx * ca - dy * sa) to (ins.y + dx * sa + dy * ca)
            }
            for (ent in ents) {
                when (ent) {
                    is DxfLine -> {
                        val (x1, y1) = xf(ent.x1, ent.y1)
                        val (x2, y2) = xf(ent.x2, ent.y2)
                        lines.add(ent.copy(x1 = x1, y1 = y1, x2 = x2, y2 = y2, paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                    is DxfCircle -> {
                        val (cx, cy) = xf(ent.centerX, ent.centerY)
                        circles.add(ent.copy(centerX = cx, centerY = cy, radius = ent.radius * kotlin.math.abs(ins.sx), paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                    is DxfArc -> {
                        val (cx, cy) = xf(ent.centerX, ent.centerY)
                        arcs.add(ent.copy(centerX = cx, centerY = cy, radius = ent.radius * kotlin.math.abs(ins.sx), startAngle = ent.startAngle + ins.rot, endAngle = ent.endAngle + ins.rot, paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                    is DxfLwPolyline -> {
                        lwPolylines.add(ent.copy(vertices = ent.vertices.map { (vx, vy) -> xf(vx, vy) }, paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                    is DxfHatch -> {
                        hatches.add(ent.copy(vertices = ent.vertices.map { (vx, vy) -> xf(vx, vy) }, paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                    is DxfText -> {
                        val (tx, ty) = xf(ent.x, ent.y)
                        texts.add(ent.copy(x = tx, y = ty, height = ent.height * kotlin.math.abs(ins.sy), rotation = ent.rotation + ins.rot, paperSpace = ins.paper, ownerHandle = ins.owner))
                    }
                }
            }
        }

        val resolvedImages = images.map { img ->
            val path = imageDefs[img.imageDefHandle]
            if (path != null) img.copy(imagePath = path) else img
        }

        return DxfParseResult(
            lines = lines,
            circles = circles,
            arcs = arcs,
            lwPolylines = lwPolylines,
            texts = texts,
            hatches = hatches,
            header = header,
            layouts = layouts.sortedBy { it.tabOrder },
            viewports = viewports.mapIndexed { index, viewport ->
                viewport.copy(frozenLayers = frozenHandles[index].orEmpty()
                    .mapNotNull { layersByHandle[it.uppercase()] }.toSet())
            },
            images = resolvedImages
        )
    }
    
    /**
     * セクション名の読み取り
     */
    private fun readSectionName(iterator: PeekableIterator<String>): String? {
        val (code, value) = readGroupCodePair(iterator) ?: return null
        return if (code == 2) value else null
    }
    
    /**
     * TEXTエンティティの解析
     */
    private fun parseTextEntity(fields: List<Pair<Int, String>>): DxfText? {
        var x: Double? = null
        var y: Double? = null
        var x2: Double? = null
        var y2: Double? = null
        var text: String? = null
        var height: Double = 1.0
        var rotation: Double = 0.0
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        var alignH = 0 // 水平アライメント
        var alignV = 0 // 垂直アライメント
        
        for ((code, value) in fields) {
            
            when (code) {
                8 -> layer = value
                10 -> x = value.toDoubleOrNull()
                20 -> y = value.toDoubleOrNull()
                11 -> x2 = value.toDoubleOrNull()
                21 -> y2 = value.toDoubleOrNull()
                1 -> text = value
                40 -> height = value.toDoubleOrNull() ?: 1.0
                50 -> rotation = value.toDoubleOrNull() ?: 0.0
                62 -> color = value.toIntOrNull() ?: 7
                72 -> alignH = value.toIntOrNull() ?: 0
                73 -> alignV = value.toIntOrNull() ?: 0
            }
        }
        
        // alignHまたはalignVが0でない場合、第2挿入点を使用
        val useSecondPoint = (alignH != 0 || alignV != 0) && x2 != null && y2 != null
        val finalX = if (useSecondPoint) x2 else x
        val finalY = if (useSecondPoint) y2 else y
        
        return if (finalX != null && finalY != null && text != null) {
            DxfText(finalX, finalY, text, height, rotation, color, alignH, alignV, layer)
        } else null
    }
    
    /**
     * LINEエンティティの解析
     */
    private fun parseLineEntity(fields: List<Pair<Int, String>>): DxfLine? {
        var x1: Double? = null
        var y1: Double? = null
        var x2: Double? = null
        var y2: Double? = null
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        for ((code, value) in fields) {
            
            when (code) {
                8 -> layer = value
                10 -> x1 = value.toDoubleOrNull()
                20 -> y1 = value.toDoubleOrNull()
                11 -> x2 = value.toDoubleOrNull()
                21 -> y2 = value.toDoubleOrNull()
                62 -> color = value.toIntOrNull() ?: 7
                370 -> width = sxfWidthOfLineweight(value.toIntOrNull() ?: 0)
            }
        }
        
        return if (x1 != null && y1 != null && x2 != null && y2 != null) {
            DxfLine(x1, y1, x2, y2, color, layer, lineWidth = width)
        } else null
    }
    
    /**
     * CIRCLEエンティティの解析
     */
    private fun parseCircleEntity(fields: List<Pair<Int, String>>): DxfCircle? {
        var centerX: Double? = null
        var centerY: Double? = null
        var radius: Double? = null
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        for ((code, value) in fields) {
            
            when (code) {
                8 -> layer = value
                10 -> centerX = value.toDoubleOrNull()
                20 -> centerY = value.toDoubleOrNull()
                40 -> radius = value.toDoubleOrNull()
                62 -> color = value.toIntOrNull() ?: 7
                370 -> width = sxfWidthOfLineweight(value.toIntOrNull() ?: 0)
            }
        }
        
        return if (centerX != null && centerY != null && radius != null) {
            DxfCircle(centerX, centerY, radius, color, layer, lineWidth = width)
        } else null
    }

    /**
     * ARCエンティティの解析
     */
    private fun parseArcEntity(fields: List<Pair<Int, String>>): DxfArc? {
        var centerX: Double? = null
        var centerY: Double? = null
        var radius: Double? = null
        var startAngle: Double = 0.0
        var endAngle: Double = 360.0
        var color = 7
        var layer = "0"

        var width = 0 // SXF 線幅番号。370(lineweight)から
        for ((code, value) in fields) {

            when (code) {
                8 -> layer = value
                10 -> centerX = value.toDoubleOrNull()
                20 -> centerY = value.toDoubleOrNull()
                40 -> radius = value.toDoubleOrNull()
                50 -> startAngle = value.toDoubleOrNull() ?: 0.0
                51 -> endAngle = value.toDoubleOrNull() ?: 360.0
                62 -> color = value.toIntOrNull() ?: 7
                370 -> width = sxfWidthOfLineweight(value.toIntOrNull() ?: 0)
            }
        }

        return if (centerX != null && centerY != null && radius != null) {
            DxfArc(centerX, centerY, radius, startAngle, endAngle, color, layer, lineWidth = width)
        } else null
    }

    /**
     * LWPOLYLINEエンティティの解析
     */
    private fun parseLwPolylineEntity(fields: List<Pair<Int, String>>): DxfLwPolyline? {
        val vertices = mutableListOf<Pair<Double, Double>>()
        var isClosed = false
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        var currentX: Double? = null
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        for ((code, value) in fields) {
            
            when (code) {
                8 -> layer = value
                70 -> isClosed = (value.toIntOrNull() ?: 0) and 1 != 0
                10 -> currentX = value.toDoubleOrNull()
                20 -> {
                    val y = value.toDoubleOrNull()
                    if (currentX != null && y != null) {
                        vertices.add(Pair(currentX!!, y))
                        currentX = null
                    }
                }
                62 -> color = value.toIntOrNull() ?: 7
                370 -> width = sxfWidthOfLineweight(value.toIntOrNull() ?: 0)
            }
        }
        
        return if (vertices.isNotEmpty()) {
            DxfLwPolyline(vertices, isClosed, color, layer, lineWidth = width)
        } else null
    }
    
    private val entityTypes = setOf("TEXT", "LINE", "CIRCLE", "ARC", "LWPOLYLINE", "HATCH", "VIEWPORT", "IMAGE", "INSERT")

    private fun parseImageDef(fields: List<Pair<Int, String>>): Pair<String, String>? {
        val handle = fields.firstOrNull { it.first == 5 }?.second?.takeIf { it.isNotBlank() } ?: return null
        val path = fields.firstOrNull { it.first == 1 }?.second?.takeIf { it.isNotBlank() } ?: return null
        return handle to path
    }

    private fun parseImageEntity(fields: List<Pair<Int, String>>): DxfImage? {
        var insX = 0.0; var insY = 0.0
        var uX = 0.0; var uY = 0.0
        var vX = 0.0; var vY = 0.0
        var sizeU = 0.0; var sizeV = 0.0
        var defHandle: String? = null
        var layer = "0"
        var color = 7
        for ((code, value) in fields) {
            when (code) {
                8 -> layer = value
                62 -> color = value.toIntOrNull() ?: 7
                10 -> insX = value.toDoubleOrNull() ?: 0.0
                20 -> insY = value.toDoubleOrNull() ?: 0.0
                11 -> uX = value.toDoubleOrNull() ?: 0.0
                21 -> uY = value.toDoubleOrNull() ?: 0.0
                12 -> vX = value.toDoubleOrNull() ?: 0.0
                22 -> vY = value.toDoubleOrNull() ?: 0.0
                13 -> sizeU = value.toDoubleOrNull() ?: 0.0
                23 -> sizeV = value.toDoubleOrNull() ?: 0.0
                340 -> defHandle = value
            }
        }
        val handle = defHandle?.takeIf { it.isNotBlank() } ?: return null
        if (sizeU <= 0.0 || sizeV <= 0.0) return null
        return DxfImage(insX, insY, uX, uY, vX, vY, sizeU, sizeV, handle, null, color, layer)
    }

    private fun readRecord(iterator: PeekableIterator<String>): List<Pair<Int, String>> = buildList {
        while (iterator.hasNext() && iterator.peek()?.trim() != "0") {
            readGroupCodePair(iterator)?.let(::add)
        }
    }

    private fun entityOwner(fields: List<Pair<Int, String>>): String? {
        var depth = 0
        for ((code, value) in fields) {
            if (code == 102 && value.startsWith("{")) depth++
            if (code == 102 && value == "}") depth--
            if (code == 330 && depth == 0) return value
        }
        return null
    }

    /**
     * 未対応エンティティの読み飛ばし
     */
    private fun skipEntity(iterator: PeekableIterator<String>) {
        while (iterator.hasNext()) {
            // 次のエンティティの開始をチェック
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break
            
            // グループコードペアを読み飛ばし
            readGroupCodePair(iterator)
        }
    }
    
    /**
     * グループコードと値のペアを読み取り
     */
    /** DXF の lineweight(370、1/100mm)を、いちばん近い SXF 線幅番号(1..9 = 0.13〜2.0mm)にする。0 以下(ByLayer 等)は 0 */
    internal fun sxfWidthOfLineweight(lw: Int): Int {
        if (lw <= 0) return 0
        val mm = listOf(13, 18, 25, 35, 50, 70, 100, 140, 200)
        return mm.indices.minBy { kotlin.math.abs(mm[it] - lw) } + 1
    }

    private fun readGroupCodePair(iterator: PeekableIterator<String>): Pair<Int, String>? {
        if (!iterator.hasNext()) return null
        val codeStr = iterator.next().trim()
        if (!iterator.hasNext()) return null
        val value = iterator.next().trim()
        
        val code = codeStr.toIntOrNull() ?: return null
        return Pair(code, value)
    }
    
    /**
     * ヘッダー変数の解析
     */
    private fun parseHeaderVariable(iterator: PeekableIterator<String>, currentHeader: DxfHeader, varName: String): DxfHeader {
        return when (varName) {
            "\$ACADVER" -> {
                val (_, value) = readGroupCodePair(iterator) ?: return currentHeader
                currentHeader.copy(acadVer = value)
            }
            "\$INSUNITS" -> {
                val (_, value) = readGroupCodePair(iterator) ?: return currentHeader
                currentHeader.copy(insUnits = value.toIntOrNull() ?: 6)
            }
            "\$EXTMIN" -> {
                val x = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val y = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0 
                val z = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                currentHeader.copy(extMin = Triple(x, y, z))
            }
            "\$EXTMAX" -> {
                val x = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val y = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val z = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                currentHeader.copy(extMax = Triple(x, y, z))
            }
            "\$LIMMIN" -> {
                val x = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val y = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                currentHeader.copy(limMin = Pair(x, y))
            }
            "\$LIMMAX" -> {
                val x = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val y = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                currentHeader.copy(limMax = Pair(x, y))
            }
            "\$INSBASE" -> {
                val x = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val y = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                val z = readGroupCodePair(iterator)?.second?.toDoubleOrNull() ?: 0.0
                currentHeader.copy(insBase = Triple(x, y, z))
            }
            "\$DIMSCALE" -> {
                val (_, value) = readGroupCodePair(iterator) ?: return currentHeader
                currentHeader.copy(dimScale = value.toDoubleOrNull() ?: 1.0)
            }
            else -> {
                // 未対応のヘッダー変数は読み飛ばす
                readGroupCodePair(iterator)
                currentHeader
            }
        }
    }

    private fun parseHatchEntity(fields: List<Pair<Int, String>>): DxfHatch? {
        var layer = "0"
        var color = 7
        var trueColor: Int? = null
        val vertices = mutableListOf<Pair<Double, Double>>()

        var currentX = 0.0
        var currentY = 0.0
        var insideBoundaryLoop = false

        for ((groupCode, value) in fields) {
            when (groupCode) {
                8 -> layer = value
                62 -> color = value.trim().toIntOrNull() ?: 7
                420 -> trueColor = value.trim().toIntOrNull()
                92, 93 -> insideBoundaryLoop = true
                97, 75, 76, 52, 41, 77, 78, 98 -> insideBoundaryLoop = false
                10 -> {
                    if (insideBoundaryLoop) {
                        currentX = value.toDoubleOrNull() ?: 0.0
                    }
                }
                20 -> {
                    if (insideBoundaryLoop) {
                        currentY = value.toDoubleOrNull() ?: 0.0
                        vertices.add(Pair(currentX, currentY))
                    }
                }
            }
        }

        if (vertices.isEmpty()) return null
        
        val uniqueVertices = if (vertices.size > 1 && 
            kotlin.math.abs(vertices.first().first - vertices.last().first) < 1e-3 && 
            kotlin.math.abs(vertices.first().second - vertices.last().second) < 1e-3) {
            vertices.dropLast(1)
        } else {
            vertices
        }

        return DxfHatch(
            vertices = uniqueVertices,
            color = color,
            layer = layer,
            trueColor = trueColor
        )
    }
}
