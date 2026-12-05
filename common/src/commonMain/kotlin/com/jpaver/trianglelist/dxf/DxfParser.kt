package com.jpaver.trianglelist.dxf

/**
 * DXFファイル解析クラス
 * Android版DxfFileWriterの出力に対応した読み込み機能を提供
 */
class DxfParser {

    // スキップ対象のエンティティタイプ（巨大なバイナリデータを含むもの）
    private val skipEntityTypes = setOf(
        "OLE2FRAME",  // 埋め込みOLEオブジェクト（画像など）
        "IMAGE",      // 埋め込み画像
        "WIPEOUT"     // ワイプアウト領域
    )

    /**
     * DXFテキストを解析してDxfParseResultを返す
     */
    fun parse(dxfText: String): DxfParseResult {
        try {
            // 巨大エンティティを事前除去してから解析
            val filteredText = removeHeavyEntities(dxfText)
            val lines = filteredText.lines()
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
     * OLE2FRAMEなど巨大なエンティティを事前除去
     * パース前に除去することで大幅な高速化を実現
     */
    private fun removeHeavyEntities(dxfText: String): String {
        val lines = dxfText.lines()
        val result = StringBuilder()
        var removedCount = 0
        var removedBytes = 0L
        var skipMode = false

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmedLine = line.trim()

            // グループコード0を検出（エンティティの区切り）
            if (trimmedLine == "0" && i + 1 < lines.size) {
                val nextLine = lines[i + 1].trim()
                // エンティティタイプは大文字アルファベットで構成される（数字のみは除外）
                val isEntityType = nextLine.matches(Regex("^[A-Z][A-Z0-9_]*$"))

                if (nextLine in skipEntityTypes) {
                    // スキップ対象エンティティの開始
                    skipMode = true
                    removedCount++
                    // "0" と エンティティタイプ の分も加算
                    removedBytes += lines[i].length + 1 + lines[i + 1].length + 1
                    i += 2  // "0" と エンティティタイプ をスキップ
                    continue
                } else if (skipMode && isEntityType) {
                    // スキップ終了（次の有効なエンティティ開始）
                    skipMode = false
                }
            }

            if (skipMode) {
                // スキップ中は何も出力しない
                removedBytes += line.length + 1  // +1 for newline
            } else {
                result.appendLine(line)
            }
            i++
        }

        if (removedCount > 0) {
            println("DxfParser: Skipped $removedCount heavy entities (${removedBytes / 1024} KB)")
        }

        return result.toString()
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
        
        while (peekableIterator.hasNext()) {
            val (code, value) = readGroupCodePair(peekableIterator) ?: continue
            
            when (code) {
                0 -> {
                    when (value) {
                        "SECTION" -> {
                            currentSection = readSectionName(peekableIterator)
                        }
                        "ENDSEC" -> {
                            currentSection = null
                        }
                        "TEXT" -> {
                            if (currentSection == "ENTITIES") {
                                parseTextEntity(peekableIterator)?.let { texts.add(it) }
                            }
                        }
                        "LINE" -> {
                            if (currentSection == "ENTITIES") {
                                parseLineEntity(peekableIterator)?.let { lines.add(it) }
                            }
                        }
                        "CIRCLE" -> {
                            if (currentSection == "ENTITIES") {
                                parseCircleEntity(peekableIterator)?.let { circles.add(it) }
                            }
                        }
                        "ARC" -> {
                            if (currentSection == "ENTITIES") {
                                parseArcEntity(peekableIterator)?.let { arcs.add(it) }
                            }
                        }
                        "LWPOLYLINE" -> {
                            if (currentSection == "ENTITIES") {
                                parseLwPolylineEntity(peekableIterator)?.let { lwPolylines.add(it) }
                            }
                        }
                        "HATCH" -> {
                            if (currentSection == "ENTITIES") {
                                parseHatchEntity(peekableIterator)?.let { hatches.add(it) }
                            }
                        }
                        else -> {
                            // 未対応エンティティは読み飛ばす
                            if (currentSection == "ENTITIES") {
                                skipEntity(peekableIterator)
                            }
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
        
        return DxfParseResult(
            lines = lines,
            circles = circles,
            arcs = arcs,
            lwPolylines = lwPolylines,
            texts = texts,
            hatches = hatches,
            header = header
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
    private fun parseTextEntity(iterator: PeekableIterator<String>): DxfText? {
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
        
        while (iterator.hasNext()) {
            // 次のエンティティの開始をチェック
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break
            
            val (code, value) = readGroupCodePair(iterator) ?: continue
            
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
    private fun parseLineEntity(iterator: PeekableIterator<String>): DxfLine? {
        var x1: Double? = null
        var y1: Double? = null
        var x2: Double? = null
        var y2: Double? = null
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        while (iterator.hasNext()) {
            // 次のエンティティの開始をチェック
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break
            
            val (code, value) = readGroupCodePair(iterator) ?: continue
            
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
    private fun parseCircleEntity(iterator: PeekableIterator<String>): DxfCircle? {
        var centerX: Double? = null
        var centerY: Double? = null
        var radius: Double? = null
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        while (iterator.hasNext()) {
            // 次のエンティティの開始をチェック
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break
            
            val (code, value) = readGroupCodePair(iterator) ?: continue
            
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
    private fun parseArcEntity(iterator: PeekableIterator<String>): DxfArc? {
        var centerX: Double? = null
        var centerY: Double? = null
        var radius: Double? = null
        var startAngle: Double = 0.0
        var endAngle: Double = 360.0
        var color = 7
        var layer = "0"

        var width = 0 // SXF 線幅番号。370(lineweight)から
        while (iterator.hasNext()) {
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break

            val (code, value) = readGroupCodePair(iterator) ?: continue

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
    private fun parseLwPolylineEntity(iterator: PeekableIterator<String>): DxfLwPolyline? {
        val vertices = mutableListOf<Pair<Double, Double>>()
        var isClosed = false
        var color = 7 // デフォルト色（白/黒）
        var layer = "0" // レイヤー
        var currentX: Double? = null
        
        var width = 0 // SXF 線幅番号。370(lineweight)から
        while (iterator.hasNext()) {
            // 次のエンティティの開始をチェック
            val nextCode = iterator.peek()?.trim()
            if (nextCode == "0") break
            
            val (code, value) = readGroupCodePair(iterator) ?: continue
            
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

    private fun parseHatchEntity(iterator: PeekableIterator<String>): DxfHatch? {
        var layer = "0"
        var color = 7
        var trueColor: Int? = null
        val vertices = mutableListOf<Pair<Double, Double>>()

        var currentX = 0.0
        var currentY = 0.0
        var insideBoundaryLoop = false

        while (iterator.hasNext()) {
            val groupCodeStr = iterator.peek() ?: break
            val groupCode = groupCodeStr.trim().toIntOrNull() ?: break
            if (groupCode == 0) break

            iterator.next()
            val value = iterator.next()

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
