package com.jpaver.trianglelist.dxf

/**
 * DXF解析結果を格納するメインデータクラス
 */
data class DxfParseResult(
    val lines: List<DxfLine> = emptyList(),
    val circles: List<DxfCircle> = emptyList(),
    val arcs: List<DxfArc> = emptyList(),
    val lwPolylines: List<DxfLwPolyline> = emptyList(),
    val texts: List<DxfText> = emptyList(),
    val hatches: List<DxfHatch> = emptyList(),
    val header: DxfHeader? = null,
    /**
     * 紙の縮尺の分母。1/50 の図面なら 50f。
     * trianglelist 出力 DXF では DrawingFileWriter.writeDrawingFrame が必ず
     * `1/${st.toInt()} (A3)` 形式 of TEXT を埋め込むので、それを正規表現で抽出する。
     * 取得できなければ null。
     */
    val drawingScaleDenominator: Float? = null,
    val validationErrors: List<String> = emptyList(),
    /**
     * 文字送りの扱い。null = フォント本来の送り。
     * 数値 = 等幅 CAD 文字として 全角 1 字を「文字高 × この値」、半角をその半分で送る
     * (CADWe'll .tfv は 1.0607 ── 画面実測、TfvDecoder が設定)。
     */
    val monospaceAdvance: Double? = null,
    val pointMarkers: List<DxfPointMarker> = emptyList(),
    val ellipses: List<DxfEllipse> = emptyList(),
    val preservedSfcFeatures: List<DxfSfcFeature> = emptyList(),
    val unsupportedSfcFeatureCounts: Map<String, Int> = emptyMap(),
    val layouts: List<DxfLayout> = emptyList(),
    val viewports: List<DxfViewport> = emptyList(),
    val images: List<DxfImage> = emptyList()
)

/**
 * DXF LINE エンティティ
 */
data class DxfLine(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double,
    val color: Int = 7,
    val layer: String = "0",
    /** SXF の線種番号(1=実線 2=破線 7=点線 8=一点鎖線 ...)。tfv 等から読む時に付く */
    val lineType: Int = 1,
    /** SXF の線幅番号(1..9 = 0.13 0.18 0.25 0.35 0.5 0.7 1.0 1.4 2.0mm)。0 = 指定なし(レイヤの既定に従う) */
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)

/**
 * DXF CIRCLE エンティティ
 */
data class DxfCircle(
    val centerX: Double,
    val centerY: Double,
    val radius: Double,
    val color: Int = 7,
    val layer: String = "0",
    val lineType: Int = 1,
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)

/**
 * DXF ARC エンティティ
 * 円弧：中心点、半径、開始角度、終了角度で定義
 * 角度は度数法（0-360）、反時計回りが正
 */
data class DxfArc(
    val centerX: Double,
    val centerY: Double,
    val radius: Double,
    val startAngle: Double,  // 開始角度（度）
    val endAngle: Double,    // 終了角度（度）
    val color: Int = 7,
    val layer: String = "0",
    val lineType: Int = 1,
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)

/**
 * DXF LWPOLYLINE エンティティ
 */
data class DxfLwPolyline(
    val vertices: List<Pair<Double, Double>>,
    val isClosed: Boolean = false,
    val color: Int = 7,
    val layer: String = "0",
    val lineType: Int = 1,
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)

/**
 * DXF TEXT エンティティ
 */
