package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.*
import com.jpaver.trianglelist.util.CanvasUtil
import java.awt.*
import java.awt.event.*
import java.awt.font.TextLayout
import java.awt.geom.*
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JPanel

/**
 * AWT Graphics2D ベースの DXF ビューワーパネル
 * JPanel を継承し、paintComponent で DXF エンティティを描画する
 */
class AwtCadPanel : JPanel() {

    private var rasterUnderlay: RasterUnderlay? = null
    fun setRasterUnderlay(value: RasterUnderlay?) { rasterUnderlay = value; repaint() }

    private var parseResult: DxfParseResult? = null
    private var flippedData: DxfParseResult? = null

    // ビュー変換パラメータ
    private var scale: Double = 1.0
    private var offsetX: Double = 0.0
    private var offsetY: Double = 0.0
    private var isInitialized = false

    // ドラッグ用
    private var lastDragPoint: Point? = null

    companion object {
        /** 紙の字の大きさ [pt] を 1/[dpi] インチに丸める(最低 1 点)。CADWe'll の PDF と同じ丸め([textSizeDpi]) */
        fun paperFontSizePt(pt: Double, dpi: Int): Double {
            val dots = Math.round(pt / 72.0 * dpi).coerceAtLeast(1L)
            return dots * 72.0 / dpi
        }

        // DXF は STYLE テーブルの XDATA (ACAD/1000) で "@MS Gothic" を既に宣言している
        // (DxfTable.kt) が、MS Gothic 自体は Microsoft 資産で自由に同梱できない。
        // web 版が Compose/Skia 描画で既に使っている「さわらびゴシック」(SIL OFL 1.1、
        // 自由に再配布可、common/src/desktopMain/resources/jp_font.ttf に1箇所だけ置き、
        // :desktop が :common に依存しているので classpath 経由で見える) を、こちらの
        // 内製ビューワーの近似フォントとして統一する (2026-08-12、PlatformTextMetrics.desktop.kt
        // の実測フォントとも同一ファイル)。旧 "SansSerif" は Java のデフォルト論理フォントで、
        // 日本語グリフの幅比率が実際の CAD 環境 (MS Gothic 系) と揃う保証が無かった。
        val japaneseFont: Font? by lazy {
            try {
                AwtCadPanel::class.java.classLoader.getResourceAsStream("jp_font.ttf")?.use { stream ->
                    Font.createFont(Font.TRUETYPE_FONT, stream)
                }
            } catch (e: Exception) {
                println("さわらびゴシック読み込み失敗、SansSerif にフォールバック: ${e.message}")
                null
            }
        }

        fun baseFont(): Font = japaneseFont ?: Font("SansSerif", Font.PLAIN, 1)

        /**
         * CADWe'll と同じ書体(MS ゴシック)。Windows に入っていればそれ、無ければ [baseFont]。
         * アプリ画面・PNG・PDF の図面描画はこれで描く(2026-11-14: アプリ画面だけ別の書体・別の文字組みで、字幅が CADWe'll と違っていた)。
         */
        val cadFont: Font by lazy {
            val ms = Font("MS Gothic", Font.PLAIN, 1)
            if (ms.getFamily(java.util.Locale.ENGLISH).equals("MS Gothic", ignoreCase = true)) ms else baseFont()
        }

        /** 縦書きで 90° 回す全角の字(括弧・長音・ダッシュ・波ダッシュ・三点リーダ・等号・矢印) */
        internal const val VERTICAL_ROTATED = "（）［］｛｝「」『』【】〔〕〈〉《》ー－～〜―‐…‥＝→←"

        /** 字形の無い字の代わり: Windows の MS ゴシック → Java の論理フォント Dialog(OS のフォントへ振り分ける) の順で、描ける方 */
        private val fallbackFonts: List<Font> by lazy {
            listOf(Font("MS Gothic", Font.PLAIN, 1), Font(Font.DIALOG, Font.PLAIN, 1))
        }

        internal fun fallbackFontFor(c: Char): Font? = fallbackFonts.firstOrNull { it.canDisplay(c) }

        // ACI カラーテーブル (0-255) — java.awt.Color 版（全インスタンスで共有）
        private val aciColorTable: Array<Color> = arrayOf(
        Color(0, 0, 0),          // 0: ByBlock
        Color(255, 0, 0),        // 1: Red
        Color(255, 255, 0),      // 2: Yellow
        Color(0, 255, 0),        // 3: Green
        Color(0, 255, 255),      // 4: Cyan
        Color(0, 0, 255),        // 5: Blue
        Color(255, 0, 255),      // 6: Magenta
        Color(0, 0, 0),          // 7: White→黒（白背景用）
        Color(128, 128, 128),    // 8: Gray
        Color(192, 192, 192),    // 9: Light Gray
        Color(255, 0, 0),        // 10
        Color(255, 127, 127),    // 11
        Color(204, 0, 0),        // 12
        Color(204, 102, 102),    // 13
        Color(153, 0, 0),        // 14
        Color(153, 76, 76),      // 15
        Color(127, 0, 0),        // 16
        Color(127, 63, 63),      // 17
        Color(76, 0, 0),         // 18
        Color(76, 38, 38),       // 19
        Color(255, 63, 0),       // 20
        Color(255, 159, 127),    // 21
        Color(204, 51, 0),       // 22
        Color(204, 127, 102),    // 23
        Color(153, 38, 0),       // 24
        Color(153, 95, 76),      // 25
        Color(127, 31, 0),       // 26
        Color(127, 79, 63),      // 27
        Color(76, 19, 0),        // 28
        Color(76, 47, 38),       // 29
        Color(255, 127, 0),      // 30
        Color(255, 191, 127),    // 31
        Color(204, 102, 0),      // 32
        Color(204, 153, 102),    // 33
        Color(153, 76, 0),       // 34
        Color(153, 114, 76),     // 35
        Color(127, 63, 0),       // 36
        Color(127, 95, 63),      // 37
        Color(76, 38, 0),        // 38
        Color(76, 57, 38),       // 39
        Color(255, 191, 0),      // 40
        Color(255, 223, 127),    // 41
        Color(204, 153, 0),      // 42
        Color(204, 178, 102),    // 43
        Color(153, 114, 0),      // 44
        Color(153, 133, 76),     // 45
        Color(127, 95, 0),       // 46
        Color(127, 111, 63),     // 47
        Color(76, 57, 0),        // 48
        Color(76, 66, 38),       // 49
        Color(255, 255, 0),      // 50
        Color(255, 255, 127),    // 51
        Color(204, 204, 0),      // 52
        Color(204, 204, 102),    // 53
        Color(153, 153, 0),      // 54
        Color(153, 153, 76),     // 55
        Color(127, 127, 0),      // 56
        Color(127, 127, 63),     // 57
        Color(76, 76, 0),        // 58
        Color(76, 76, 38),       // 59
        Color(191, 255, 0),      // 60
        Color(223, 255, 127),    // 61
        Color(153, 204, 0),      // 62
        Color(178, 204, 102),    // 63
        Color(114, 153, 0),      // 64
        Color(133, 153, 76),     // 65
        Color(95, 127, 0),       // 66
        Color(111, 127, 63),     // 67
        Color(57, 76, 0),        // 68
        Color(66, 76, 38),       // 69
        Color(127, 255, 0),      // 70
        Color(191, 255, 127),    // 71
        Color(102, 204, 0),      // 72
        Color(153, 204, 102),    // 73
        Color(76, 153, 0),       // 74
        Color(114, 153, 76),     // 75
        Color(63, 127, 0),       // 76
        Color(95, 127, 63),      // 77
        Color(38, 76, 0),        // 78
        Color(57, 76, 38),       // 79
        Color(63, 255, 0),       // 80
        Color(159, 255, 127),    // 81
        Color(51, 204, 0),       // 82
        Color(127, 204, 102),    // 83
        Color(38, 153, 0),       // 84
        Color(95, 153, 76),      // 85
        Color(31, 127, 0),       // 86
        Color(79, 127, 63),      // 87
        Color(19, 76, 0),        // 88
        Color(47, 76, 38),       // 89
        Color(0, 255, 0),        // 90
        Color(127, 255, 127),    // 91
        Color(0, 204, 0),        // 92
        Color(102, 204, 102),    // 93
        Color(0, 153, 0),        // 94
        Color(76, 153, 76),      // 95
        Color(0, 127, 0),        // 96
        Color(63, 127, 63),      // 97
        Color(0, 76, 0),         // 98
        Color(38, 76, 38),       // 99
        Color(0, 255, 63),       // 100
        Color(127, 255, 159),    // 101
        Color(0, 204, 51),       // 102
        Color(102, 204, 127),    // 103
        Color(0, 153, 38),       // 104
        Color(76, 153, 95),      // 105
        Color(0, 127, 31),       // 106
        Color(63, 127, 79),      // 107
        Color(0, 76, 19),        // 108
        Color(38, 76, 47),       // 109
        Color(0, 255, 127),      // 110
        Color(127, 255, 191),    // 111
        Color(0, 204, 102),      // 112
        Color(102, 204, 153),    // 113
        Color(0, 153, 76),       // 114
        Color(76, 153, 114),     // 115
        Color(0, 127, 63),       // 116
        Color(63, 127, 95),      // 117
        Color(0, 76, 38),        // 118
        Color(38, 76, 57),       // 119
        Color(0, 255, 191),      // 120
        Color(127, 255, 223),    // 121
        Color(0, 204, 153),      // 122
        Color(102, 204, 178),    // 123
        Color(0, 153, 114),      // 124
        Color(76, 153, 133),     // 125
        Color(0, 127, 95),       // 126
        Color(63, 127, 111),     // 127
        Color(0, 76, 57),        // 128
        Color(38, 76, 66),       // 129
        Color(0, 255, 255),      // 130
        Color(127, 255, 255),    // 131
        Color(0, 204, 204),      // 132
        Color(102, 204, 204),    // 133
        Color(0, 153, 153),      // 134
        Color(76, 153, 153),     // 135
        Color(0, 127, 127),      // 136
        Color(63, 127, 127),     // 137
        Color(0, 76, 76),        // 138
        Color(38, 76, 76),       // 139
        Color(0, 191, 255),      // 140
        Color(127, 223, 255),    // 141
        Color(0, 153, 204),      // 142
        Color(102, 178, 204),    // 143
        Color(0, 114, 153),      // 144
        Color(76, 133, 153),     // 145
        Color(0, 95, 127),       // 146
        Color(63, 111, 127),     // 147
        Color(0, 57, 76),        // 148
        Color(38, 66, 76),       // 149
        Color(0, 127, 255),      // 150
        Color(127, 191, 255),    // 151
        Color(0, 102, 204),      // 152
        Color(102, 153, 204),    // 153
        Color(0, 76, 153),       // 154
        Color(76, 114, 153),     // 155
        Color(0, 63, 127),       // 156
        Color(63, 95, 127),      // 157
        Color(0, 38, 76),        // 158
        Color(38, 57, 76),       // 159
        Color(0, 63, 255),       // 160
        Color(127, 159, 255),    // 161
        Color(0, 51, 204),       // 162
        Color(102, 127, 204),    // 163
        Color(0, 38, 153),       // 164
        Color(76, 95, 153),      // 165
        Color(0, 31, 127),       // 166
        Color(63, 79, 127),      // 167
        Color(0, 19, 76),        // 168
        Color(38, 47, 76),       // 169
        Color(0, 0, 255),        // 170
        Color(127, 127, 255),    // 171
        Color(0, 0, 204),        // 172
        Color(102, 102, 204),    // 173
        Color(0, 0, 153),        // 174
        Color(76, 76, 153),      // 175
        Color(0, 0, 127),        // 176
        Color(63, 63, 127),      // 177
        Color(0, 0, 76),         // 178
        Color(38, 38, 76),       // 179
        Color(63, 0, 255),       // 180
        Color(159, 127, 255),    // 181
        Color(51, 0, 204),       // 182
        Color(127, 102, 204),    // 183
        Color(38, 0, 153),       // 184
        Color(95, 76, 153),      // 185
        Color(31, 0, 127),       // 186
        Color(79, 63, 127),      // 187
        Color(19, 0, 76),        // 188
        Color(47, 38, 76),       // 189
        Color(127, 0, 255),      // 190
        Color(191, 127, 255),    // 191
        Color(102, 0, 204),      // 192
        Color(153, 102, 204),    // 193
        Color(76, 0, 153),       // 194
        Color(114, 76, 153),     // 195
        Color(63, 0, 127),       // 196
        Color(95, 63, 127),      // 197
        Color(38, 0, 76),        // 198
        Color(57, 38, 76),       // 199
        Color(191, 0, 255),      // 200
        Color(223, 127, 255),    // 201
        Color(153, 0, 204),      // 202
        Color(178, 102, 204),    // 203
        Color(114, 0, 153),      // 204
        Color(133, 76, 153),     // 205
        Color(95, 0, 127),       // 206
        Color(111, 63, 127),     // 207
        Color(57, 0, 76),        // 208
        Color(66, 38, 76),       // 209
        Color(255, 0, 255),      // 210
        Color(255, 127, 255),    // 211
        Color(204, 0, 204),      // 212
        Color(204, 102, 204),    // 213
        Color(153, 0, 153),      // 214
        Color(153, 76, 153),     // 215
        Color(127, 0, 127),      // 216
        Color(127, 63, 127),     // 217
        Color(76, 0, 76),        // 218
        Color(76, 38, 76),       // 219
        Color(255, 0, 191),      // 220
        Color(255, 127, 223),    // 221
        Color(204, 0, 153),      // 222
        Color(204, 102, 178),    // 223
        Color(153, 0, 114),      // 224
        Color(153, 76, 133),     // 225
        Color(127, 0, 95),       // 226
        Color(127, 63, 111),     // 227
        Color(76, 0, 57),        // 228
        Color(76, 38, 66),       // 229
        Color(255, 0, 127),      // 230
        Color(255, 127, 191),    // 231
        Color(204, 0, 102),      // 232
        Color(204, 102, 153),    // 233
        Color(153, 0, 76),       // 234
        Color(153, 76, 114),     // 235
        Color(127, 0, 63),       // 236
        Color(127, 63, 95),      // 237
        Color(76, 0, 38),        // 238
        Color(76, 38, 57),       // 239
        Color(255, 0, 63),       // 240
        Color(255, 127, 159),    // 241
        Color(204, 0, 51),       // 242
        Color(204, 102, 127),    // 243
        Color(153, 0, 38),       // 244
        Color(153, 76, 95),      // 245
        Color(127, 0, 31),       // 246
        Color(127, 63, 79),      // 247
        Color(76, 0, 19),        // 248
        Color(76, 38, 47),       // 249
        Color(51, 51, 51),       // 250
        Color(80, 80, 80),       // 251
        Color(105, 105, 105),    // 252
        Color(130, 130, 130),    // 253
        Color(190, 190, 190),    // 254
        Color(255, 255, 255),    // 255
        )
    }

