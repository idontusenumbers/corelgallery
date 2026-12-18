plugins {
    application
    id("edu.sc.seis.launch4j") version "4.0.0"   // wraps the jar in a Windows .exe; works on any system
}

group = "gallery"
// The version shown to users and compared by the update check. A release build takes it from the tag (the workflow
// passes -PappVersion=v2.2; the v is dropped), so the tag alone decides it; this default is for local and untagged builds.
version = providers.gradleProperty("appVersion").map { it.removePrefix("v") }.getOrElse("2.1")

repositories {
    mavenCentral()
}

dependencies {
    // ONNX Runtime (MIT): runs the CLIP model for visual keywords; the jar carries its native libraries
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
}

// The Neural Engine path for visual keywords runs Apple's MobileCLIP through a small Swift helper
// (src/main/swift), built here on macOS with Apple's swiftc and carried in the jar. Without it (other systems, no
// Xcode tools) the app takes the GPU or CPU path instead. Its models are downloaded at runtime, never bundled.
val swiftHelperOut = layout.buildDirectory.dir("generated/swift")
val canBuildSwift = System.getProperty("os.name").startsWith("Mac") && File("/usr/bin/swiftc").exists()
val mobileClipHelper = tasks.register<Exec>("mobileClipHelper") {
    val source = layout.projectDirectory.file("src/main/swift/mobileclip-helper.swift")
    val binary = swiftHelperOut.get().file("gallery/vision/mobileclip-helper").asFile
    val enabled = canBuildSwift   // locals only: the configuration cache cannot keep script references
    inputs.file(source)
    outputs.file(binary)
    onlyIf { enabled }
    doFirst { binary.parentFile.mkdirs() }
    commandLine("/usr/bin/swiftc", "-O", "-o", binary.path, source.asFile.path)
}
sourceSets.main { resources.srcDir(files(swiftHelperOut).builtBy(mobileClipHelper)) }

java {
    // runs on any JDK 17+
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
}

// Decoding and verification tools (src/tools/java, package gallery.tools): not part of the app jar.
// Run one with: ./gradlew tool -Ptool=RecordCensus --args="20000"
sourceSets {
    create("tools") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }
}

// Tools run headless with most of the machine's memory (they use every processor themselves).
fun JavaExec.toolTask(className: String?, vararg toolArgs: Any) {
    group = "tools"
    classpath = sourceSets["tools"].runtimeClasspath
    if (className != null) mainClass = "gallery.tools.$className"
    jvmArgs("-Djava.awt.headless=true", "-XX:MaxRAMPercentage=75")
    if (toolArgs.isNotEmpty()) args(*toolArgs)
}

tasks.register<JavaExec>("tool") {
    description = "Runs a tool from gallery.tools: -Ptool=<class name> --args=\"...\""
    toolTask(null)
    mainClass = providers.gradleProperty("tool").map { "gallery.tools.$it" }
}

tasks.register<JavaExec>("thumbnailCheckAll") {
    description = "Checks that every CCX file's thumbnail draws exactly what the full decoder draws (all processors)"
    toolTask("ThumbnailCheck", "all")
}

tasks.register<JavaExec>("previewCheckAll") {
    description = "Compares every CCX file's embedded preview with our render and ranks the files that differ most (all processors)"
    toolTask("PreviewCheck", "all")
}

tasks.register<JavaExec>("wiCheckAll") {
    description = "Decodes every .WI photo with the Java decoder and with swi32.dll (emulated) and compares them pixel for pixel"
    toolTask("WiCheck", "all")
}

tasks.register<JavaExec>("regressionRecord") {
    description = "Records checksums of every output (render, thumbnail, SVG, PDF, EPS, WMF) as the regression baseline; -Pfiles=all|N"
    toolTask("RegressionCheck", "record", providers.gradleProperty("files").getOrElse("3000"))
}

tasks.register<JavaExec>("regressionCheck") {
    description = "Compares every output with the regression baseline and lists what changed"
    toolTask("RegressionCheck", "check")
}

tasks.named("build") { dependsOn("toolsClasses") }   // keep the tools compiling

application {
    mainClass = "gallery.Main"
}

tasks.jar {
    archiveFileName = "CorelGallery.jar"
    manifest {
        attributes("Main-Class" to "gallery.Main", "Implementation-Version" to project.version.toString())
    }
    // one runnable jar: the dependencies go inside it
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "**/*.dSYM/**")
}