data class DxfText(
    val x: Double,
    val y: Double,
    val text: String,
    val height: Double = 1.0,
    val rotation: Double = 0.0,
    val color: Int = 7,
    val alignH: Int = 0, // 水平アライメント（0=左、1=中央、2=右）
    val alignV: Int = 0, // 垂直アライメント（0=ベースライン、1=下、2=中央、3=上）
    val layer: String = "0",
    val sourceId: Int? = null,
    /**
     * 等幅 CAD 文字の全角 1 字の幅(ワールド単位)。null = 指定なし([DxfParseResult.monospaceAdvance] かフォント本来の送り)。
     * 送り = 全角 [charWidth] / 半角 [charWidth]/2 に [charSpacing] を足したもの(tfv の文字レコード、SXF の width/spacing)。
     */
    val charWidth: Double? = null,
    /** 文字間隔(ワールド単位)。[charWidth] がある時だけ使う */
    val charSpacing: Double = 0.0,
    /** 縦書き(1 字ずつ下へ並べる。半角と括弧類は 90° 回して置く)。tfv の文字フラグ / SXF の direct=2 */
    val vertical: Boolean = false,
    /**
     * 縦書きで、字を 1 字ずつ 90° 左へ寝かせて置く(正しい縦書きの字形を字の中心で -90° 回した形)。
     * tfv の縦書きで、配置コードの後ろに縦書きフォントの印(0x40)が無い文字。CADWe'll の PDF がこう描く
     * (2026-11-16 完成図面_第1号_平面図の「白線(実線）」3 件、漢字が横倒し・括弧は正立)。
     */
    val verticalSideways: Boolean = false,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)

/**
 * DXF ヘッダー情報
 */
data class DxfHeader(
    val acadVer: String = "AC1015",
    val insUnits: Int = 6,
    val extMin: Triple<Double, Double, Double> = Triple(0.0, 0.0, 0.0), // 図面範囲最小値
    val extMax: Triple<Double, Double, Double> = Triple(0.0, 0.0, 0.0), // 図面範囲最大値
    val limMin: Pair<Double, Double> = Pair(0.0, 0.0), // 図面制限最小値
    val limMax: Pair<Double, Double> = Pair(0.0, 0.0), // 図面制限最大値
    val insBase: Triple<Double, Double, Double> = Triple(0.0, 0.0, 0.0), // 挿入基点
    val dimScale: Double = 1.0 // 寸法尺度
)

/**
 * DXF HATCH エンティティ
 */
data class DxfHatch(
    val vertices: List<Pair<Double, Double>>,
    val color: Int = 7,
    val layer: String = "0",
    val trueColor: Int? = null,
    /** 単色の塗り(tfv の塗り)。SFC には境界の複合曲線 + fill_area_style_colour_feature で書く。false(DXF の HATCH 等)は輪郭線だけ書く */
    val solid: Boolean = false,
    /**
     * 表示専用。SFC の fill_area_style_colour_feature を描くために SfcParser が作る(元の feature は preservedSfcFeatures で別に保持)。
     * SFC へ書き出す側(DxfToSfc)はこれを書かない(書くと塗りが二重になる)
     */
    val displayOnly: Boolean = false,
    val lineType: Int = 1,
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)


/** SXF point_marker_feature. Marker size is in paper units and ignores sfig scale. */
data class DxfPointMarker(
    val x: Double,
    val y: Double,
    val markerCode: Int,
    val rotation: Double,
    val scale: Double,
    val color: Int = 7,
    val layer: String = "0",
    val sourceId: Int? = null,
)

/** SXF ellipse_feature, represented without tessellation. */
data class DxfEllipse(
    val centerX: Double,
    val centerY: Double,
    val radiusX: Double,
    val radiusY: Double,
    val rotation: Double,
    val color: Int = 7,
    val layer: String = "0",
    val lineType: Int = 1,
    val lineWidth: Int = 0,
    val sourceId: Int? = null,
)

/** SXF feature retained as source arguments for relationships the DXF model cannot express. */
data class DxfSfcFeature(
    val sourceId: Int,
    val featureType: String,
    val rawArguments: String,
    val layer: String? = null,
    val color: Int? = null,
    val compositeMembers: List<DxfSfcFeatureMember> = emptyList(),
)

data class DxfSfcFeatureMember(
    val sourceId: Int,
    val featureType: String,
    val rawArguments: String,
    val layer: String? = null,
    val color: Int? = null,
)

/**
 * DXF IMAGE エンティティ (IMAGEDEF 参照)
 */
data class DxfImage(
    val insertionX: Double,
    val insertionY: Double,
    val uX: Double,
    val uY: Double,
    val vX: Double,
    val vY: Double,
    val sizeU: Double,
    val sizeV: Double,
    val imageDefHandle: String,
    val imagePath: String? = null,
    val color: Int = 7,
    val layer: String = "0",
    val paperSpace: Boolean = false,
    val ownerHandle: String? = null
)
