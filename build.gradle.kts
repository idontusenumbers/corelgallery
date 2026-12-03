plugins {
    application
}

group = "gallery"
version = "2.0"

repositories {
    mavenCentral()
}

dependencies {
    // ONNX Runtime (MIT): runs the CLIP model for visual keywords; the jar carries its native libraries
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
}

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
        attributes("Main-Class" to "gallery.Main")
    }
    // one runnable jar: the dependencies go inside it
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "**/*.dSYM/**")
}