    /** 方眼と原点の十字を描くか(縮小画像など、図面だけを描きたい時は false) */
    var showGuides = true

    /**
     * 紙の線幅・線種で描く時の「ワールド単位 / 紙 mm」。null(既定) = 従来どおり全線を画面 1px の実線で描く(ビューワ)。
     * 値がある時は SXF 線幅番号 → 紙 mm([PaperStroke.SXF_WIDTH_MM])を太さに、SXF 線種番号を破線パターンにする(PDF 出力)。
     */
    var paperUnitsPerMm: Double? = null

    /** 紙の線幅を丸める解像度(dpi)。CADWe'll の PDF は 600dpi のドットに丸めた幅(0.13mm → 0.36pt)。null = 丸めない */
    var lineWidthDpi: Int? = null

    /**
     * 円・円弧を折れ線にして頂点を丸める出力の格子(dpi、出力座標が pt の時)。null = 丸めない(Ellipse2D / Arc2D のまま)。
     * CADWe'll の PDF は円・円弧をベジェでなく、出力の左上を原点とする 1/600 インチ格子に頂点を乗せた折れ線で出す
     * (2026-11-16 golden 5 枚: ベジェ 0 個、全座標が 1/600 インチの倍数)。半径が格子 1〜2 個分の円(縁石断面の点模様)は
     * 1 格子の短い線か長さ 0 の線に潰れ、長さ 0 の線は PDF の規則(角端の退化した線は描かない)で紙に出ない。
     */
    var curveGridDpi: Int? = null

