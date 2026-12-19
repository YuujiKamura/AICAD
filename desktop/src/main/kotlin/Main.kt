import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.rememberWindowState
import com.jpaver.trianglelist.cadview.CADView
import com.jpaver.trianglelist.cadview.CADViewAwt
import com.jpaver.trianglelist.cadview.GhosttyCanvas
import com.jpaver.trianglelist.cadview.GhosttyOptions
import com.jpaver.trianglelist.cadview.SurfaceRegistry
import com.jpaver.trianglelist.cadview.GhosttyScene
import com.jpaver.trianglelist.cadview.ViewStateManager
import com.jpaver.trianglelist.cadview.RasterUnderlay
import com.jpaver.trianglelist.cadview.RasterPlacement
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.agent.AgentLayers
import com.jpaver.trianglelist.agent.AgentEdit
import com.jpaver.trianglelist.agent.RedlineEngine
import com.jpaver.trianglelist.agent.Parts
import com.jpaver.trianglelist.agent.parseArgs
import com.jpaver.trianglelist.agent.exportDxf
import com.jpaver.trianglelist.dxf.CrosswalkGenerator
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.MarkingCommand
import com.jpaver.trianglelist.dxf.MarkingCommandExecutor
import com.jpaver.trianglelist.test.TextGeometryTestWidget
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import com.jpaver.trianglelist.dxf.DxfLayout
import com.jpaver.trianglelist.dxf.entitiesIn
import com.jpaver.trianglelist.dxf.paperLayouts
import java.io.File
import kotlinx.coroutines.delay

fun main(args: Array<String>) = application {
    val ghosttyOptions = remember { GhosttyOptions.from(args) }
    val cpPort = remember { SurfaceRegistry.resolveCpPort(args, isGhosttyMode = ghosttyOptions != null) }
    // コマンドライン引数を処理
    val isTestMode = args.contains("--test") || args.contains("-t")
    val isDebugMode = args.contains("--debug") || args.contains("-d")
    val useAwtViewer = args.contains("--viewer=awt")
    // DXF/SFCファイルパスを取得（オプション以外の引数）
    // --textmm=<紙 mm>: CSV から起こす時の寸法値サイズを紙面基準で指定する。
    // 既定 (未指定) は従来の固定表。JIS Z 8313 の寸法値は 3.5mm
    val dimTextPaperMm = args.firstOrNull { it.startsWith("--textmm=") }?.substringAfter("=")?.toFloatOrNull()
    // --escape: 番号サークルの自動退避を掛けて書き出す (CSV から起こす時のみ)
    val escapeNumbers = args.contains("--escape")
    val dxfFilePath = args.firstOrNull { !it.startsWith("-") && (it.endsWith(".dxf", ignoreCase = true) || it.endsWith(".sfc", ignoreCase = true) || it.endsWith(".tfv", ignoreCase = true)) }
        ?: args.firstOrNull { !it.startsWith("-") && it.endsWith(".csv", ignoreCase = true) }
            ?.let { csvToDxfForViewer(it, dimTextPaperMm, escapeNumbers) }

    if (ghosttyOptions != null) {
        CADViewerApp(initialFilePath = dxfFilePath, ghosttyOptions = ghosttyOptions, cpPort = cpPort)
        return@application
    }

    // 前回起動時のウィンドウサイズ・位置を復元し、無ければデスクトップ左下1/4に配置
    val screenSize = Toolkit.getDefaultToolkit().screenSize
    val windowWidth = screenSize.width / 2
    val windowHeight = screenSize.height / 2
    val windowX = 0
    val windowY = screenSize.height / 2
    val viewStateManager = remember { ViewStateManager() }
    val savedBounds = remember { viewStateManager.loadWindowBounds() }

    val windowState = rememberWindowState(
        size = DpSize((savedBounds?.width ?: windowWidth).dp, (savedBounds?.height ?: windowHeight).dp),
        position = if (savedBounds != null) WindowPosition(savedBounds.x.dp, savedBounds.y.dp)
                   else WindowPosition(windowX.dp, windowY.dp)
    )

    LaunchedEffect(windowState.size, windowState.position) {
        delay(200)
        val pos = windowState.position
        if (pos.isSpecified) {
            viewStateManager.saveWindowBounds(
                x = pos.x.value.toInt(),
                y = pos.y.value.toInt(),
                width = windowState.size.width.value.toInt(),
                height = windowState.size.height.value.toInt()
            )
        }
    }

    Window(
        onCloseRequest = {
            val pos = windowState.position
            if (pos.isSpecified) {
                viewStateManager.saveWindowBounds(
                    x = pos.x.value.toInt(),
                    y = pos.y.value.toInt(),
                    width = windowState.size.width.value.toInt(),
                    height = windowState.size.height.value.toInt()
                )
            }
            exitApplication()
        },
        title = if (isTestMode) "テキストジオメトリテスト" else "CAD Viewer",
        state = windowState
    ) {
        if (isTestMode) {
            // テストモード
            TextGeometryTestWidget()
        } else {
            // 通常のCADビューアモード
            // window (= ComposeWindow / extends JFrame) を CP の capture コマンドに渡す。
            // contentPane を BufferedImage に paintAll するための AWT 参照。
            CADViewerApp(windowScope = this, initialFilePath = dxfFilePath, initialDebugMode = isDebugMode, useAwtViewer = useAwtViewer, awtWindow = window, viewStateManager = viewStateManager, cpPort = cpPort)
        }
    }
}

/**
 * 開発ループ高速化 (2026-08-27): viewer に CSV をそのまま渡せるようにする。
 * アプリ本番と同じ書き出し経路 (WebDrawingExport.buildDxfText → common DxfFileWriter) で
 * DXF に変換して build/viewer-dxf/ に置き、それを開く。
 *
 * これが無いと「samples の CSV を viewer で見る」たびに別タスク (gradle test 経由の
 * 書き出し probe、約 20 秒) を挟むことになる ── 実データで見た目を検証する動線が
 * 遅いと、検証そのものが省かれる。CSV は MS932 (アプリ保存出力そのまま)。
 */
private fun csvToDxfForViewer(
    csvPath: String,
    dimTextPaperMm: Float? = null,
    escapeNumbers: Boolean = false,
): String? = try {
    val ms932 = java.nio.charset.Charset.forName("MS932")
    val csvFile = File(csvPath).absoluteFile
    val dxf = com.jpaver.trianglelist.web.WebDrawingExport
        .buildDxfText(csvFile.readText(ms932), "", false, dimTextPaperMm, escapeNumbers)
    val outDir = File(System.getProperty("user.dir"), "build/viewer-dxf").apply { mkdirs() }
    val suffix = (dimTextPaperMm?.let { "_" + it.toString().replace('.', 'p') + "mm" } ?: "") +
        (if (escapeNumbers) "_esc" else "")
    val out = File(outDir, csvFile.nameWithoutExtension + suffix + ".dxf")
    out.writeText(dxf, ms932)
    println("CSV → DXF: ${csvFile.absolutePath} → ${out.absolutePath}")
    out.absolutePath
} catch (e: Exception) {
    System.err.println("CSV 変換に失敗: $csvPath (${e.message})")
    null
}


