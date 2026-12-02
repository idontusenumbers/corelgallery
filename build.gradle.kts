plugins {
    application
}

group = "gallery"
version = "2.0"

java {
    // no dependencies; runs on any JDK 17+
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

tasks.register<JavaExec>("tool") {
    group = "tools"
    description = "Runs a tool from gallery.tools: -Ptool=<class name> --args=\"...\""
    classpath = sourceSets["tools"].runtimeClasspath
    mainClass = providers.gradleProperty("tool").map { "gallery.tools.$it" }
    jvmArgs("-Djava.awt.headless=true", "-Xmx2g")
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
}
