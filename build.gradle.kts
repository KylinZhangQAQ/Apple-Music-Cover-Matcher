import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.20"
    kotlin("plugin.serialization") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
    id("org.jetbrains.compose") version "1.13.0"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "com.applemusic.covermatcher"
version = "1.0.3"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev25") {
        isTransitive = false
    }
    compileOnly("org.pf4j:pf4j:3.12.0")

    // Host provides Compose Desktop and Skiko at runtime; keep compileOnly to avoid PF4J classloader split.
    compileOnly("org.jetbrains.compose.desktop:desktop:1.13.0")

    // Salt UI & runtime persistence / JSON libraries packaged into .spmod lib/
    implementation("io.github.moriafly:salt-ui:3.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")

    // Test dependencies: full runtime access to Workshop API, Compose Desktop/Skiko, and JUnit 4
    testImplementation(kotlin("stdlib"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev25") {
        isTransitive = false
    }
    testImplementation("org.pf4j:pf4j:3.12.0")
    testImplementation(compose.desktop.currentOs)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
}

// Shared runtimes belong to SPW host; never duplicate them inside plugin lib/.
configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin")
    exclude(group = "org.jetbrains.skiko")
    exclude(group = "net.java.dev.jna")
    exclude(group = "androidx.lifecycle")
    exclude(group = "org.jetbrains.androidx.lifecycle")
    exclude(group = "androidx.savedstate")
    exclude(group = "org.jetbrains.androidx.savedstate")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    listOf("animation", "foundation", "material", "material3", "runtime", "ui", "desktop", "components")
        .forEach { exclude(group = "org.jetbrains.compose.$it") }
    listOf("animation", "foundation", "material", "material3", "runtime", "ui")
        .forEach { exclude(group = "androidx.compose.$it") }
}

tasks.jar {
    exclude("native/compose/**")
}

spmod {
    PluginClass = "com.applemusic.covermatcher.integration.AppleMusicCoverPlugin"
    PluginId = "com.applemusic.covermatcher"
    PluginName = "Apple Music Cover Matcher"
    PluginProvider = "AppleMusicCoverMatcher"
    PluginVersion = project.version.toString()
    PluginDescription = "Apple Music 高清封面匹配与管理插件"
    PluginOpenSourceUrl = "https://github.com/KylinZhangQAQ/apple-music-cover-matcher"
    PluginHasConfig = true
    PluginPermissions = listOf(
        PluginPermission.LIBRARY_READ,
        PluginPermission.CLASS_TRANSFORM,
        PluginPermission.KEY_BINDINGS
    )
}

tasks.named<Zip>("plugin") {
    archiveFileName.set("apple-music-cover-matcher-${project.version}.spmod")
    duplicatesStrategy = org.gradle.api.file.DuplicatesStrategy.EXCLUDE
    exclude("**/kotlin-stdlib-*.jar", "**/annotations-*.jar")
}

tasks.test {
    useJUnit()
    val testSkikoDir = layout.buildDirectory.dir("skiko-test-data").get().asFile
    val testUserHome = layout.buildDirectory.dir("test-user-home").get().asFile
    doFirst {
        testSkikoDir.mkdirs()
        testUserHome.mkdirs()
    }
    jvmArgs(
        "-Xmx1g",
        "-Dfile.encoding=UTF-8",
        "-Djava.awt.headless=true",
        "-Dskiko.data.path=${testSkikoDir.absolutePath}",
        "-Duser.home=${testUserHome.absolutePath}",
        "-DrealAppleApiVerify=${System.getProperty("realAppleApiVerify") ?: "false"}",
    )
    testLogging {
        showStandardStreams = true
        events("passed", "skipped", "failed")
    }
}
