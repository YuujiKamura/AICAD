import org.jetbrains.compose.desktop.application.dsl.TargetFormat

val deliveryRulesDir = file("../../DENSHIAI/src/main/resources/disk1")
val syncDeliveryRules by tasks.registering(Copy::class) {
    val sourceDir = providers.gradleProperty("denshiaiRulesDir").map { file(it) }.orElse(deliveryRulesDir)
    from(sourceDir) { include("delivery-rules.json", "delivery-rule-cases.json") }
    into(layout.buildDirectory.dir("generated/delivery-rules"))
    doFirst {
        val source = sourceDir.get()
        for (name in listOf("delivery-rules.json", "delivery-rule-cases.json"))
            require(source.resolve(name).isFile) { "DENSHIAI rule source missing: ${source.resolve(name)}" }
    }
}

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

dependencies {
    implementation(project(":common"))
    implementation(compose.desktop.currentOs)
    implementation(compose.ui)
    implementation("org.apache.poi:poi-ooxml:5.4.1")
    implementation("org.apache.pdfbox:pdfbox:3.0.2")
    // tfv/SFC → PDF(DrawingPdfExporter): Graphics2D を PDF のベクタ・埋込フォント文字にする。Apache-2.0
    implementation("de.rototor.pdfbox:graphics2d:3.0.5")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")

    // LWJGL (OpenGL viewer)
    val lwjglVersion = "3.3.4"
    val lwjglNatives = "natives-windows"
    implementation("org.lwjgl:lwjgl:$lwjglVersion")
    implementation("org.lwjgl:lwjgl-opengl:$lwjglVersion")
    implementation("org.lwjgl:lwjgl-glfw:$lwjglVersion")
    implementation("org.lwjgl:lwjgl-stb:$lwjglVersion")
    runtimeOnly("org.lwjgl:lwjgl:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-opengl:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-glfw:$lwjglVersion:$lwjglNatives")
    runtimeOnly("org.lwjgl:lwjgl-stb:$lwjglVersion:$lwjglNatives")

    // JavaFX
    val javafxVersion = "21.0.2"
    val javafxPlatform = "win"
    implementation("org.openjfx:javafx-base:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-graphics:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-controls:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-swing:$javafxVersion:$javafxPlatform")

    // テスト依存関係
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

sourceSets.main { resources.srcDir(syncDeliveryRules) }

compose.desktop {
    application {
        mainClass = "MainKt"
        jvmArgs += listOf("-Dcompose.swing.render.on.graphics=true")
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "AICAD"
            packageVersion = "1.0.0"
        }
    }
}

// 開発ループ高速化: viewer の runtime classpath をファイルに落とす
tasks.register("dumpRuntimeClasspath") {
    group = "application"
    description = "AICAD 起動用の classpath を build/viewer-classpath.txt に書き出す"
    val out = layout.buildDirectory.file("viewer-classpath.txt")
    val cp = sourceSets["main"].runtimeClasspath
    inputs.files(cp)
    outputs.file(out)
    doLast {
        val sep = File.pathSeparator
        val joined = cp.joinToString(sep) { it.absolutePath.replace(File.separatorChar, '/') }
        out.get().asFile.writeText("-cp " + "\"" + joined + "\"" + System.lineSeparator())
    }
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

tasks.register<Exec>("buildGhosttySurface") {
    group = "application"
    description = "Builds the Windows D3D11 bridge for --ghostty-pipe"
    val nativeSource = layout.projectDirectory.dir("native")
    val output = layout.buildDirectory.dir("native")
    inputs.files(nativeSource.file("ghostty_surface.cpp"), nativeSource.file("build-ghostty-surface.ps1"))
    outputs.file(output.map { it.file("aicad-ghostty-surface.dll") })
    commandLine(
        "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
        "-File", nativeSource.file("build-ghostty-surface.ps1").asFile,
        "-JavaHome", System.getProperty("java.home"),
        "-OutputDirectory", output.get().asFile
    )
}