@Composable
private fun CADViewerApp(
    windowScope: FrameWindowScope? = null,
    ghosttyOptions: GhosttyOptions? = null,
    initialFilePath: String? = null,
    initialDebugMode: Boolean = false,
    useAwtViewer: Boolean = false,
    awtWindow: java.awt.Window? = null,
    viewStateManager: ViewStateManager = remember { ViewStateManager() },
    cpPort: Int = 9876
) {
    val drawingCommands = remember { com.jpaver.trianglelist.cadview.DrawingCommands() }
    val ghosttyCanvas = remember(ghosttyOptions) { ghosttyOptions?.let { GhosttyCanvas() } }
    var parseResult by remember { mutableStateOf<DxfParseResult?>(null) }
    // エージェント作図の下敷き (ファイル由来の解析結果)。part/clear の度にこれへ重ねて parseResult を作る。
    var baseParseResult by remember { mutableStateOf<DxfParseResult?>(null) }
    // エージェント作図のリビジョン。CADView は key() で再生成されないと
    // 内部の isInitialized を抱えたままなので、part/clear の度にこれを進めて key に混ぜる。
    var agentRev by remember { mutableStateOf(0) }
    // 編集モード: エージェント図形を掴んで動かす / 文字を書き換える (2026-08-30 user 要望)
    var editMode by remember { mutableStateOf(true) }
    var selectedIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var rubberBand by remember { mutableStateOf(false) }
    // 全体フィットの要求カウンタ (CADView の LaunchedEffect を発火させる)
    var fitRequest by remember { mutableStateOf(0) }
    var editText by remember { mutableStateOf("") }
    var showDialog by remember { mutableStateOf(false) }
    var debugMode by remember { mutableStateOf(initialDebugMode) }
    var hotReload by remember { mutableStateOf(true) }
    // LabelBox overlay (rev2): 判定が見ている box を青枠で重ね描きする。CP 「boxes on/off」で切替
    var showLabelBoxes by remember { mutableStateOf(false) }
    var currentFile by remember { mutableStateOf<File?>(null) }
    var lastModified by remember { mutableStateOf(0L) }
    var rasterUnderlay by remember { mutableStateOf<RasterUnderlay?>(null) }
    var placingRaster by remember { mutableStateOf(false) }
    var firstRasterPoint by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var rasterLoadError by remember { mutableStateOf<String?>(null) }
    var rasterOwner by remember { mutableStateOf<String?>(null) }

    fun suggestedPlacement(file: File): RasterPlacement {
        val image = javax.imageio.ImageIO.read(file) ?: error("対応していない画像形式です")
        val r = parseResult ?: error("先に図面を開いてください")
        val xs = mutableListOf<Double>(); val ys = mutableListOf<Double>()
        r.lines.forEach { xs.add(it.x1); xs.add(it.x2); ys.add(it.y1); ys.add(it.y2) }
        r.lwPolylines.forEach { poly -> poly.vertices.forEach { (x, y) -> xs.add(x); ys.add(y) } }
        r.circles.forEach { xs.add(it.centerX-it.radius); xs.add(it.centerX+it.radius); ys.add(it.centerY-it.radius); ys.add(it.centerY+it.radius) }
        require(xs.isNotEmpty() && ys.isNotEmpty()) { "配置の目安となる図形がありません" }
        val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
        require(maxX > minX && maxY > minY) { "図面の範囲を取得できません" }
        val factor = minOf((maxX-minX)/image.width, (maxY-minY)/image.height)
        val w = image.width*factor; val h = image.height*factor
        return RasterPlacement((minX+maxX-w)/2, (minY+maxY-h)/2, w, h, 0.65f)
    }

    fun parseRasterPlacement(value: String): RasterPlacement {
        val parts = value.trim().split(Regex("[,\\s]+"))
        require(parts.size == 5) { "左下X, 左下Y, 幅, 高さ, 不透明度の5項目が必要です" }
        return RasterPlacement(parts[0].toDouble(), parts[1].toDouble(), parts[2].toDouble(), parts[3].toDouble(), parts[4].toFloat())
    }
    fun placementText(p: RasterPlacement) = "${p.x}, ${p.y}, ${p.width}, ${p.height}, ${p.opacity}"
    fun promptRasterPlacement(p: RasterPlacement): RasterPlacement? {
        val value = javax.swing.JOptionPane.showInputDialog(awtWindow,
            "左下X, 左下Y, 幅, 高さ, 不透明度 (0〜1)\n初期配置は概算です。位置合わせを確認してください。",
            placementText(p)) ?: return null
        return parseRasterPlacement(value)
    }
    fun saveRasterConfig(file: File, raster: RasterUnderlay) {
        val p = raster.placement
        val props = java.util.Properties().apply {
            val relative = runCatching { file.absoluteFile.parentFile.toPath().relativize(raster.file.toPath()).toString() }
                .getOrElse { raster.file.absolutePath }
            setProperty("image", relative); setProperty("x", p.x.toString()); setProperty("y", p.y.toString())
            setProperty("width", p.width.toString()); setProperty("height", p.height.toString()); setProperty("opacity", p.opacity.toString())
        }
        file.outputStream().use { props.store(it, "AICAD background image, model units") }
    }
    fun loadRasterConfig(file: File): RasterUnderlay {
        val props = java.util.Properties().apply { file.inputStream().use { load(it) } }
        val imagePath = props.getProperty("image") ?: error("画像パスがありません")
        val imageFile = File(imagePath).let { if (it.isAbsolute) it else File(file.absoluteFile.parentFile, imagePath) }
        val p = RasterPlacement(props.getProperty("x").toDouble(), props.getProperty("y").toDouble(),
            props.getProperty("width").toDouble(), props.getProperty("height").toDouble(), props.getProperty("opacity").toFloat())
        return RasterUnderlay.load(imageFile, p)
    }

    // A saved sidecar is opt-in and belongs to exactly one drawing.
    // Never carry the previous drawing's background into a different file.
    LaunchedEffect(currentFile?.absolutePath) {
        val owner = currentFile?.absolutePath
        if (rasterOwner != owner) {
            rasterUnderlay = null; placingRaster = false; firstRasterPoint = null; rasterLoadError = null
            val sidecar = currentFile?.let { File(it.absolutePath + ".background.properties") }
            if (sidecar?.isFile == true) {
                try { rasterUnderlay = loadRasterConfig(sidecar) }
                catch (e: Exception) { rasterLoadError = "背景を開けません: ${e.message}" }
            }
            rasterOwner = owner
        }
    }


    // サンプル切替 (2026-08-28 user「そのつど作り直すよりビューワーにリスト UI を持たせて
    // 切り替えられるようにしたほうが良い」)。自動配置の効き目は「同じ図面を ON/OFF で
    // 見比べる」ことでしか判断できないのに、毎回 gradle 経由で DXF を作り直していた。
    // samples/*.csv を一覧し、紙面 mm と自動配置 ON/OFF を掛けた組を即座に開く。
    // 一覧は開くたびに読み直す。サンプルは検討しながら足していくものなので、
    // 起動時に固定すると「今作った CSV が出てこない」で毎回再起動になる
    fun scanSamples(): List<File> {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").exists() }
        return root?.let { File(it, "samples").listFiles { f -> f.extension.equals("csv", true) } }
            ?.sortedBy { it.name } ?: emptyList()
    }
    var sampleFiles by remember { mutableStateOf(scanSamples()) }
    var sampleMenuOpen by remember { mutableStateOf(false) }
    var mmMenuOpen by remember { mutableStateOf(false) }
    var currentSample by remember { mutableStateOf<File?>(null) }
    var arrangeOn by remember { mutableStateOf(false) }
    var paperMm by remember { mutableStateOf(com.jpaver.trianglelist.scale.TextSizePolicy.DIMENSION_PAPER_MM) }

    // ビューステート管理
    var initialScale by remember { mutableStateOf<Float?>(null) }
    var initialOffset by remember { mutableStateOf<Offset?>(null) }

    // 現在のビューステート（保存用）
    var currentScale by remember { mutableStateOf<Float?>(null) }
    var currentOffset by remember { mutableStateOf<Offset?>(null) }

    var layoutName by remember { mutableStateOf("Model") }
    var layoutFile by remember { mutableStateOf<File?>(null) }

    fun activeLayout(): DxfLayout? = if (layoutFile == currentFile) {
        parseResult?.paperLayouts?.firstOrNull { it.name == layoutName }
    } else null

    fun requestFit() {
        initialScale = null
        initialOffset = null
        currentScale = null
        currentOffset = null
        fitRequest++
    }

    fun selectLayout(name: String): String? {
        val resolved = if (name.equals("Model", ignoreCase = true)) "Model" else
            parseResult?.paperLayouts?.firstOrNull { it.name.equals(name, ignoreCase = true) }?.name
                ?: return null
        layoutFile = currentFile
        layoutName = resolved
        requestFit()
        return resolved
    }

    // 現在のステートを保存する関数
    fun saveCurrentViewState() {
        if (ghosttyCanvas != null || activeLayout() != null) return
        currentFile?.let { file ->
            currentScale?.let { scale ->
                currentOffset?.let { offset ->
                    viewStateManager.saveViewState(file.absolutePath, scale, offset)
                }
            }
        }
    }

    // ズーム・パンが変化したら随時保存する(強制終了や再起動でも失われないように)
    LaunchedEffect(currentFile, currentScale, currentOffset, layoutName) {
        if (ghosttyCanvas != null || activeLayout() != null) return@LaunchedEffect
        val file = currentFile ?: return@LaunchedEffect
        val scale = currentScale ?: return@LaunchedEffect
        val offset = currentOffset ?: return@LaunchedEffect
        delay(150)
        viewStateManager.saveViewState(file.absolutePath, scale, offset)
    }

    // コンポーネント破棄時に保存
    DisposableEffect(Unit) {
        onDispose {
            saveCurrentViewState()
        }
    }

    fun loadCadFile(file: File): DxfParseResult? {
        return try {
            val result = com.jpaver.trianglelist.agent.DenshiPipeline.load(file) ?: return null

            println("=== CAD Loaded: ${file.name} (${file.absolutePath}) ===")
            println("Lines: ${result.lines.size}, Circles: ${result.circles.size}, Arcs: ${result.arcs.size}, Polylines: ${result.lwPolylines.size}, Texts: ${result.texts.size}, Hatches: ${result.hatches.size}")

            result.lwPolylines.forEachIndexed { idx, poly ->
                val xs = poly.vertices.map { it.first }
                val ys = poly.vertices.map { it.second }
                val minX = xs.minOrNull() ?: 0.0
                val maxX = xs.maxOrNull() ?: 0.0
                val minY = ys.minOrNull() ?: 0.0
                val maxY = ys.maxOrNull() ?: 0.0
                println("  Polyline[$idx]: vertices=${poly.vertices.size}, bounds=(${minX.toInt()},${minY.toInt()})-(${maxX.toInt()},${maxY.toInt()}), size=${(maxX-minX).toInt()}x${(maxY-minY).toInt()}")
            }

            result
        } catch (e: Exception) {
            println("Error loading CAD file: ${e.message}")
            null
        }
    }

    /**
     * サンプル CSV を「今の紙面 mm / 自動配置 ON-OFF」で DXF に焼き直して開く。
     * 出力先は組合せごとに別名 (build/viewer-dxf/<name>_3p5mm[_esc].dxf) なので、
     * ON/OFF を往復してもキャッシュが効き、CADView の key も切り替わる。
     * view state は毎回リセットする ── 別図形を前の倍率で開くと枠外に飛ぶため。
     */
    fun openSample(csv: File, mm: Float, escape: Boolean) {
        val dxfPath = csvToDxfForViewer(csv.absolutePath, mm, escape) ?: return
        val dxf = File(dxfPath)
        loadCadFile(dxf)?.let { result ->
            parseResult = result
            baseParseResult = result
            currentFile = dxf
            currentSample = csv
            lastModified = dxf.lastModified()
            initialScale = null
            initialOffset = null
            currentScale = null
            currentOffset = null
        }
    }

    LaunchedEffect(initialFilePath) {
        // コマンドライン引数 or 最後に開いたファイル
        val pathToOpen = initialFilePath ?: if (ghosttyCanvas == null) viewStateManager.getLastOpenedFile() else null

        pathToOpen?.let { path ->
            val file = File(path)
            if (file.exists()) {
                // 保存されたビューステートを読み込む
                if (ghosttyCanvas == null) viewStateManager.loadViewState(path)?.let { (scale, offset) ->
                    initialScale = scale
                    initialOffset = offset
                    currentScale = scale
                    currentOffset = offset
                }

                loadCadFile(file)?.let { result ->
                    parseResult = result
                    baseParseResult = result
                    currentFile = file
                    lastModified = file.lastModified()
                    // 最後に開いたファイルを保存
                    if (ghosttyCanvas == null) viewStateManager.saveLastOpenedFile(file.absolutePath)
                }
            } else {
                println("File not found: $path")
            }
        }
    }

    LaunchedEffect(currentFile, hotReload) {
        if (currentFile != null && hotReload) {
            while (true) {
                delay(1000)
                currentFile?.let { file ->
                    if (file.exists()) {
                        val newModified = file.lastModified()
                        if (newModified > lastModified) {
                            println("File changed, reloading...")
                            loadCadFile(file)?.let { result ->
                                parseResult = result
                                baseParseResult = result
                                lastModified = newModified
                            }
                        }
                    }
                }
            }
        }
    }

    // コマンドファイル監視（エージェントからの区画線追加用）
    val commandExecutor = remember { MarkingCommandExecutor() }
    var commandFileModified by remember { mutableStateOf(0L) }

    // CP スレッド用の実測メトリクス (rev5): UI と同じ resolver/density から専用
    // TextMeasurer を作る ── フォントは描画と同一 (MS Gothic + cap 補正)、
    // cache は UI と共有しない (TextMeasurer の cache は thread-safe でないため)
    val cpLabelMetrics = if (ghosttyCanvas != null) {
        com.jpaver.trianglelist.label.LabelMetrics.Approximate
    } else {
        val cpFontResolver = androidx.compose.ui.platform.LocalFontFamilyResolver.current
        val cpDensity = androidx.compose.ui.platform.LocalDensity.current
        remember(cpFontResolver, cpDensity) {
            com.jpaver.trianglelist.adapter.MeasuredLabelMetrics(
                androidx.compose.ui.text.TextMeasurer(
                    cpFontResolver, cpDensity, androidx.compose.ui.unit.LayoutDirection.Ltr
                ),
                cpDensity
            )
        }
    }


    // CP (control plane): localhost:9876 で TCP listen し、
    // 「open <path>」の 1 行を受信したら viewer 再起動なしで DXF を差し替える。
    // CLI 側は desktop/scripts/cad-open.ps1 で送信する。
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var surfaceFile: File? = null
            try {
                val server = java.net.ServerSocket(cpPort, 50, java.net.InetAddress.getByName("127.0.0.1"))
                val boundPort = server.localPort
                println("CP listening on 127.0.0.1:$boundPort")
                if (ghosttyOptions != null) {
                    surfaceFile = SurfaceRegistry.registerSurface(ghosttyOptions.tab, boundPort, ghosttyOptions.pipe)
                    val registered = surfaceFile
                    Runtime.getRuntime().addShutdownHook(Thread { SurfaceRegistry.unregisterSurface(registered) })
                    println("Surface registered: ${surfaceFile.absolutePath}")
                }
                while (true) {
                    val socket = server.accept()
                    try {
                        // 2026-08-12: プラットフォーム default charset (Windows では MS932 系) だと
                        // client 側が UTF-8 で送った日本語 filter 文字列 (dumptexts <日本語>) が化ける。
                        // CP は明示的に UTF-8 固定にする。
                        val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()?.trim()
                        if (line == null) {
                            socket.close()
                            continue
                        }
                        println("CP recv: $line")
                        val out = socket.getOutputStream()
                        when {
                            line.startsWith("background set ") -> {
                                try {
                                    val parts = line.removePrefix("background set ").split("|", limit = 2)
                                    require(parts.size == 2) { "usage: background set x y width height opacity | image-path" }
                                    require(currentFile != null && parseResult != null) { "先に図面を開いてください" }
                                    val placement = parseRasterPlacement(parts[0])
                                    val target = File(parts[1].trim())
                                    val loaded = RasterUnderlay.load(target, placement)
                                    rasterOwner = currentFile?.absolutePath; rasterLoadError = null; rasterUnderlay = loaded
                                    out.write("ok background ${target.absolutePath}\n".toByteArray(Charsets.UTF_8))
                                } catch (e: Exception) { out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8)) }
                            }
                            line == "background place" -> {
                                if (rasterUnderlay == null) out.write("error: no background\n".toByteArray(Charsets.UTF_8))
                                else if (useAwtViewer || (!editMode && currentFile?.extension?.lowercase() in setOf("tfv", "sfc"))) out.write("error: two-point placement is unavailable in this viewer\n".toByteArray(Charsets.UTF_8))
                                else { placingRaster = true; firstRasterPoint = null; out.write("ok background placement started\n".toByteArray(Charsets.UTF_8)) }
                            }
                            line == "background cancel" -> {
                                placingRaster = false; firstRasterPoint = null
                                out.write("ok background placement cancelled\n".toByteArray(Charsets.UTF_8))
                            }
                            line == "background clear" -> {
                                rasterOwner = currentFile?.absolutePath; rasterLoadError = null
                                rasterUnderlay = null; placingRaster = false; firstRasterPoint = null
                                out.write("ok background cleared\n".toByteArray(Charsets.UTF_8))
                            }
                            line == "background state" -> {
                                val raster = rasterUnderlay
                                val info = if (raster == null) "none" else "${placementText(raster.placement)} | ${raster.file.absolutePath}"
                                out.write("ok background $info\n".toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("background save ") -> {
                                try {
                                    val raster = rasterUnderlay ?: error("背景画像がありません")
                                    saveRasterConfig(File(line.removePrefix("background save ").trim()), raster)
                                    out.write("ok background saved\n".toByteArray(Charsets.UTF_8))
                                } catch (e: Exception) { out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8)) }
                            }
                            line.startsWith("background load ") -> {
                                try {
                                    require(currentFile != null && parseResult != null) { "先に図面を開いてください" }
                                    val loaded = loadRasterConfig(File(line.removePrefix("background load ").trim()))
                                    rasterOwner = currentFile?.absolutePath; rasterLoadError = null; rasterUnderlay = loaded
                                    out.write("ok background loaded\n".toByteArray(Charsets.UTF_8))
                                } catch (e: Exception) { out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8)) }
                            }
                            line == "layouts" -> {
                                val names = listOf("Model") + parseResult?.paperLayouts.orEmpty().map { it.name }
                                out.write((names.joinToString(",") + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("layout ") -> {
                                val name = line.removePrefix("layout ").trim()
                                val layout = selectLayout(name)
                                val response = layout?.let { "ok layout $it" } ?: "error: unknown layout $name"
                                out.write((response + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line == "label" || line.startsWith("label ") || line.startsWith("open ") -> {
                                val response = drawingCommands.handle(line) { target ->
                                    if (!target.exists()) return@handle false
                                    val result = loadCadFile(target) ?: return@handle false
                                    layoutName = "Model"
                                    parseResult = result
                                    baseParseResult = result
                                    currentFile = target
                                    lastModified = target.lastModified()
                                    // 別ファイルを開く ── 保存された view state を復元、
                                    // 無ければ null にして CADView の fit を再計算させる。
                                    // これをしないと前ファイルの scale/offset が残って枠が画面外にはみ出る。
                                    val saved = if (ghosttyCanvas == null) viewStateManager.loadViewState(target.absolutePath) else null
                                    initialScale = saved?.first
                                    initialOffset = saved?.second
                                    currentScale = saved?.first
                                    currentOffset = saved?.second
                                    if (ghosttyCanvas == null) viewStateManager.saveLastOpenedFile(target.absolutePath)
                                    true
                                }
                                out.write((response + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("movetext ") || line.startsWith("undotext ") || line.startsWith("settextat ") || line.startsWith("deltext ") || line.startsWith("cleartext ") || line.startsWith("centertext ") || line.startsWith("stationrow ") -> {
                                // 文字を 1 つ動かして tfv をその場で書き直し、表示範囲を保ったまま描き直す(JVM を起動し直さない軽い経路)
                                //   movetext <tfv>|<文字列>|<x紙mm>|<y紙mm>|<dx紙mm>|<dy紙mm>|<引出線 0/1>
                                //   settextat <tfv>|<文字列>|<x>|<y>|<新しい文字列>   deltext <tfv>|<文字列>|<x>|<y>
                                //   undotext <tfv>   ── 直前の 1 回を戻す(<tfv>.undo から)
                                try {
                                    val undo = line.startsWith("undotext ")
                                    var centerReport = ""
                                    val a = line.substringAfter(" ").split("|")
                                    val f = File(a[0].trim())
                                    val u = File(f.path + ".undo")
                                    if (undo) {
                                        if (!u.isFile) error("no undo")
                                        u.copyTo(f, overwrite = true); u.delete()
                                    } else {
                                        val p = com.jpaver.trianglelist.agent.DenshiPipeline.load(f) ?: error("cannot read ${f.name}")
                                        val r = when {
                                            line.startsWith("settextat ") -> com.jpaver.trianglelist.agent.TextEdit.setText(p, a[1], a[2].toDouble(), a[3].toDouble(), a[4])
                                            line.startsWith("deltext ") -> com.jpaver.trianglelist.agent.TextEdit.delete(p, a[1], a[2].toDouble(), a[3].toDouble())
                                            // cleartext <tfv>|<文字列>|<x>|<y>|<離す mm>|<向き -1/1>: 読む向きに沿って、交差する線から離れるまで動かす
                                            // centertext <tfv>|<正規表現>[|<向き度>]: 合う文字を「沿う線の前後で交わる 2 本の線の真ん中」へ(基線に対してセンター)
                                            line.startsWith("centertext ") -> com.jpaver.trianglelist.agent.TextEdit.centerBetween(p, Regex(a[1]), rotationDeg = a.getOrNull(2)?.trim()?.toDoubleOrNull()).let { (r2, res) -> centerReport = "centered=${res.count { it.fits }} notfit=${res.filter { !it.fits }.joinToString(",") { it.text.text }}"; r2 }
                                            // stationrow <tfv>|<正規表現>[|<gapMm>]: 測点名を横断方向に回し、中心から同じ距離にそろえる(正規表現内の | を壊さないよう末尾数値のみ gapMm 扱い)
                                            line.startsWith("stationrow ") -> {
                                                val raw = line.substringAfter(" ").substringAfter("|", "")
                                                val maybeGap = raw.substringAfterLast("|", "").trim().toDoubleOrNull()
                                                val pat = if (maybeGap != null && raw.contains("|")) raw.substringBeforeLast("|") else raw
                                                val gap = maybeGap ?: 2.0
                                                com.jpaver.trianglelist.agent.TextEdit.stationRowWithGuides(p, Regex(pat), gapMm = gap).let { res ->
                                                    AgentLayers.clear("_GUIDE")
                                                    AgentLayers.add("_GUIDE", res.guides)
                                                    centerReport = "stations=${res.moved}" + (if (res.unmatched.isNotEmpty()) " unmatched=${res.unmatched.joinToString(",") { it.text }}" else "")
                                                    res.parsed
                                                }
                                            }
                                            line.startsWith("cleartext ") -> com.jpaver.trianglelist.agent.TextEdit.clearAlong(p, a[1], a[2].toDouble(), a[3].toDouble(), a.getOrNull(4)?.toDoubleOrNull() ?: 1.0, a.getOrNull(5)?.trim()?.toIntOrNull() ?: -1)?.first
                                            else -> com.jpaver.trianglelist.agent.TextEdit.move(p, a[1], a[2].toDouble(), a[3].toDouble(), a[4].toDouble(), a[5].toDouble(), leader = a.getOrNull(6)?.trim() == "1")
                                        }
                                            ?: error("text not found: ${a[1]}")
                                        val bytes = com.jpaver.trianglelist.agent.TfvWriter.write(f.readBytes(), r).bytes
                                        f.copyTo(u, overwrite = true)
                                        f.writeBytes(bytes)
                                    }
                                    loadCadFile(f)?.let { result ->
                                        baseParseResult = result
                                        parseResult = AgentLayers.merge(result)
                                        agentRev++
                                        currentFile = f; lastModified = f.lastModified()
                                    }
                                    out.write(("ok ${if (undo) "undo" else "moved"} ${f.name} $centerReport\n").toByteArray(Charsets.UTF_8))
                                } catch (e: Exception) {
                                    out.write(("error: ${e.message}\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line == "samples" -> {
                                sampleFiles = scanSamples()
                                out.write((sampleFiles.joinToString(",") { it.nameWithoutExtension } + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("sample ") -> {
                                // 「sample <名前> [紙面mm] [on|off]」── UI のドロップダウンと同じ経路を
                                // CP から叩く。ON/OFF の見比べを人手のクリックなしで回せるようにする
                                val a = line.removePrefix("sample ").trim().split(" ").filter { it.isNotEmpty() }
                                sampleFiles = scanSamples()
                                val target = sampleFiles.firstOrNull { it.nameWithoutExtension == a.getOrNull(0) }
                                if (target == null) {
                                    out.write("error: unknown sample (see 'samples')\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val mm = a.getOrNull(1)?.toFloatOrNull() ?: paperMm
                                    val esc = when (a.getOrNull(2)?.lowercase()) {
                                        "on", "true" -> true
                                        "off", "false" -> false
                                        else -> arrangeOn
                                    }
                                    paperMm = mm
                                    arrangeOn = esc
                                    openSample(target, mm, esc)
                                    out.write("ok sample=${target.nameWithoutExtension} mm=$mm arrange=${if (esc) "on" else "off"}\n".toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("zoom ") -> {
                                // 「zoom <factor>」 ── 現在 scale に factor を乗算する
                                val factor = line.removePrefix("zoom ").trim().toFloatOrNull()
                                if (factor != null) {
                                    run {
                                        val base = currentScale ?: initialScale ?: 1f
                                        val ns = base * factor
                                        initialScale = ns
                                        if (ghosttyCanvas != null) initialOffset = currentOffset
                                        currentScale = ns
                                        saveCurrentViewState()
                                    }
                                    out.write("ok scale=${currentScale}\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    out.write("error: invalid factor\n".toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("pan ") -> {
                                // 「pan <dx> <dy>」 ── current offset に (dx, dy) を加算
                                val parts = line.removePrefix("pan ").split(" ").mapNotNull { it.toFloatOrNull() }
                                if (parts.size >= 2) {
                                    run {
                                        val base = currentOffset ?: initialOffset ?: Offset.Zero
                                        val no = Offset(base.x + parts[0], base.y + parts[1])
                                        initialOffset = no
                                        if (ghosttyCanvas != null) initialScale = currentScale
                                        currentOffset = no
                                        saveCurrentViewState()
                                    }
                                    out.write("ok offset=${currentOffset}\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    out.write("error: pan needs <dx> <dy>\n".toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("view ") -> {
                                // 「view <scale> <ox> <oy>」 ── 絶対値で set
                                val parts = line.removePrefix("view ").split(" ").mapNotNull { it.toFloatOrNull() }
                                if (parts.size >= 3) {
                                    run {
                                        initialScale = parts[0]
                                        initialOffset = Offset(parts[1], parts[2])
                                        currentScale = parts[0]
                                        currentOffset = Offset(parts[1], parts[2])
                                        saveCurrentViewState()
                                    }
                                    out.write("ok scale=${parts[0]} offset=(${parts[1]},${parts[2]})\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    out.write("error: view needs <scale> <ox> <oy>\n".toByteArray(Charsets.UTF_8))
                                }
                            }
                            // ===== エージェント作図機構 (2026-08-29) =====
                            // 1 エージェント = 1 レイヤ。書き込みは自分のレイヤに限定され、
                            // peer 同士が互いの成果物を壊せない (AgentParts.kt 参照)。
                            line.startsWith("part ") -> {
                                val rest = line.removePrefix("part ").trim()
                                val sp = rest.split(" ", limit = 3)
                                if (sp.size < 2) {
                                    out.write("error: usage: part <layer> <kind> k=v...\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val layer = sp[0]
                                    val kind = sp[1]
                                    val args = parseArgs(if (sp.size > 2) sp[2] else "")
                                    val agent = args["agent"] ?: "-"
                                    if (!AgentLayers.claim(layer, agent)) {
                                        out.write("error: layer is owned by another agent\n".toByteArray(Charsets.UTF_8))
                                    } else {
                                        val built = runCatching { Parts.build(kind, args, layer) }
                                        val ents = built.getOrNull()
                                        if (built.isFailure) {
                                            out.write(("error: " + built.exceptionOrNull()?.message + "\n").toByteArray(Charsets.UTF_8))
                                        } else if (ents == null) {
                                            out.write(("error: unknown kind " + kind + " of " + Parts.kinds.joinToString(",") + "\n").toByteArray(Charsets.UTF_8))
                                        } else {
                                            AgentLayers.add(layer, ents)
                                            parseResult = AgentLayers.merge(baseParseResult)
                                            agentRev++
                                            out.write(("ok part " + kind + " n=" + ents.size + " layer=" + layer + "\n").toByteArray(Charsets.UTF_8))
                                        }
                                    }
                                }
                            }
                            line.startsWith("clear") -> {
                                val lay = line.removePrefix("clear").trim()
                                if (lay.isEmpty() || lay == "*") AgentLayers.clearAll() else AgentLayers.clear(lay)
                                parseResult = AgentLayers.merge(baseParseResult)
                                            agentRev++
                                out.write(("ok clear " + (if (lay.isEmpty()) "*" else lay) + "\n").toByteArray(Charsets.UTF_8))
                            }
                            // ===== 赤書き（朱書き）エンジン (RedlineEngine) =====
                            line.startsWith("redline ") -> {
                                val sub = line.removePrefix("redline ").trim()
                                val r = parseResult
                                if (r == null) {
                                    out.write("error: no active drawing\n".toByteArray(Charsets.UTF_8))
                                } else when {
                                    sub.startsWith("replace ") -> {
                                        val args = parseArgs(sub.removePrefix("replace ").trim())
                                        val target = args["target"] ?: ""
                                        val text = args["text"] ?: ""
                                        val layer = args["layer"] ?: "REDLINE"
                                        if (target.isEmpty() || text.isEmpty()) {
                                            out.write("error: usage: redline replace target=<str> text=<str> [layer=REDLINE]\n".toByteArray(Charsets.UTF_8))
                                        } else {
                                            val res = RedlineEngine.replace(r, target, text, layer)
                                            if (res.success) {
                                                parseResult = AgentLayers.merge(baseParseResult)
                                                agentRev++
                                                out.write(("ok ${res.message}\n").toByteArray(Charsets.UTF_8))
                                            } else {
                                                out.write(("error: ${res.message}\n").toByteArray(Charsets.UTF_8))
                                            }
                                        }
                                    }
                                    sub.startsWith("ditto ") -> {
                                        val args = parseArgs(sub.removePrefix("ditto ").trim())
                                        val target = args["target"] ?: ""
                                        val layer = args["layer"] ?: "REDLINE"
                                        if (target.isEmpty()) {
                                            out.write("error: usage: redline ditto target=<str> [layer=REDLINE]\n".toByteArray(Charsets.UTF_8))
                                        } else {
                                            val res = RedlineEngine.ditto(r, target, layer)
                                            if (res.success) {
                                                parseResult = AgentLayers.merge(baseParseResult)
                                                agentRev++
                                                out.write(("ok ${res.message}\n").toByteArray(Charsets.UTF_8))
                                            } else {
                                                out.write(("error: ${res.message}\n").toByteArray(Charsets.UTF_8))
                                            }
                                        }
                                    }
                                    sub.startsWith("shousa") -> {
                                        val restArgs = sub.removePrefix("shousa").trim()
                                        val args = parseArgs(restArgs)
                                        val title = args["title"] ?: "平面図"
                                        val stamp = args["stamp"] ?: "（設計照査）"
                                        val layer = args["layer"] ?: "REDLINE"
                                        val res = RedlineEngine.shousa(r, title, stamp, layer)
                                        if (res.success) {
                                            parseResult = AgentLayers.merge(baseParseResult)
                                            agentRev++
                                            out.write(("ok ${res.message}\n").toByteArray(Charsets.UTF_8))
                                        } else {
                                            out.write(("error: ${res.message}\n").toByteArray(Charsets.UTF_8))
                                        }
                                    }
                                    sub == "list" || sub.startsWith("list ") -> {
                                        val layer = sub.removePrefix("list").trim().ifEmpty { "REDLINE" }
                                        val list = RedlineEngine.list(layer)
                                        if (list.isEmpty()) {
                                            out.write("(none)\n".toByteArray(Charsets.UTF_8))
                                        } else {
                                            val sb = list.joinToString("\n") { t ->
                                                "text=\"${t.text}\" x=%.2f y=%.2f h=%.2f rot=%.1f layer=${t.layer}".format(t.x, t.y, t.height, t.rotation)
                                            }
                                            out.write("$sb\n".toByteArray(Charsets.UTF_8))
                                        }
                                    }
                                    sub == "clear" || sub.startsWith("clear ") -> {
                                        val layer = sub.removePrefix("clear").trim().ifEmpty { "REDLINE" }
                                        RedlineEngine.clear(layer)
                                        parseResult = AgentLayers.merge(baseParseResult)
                                        agentRev++
                                        out.write("ok cleared redline layer '$layer'\n".toByteArray(Charsets.UTF_8))
                                    }
                                    sub.startsWith("export ") -> {
                                        val outPath = sub.removePrefix("export ").trim()
                                        val src = currentFile
                                        if (src == null || !src.exists()) {
                                            out.write("error: current drawing file not found\n".toByteArray(Charsets.UTF_8))
                                        } else {
                                            val ok = RedlineEngine.exportSfc(src, File(outPath))
                                            if (ok) {
                                                out.write("ok exported to $outPath\n".toByteArray(Charsets.UTF_8))
                                            } else {
                                                out.write("error: export failed\n".toByteArray(Charsets.UTF_8))
                                            }
                                        }
                                    }
                                    else -> {
                                        out.write("error: unknown redline subcommand (replace|ditto|shousa|list|clear|export)\n".toByteArray(Charsets.UTF_8))
                                    }
                                }
                            }
                            // ===== 編集操作 (CP 経由) 2026-08-30 =====
                            // 画面のマウス操作と同じことを CP から行う。
                            // エージェントが「自分が置いた図形を後から直す」経路になる。
                            line == "list" || line.startsWith("list ") -> {
                                val filt = line.removePrefix("list").trim()
                                val sb = StringBuilder()
                                AgentLayers.flat().forEachIndexed { i, pair ->
                                    if (filt.isEmpty() || pair.first == filt) {
                                        val a = AgentEdit.anchorOf(i)
                                        val tx = AgentEdit.textOf(i)
                                        sb.append(AgentEdit.describe(i))
                                        if (a != null) sb.append(" @").append(Math.round(a.first)).append(",").append(Math.round(a.second))
                                        if (tx != null) sb.append(" t=").append(tx)
                                        sb.append(" | ")
                                    }
                                }
                                out.write(((if (sb.isEmpty()) "(none)" else sb.toString()) + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line == "sel" -> {
                                out.write(((if (selectedIndices.isEmpty()) "none"
                                            else AgentEdit.describeMany(selectedIndices)) + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("pickat ") -> {
                                val p = line.removePrefix("pickat ").trim().split(Regex("\\s+"))
                                val mx = p.getOrNull(0)?.toDoubleOrNull()
                                val my = p.getOrNull(1)?.toDoubleOrNull()
                                val tol = p.getOrNull(2)?.toDoubleOrNull() ?: 5.0
                                if (mx == null || my == null) {
                                    out.write("error: usage: pickat x y tol\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val idx = AgentEdit.hitTest(mx, my, tol)
                                    selectedIndices = if (idx == null) emptySet() else setOf(idx)
                                    editText = if (idx != null) (AgentEdit.textOf(idx) ?: "") else ""
                                    out.write(((if (idx == null) "none" else "ok " + AgentEdit.describe(idx)) + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("pick ") -> {
                                val i = line.removePrefix("pick ").trim().toIntOrNull()
                                if (i == null || i < 0 || i >= AgentLayers.flat().size) {
                                    out.write("error: index out of range\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    selectedIndices = setOf(i)
                                    editText = AgentEdit.textOf(i) ?: ""
                                    out.write(("ok " + AgentEdit.describe(i) + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("move ") -> {
                                val p = line.removePrefix("move ").trim().split(Regex("\\s+"))
                                val i = p.getOrNull(0)?.toIntOrNull()
                                val dx = p.getOrNull(1)?.toDoubleOrNull()
                                val dy = p.getOrNull(2)?.toDoubleOrNull()
                                if (i == null || dx == null || dy == null || i < 0 || i >= AgentLayers.flat().size) {
                                    out.write("error: usage: move index dx dy\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    AgentEdit.move(i, dx, dy)
                                    parseResult = AgentLayers.merge(baseParseResult)
                                    agentRev++
                                    out.write(("ok move " + i + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("moveto ") -> {
                                val p = line.removePrefix("moveto ").trim().split(Regex("\\s+"))
                                val i = p.getOrNull(0)?.toIntOrNull()
                                val x = p.getOrNull(1)?.toDoubleOrNull()
                                val y = p.getOrNull(2)?.toDoubleOrNull()
                                val anc = if (i == null) null else AgentEdit.anchorOf(i)
                                if (i == null || x == null || y == null || anc == null) {
                                    out.write("error: usage: moveto index x y\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    AgentEdit.move(i, x - anc.first, y - anc.second)
                                    parseResult = AgentLayers.merge(baseParseResult)
                                    agentRev++
                                    out.write(("ok moveto " + i + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("settext ") -> {
                                val rest = line.removePrefix("settext ").trim()
                                val sp = rest.split(" ", limit = 2)
                                val i = sp.getOrNull(0)?.toIntOrNull()
                                if (i == null || i < 0 || i >= AgentLayers.flat().size) {
                                    out.write("error: usage: settext index text\n".toByteArray(Charsets.UTF_8))
                                } else if (AgentEdit.textOf(i) == null) {
                                    out.write("error: not a TEXT entity\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val s = sp.getOrNull(1) ?: ""
                                    AgentEdit.setText(i, s)
                                    if (selectedIndices == setOf(i)) editText = s
                                    parseResult = AgentLayers.merge(baseParseResult)
                                    agentRev++
                                    out.write(("ok settext " + i + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("delete ") -> {
                                val i = line.removePrefix("delete ").trim().toIntOrNull()
                                if (i == null || i < 0 || i >= AgentLayers.flat().size) {
                                    out.write("error: index out of range\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    AgentEdit.deleteAt(i)
                                    if (i in selectedIndices) { selectedIndices = emptySet(); editText = "" }
                                    parseResult = AgentLayers.merge(baseParseResult)
                                    agentRev++
                                    out.write(("ok delete " + i + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("denshi_check ") -> {
                                // 電子納品検査: denshi_check <abs.sfc> → "ok|ng <ファイル: error=N warn=M> | [規則ID] ..."
                                val o = com.jpaver.trianglelist.agent.DenshiPipeline.check(line.removePrefix("denshi_check ").trim())
                                out.write((o.oneLine() + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("layout_report ") -> {
                                val parts = line.removePrefix("layout_report ").split(" => ", limit = 2)
                                val msg = if (parts.size != 2) "error: usage: layout_report <input> => <output-dir> [reference.pdf]"
                                else try {
                                    val right = parts[1].trim().split(" | ", limit = 2)
                                    com.jpaver.trianglelist.agent.LayoutReport.run(File(parts[0].trim()), File(right[0].trim()), right.getOrNull(1)?.let(::File)).oneLine()
                                } catch (e: Exception) { "error: ${e.message}" }
                                out.write((msg + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("denshi_drawings ") -> {
                                // 納品の図面フォルダ: denshi_drawings <設定ファイル> => <出力先フォルダ>
                                val parts = line.removePrefix("denshi_drawings ").trim().split(" => ")
                                if (parts.size != 2) {
                                    out.write("error: usage: denshi_drawings <manifest.txt> => <outDir>\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val r = com.jpaver.trianglelist.agent.DrawingPackage.fromManifest(java.io.File(parts[0].trim()), java.io.File(parts[1].trim()))
                                    out.write(((if (r.ok) "ok " else "ng ") + r.lines.joinToString(" | ") + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("denshi_convert ") -> {
                                // denshi_convert <入力.tfv|dxf> => <出力.sfc> [fixframe]
                                var rest = line.removePrefix("denshi_convert ").trim()
                                val fix = rest.endsWith(" fixframe")
                                if (fix) rest = rest.removeSuffix(" fixframe").trim()
                                val parts = rest.split(" => ")
                                if (parts.size != 2) {
                                    out.write("error: usage: denshi_convert <in.tfv|in.dxf> => <out.sfc> [fixframe]\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val o = com.jpaver.trianglelist.agent.DenshiPipeline.convert(parts[0].trim(), parts[1].trim(), fix)
                                    out.write((o.oneLine() + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("sfc_fidelity ") -> {
                                // sfc_fidelity <in.tfv> => <out.sfc> [fixframe|nofixframe] → "OK|WARN|NG <件数要約> | <表の行> ..."
                                var rest = line.removePrefix("sfc_fidelity ").trim()
                                val ff = when { rest.endsWith(" nofixframe") -> false; rest.endsWith(" fixframe") -> true; else -> null }
                                if (ff != null) rest = rest.substringBeforeLast(' ').trim()
                                val parts = rest.split(" => ")
                                val msg = if (parts.size != 2) "error: usage: sfc_fidelity <in.tfv> => <out.sfc> [fixframe|nofixframe]"
                                else try {
                                    com.jpaver.trianglelist.agent.SfcFidelity.compare(java.io.File(parts[0].trim()), java.io.File(parts[1].trim()), ff).oneLine()
                                } catch (e: Exception) { "error: " + e.message }
                                out.write((msg + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("denshi_republish ") -> {
                                // denshi_republish <in.tfv> => <本登録の SFC> => <DSSnnn/DNS2> => <DocID> => <backup> [fixframe] [dryrun]
                                // 変換→検査→忠実度→PNG→退避→本登録へ配置→DNS2 の図面と縮小画像を差し替え→md5 照合。結果は " | " 区切り
                                val msg = try {
                                    com.jpaver.trianglelist.agent.DenshiRepublish.run(com.jpaver.trianglelist.agent.DenshiRepublish.parseCp(line.removePrefix("denshi_republish "))).oneLine()
                                } catch (e: IllegalArgumentException) { "error: " + e.message } catch (e: Exception) { "ng 失敗: " + e.message }
                                out.write((msg.replace("\n", " ") + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("pdf ") -> {
                                // pdf <in.tfv|in.sfc> => <out.pdf>  (A1 横、紙の線幅・埋込フォント)
                                val parts = line.removePrefix("pdf ").trim().split(" => ")
                                val msg = if (parts.size != 2) "error: usage: pdf <in.tfv|in.sfc> => <out.pdf>"
                                    else try { com.jpaver.trianglelist.pdf.DrawingPdfExporter.export(java.io.File(parts[0].trim()), java.io.File(parts[1].trim())).oneLine() }
                                    catch (e: Exception) { "error: " + e.message }
                                out.write((msg + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("tfv_separate ") -> {
                                // tfv_separate <in.tfv> => <out.tfv> <prefix> <layerName> [hidden|visible]  (旧構文)
                                // tfv_separate <in.tfv> => <out.tfv> name=<layer> [hidden|visible] text~=^DL= type=text color=2 layer=D-BGD bbox=x1,y1,x2,y2 ...
                                val editor = com.jpaver.trianglelist.agent.TfvLayerEditor
                                val parts = line.removePrefix("tfv_separate ").trim().split(" => ")
                                val tail = parts.getOrNull(1)?.trim()?.split(" ")?.filter { it.isNotEmpty() }
                                if (parts.size != 2 || tail == null || tail.size < 3) {
                                    out.write("error: usage: tfv_separate <in.tfv> => <out.tfv> ${editor.SPEC_USAGE.replace("\n", " ")}\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val msg = try {
                                        editor.separateFile(java.io.File(parts[0].trim()), java.io.File(tail[0]), editor.parseSpec(tail.drop(1)))
                                    } catch (e: Exception) { "error: " + e.message?.replace("\n", " ") }
                                    out.write((msg + "\n").toByteArray(Charsets.UTF_8))
                                }
                            }
                            line.startsWith("tfv_inspect ") -> {
                                // tfv_inspect layers <a.tfv> | texts <a.tfv> [=> --layer 名] [=> --match 正規表現] | diff <a.tfv> => <b.tfv>
                                val msg = try {
                                    com.jpaver.trianglelist.agent.TfvInspector.run(com.jpaver.trianglelist.agent.TfvInspector.parseCpLine(line.removePrefix("tfv_inspect ")))
                                } catch (e: Exception) { "error: " + e.message }
                                out.write((msg + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line == "layers" -> {
                                out.write((AgentLayers.listing() + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line == "kinds" -> {
                                out.write((Parts.kinds.joinToString(",") + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("save ") -> {
                                val path = line.removePrefix("save ").trim()
                                val r = parseResult
                                if (r == null) {
                                    out.write("error: nothing to save\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    try {
                                        java.io.File(path).writeText(exportDxf(r), java.nio.charset.Charset.forName("MS932"))
                                        out.write(("ok save " + path + "\n").toByteArray(Charsets.UTF_8))
                                    } catch (e: Exception) {
                                        out.write(("error: " + e.message + "\n").toByteArray(Charsets.UTF_8))
                                    }
                                }
                            }
                            line == "fit" -> {
                                requestFit()
                                out.write("ok fit\n".toByteArray(Charsets.UTF_8))
                            }
                            line == "state" -> {
                                val wb = awtWindow?.let { "${it.x},${it.y},${it.width},${it.height}" } ?: "null"
                                out.write("scale=${currentScale ?: initialScale} offset=${currentOffset ?: initialOffset} window=$wb\n".toByteArray(Charsets.UTF_8))
                            }
                            line == "inspector" -> {
                                // 画面に頼らず Inspector 数値を CP 越しに text で取る。
                                // capture (Robot screenshot) が他 window に覆われる環境でも
                                // viewer 内部状態から数値で観測できる経路。
                                val r = parseResult
                                if (r == null || r.texts.isEmpty()) {
                                    out.write("error: no parseResult or no texts\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val heights = r.texts.map { it.height }
                                    val minH = heights.min().toFloat()
                                    val avgH = heights.average().toFloat()
                                    val maxH = heights.max().toFloat()
                                    val ds = r.drawingScaleDenominator
                                    val scaleStr = ds?.let { "1/${it.toInt()}" } ?: "unknown"
                                    val paperAvg = ds?.let {
                                        com.jpaver.trianglelist.scale.TextSizePolicy.modelToPaper(avgH, it)
                                    }
                                    val paperAvgStr = paperAvg?.let { "%.4f".format(it) } ?: "null"
                                    val jisGap = if (paperAvg != null && paperAvg > 0f) {
                                        "%.2f".format(com.jpaver.trianglelist.scale.TextSizePolicy.DIMENSION_PAPER_MM / paperAvg)
                                    } else "null"
                                    out.write(
                                        ("texts_count=${r.texts.size} " +
                                         "height_min=%.2f height_avg=%.2f height_max=%.2f ".format(minH, avgH, maxH) +
                                         "drawing_scale=$scaleStr " +
                                         "paper_avg_mm=$paperAvgStr " +
                                         "jis_gap_factor=$jisGap\n").toByteArray()
                                    )
                                }
                            }
                            line == "overlaps" || line.startsWith("overlaps ") -> {
                                // 「overlaps [<textWidthFactor>]」 ── 現状図面の重なりを数値で観測する
                                // (ADR 0002 段階 2: まず測る、直すのは後)。配置は一切変更しない。
                                val argStr = line.removePrefix("overlaps").trim()
                                val factor = if (argStr.isEmpty()) 1.0f else argStr.toFloatOrNull()
                                val r = parseResult
                                if (factor == null) {
                                    out.write("error: invalid factor\n".toByteArray(Charsets.UTF_8))
                                } else if (r == null || r.texts.isEmpty()) {
                                    out.write("error: no parseResult or no texts\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    // rev5 確定: 描画と同一の実測メトリクス (MS Gothic + cap 補正) で判定
                                    val report = com.jpaver.trianglelist.label.DxfOverlapAnalyzer.analyze(r, factor, cpLabelMetrics)
                                    // 深さ 0 (〜EPS) = contact (寄り添い、正常)、> EPS = intrusion (めり込み)。
                                    // 足切りはせず観測層のここで分けて報告する (rev1)
                                    val eps = com.jpaver.trianglelist.label.LabelBox.EPS
                                    val (intrusions, contacts) = report.pairs.partition { it.depthMm > eps }
                                    val top = report.pairs.sortedByDescending { it.depthMm }.take(5)
                                        .joinToString(",") { "${it.textId}x${it.otherId}@%.1f".format(it.depthMm) }
                                    out.write(
                                        ("overlap_texts=${report.overlappingTexts}/${report.totalTexts} " +
                                         "pairs=${report.pairs.size} contact=${contacts.size} intrusion=${intrusions.size} " +
                                         "circled=${report.circledNumbers.size} " +
                                         "top=$top\n").toByteArray()
                                    )
                                }
                            }
                            line == "textfit" || line.startsWith("textfit ") -> {
                                // 「textfit [pad] [minh]」 ── 文字が線にかかる・緑の字・小さすぎる字を数える(TextFit.kt)。直さない
                                val a = line.removePrefix("textfit").trim().split(" ").mapNotNull { it.toDoubleOrNull() }
                                val r = parseResult
                                if (r == null) out.write("error: no parseResult\n".toByteArray(Charsets.UTF_8))
                                else out.write((com.jpaver.trianglelist.agent.TextFit.summary(
                                    com.jpaver.trianglelist.agent.TextFit.check(r, pad = a.getOrElse(0) { 0.8 }, minHeight = a.getOrElse(1) { 2.0 })) + "\n").toByteArray(Charsets.UTF_8))
                            }
                            line == "boxes on" || line == "boxes off" -> {
                                // LabelBox overlay の表示トグル (rev2)。判定が見ている box を目で確認する
                                showLabelBoxes = line.endsWith("on")
                                out.write("ok boxes=${if (showLabelBoxes) "on" else "off"}\n".toByteArray(Charsets.UTF_8))
                            }
                            line.startsWith("capture ") -> {
                                // viewer 窓を AlwaysOnTop で一瞬前面に出して Robot で撮る。
                                // toFront だけでは Windows 11 の focus-steal 抑止で前面に出ない、
                                // AlwaysOnTop なら確実 (撮ったあとすぐ解除して user 作業に戻す)。
                                val path = line.removePrefix("capture ").trim()
                                val win = awtWindow
                                if (ghosttyCanvas != null) {
                                    val response = try {
                                        val img = ghosttyCanvas.capture() ?: error("Ghostty surface has no frame")
                                        val outFile = File(path)
                                        outFile.parentFile?.mkdirs()
                                        javax.imageio.ImageIO.write(img, "png", outFile)
                                        "ok " + outFile.absolutePath
                                    } catch (e: Exception) { "error: " + e.message }
                                    out.write((response + "\n").toByteArray(Charsets.UTF_8))
                                } else if (win == null) {
                                    out.write("error: no awt window\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    try {
                                        javax.swing.SwingUtilities.invokeAndWait {
                                            win.isAlwaysOnTop = true
                                            win.toFront()
                                        }
                                        Thread.sleep(200)  // 前面化 + 再描画待ち
                                        val bounds = win.bounds
                                        val robot = java.awt.Robot()
                                        val img = robot.createScreenCapture(bounds)
                                        javax.swing.SwingUtilities.invokeAndWait {
                                            win.isAlwaysOnTop = false
                                        }
                                        val outFile = java.io.File(path)
                                        outFile.parentFile?.mkdirs()
                                        javax.imageio.ImageIO.write(img, "png", outFile)
                                        out.write("ok ${outFile.absolutePath}\n".toByteArray(Charsets.UTF_8))
                                        println("CP capture: ${outFile.absolutePath} (${bounds.width}x${bounds.height} at ${bounds.x},${bounds.y})")
                                    } catch (e: Exception) {
                                        out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8))
                                        println("CP capture error: ${e.message}")
                                    }
                                }
                            }
                            line.startsWith("dumptexts") -> {
                                // タイトル文字列の目視によるセンタリング判断は主観に頼るので、
                                // parseResult.texts の実座標を客観的な数値で取る (2026-08-12)。
                                // 「dumptexts [containsフィルタ]」で部分一致する text だけ絞れる。
                                val filter = line.removePrefix("dumptexts").trim()
                                val r = parseResult
                                if (r == null) {
                                    out.write("error: no parseResult\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    val matched = if (filter.isEmpty()) r.texts else r.texts.filter { it.text.contains(filter) }
                                    if (matched.isEmpty()) {
                                        out.write("error: no texts matched '$filter'\n".toByteArray(Charsets.UTF_8))
                                    } else {
                                        val lines = matched.joinToString("\n") { t ->
                                            "text=\"${t.text}\" x=%.4f y=%.4f height=%.4f alignH=${t.alignH} alignV=${t.alignV}".format(t.x, t.y, t.height)
                                        }
                                        out.write("$lines\n".toByteArray(Charsets.UTF_8))
                                    }
                                }
                            }
                            line.startsWith("renderbuffer") -> {
                                // Robot/OS スクリーンショットを一切使わず、AwtCadPanel.paint() で
                                // オフスクリーン BufferedImage に直接描画して PNG 保存する (2026-08-12
                                // user 指示「スクショ以外の方法でコントローラからバッファ画像を確認
                                // できるようにしろ」)。ウィンドウの可視性・重なり・前面化・DPI に
                                // 一切依存しない ── AwtCadPanelImageGoldenTest と同じ技法をライブの
                                // parseResult に適用するだけ。「renderbuffer <path> [w] [h]」。
                                val args = line.removePrefix("renderbuffer").trim().split(" ").filter { it.isNotBlank() }
                                val path = args.getOrNull(0)
                                val w = args.getOrNull(1)?.toIntOrNull() ?: 1600
                                val h = args.getOrNull(2)?.toIntOrNull() ?: 1200
                                val r = parseResult
                                val layout = activeLayout()
                                if (path == null) {
                                    out.write("error: renderbuffer needs <path> [w] [h]\n".toByteArray(Charsets.UTF_8))
                                } else if (r == null) {
                                    out.write("error: no parseResult (open a file first)\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    try {
                                        // AWT の TextLayout は空文字で例外を投げる (図枠の空欄セル由来)。
                                        // AwtCadPanelImageGoldenTest と同じ除外を適用する。
                                        val nonempty = r.copy(texts = r.texts.filter { it.text.isNotEmpty() })
                                        val entities = nonempty.entitiesIn(layout)
                                        val panel = com.jpaver.trianglelist.cadview.AwtCadPanel()
                                        panel.setBounds(0, 0, w, h)
                                        panel.showLabelBoxes = showLabelBoxes
                                        panel.labelMetrics = cpLabelMetrics
                                        panel.setParseResult(entities, layout, layout?.let { nonempty.entitiesIn() })
                                        val customScale = args.getOrNull(3)?.toDoubleOrNull()
                                        val customOx = args.getOrNull(4)?.toDoubleOrNull()
                                        val customOy = args.getOrNull(5)?.toDoubleOrNull()
                                        if (customScale != null && customOx != null && customOy != null) {
                                            panel.setView(customScale, customOx, customOy)
                                        }
                                        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
                                        val g = img.createGraphics()
                                        try { panel.paint(g) } finally { g.dispose() }
                                        val outFile = java.io.File(path)
                                        outFile.parentFile?.mkdirs()
                                        javax.imageio.ImageIO.write(img, "png", outFile)
                                        out.write("ok ${outFile.absolutePath} ${w}x${h}\n".toByteArray(Charsets.UTF_8))
                                        println("CP renderbuffer: ${outFile.absolutePath} (${w}x${h}, no screenshot)")
                                    } catch (e: Exception) {
                                        out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8))
                                        println("CP renderbuffer error: ${e.message}")
                                    }
                                }
                            }
                            line.startsWith("sendto") -> {
                                // 現在開いているファイルを外部アプリで開く (2026-08-12 user 指示
                                // 「デスクトップ操作するんじゃなくてビューワ上から dxf を外部アプリに
                                // センドできるようにしろ」「エクスプローラーのプログラムで開く相当」)。
                                // 「sendto」(引数無し) = OS 既定の関連付け (java.awt.Desktop.open、
                                // エクスプローラーでファイルをダブルクリックするのと同じ経路)。
                                // 「sendto <実行ファイルパス>」= そのプログラムを直接起動して引数に
                                // ファイルパスを渡す (エクスプローラーの「プログラムから開く」相当、
                                // 既定アプリが違っても狙ったアプリを明示できる)。UI 操作の自動化 (メニュー
                                // クリック連打) より、こちらの方が確実で再現性がある。
                                val arg = line.removePrefix("sendto").trim()
                                val file = currentFile
                                if (file == null || !file.exists()) {
                                    out.write("error: no file open (open a file first)\n".toByteArray(Charsets.UTF_8))
                                } else {
                                    try {
                                        if (arg.isEmpty()) {
                                            java.awt.Desktop.getDesktop().open(file)
                                            out.write("ok opened via OS default association: ${file.absolutePath}\n".toByteArray(Charsets.UTF_8))
                                            println("CP sendto: OS 既定アプリで開いた ${file.absolutePath}")
                                        } else {
                                            ProcessBuilder(arg, file.absolutePath).start()
                                            out.write("ok launched \"$arg\" ${file.absolutePath}\n".toByteArray(Charsets.UTF_8))
                                            println("CP sendto: $arg で開いた ${file.absolutePath}")
                                        }
                                    } catch (e: Exception) {
                                        out.write("error: ${e.message}\n".toByteArray(Charsets.UTF_8))
                                        println("CP sendto error: ${e.message}")
                                    }
                                }
                            }
                            else -> {
                                out.write("error: unknown command (open|layouts|layout|samples|sample|zoom|pan|view|fit|state|overlaps|boxes|capture|renderbuffer|sendto)\n".toByteArray(Charsets.UTF_8))
                            }
                        }
                    } catch (e: Exception) {
                        println("CP handler error: ${e.message}")
                    } finally {
                        try { socket.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                println("CP fatal: ${e.message}")
            } finally {
                SurfaceRegistry.unregisterSurface(surfaceFile)
            }
        }
    }

    LaunchedEffect(currentFile) {
        if (currentFile != null) {
            val commandFile = File(currentFile!!.parent, ".cadview_commands.json")
            println("Watching command file: ${commandFile.absolutePath}")

            while (true) {
                delay(500)  // 0.5秒間隔で監視
                if (commandFile.exists()) {
                    val newModified = commandFile.lastModified()
                    if (newModified > commandFileModified) {
                        commandFileModified = newModified
                        try {
                            val content = commandFile.readText()
                            if (content.isNotBlank()) {
                                println("Command file detected: $content")
                                val commands = MarkingCommand.listFromJson(content)

                                parseResult?.let { currentResult ->
                                    var updatedResult = currentResult
                                    for (cmd in commands) {
                                        val result = commandExecutor.execute(cmd, updatedResult, currentFile?.absolutePath)
                                        println("Command executed: ${result.message}")
                                        updatedResult = updatedResult.copy(
                                            lines = updatedResult.lines + result.lines,
                                            texts = updatedResult.texts + result.texts
                                        )
                                    }
                                    parseResult = updatedResult
                                }

                                // コマンド実行後、ファイルを削除
                                commandFile.delete()
                                println("Command file processed and deleted")
                            }
                        } catch (e: Exception) {
                            println("Error processing command file: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    if (ghosttyOptions != null && ghosttyCanvas != null) {
        LaunchedEffect(ghosttyOptions) {
            try {
                ghosttyCanvas.run(
                    ghosttyOptions,
                    getScene = {
                        val active = activeLayout()
                        val allLayouts = listOf("Model") + parseResult?.paperLayouts?.map { it.name }.orEmpty()
                        GhosttyScene(parseResult, active, currentFile, initialScale,
                            initialOffset?.x, initialOffset?.y, fitRequest, selectedIndices,
                            rasterUnderlay, showLabelBoxes, allLayouts, active?.name ?: "Model",
                            drawingCommands.label, lastModified)
                    },
                    onView = { view ->
                        currentScale = view.scale.toFloat()
                        currentOffset = Offset(view.x.toFloat(), view.y.toFloat())
                    },
                    onPick = { index ->
                        selectedIndices = if (index == null) emptySet() else setOf(index)
                        editText = index?.let(AgentEdit::textOf).orEmpty()
                    },
                    onSelectLayout = { name ->
                        selectLayout(name)
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                System.err.println("Ghostty surface: " + e.message)
                kotlin.system.exitProcess(1)
            } catch (e: UnsatisfiedLinkError) {
                System.err.println("Ghostty surface: " + e.message)
                kotlin.system.exitProcess(1)
            }
        }
        return
    }

    if (showDialog) {
        LaunchedEffect(Unit) {
            val frame = Frame()
            val dialog = FileDialog(frame, "CADファイルを選択", FileDialog.LOAD)
            dialog.isVisible = true

            dialog.file?.let { fileName ->
                val selectedFile = File(dialog.directory, fileName)

                // 現在のファイルのステートを保存
                saveCurrentViewState()

                // 保存されたビューステートを読み込む
                viewStateManager.loadViewState(selectedFile.absolutePath)?.let { (scale, offset) ->
                    initialScale = scale
                    initialOffset = offset
                } ?: run {
                    // 保存されていなければリセット
                    initialScale = null
                    initialOffset = null
                }

                loadCadFile(selectedFile)?.let { result ->
                    parseResult = result
                    baseParseResult = result
                    currentFile = selectedFile
                    lastModified = selectedFile.lastModified()
                    // 最後に開いたファイルを保存
                    viewStateManager.saveLastOpenedFile(selectedFile.absolutePath)
                }
            }
            dialog.dispose()
            frame.dispose()
            showDialog = false
        }
    }

    // ===== メニューバー (2026-08-30) =====
    // 画面上部に並べていたボタン群を、Windows 標準のメニューへ移した。
    // 図面を出す道具なので、描画領域を潰さないことを優先する。
    checkNotNull(windowScope).MenuBar {
        Menu("ファイル(F)", mnemonic = 'F') {
            Item("CADファイルを開く...", onClick = { showDialog = true })
            Item("背景画像を読み込む...", onClick = {
                val dlg = FileDialog(null as Frame?, "背景画像を選択", FileDialog.LOAD)
                dlg.isVisible = true
                val directory = dlg.directory; val name = dlg.file
                if (directory != null && name != null) try {
                    val file = File(directory, name)
                    val placement = promptRasterPlacement(suggestedPlacement(file))
                    if (placement != null) {
                        val loaded = RasterUnderlay.load(file, placement)
                        rasterOwner = currentFile?.absolutePath; rasterLoadError = null; rasterUnderlay = loaded
                    }
                } catch (e: Exception) { javax.swing.JOptionPane.showMessageDialog(awtWindow, e.message, "背景画像", javax.swing.JOptionPane.ERROR_MESSAGE) }
                dlg.dispose()
            })
            Item("背景を2点で配置", enabled = rasterUnderlay != null && !useAwtViewer && (editMode || currentFile?.extension?.lowercase() !in setOf("tfv", "sfc")), onClick = {
                placingRaster = true; firstRasterPoint = null
            })
            Item("背景の位置・大きさ...", enabled = rasterUnderlay != null, onClick = {
                try {
                    val raster = rasterUnderlay
                    if (raster != null) promptRasterPlacement(raster.placement)?.let { rasterUnderlay = raster.copy(placement = it) }
                } catch (e: Exception) { javax.swing.JOptionPane.showMessageDialog(awtWindow, e.message, "背景画像", javax.swing.JOptionPane.ERROR_MESSAGE) }
            })
            Item("背景設定を保存...", enabled = rasterUnderlay != null, onClick = {
                val dlg = FileDialog(null as Frame?, "背景設定を保存", FileDialog.SAVE)
                dlg.directory = currentFile?.parent
                dlg.file = (currentFile?.name ?: "drawing") + ".background.properties"
                dlg.isVisible = true
                val directory = dlg.directory; val name = dlg.file; val raster = rasterUnderlay
                if (directory != null && name != null && raster != null) try { saveRasterConfig(File(directory, name), raster) }
                catch (e: Exception) { javax.swing.JOptionPane.showMessageDialog(awtWindow, e.message, "背景画像", javax.swing.JOptionPane.ERROR_MESSAGE) }
                dlg.dispose()
            })
            Item("背景設定を開く...", onClick = {
                val dlg = FileDialog(null as Frame?, "背景設定を選択", FileDialog.LOAD); dlg.isVisible = true
                val directory = dlg.directory; val name = dlg.file
                if (directory != null && name != null) try {
                    require(currentFile != null) { "先に図面を開いてください" }
                    val loaded = loadRasterConfig(File(directory, name))
                    rasterOwner = currentFile?.absolutePath; rasterLoadError = null; rasterUnderlay = loaded
                }
                catch (e: Exception) { javax.swing.JOptionPane.showMessageDialog(awtWindow, e.message, "背景画像", javax.swing.JOptionPane.ERROR_MESSAGE) }
                dlg.dispose()
            })
            Item("背景画像を外す", enabled = rasterUnderlay != null, onClick = { rasterOwner = currentFile?.absolutePath; rasterLoadError = null; rasterUnderlay = null; placingRaster = false; firstRasterPoint = null })
            Separator()
            Menu("サンプルを開く") {
                sampleFiles.forEach { f ->
                    Item(f.nameWithoutExtension, onClick = { openSample(f, paperMm, arrangeOn) })
                }
            }
            Separator()
            Item("DXFに保存...", onClick = {
                val dlg = FileDialog(null as Frame?, "DXFに保存", FileDialog.SAVE)
                dlg.file = "kisei.dxf"
                dlg.isVisible = true
                val d = dlg.directory; val fn = dlg.file
                val r = parseResult
                if (d != null && fn != null && r != null) {
                    File(d, fn).writeText(exportDxf(r), java.nio.charset.Charset.forName("MS932"))
                }
            })
            Separator()
            Item("終了(X)", onClick = { kotlin.system.exitProcess(0) })
        }
        Menu("編集(E)", mnemonic = 'E') {
            CheckboxItem("編集モード", checked = editMode, onCheckedChange = {
                editMode = it
                if (!it) selectedIndices = emptySet()
            })
            CheckboxItem("範囲選択", checked = rubberBand, onCheckedChange = { rubberBand = it })
            Separator()
            Item("選択を解除", enabled = selectedIndices.isNotEmpty(), onClick = {
                selectedIndices = emptySet(); editText = ""
            })
            Item("選択を削除", enabled = selectedIndices.isNotEmpty(), onClick = {
                AgentEdit.deleteMany(selectedIndices)
                selectedIndices = emptySet(); editText = ""
                parseResult = AgentLayers.merge(baseParseResult)
                agentRev++
            })
        }
        Menu("表示(V)", mnemonic = 'V') {
            Item("全体フィット", onClick = {
                initialScale = null; initialOffset = null
                currentScale = null; currentOffset = null
                fitRequest++
            })
            Separator()
            CheckboxItem("デバッグ表示", checked = debugMode, onCheckedChange = { debugMode = it })
            CheckboxItem("自動更新", checked = hotReload, onCheckedChange = { hotReload = it })
            CheckboxItem("判定枠", checked = showLabelBoxes, onCheckedChange = { showLabelBoxes = it })
            CheckboxItem("自動配置", checked = arrangeOn, onCheckedChange = {
                arrangeOn = it
                currentSample?.let { s -> openSample(s, paperMm, arrangeOn) }
            })
            Separator()
            Menu("紙面 文字高") {
                listOf(2.5f, 3.0f, 3.5f, 4.0f, 5.0f).forEach { mm ->
                    RadioButtonItem(mm.toString() + " mm", selected = paperMm == mm, onClick = {
                        paperMm = mm
                        currentSample?.let { s -> openSample(s, paperMm, arrangeOn) }
                    })
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        // 編集バー: 選択中のエージェント図形を表示し、文字の書き換えと削除を行う。
        // 移動は画面上のドラッグ (CADView 側)。
        if (editMode) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 8.dp)
            ) {
                val sel = selectedIndices.singleOrNull()
                if (selectedIndices.isNotEmpty()) {
                    if (sel != null && AgentEdit.textOf(sel) != null) {
                        OutlinedTextField(
                            value = editText,
                            onValueChange = { v ->
                                editText = v
                                AgentEdit.setText(sel, v)
                                parseResult = AgentLayers.merge(baseParseResult)
                                agentRev++
                            },
                            label = { Text("文字") },
                            singleLine = true,
                            modifier = Modifier.width(360.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Button(onClick = {
                        AgentEdit.deleteMany(selectedIndices)
                        selectedIndices = emptySet()
                        editText = ""
                        parseResult = AgentLayers.merge(baseParseResult)
                        agentRev++
                    }) { Text("削除") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { selectedIndices = emptySet(); editText = "" }) { Text("選択解除") }
                }
            }
        }

        rasterLoadError?.let { message ->
            Text(message, color = androidx.compose.ui.graphics.Color.Red)
        }
        if (placingRaster) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (firstRasterPoint == null) "背景画像の一方の角をクリック" else "対角をクリック（縦横比は選択位置に従います）")
                Spacer(Modifier.width(8.dp))
                Button(onClick = { placingRaster = false; firstRasterPoint = null }) { Text("配置を取消") }
            }
        }

        // 衝突サマリ + 凡例。boxes on の枠の色が何を意味するかを画面上で対応づける
        // (色だけ出しても「赤が何件で何と当たっているのか」は引きの倍率では読めない)。
        if (showLabelBoxes) {
            parseResult?.let { result ->
                val kinds = remember(result) {
                    com.jpaver.trianglelist.label.DxfOverlapAnalyzer.analyze(result, metrics = cpLabelMetrics)
                        .collisionKindByText
                }
                val labelN = kinds.count { it.value == com.jpaver.trianglelist.label.ObstacleKind.LABEL }
                val circleN = kinds.count { it.value == com.jpaver.trianglelist.label.ObstacleKind.CIRCLE }
                val edgeN = kinds.count { it.value == com.jpaver.trianglelist.label.ObstacleKind.EDGE }
                val total = com.jpaver.trianglelist.label.DxfOverlapAnalyzer
                    .textBoxes(result, metrics = cpLabelMetrics).size
                Row(
                    modifier = Modifier.padding(bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "[衝突] ${kinds.size}/$total  ",
                        style = MaterialTheme.typography.caption
                    )
                    Text(
                        text = "■ 文字どうし $labelN",
                        style = MaterialTheme.typography.caption,
                        color = androidx.compose.ui.graphics.Color(0xFFE53935)
                    )
                    Text(
                        text = "  ■ 番号サークル $circleN",
                        style = MaterialTheme.typography.caption,
                        color = androidx.compose.ui.graphics.Color(0xFF8E24AA)
                    )
                    Text(
                        text = "  ■ 線が通る $edgeN",
                        style = MaterialTheme.typography.caption,
                        color = androidx.compose.ui.graphics.Color(0xFFFB8C00)
                    )
                    Text(
                        text = "  ■ 衝突なし ${total - kinds.size}",
                        style = MaterialTheme.typography.caption,
                        color = androidx.compose.ui.graphics.Color.Blue
                    )
                }
            }
        }

        val layout = activeLayout()
        val paperLayouts = parseResult?.paperLayouts.orEmpty()
        if (paperLayouts.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (name in listOf("Model") + paperLayouts.map { it.name }) {
                    TextButton(onClick = { selectLayout(name) }, enabled = name != (layout?.name ?: "Model")) {
                        Text(name)
                    }
                }
            }
        }

        // 図面領域は残り全部を取る (weight)。こうしないと下のステータスバーが画面外へ出る。
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
        parseResult?.let { result ->
            // ファイル名を key にして CADView を再生成。
            // CADView 内部の isInitialized が remember に抱えられているため、
            // 別ファイルを CP 越しに open しても fit が再計算されないバグへの対処。
            val model = remember(result) { result.entitiesIn() }
            val entities = remember(result, layout) { layout?.let { result.entitiesIn(it) } ?: model }
            androidx.compose.runtime.key(currentFile?.absolutePath, layout?.name) {
                // tfv/SFC の字幅・字間・縦書きは AWT 描画で実装されている。
                // 通常表示では CLI の PNG/PDF/layout_report と同じ描画器を使う。
                // 編集モードは選択・移動操作を持つ Compose 表示に戻す。
                if (useAwtViewer || (!editMode && currentFile?.extension?.lowercase() in setOf("tfv", "sfc"))) {
                    CADViewAwt(
                        parseResult = entities,
                        layout = layout,
                        model = model,
                        rasterUnderlay = rasterUnderlay.takeIf { layout == null },
                        modifier = Modifier.fillMaxSize(),
                        fitRequest = fitRequest
                    )
                } else {
                    CADView(
                        parseResult = entities,
                        layout = layout,
                        model = model,
                        rasterUnderlay = rasterUnderlay.takeIf { layout == null },
                        placingRaster = placingRaster && layout == null,
                        onRasterPoint = { x, y ->
                            val first = firstRasterPoint
                            if (first == null) firstRasterPoint = x to y
                            else {
                                val raster = rasterUnderlay
                                val width = kotlin.math.abs(x-first.first); val height = kotlin.math.abs(y-first.second)
                                if (raster != null && width > 0 && height > 0) {
                                    rasterUnderlay = raster.copy(placement = RasterPlacement.fromCorners(
                                        first.first, first.second, x, y, raster.placement.opacity))
                                }
                                placingRaster = false; firstRasterPoint = null
                            }
                        },
                        debugMode = debugMode,
                        showLabelBoxes = showLabelBoxes,
                        initialScale = initialScale,
                        initialOffset = initialOffset,
                        onViewStateChanged = { scale, offset ->
                            currentScale = scale
                            currentOffset = offset
                        },
                        editable = editMode && layout == null,
                        selectedIndices = selectedIndices,
                        rubberBand = rubberBand,
                        rev = agentRev,
                        fitRequest = fitRequest,
                        onPick = { idx ->
                            selectedIndices = if (idx == null) emptySet() else setOf(idx)
                            editText = if (idx != null) (AgentEdit.textOf(idx) ?: "") else ""
                        },
                        onRectSelect = { x1, y1, x2, y2 ->
                            selectedIndices = AgentEdit.hitTestRect(x1, y1, x2, y2).toSet()
                            editText = ""
                        },
                        onEdited = {
                            parseResult = AgentLayers.merge(baseParseResult)
                            agentRev++
                        }
                    )
                }
            }
        }

        }

        // ===== ステータスバー (2026-08-30) =====
        // ファイル名・図形数・選択状態・視点・Inspector を下部1本に集約する。
        Row(
            modifier = Modifier.fillMaxWidth()
                .background(androidx.compose.ui.graphics.Color(0xFFEEEEEE))
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val r = parseResult
            val ents = if (r == null) 0
                       else r.lines.size + r.circles.size + r.arcs.size + r.lwPolylines.size + r.texts.size
            val selLabel = if (!editMode) "編集OFF"
                           else if (selectedIndices.isEmpty())
                               (if (rubberBand) "範囲選択: ドラッグで矩形" else "未選択")
                           else AgentEdit.describeMany(selectedIndices)
            val viewLabel = currentScale?.let {
                "×" + "%.3f".format(it)
            } ?: "─"
            // Inspector: TEXT の高さを紙面mmへ逆算して JIS 3.5mm との乖離を出す
            val insp = if (r == null || r.texts.isEmpty()) "TEXT なし" else {
                val hs = r.texts.map { it.height }
                val avg = hs.average().toFloat()
                val ds = r.drawingScaleDenominator
                val paper = ds?.let {
                    com.jpaver.trianglelist.scale.TextSizePolicy.modelToPaper(avg, it)
                }
                "TEXT " + r.texts.size + " 件 / 高さ " +
                    "%.2f".format(hs.min().toFloat()) + "〜" + "%.2f".format(hs.max().toFloat()) +
                    " (平均 " + "%.2f".format(avg) + ") / 縮尺 " +
                    (ds?.let { "1:" + it.toInt() } ?: "不明") +
                    (paper?.let { " → 紙面 " + "%.2f".format(it) + "mm" } ?: "")
            }
            Text(
                text = (currentFile?.name ?: "(ファイルなし)") + "  │  図形 " + ents + " 個  │  " +
                    selLabel + "  │  倍率 " + viewLabel + "  │  " + insp,
                style = MaterialTheme.typography.caption
            )
        }
    }
}