// ------------------------------------------------------------------ distribution
// ./gradlew dist builds both into build/dist: macos/Corel Gallery.app (jpackage, with its own Java runtime; macOS only)
// and windows/CorelGallery.exe (Launch4j: the jar wrapped in an .exe, using an installed Java 17+). Their icons are made
// from the app's own icon, src/main/resources/gallery/ui/icon.png.

val appName = "Corel Gallery"
val distDir = layout.buildDirectory.dir("dist")
val isMac = System.getProperty("os.name").startsWith("Mac")

/** The Mac .iconset and the Windows .ico, made from icon.png by gallery.tools.AppIcons. */
val iconDir = layout.buildDirectory.dir("tmp/appIcons")
val appIcons = tasks.register<JavaExec>("appIcons") {
    val dir = iconDir
    toolTask("AppIcons", dir.get().dir("CorelGallery.iconset").asFile.path, dir.get().file("CorelGallery.ico").asFile.path)
    group = null
    inputs.files(sourceSets.main.get().resources)
    outputs.dir(dir)
    doFirst { dir.get().asFile.deleteRecursively() }
}
val macIcon = tasks.register<Exec>("macIcon") {
    dependsOn(appIcons)
    val dir = iconDir.map { it.dir("CorelGallery.iconset") }
    val icns = layout.buildDirectory.file("tmp/macIcon/CorelGallery.icns")
    val enabled = isMac
    inputs.dir(dir)
    outputs.file(icns)
    onlyIf("iconutil is part of macOS") { enabled }
    commandLine("iconutil", "-c", "icns", "-o", icns.get().asFile.path, dir.get().asFile.path)
}

/** Just the app jar (it carries its dependencies), as jpackage's input folder. */
val macAppInput = tasks.register<Sync>("macAppInput") {
    from(tasks.jar)
    into(layout.buildDirectory.dir("tmp/macAppInput"))
}

val macApp = tasks.register<Exec>("macApp") {
    group = "distribution"
    description = "Builds build/dist/macos/$appName.app with its own Java runtime (macOS only)"
    dependsOn(macIcon, macAppInput)
    val input = layout.buildDirectory.dir("tmp/macAppInput")
    val icns = layout.buildDirectory.file("tmp/macIcon/CorelGallery.icns")
    val dest = distDir.get().dir("macos").asFile
    val jpackage = File(System.getProperty("java.home"), "bin/jpackage").path
    val enabled = isMac
    inputs.dir(input)
    inputs.file(icns)
    outputs.dir(dest)
    onlyIf("the Mac app is built on macOS") { enabled }
    doFirst { dest.deleteRecursively() }
    commandLine(
        jpackage, "--type", "app-image", "--dest", dest.path,
        "--name", appName, "--app-version", project.version.toString(), "--icon", icns.get().asFile.path,
        "--input", input.get().asFile.path, "--main-jar", "CorelGallery.jar", "--main-class", "gallery.Main",
        "--mac-package-identifier", "gallery.CorelGallery",
        // the modules the app uses (jdeps --print-module-deps), keeping the runtime small
        "--add-modules", "java.base,java.desktop,java.logging,java.prefs",
    )
}

launch4j {
    outputDir = "dist/windows"   // relative to build
    outfile = "CorelGallery.exe"
    mainClassName = "gallery.Main"
    icon = iconDir.get().file("CorelGallery.ico").asFile.path   // made by appIcons
    headerType = "gui"
    jarFiles = files(tasks.jar)
    copyConfigurable = emptyList<Any>()   // the jar already holds its dependencies
    classpath = emptySet()
    jreMinVersion = "17"
    jvmOptions = setOf("-Dlaunch4j.exefile=\"%EXEFILE%\"")   // tells the update check which .exe to replace
    downloadUrl = "https://adoptium.net/temurin/releases/?version=21"
    productName = appName
    fileDescription = appName
    internalName = "CorelGallery"
    copyright = "Copyright (c) 2026 Charlie Hayes (MIT License)"
    version = project.version.toString()
    textVersion = project.version.toString()
}

val windowsExe = tasks.register("windowsExe") {
    group = "distribution"
    description = "Builds build/dist/windows/CorelGallery.exe (needs Java 17+ installed on the Windows machine)"
    dependsOn(tasks.named("createExe"))
}
tasks.named("createExe") { dependsOn(appIcons) }

tasks.register("dist") {
    group = "distribution"
    description = "Builds the Mac app and the Windows .exe into build/dist"
    dependsOn(macApp, windowsExe)
}