    /**
     * 紙に描く時の字の大きさを丸める解像度(dpi)。null = 丸めない(ビューワ)。
     * CADWe'll の PDF の字の大きさ(Tf × 行列)は文字高を 1/1200 インチ(0.06pt)に丸めた値
     * (2026-11-16 golden 5 枚: 3.5mm→9.90pt、5mm→14.16pt、1.8mm→5.10pt、7mm→19.86pt、10mm→28.32pt、14mm→39.66pt)。
     * 値がある時は、字を描く変換を紙 pt 単位に直してから描く(ワールド単位のまま描くと PdfBoxGraphics2D が
     * 変換行列を小数 4 桁で書き、0.005669 → 0.0057 で字が 0.5% 大きくなる)。
     */
    var textSizeDpi: Int? = null

    /** 文字のフォント(null = [baseFont])。PDF ではフォントを埋め込むために MS ゴシックを渡す */
    var textFont: Font? = null
    /** 判定枠(LabelBox)と文字の基準点アンカーを重ねて描くか(boxes on 連動) */
    var showLabelBoxes = false

    /**
     * 描いた文字の記録先。null でなければ [paint] のたびに空にしてから、描いた文字 1 つごとに [DrawnText] を足す。
     * 矩形は描画と同じ計算(同じフォント・同じ送り・同じ回転)から出した実寸の字形の外形(反転済みワールド座標)。後から推定し直さない。
     */
    var textRecorder: MutableList<DrawnText>? = null

    /** 図形を描き始めた時の変換(ワールド → 出力)。字形の外形をワールド座標に戻すのに使う */
    private var worldBase: AffineTransform? = null
    /** 1 文字列の描画中に集める字形の外形(ワールド座標の四隅) */
    private var glyphSink: MutableList<DrawnText.Glyph>? = null
    var labelMetrics: com.jpaver.trianglelist.label.LabelMetrics = com.jpaver.trianglelist.label.LabelMetrics.Approximate

    init {
        background = Color.WHITE
        isFocusable = true

        // パンのドラッグ
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                lastDragPoint = e.point
            }

            override fun mouseReleased(e: MouseEvent) {
                lastDragPoint = null
            }
        })

        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                val last = lastDragPoint ?: return
                panBy((e.x - last.x).toDouble(), (e.y - last.y).toDouble())
                lastDragPoint = e.point
            }
        })

        // ホイールでズーム（カーソル中心）
        addMouseWheelListener { e ->
            val zoomFactor = if (e.wheelRotation > 0) 0.9 else 1.1
            zoomAt(e.x.toDouble(), e.y.toDouble(), zoomFactor)
        }
    }

    internal val view: CadPanelView get() = CadPanelView(scale, offsetX, offsetY)

    internal fun resetView() {
        isInitialized = false
        repaint()
    }

    internal fun panBy(dx: Double, dy: Double) {
        offsetX += dx
        offsetY += dy
        repaint()
    }

    internal fun zoomAt(x: Double, y: Double, factor: Double) {
        val newScale = (scale * factor).coerceIn(0.0001, 1000.0)
        val ratio = newScale / scale
        setView(newScale, x - (x - offsetX) * ratio, y - (y - offsetY) * ratio)
    }

    internal var modelMarkers: List<Pair<Double, Double>> = emptyList()
    internal var paperMarker: Pair<Double, Double>? = null

    private var activeLayout: com.jpaver.trianglelist.dxf.DxfLayout? = null
    private var flippedModel: DxfParseResult? = null
    private var viewportScale = 1.0
    private var baseDir: File? = null
    private val dxfImageCache = mutableMapOf<String, Pair<Long, BufferedImage?>>()

    fun setParseResult(
        result: DxfParseResult?,
        layout: com.jpaver.trianglelist.dxf.DxfLayout? = null,
        model: DxfParseResult? = null,
        baseDir: File? = null
    ) {
        if (activeLayout != layout) isInitialized = false
        activeLayout = layout
        if (baseDir != null && this.baseDir != baseDir) {
            dxfImageCache.clear()
        }
        if (baseDir != null) this.baseDir = baseDir
        flippedModel = model?.let { CanvasUtil.flipYAxis(it) }
        parseResult = result
        flippedData = result?.let { CanvasUtil.flipYAxis(it) }
        if (result != null && !isInitialized) {
            isInitialized = false // fitToView を paintComponent 内で実行
        }
        repaint()
    }

    private fun aciToAwtColor(aciIndex: Int): Color {
        return when {
            // 白背景なので ACI 7(白/黒) と 256(ByLayer) は黒で描画
            aciIndex == DxfConstants.Colors.WHITE_BLACK -> Color.BLACK
            aciIndex == DxfConstants.Colors.WHITE -> Color.BLACK
            aciIndex in 0..255 -> aciColorTable[aciIndex]
            else -> Color.BLACK
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2d = g as Graphics2D

        // 明示的に白背景を描画（SwingPanel が JPanel.background を無視する場合の対策）
        g2d.color = Color.WHITE
        g2d.fillRect(0, 0, width, height)

        // アンチエイリアス
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)

        val data = flippedData ?: return

        // 初回表示時にフィット
        if (!isInitialized) {
            fitToView(data)
            isInitialized = true
        }

        // ワールド→スクリーン変換
        val viewTransform = AffineTransform().apply {
            translate(offsetX, offsetY)
            scale(scale, scale)
        }
        g2d.transform(viewTransform)

        rasterUnderlay?.let { raster ->
            val p = raster.placement
            val before = g2d.composite
            g2d.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, p.opacity)
            val placement = AffineTransform().apply {
                translate(p.x, -(p.y + p.height))
                scale(p.width / raster.image.width, p.height / raster.image.height)
            }
            g2d.drawImage(raster.image, placement, null)
            g2d.composite = before
        }

        // グリッド描画
        if (showGuides && activeLayout == null) drawGrid(g2d)

        // 原点十字
        if (showGuides && activeLayout == null) drawOriginCross(g2d)

        activeLayout?.sheetBounds()?.let { (left, right, top, bottom) ->
            g2d.color = Color(222, 225, 229)
            val outside = java.awt.geom.Area(g2d.clip ?: Rectangle2D.Double(
                -offsetX / scale, -offsetY / scale, width / scale, height / scale
            ))
            outside.subtract(java.awt.geom.Area(Rectangle2D.Double(left, top, right - left, bottom - top)))
            g2d.fill(outside)
        }

        textRecorder?.clear()
        worldBase = AffineTransform(g2d.transform)
        flippedModel?.let { model ->
            for (viewport in data.viewports.filter { it.displaysModel }) {
                val (left, right, top, bottom) = viewport.clipBounds()
                val view = g2d.create() as Graphics2D
                try {
                    view.clip(Rectangle2D.Double(left, top, right - left, bottom - top))
                    view.translate(viewport.screenX, viewport.screenY)
                    view.scale(viewport.scale, viewport.scale)
                    view.rotate(Math.toRadians(-viewport.viewTwist))
                    viewportScale = viewport.scale
                    drawEntities(view, model.visibleIn(viewport))
                    drawMarkers(view, modelMarkers)
                } finally {
                    viewportScale = 1.0
                    view.dispose()
                }
            }
        }
        drawEntities(g2d, data)
        drawMarkers(g2d, if (activeLayout == null) modelMarkers else listOfNotNull(paperMarker))
        if (showLabelBoxes) {
            parseResult?.let { drawLabelBoxes(g2d, it) }
        }
    }

    private fun drawMarkers(g2d: Graphics2D, points: List<Pair<Double, Double>>) {
        if (points.isEmpty()) return
        val pixel = 1 / (scale * viewportScale)
        val radius = pixel * 8
        g2d.color = Color(0x1565C0)
        g2d.stroke = BasicStroke((pixel * 2).toFloat())
        for ((x, y) in points) {
            g2d.draw(Ellipse2D.Double(x - radius, -y - radius, radius * 2, radius * 2))
        }
    }

    private fun isWhiteMaskHatch(hatch: DxfHatch): Boolean =
        hatch.trueColor == 0xFFFFFF || hatch.trueColor == 0xFFFFDC || hatch.layer.endsWith("_LABEL", ignoreCase = true)

    private fun drawEntities(g2d: Graphics2D, data: DxfParseResult) {
        drawImages(g2d, data.images)
        drawHatches(g2d, data.hatches.filterNot(::isWhiteMaskHatch))
        drawLines(g2d, data.lines)
        drawCircles(g2d, data.circles)
        drawArcs(g2d, data.arcs)
        drawPolylines(g2d, data.lwPolylines.filterNot { it.layer.endsWith("_LABEL", ignoreCase = true) })
        drawEllipses(g2d, data.ellipses)
        drawHatches(g2d, data.hatches.filter(::isWhiteMaskHatch))
        drawPolylines(g2d, data.lwPolylines.filter { it.layer.endsWith("_LABEL", ignoreCase = true) })
        drawTexts(g2d, data.texts, data.monospaceAdvance)
    }

    private fun resolveImageFile(rawPath: String): File? {
        val direct = File(rawPath)
        if (direct.isFile) return direct
        baseDir?.let { dir ->
            val rel = File(dir, rawPath)
            if (rel.isFile) return rel
            val byName = File(dir, direct.name)
            if (byName.isFile) return byName
        }
        return null
    }

    private fun drawImages(g2d: Graphics2D, images: List<DxfImage>) {
        if (images.isEmpty()) return
        for (img in images) {
            val rawPath = img.imagePath ?: continue
            val file = resolveImageFile(rawPath) ?: continue
            val key = file.absolutePath
            val mtime = file.lastModified()
            val cached = dxfImageCache[key]
            val bmp = if (cached != null && cached.first == mtime) {
                cached.second
            } else {
                val loaded = try { ImageIO.read(file) } catch (_: Exception) { null }
                dxfImageCache[key] = mtime to loaded
                loaded
            } ?: continue
            if (bmp.width <= 0 || bmp.height <= 0) continue

            val sx = img.sizeU / bmp.width
            val sy = img.sizeV / bmp.height
            val m00 = sx * img.uX
            val m10 = -sx * img.uY
            val m01 = -sy * img.vX
            val m11 = sy * img.vY
            val tx = img.insertionX + img.sizeV * img.vX
            val ty = -(img.insertionY + img.sizeV * img.vY)
            val txForm = AffineTransform(m00, m10, m01, m11, tx, ty)
            g2d.drawImage(bmp, txForm, null)
        }
    }

    private fun fitToView(data: DxfParseResult) {
        val bounds = activeLayout?.sheetBounds() ?: calculateBounds(data) ?: return
        val (minX, maxX, minY, maxY) = bounds
        val drawingWidth = maxX - minX
        val drawingHeight = maxY - minY
        if (drawingWidth <= 0 || drawingHeight <= 0) return

        val canvasW = width.toDouble()
        val canvasH = height.toDouble()
        if (canvasW <= 0 || canvasH <= 0) return

        scale = minOf(canvasW / drawingWidth, canvasH / drawingHeight) * 0.9

        val drawingCenterX = (minX + maxX) / 2.0
        val drawingCenterY = (minY + maxY) / 2.0
        offsetX = canvasW / 2.0 - drawingCenterX * scale
        offsetY = canvasH / 2.0 - drawingCenterY * scale
    }

    private fun calculateBounds(data: DxfParseResult): List<Double>? {
        // ヘッダーから取得
        data.header?.let { header ->
            val minX = header.extMin.first
            val minY = header.extMin.second
            val maxX = header.extMax.first
            val maxY = header.extMax.second
            if (maxX > minX && maxY > minY) {
                return listOf(minX, maxX, minY, maxY)
            }
            if (header.limMax.first > header.limMin.first && header.limMax.second > header.limMin.second) {
                return listOf(header.limMin.first, header.limMax.first, header.limMin.second, header.limMax.second)
            }
        }

        // エンティティから計算
        val xs = mutableListOf<Double>()
        val ys = mutableListOf<Double>()

        data.lines.forEach { line ->
            xs += line.x1; xs += line.x2
            ys += line.y1; ys += line.y2
        }
        data.circles.forEach { circle ->
            xs += circle.centerX - circle.radius; xs += circle.centerX + circle.radius
            ys += circle.centerY - circle.radius; ys += circle.centerY + circle.radius
        }
        data.arcs.forEach { arc ->
            xs += arc.centerX - arc.radius; xs += arc.centerX + arc.radius
            ys += arc.centerY - arc.radius; ys += arc.centerY + arc.radius
        }
        data.lwPolylines.forEach { poly ->
            poly.vertices.forEach { (x, y) -> xs += x; ys += y }
        }
        data.texts.forEach { text ->
            xs += text.x; ys += text.y
        }
        data.hatches.forEach { hatch ->
            hatch.vertices.forEach { (x, y) -> xs += x; ys += y }
        }
        data.images.forEach { img ->
            val corners = listOf(
                0.0 to 0.0,
                img.sizeU to 0.0,
                0.0 to img.sizeV,
                img.sizeU to img.sizeV
            )
            corners.forEach { (u, v) ->
                xs += img.insertionX + u * img.uX + v * img.vX
                ys += -(img.insertionY + u * img.uY + v * img.vY)
            }
        }

        if (xs.isEmpty() || ys.isEmpty()) return null

        if (xs.size >= 50 && (xs.max() - xs.min() > 1_000_000.0 || ys.max() - ys.min() > 1_000_000.0)) {
            val sortedX = xs.sorted()
            val sortedY = ys.sorted()
            val p5X = sortedX[(sortedX.size * 0.05).toInt()]
            val p95X = sortedX[(sortedX.size * 0.95).toInt()]
            val p5Y = sortedY[(sortedY.size * 0.05).toInt()]
            val p95Y = sortedY[(sortedY.size * 0.95).toInt()]
            val marginX = (p95X - p5X) * 0.2
            val marginY = (p95Y - p5Y) * 0.2
            val filteredX = xs.filter { it in (p5X - marginX)..(p95X + marginX) }
            val filteredY = ys.filter { it in (p5Y - marginY)..(p95Y + marginY) }
            if (filteredX.isNotEmpty() && filteredY.isNotEmpty()) {
                return listOf(filteredX.min(), filteredX.max(), filteredY.min(), filteredY.max())
            }
        }

        return listOf(xs.min(), xs.max(), ys.min(), ys.max())
    }

    fun setView(scale: Double, offsetX: Double, offsetY: Double) {
        this.scale = scale
        this.offsetX = offsetX
        this.offsetY = offsetY
        this.isInitialized = true
        repaint()
    }

    private fun drawGrid(g2d: Graphics2D) {
        val gridSpacing = 1000.0
        val gridColor = Color(200, 200, 200, 50)
        g2d.color = gridColor
        val strokeWidth = (1.0 / scale).toFloat()
        g2d.stroke = BasicStroke(strokeWidth)

        val worldMinX = -offsetX / scale
        val worldMinY = -offsetY / scale
        val worldMaxX = (width - offsetX) / scale
        val worldMaxY = (height - offsetY) / scale

        var gx = (worldMinX / gridSpacing).toLong() * gridSpacing
        while (gx <= worldMaxX) {
            g2d.draw(Line2D.Double(gx, worldMinY, gx, worldMaxY))
            gx += gridSpacing
        }
        var gy = (worldMinY / gridSpacing).toLong() * gridSpacing
        while (gy <= worldMaxY) {
            g2d.draw(Line2D.Double(worldMinX, gy, worldMaxX, gy))
            gy += gridSpacing
        }
    }

    private fun drawOriginCross(g2d: Graphics2D) {
        val crossSize = 100.0 / scale
        val strokeWidth = (2.0 / scale).toFloat()
        g2d.color = Color.RED
        g2d.stroke = BasicStroke(strokeWidth)
        g2d.draw(Line2D.Double(-crossSize, 0.0, crossSize, 0.0))
        g2d.draw(Line2D.Double(0.0, -crossSize, 0.0, crossSize))
    }

    /** 線 1 本の筆。[paperUnitsPerMm] が無ければ画面の px で描く実線（太さは [screenPx]） */
    private fun strokeFor(lineType: Int, lineWidth: Int, lengthWorld: Double? = null): Stroke {
        val k = paperUnitsPerMm ?: return BasicStroke((PaperStroke.screenPx(lineWidth) / (scale * viewportScale)).toFloat())
        return PaperStroke.stroke(lineType, lineWidth, k, lineWidthDpi, lengthWorld?.let { it / k })
    }

    private fun drawLines(g2d: Graphics2D, lines: List<DxfLine>) {
        lines.forEach { line ->
            val len = Math.hypot(line.x2 - line.x1, line.y2 - line.y1)
            g2d.color = aciToAwtColor(line.color)
            val k = paperUnitsPerMm
            val pattern = if (k != null) PaperStroke.patternMm(line.lineType, lineWidthDpi) else null
            val pieces = if (k != null && pattern != null && len > 0.0) PaperStroke.pieces(len / k, pattern) else null
            if (k != null && pieces != null) {
                // 破線・鎖線は線を引く区間ごとに実線で描く(両端が余りを受け持つ CADWe'll の描き方、[PaperStroke.pieces])
                g2d.stroke = strokeFor(1, line.lineWidth)
                val ux = (line.x2 - line.x1) / len; val uy = (line.y2 - line.y1) / len
                for (pc in pieces) {
                    val a = pc[0] * k; val b = pc[1] * k
                    g2d.draw(Line2D.Double(line.x1 + ux * a, line.y1 + uy * a, line.x1 + ux * b, line.y1 + uy * b))
                }
            } else {
                g2d.stroke = strokeFor(line.lineType, line.lineWidth, len)
                g2d.draw(Line2D.Double(line.x1, line.y1, line.x2, line.y2))
            }
        }
    }

    private fun drawCircles(g2d: Graphics2D, circles: List<DxfCircle>) {
        circles.forEach { circle ->
            g2d.stroke = strokeFor(circle.lineType, circle.lineWidth)
            g2d.color = aciToAwtColor(circle.color)
            val d = circle.radius * 2.0
            drawCurve(g2d, Ellipse2D.Double(
                circle.centerX - circle.radius,
                circle.centerY - circle.radius,
                d, d
            ))
        }
    }

    private fun drawArcs(g2d: Graphics2D, arcs: List<DxfArc>) {
        arcs.forEach { arc ->
            g2d.stroke = strokeFor(arc.lineType, arc.lineWidth)
            g2d.color = aciToAwtColor(arc.color)
            val d = arc.radius * 2.0

            // 角度は元の(Y 上向きの)座標で反時計回り。Y を反転した座標を画面にそのまま写すので、元の角度 θ の点は画面でも
            // 見た目の角度 θ(上が 90°)にある。Arc2D の角度も画面の見た目の反時計回りなので、反転せずにそのまま渡す。
            // (2026-11-13: 以前は角度を反転していて、円弧が上下逆に描かれていた。完成図面_横断図（1）の縁石の下の弧が
            //  CADWe'll の PDF では下向きの椀、AICAD では上向きのドームになっていた)
            val startAngle = arc.startAngle
            var sweepAngle = (arc.endAngle - arc.startAngle) % 360.0
            if (sweepAngle <= 0) sweepAngle += 360.0

            // Arc2D は開始角度と extent（スイープ角度）で指定
            drawCurve(g2d, Arc2D.Double(
                arc.centerX - arc.radius,
                arc.centerY - arc.radius,
                d, d,
                startAngle, sweepAngle,
                Arc2D.OPEN
            ))
        }
    }

    /** 円・円弧を描く。[curveGridDpi] があれば格子に丸めた折れ線([CurveGrid.gridPolyline])、無ければそのまま */
    private fun drawCurve(g2d: Graphics2D, shape: Shape) {
        val dpi = curveGridDpi
        if (dpi == null) { g2d.draw(shape); return }
        CurveGrid.gridPolyline(shape, g2d.transform, 72.0 / dpi)?.let { g2d.draw(it) }
    }

    private fun drawPolylines(g2d: Graphics2D, polylines: List<DxfLwPolyline>) {
        polylines.forEach { polyline ->
            if (polyline.vertices.size < 2) return@forEach
            g2d.stroke = strokeFor(polyline.lineType, polyline.lineWidth)
            g2d.color = aciToAwtColor(polyline.color)

            val path = GeneralPath()
            val first = polyline.vertices.first()
            path.moveTo(first.first.toFloat(), first.second.toFloat())

            polyline.vertices.drop(1).forEach { (x, y) ->
                path.lineTo(x.toFloat(), y.toFloat())
            }

            if (polyline.isClosed && polyline.vertices.size > 2) {
                path.closePath()
            }

            g2d.draw(path)
        }
    }

    private fun drawEllipses(g2d: Graphics2D, ellipses: List<DxfEllipse>) {
        ellipses.forEach { e ->
            g2d.stroke = strokeFor(e.lineType, e.lineWidth)
            g2d.color = aciToAwtColor(e.color)
            val saved = g2d.transform
            g2d.rotate(Math.toRadians(-e.rotation), e.centerX, e.centerY)
            g2d.draw(Ellipse2D.Double(e.centerX - e.radiusX, e.centerY - e.radiusY, e.radiusX * 2, e.radiusY * 2))
            g2d.transform = saved
        }
    }

    /** いまの変換で描いた局所の矩形 [r] を、ワールド座標の四隅にする */
    private fun toWorldCorners(g2d: Graphics2D, r: Rectangle2D): List<Point2D.Double> {
        val toWorld = (worldBase ?: AffineTransform()).createInverse().apply { concatenate(g2d.transform) }
        return listOf(Point2D.Double(r.minX, r.minY), Point2D.Double(r.maxX, r.minY), Point2D.Double(r.maxX, r.maxY), Point2D.Double(r.minX, r.maxY))
            .map { p -> Point2D.Double().also { toWorld.transform(p, it) } }
    }

    private fun toWorldShape(g2d: Graphics2D, shape: Shape): Shape {
        val toWorld = (worldBase ?: AffineTransform()).createInverse().apply { concatenate(g2d.transform) }
        return toWorld.createTransformedShape(shape)
    }

    /** 集めた字形から 1 文字列の記録を作る。外形 = 文字列の向き(回転)に沿った、字形全部を囲む矩形 */
    private fun recordText(index: Int, text: DxfText, glyphs: List<DrawnText.Glyph>) {
        val rec = textRecorder ?: return
        if (glyphs.isEmpty()) return
        val rad = Math.toRadians(text.rotation) // 反転済み座標では画面の見た目で反時計回り = -rotation の回転
        val back = AffineTransform.getRotateInstance(rad, text.x, text.y)
        val fwd = AffineTransform.getRotateInstance(-rad, text.x, text.y)
        var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (g in glyphs) for (c in g.corners) {
            val p = back.transform(c, null)
            minX = minOf(minX, p.x); maxX = maxOf(maxX, p.x); minY = minOf(minY, p.y); maxY = maxOf(maxY, p.y)
        }
        val box = listOf(Point2D.Double(minX, minY), Point2D.Double(maxX, minY), Point2D.Double(maxX, maxY), Point2D.Double(minX, maxY))
            .map { p -> Point2D.Double().also { fwd.transform(p, it) } }
        rec += DrawnText(index, text.text, text.sourceId, text.layer, text.color, text.vertical, text.height, text.rotation, box, glyphs)
    }

    private fun drawTexts(g2d: Graphics2D, texts: List<DxfText>, monospaceAdvance: Double? = null) {
        texts.forEachIndexed { index, text ->
            glyphSink = if (textRecorder != null) mutableListOf() else null
            drawText(g2d, text, monospaceAdvance)
            glyphSink?.let { recordText(index, text, it) }
            glyphSink = null
        }
    }

    private fun drawText(g2d: Graphics2D, text: DxfText, monospaceAdvance: Double?) {
        run {
            g2d.color = aciToAwtColor(text.color)

            // DXF の height はワールド座標単位
            // AffineTransform が自動でスケールするのでそのまま使用
            val fontSize = text.height.toFloat()
            if (fontSize <= 0f) return@run
            // 空文字は TextLayout が IllegalArgumentException を投げる (図枠の空欄セル由来、
            // 見た目には出ない要素なのでここで安全にスキップする。2026-08-12: --viewer=awt の
            // ライブ viewer がこれで白画面クラッシュしていた ── AwtCadPanelImageGoldenTest は
            // 呼び出し側で個別に filter していたが、panel 自体には guard が無かった)。
            if (text.text.isEmpty()) return@run

            val font = (textFont ?: if (text.charWidth != null || text.vertical) cadFont else baseFont()).deriveFont(fontSize)
            g2d.font = font
            val frc = g2d.fontRenderContext
            if (text.vertical) {
                drawVerticalText(g2d, text, font)
                return@run
            }
            val textLayout = TextLayout(text.text, font, frc)
            // 等幅 CAD 文字: 文字ごとの幅が分かっていれば 全角 = charWidth、半角 = その半分 に文字間隔を足して送る。
            // 分からなければ (CADWe'll 等) 全角 = 文字高 × monospaceAdvance、半角 = その半分で送る
            val cw = text.charWidth
            val cells = if (cw != null) text.text.map { c -> cw * cadCharWeight(c) + text.charSpacing }
                else monospaceAdvance?.let { k -> text.text.map { c -> fontSize * k * cadCharWeight(c) } }
            // 末尾の文字間隔は文字列の幅に入れない(CADWe'll の中央・右寄せの位置と一致)
            val textWidth = cells?.let { it.sum() - (if (cw != null) text.charSpacing else 0.0) } ?: textLayout.advance.toDouble()
            // 字の幅を文字高と違う値にした文字(tfv の幅欄)は、字形を横に縮める
            val glyphScaleX = if (cw != null && kotlin.math.abs(cw - fontSize) > 1e-6 * fontSize) cw / fontSize else 1.0
            val ascent = textLayout.ascent.toDouble()
            val descent = textLayout.descent.toDouble()
            val textHeight = ascent + descent

            // アライメント計算
            // 水平: 0=left, 1=center, 2=right
            val alignedX = when (text.alignH) {
                1 -> text.x - textWidth / 2.0
                2 -> text.x - textWidth
                else -> text.x
            }

            // 垂直: 0=baseline, 1=bottom, 2=middle, 3=top
            // Graphics2D の drawString は baseline Y を取るので:
            // baseline → そのまま
            // bottom → ascent 分だけ上
            // middle → ascent - textHeight/2
            // top → 下がる（descenderの分 baseline を下げる）
            val baselineY = when (text.alignV) {
                0 -> text.y             // baseline: そのまま
                1 -> text.y - descent   // bottom: descent 分上がる
                2 -> text.y + ascent - textHeight / 2.0  // middle
                3 -> text.y + ascent    // top: ascent 分下がる
                else -> text.y
            }

            val draw = {
                if (cells == null) {
                    glyphSink?.let { sink ->
                        val outline = textLayout.getOutline(AffineTransform.getTranslateInstance(alignedX, baselineY))
                        sink += DrawnText.Glyph('\u0000', toWorldCorners(g2d, outline.bounds2D), toWorldShape(g2d, outline))
                    }
                    if (textSizeDpi != null) drawPaperString(g2d, text.text, font, alignedX, baselineY)
                    else textLayout.draw(g2d, alignedX.toFloat(), baselineY.toFloat())
                } else {
                    var cx = alignedX
                    text.text.forEachIndexed { i, c ->
                        if (!c.isWhitespace()) {
                            drawGlyph(g2d, c, font, cx, baselineY, glyphScaleX)
                        }
                        cx += cells[i]
                    }
                }
            }
            if (text.rotation != 0.0) {
                val savedTransform = g2d.transform
                g2d.rotate(
                    Math.toRadians(-text.rotation),
                    text.x, text.y
                )
                draw()
                g2d.transform = savedTransform
            } else {
                draw()
            }
        }
    }

    /**
     * 1 字を (x, baseline) に描く。フォントに字形が無い字(さわらびゴシックの φ など)は代わりのフォントで描く。
     * drawString で描くので、PDF(PdfBoxGraphics2D)では輪郭ではなく埋め込みフォントの文字になる。
     */
    private fun drawGlyph(g2d: Graphics2D, c: Char, font: Font, x: Double, baseline: Double, scaleX: Double = 1.0) {
        val f = if (font.canDisplay(c)) font else fallbackFontFor(c)?.deriveFont(font.size2D) ?: font
        g2d.font = f
        glyphSink?.let { sink ->
            val outline = f.createGlyphVector(g2d.fontRenderContext, c.toString()).outline
            val saved = g2d.transform
            g2d.translate(x, baseline)
            g2d.scale(scaleX, 1.0)
            sink += DrawnText.Glyph(c, toWorldCorners(g2d, outline.bounds2D), toWorldShape(g2d, outline))
            g2d.transform = saved
        }
        if (scaleX == 1.0) {
            drawPaperString(g2d, c.toString(), f, x, baseline)
        } else {
            val saved = g2d.transform
            g2d.translate(x, baseline)
            g2d.scale(scaleX, 1.0)
            drawPaperString(g2d, c.toString(), f, 0.0, 0.0)
            g2d.transform = saved
        }
        g2d.font = font
    }

    /**
     * 文字列を (x, baseline) に描く。[textSizeDpi] がある時は、いまの変換の縦方向の倍率 s(紙 pt / ワールド単位)で
     * 変換を割り、字の大きさを紙 pt にして [paperFontSizePt] で丸めてから描く。無ければそのまま drawString。
     */
    private fun drawPaperString(g2d: Graphics2D, s: String, font: Font, x: Double, baseline: Double) {
        val dpi = textSizeDpi
        val t = g2d.transform
        val k = Math.hypot(t.shearX, t.scaleY)
        if (dpi == null || k <= 0.0) { g2d.drawString(s, x.toFloat(), baseline.toFloat()); return }
        val pt = paperFontSizePt(font.size2D * k, dpi)
        g2d.translate(x, baseline)
        g2d.scale(1.0 / k, 1.0 / k)
        g2d.font = font.deriveFont(pt.toFloat())
        g2d.drawString(s, 0f, 0f)
        g2d.transform = t
        g2d.font = font
    }

    /**
     * 縦書き: 1 字ずつ下へ並べる。全角は立てたまま、半角と括弧・長音などは 90° 右へ回して置く(CADWe'll の PDF と同じ)。
     * 字の送り = 全角 charWidth(無ければ文字高)、半角はその半分、に文字間隔を足したもの。
     * 配置: 水平(0左/1中/2右)は列の幅に、垂直(3上/2中/1,0下)は列の長さに対して。
     */
    private fun drawVerticalText(g2d: Graphics2D, text: DxfText, font: Font) {
        val size = font.size2D.toDouble()
        val cw = text.charWidth ?: size
        val sp = text.charSpacing
        val cells = text.text.map { c -> cw * cadCharWeight(c) }
        val length = cells.sum() + sp * (cells.size - 1)
        val left = when (text.alignH) { 1 -> text.x - cw / 2.0; 2 -> text.x - cw; else -> text.x }
        // 反転済み座標(y 下向き)。上寄せ = 基準点が列の上端
        val top = when (text.alignV) { 3 -> text.y; 2 -> text.y - length / 2.0; else -> text.y - length }
        val lm = font.getLineMetrics("国", g2d.fontRenderContext)
        val asc = lm.ascent.toDouble(); val desc = lm.descent.toDouble()
        val em = asc + desc
        val saved = g2d.transform
        if (text.rotation != 0.0) g2d.rotate(Math.toRadians(-text.rotation), text.x, text.y)
        var y = top
        text.text.forEachIndexed { i, c ->
            if (!c.isWhitespace()) {
                val beforeSideways = g2d.transform
                if (text.verticalSideways) {
                    // 横倒し(縦書きフォントの印が無い縦書き): 全部の字(半角・括弧も)を横書きの字形のまま、
                    // 字の箱(全角 cw、半角 cw/2)の中心で 90° 右へ回して置く(CADWe'll の PDF、字の向きは列と同じ下向き)
                    val adv = cw * cadCharWeight(c)
                    val cx = left + cw / 2.0; val cy = y + cells[i] / 2.0
                    g2d.rotate(Math.PI / 2, cx, cy)
                    drawGlyph(g2d, c, font, cx - adv / 2.0, cy - em / 2.0 + asc, cw / size)
                } else if (rotatesInVertical(c)) {
                    // 90° 右回り: 字の上側が列の右へ向く。字の高さ(em)を列の幅に収める
                    val t = g2d.transform
                    g2d.translate(left + cw * desc / em, y)
                    g2d.rotate(Math.PI / 2)
                    drawGlyph(g2d, c, font, 0.0, 0.0, cells[i] / (size * cadCharWeight(c)))
                    g2d.transform = t
                } else {
                    drawGlyph(g2d, c, font, left, y + asc, cw / size)
                }
                g2d.transform = beforeSideways
            }
            y += cells[i] + sp
        }
        g2d.transform = saved
    }

    /** 縦書きで 90° 回して置く字: 半角と、全角の括弧・長音・ダッシュ類 */
    private fun rotatesInVertical(c: Char): Boolean = cadCharWeight(c) < 1.0 || c in VERTICAL_ROTATED

    /** 等幅 CAD 文字の送り比 (全角 = 1.0、ASCII・半角カナ = 0.5) */
    private fun cadCharWeight(c: Char): Double {
        val code = c.code
        return if (code in 0x20..0x7E || code in 0xFF61..0xFF9F) 0.5 else 1.0
    }

    private fun drawHatches(g2d: Graphics2D, hatches: List<DxfHatch>) {
        hatches.forEach { hatch ->
            if (hatch.vertices.size < 3) return@forEach
            
            val color = if (hatch.trueColor != null) {
                val rgb = hatch.trueColor!!
                Color((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
            } else {
                aciToAwtColor(hatch.color)
            }
            g2d.color = color

            val path = GeneralPath()
            val first = hatch.vertices.first()
            path.moveTo(first.first.toFloat(), first.second.toFloat())
            hatch.vertices.drop(1).forEach { (x, y) ->
                path.lineTo(x.toFloat(), y.toFloat())
            }
            path.closePath()

            g2d.fill(path)
        }
    }

    private fun drawLabelBoxes(g2d: Graphics2D, pr: DxfParseResult) {
        val boxes = com.jpaver.trianglelist.label.DxfOverlapAnalyzer.textBoxes(pr, metrics = labelMetrics)
        val kinds = com.jpaver.trianglelist.label.DxfOverlapAnalyzer.analyze(pr, metrics = labelMetrics).collisionKindByText
        for ((id, box) in boxes.sortedBy { (id, _) -> if (kinds[id] == null) 0 else 1 }) {
            val kind = kinds[id]
            val col = when (kind) {
                com.jpaver.trianglelist.label.ObstacleKind.LABEL -> Color(0xE5, 0x39, 0x35)
                com.jpaver.trianglelist.label.ObstacleKind.CIRCLE -> Color(0x8E, 0x24, 0xAA)
                com.jpaver.trianglelist.label.ObstacleKind.EDGE -> Color(0xFB, 0x8C, 0x00)
                else -> Color(0x00, 0x00, 0xFF)
            }
            val corners = box.corners()
            val path = GeneralPath().apply {
                moveTo(corners[0].x.toFloat(), (-corners[0].y).toFloat())
                for (i in 1 until corners.size) lineTo(corners[i].x.toFloat(), (-corners[i].y).toFloat())
                closePath()
            }
            if (kind != null) {
                g2d.color = Color(col.red, col.green, col.blue, 56)
                g2d.fill(path)
            }
            g2d.color = col
            g2d.stroke = BasicStroke(((if (kind != null) 2.5 else 1.5) / scale).toFloat())
            g2d.draw(path)
            val srcIndex = id.split(':').getOrNull(1)?.toIntOrNull()
            val t = srcIndex?.let { pr.texts.getOrNull(it) }
            if (t != null) {
                val r = 2.5 / scale
                g2d.fill(Ellipse2D.Double(t.x - r, -t.y - r, r * 2, r * 2))
            }
        }
    }
}
