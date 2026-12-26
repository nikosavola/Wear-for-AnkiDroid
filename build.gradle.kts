import org.gradle.internal.os.OperatingSystem

// AGP 9 built-in Kotlin would otherwise pull its bundled Kotlin (2.3.10 for AGP 9.2). Force our
// Kotlin (2.4.10) onto the buildscript classpath so built-in Kotlin compiles with it and stays
// aligned with the compose-compiler plugin, which must match the Kotlin version exactly.
buildscript {
    // A literal, because the version-catalog accessor isn't available this early in buildscript{}
    // evaluation. Keep in sync with `kotlin` in gradle/libs.versions.toml.
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.10")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    // No kotlin.android plugin: AGP 9 provides built-in Kotlin, and applying it errors on a
    // duplicate `kotlin` extension. The version is pinned through the buildscript classpath above.
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.ktfmt) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ksp) apply false
}

subprojects {
    apply(plugin = "com.ncorti.ktfmt.gradle")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    // detekt 2.0 (dev.detekt) is the first line compatible with Gradle 9, and it is a pre-release.
    apply(plugin = "dev.detekt")

    configure<dev.detekt.gradle.extensions.DetektExtension> {
        buildUponDefaultConfig = true
        // Enable detekt's off-by-default rules too, like clippy pedantic and nursery.
        // config/detekt/detekt.yml turns off only the ones that conflict with our conventions.
        allRules = true
        parallel = true
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    }

    dependencies {
        add("detektPlugins", rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("compose-rules-detekt").get())
    }

    tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
        exclude("**/bindings/**")
        exclude("**/jniLibs/**")
        exclude("**/uniffi/**")
        exclude("**/wearos_core.kt")
    }

    configure<com.ncorti.ktfmt.gradle.KtfmtExtension> {
        googleStyle()
    }

    configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        filter {
            exclude("**/bindings/**")
            exclude("**/jniLibs/**")
            exclude("**/uniffi/**")
            exclude("**/wearos_core.kt")
        }
    }

    tasks.withType<com.ncorti.ktfmt.gradle.tasks.KtfmtFormatTask>().configureEach {
        exclude("**/bindings/**")
        exclude("**/jniLibs/**")
        exclude("**/uniffi/**")
        exclude("**/wearos_core.kt")
    }

    tasks.withType<com.ncorti.ktfmt.gradle.tasks.KtfmtCheckTask>().configureEach {
        exclude("**/bindings/**")
        exclude("**/jniLibs/**")
        exclude("**/uniffi/**")
        exclude("**/wearos_core.kt")
    }
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
    delete(file("bindings"))
}

// Shared library extension on the host system
val libExtension = when {
    OperatingSystem.current().isMacOsX -> "dylib"
    OperatingSystem.current().isWindows -> "dll"
    else -> "so"
}
val libPrefix = if (OperatingSystem.current().isWindows) "" else "lib"
val hostLibName = "${libPrefix}wearos_core.${libExtension}"

tasks.register<Exec>("compileRustHost") {
    group = "rust"
    description = "Compile Rust core library for host system"
    workingDir = file("core")
    environment("RUSTFLAGS", "") // Clear target-cpu=native from host
    commandLine("cargo", "build")
}

tasks.register<Exec>("compileRustAndroidWear") {
    group = "rust"
    description = "Compile Rust core library for Wear targets using cargo-ndk"
    workingDir = file("core")
    environment("RUSTFLAGS", "") // Isolate Android builds from host target-cpu flags
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-t", "armeabi-v7a",
        "-t", "x86_64",
        "-o", "${projectDir}/wear/src/main/jniLibs",
        "build", "--release"
    )
}

tasks.register<Exec>("compileRustAndroidPhone") {
    group = "rust"
    description = "Compile Rust core library for Phone targets using cargo-ndk"
    workingDir = file("core")
    environment("RUSTFLAGS", "") // Isolate Android builds from host target-cpu flags
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-t", "armeabi-v7a",
        "-t", "x86_64",
        "-o", "${projectDir}/phone/src/main/jniLibs",
        "build", "--release"
    )
}

tasks.register("generateBindings") {
    group = "rust"
    description = "Compile the Rust core for every target and generate the Kotlin bindings"
    dependsOn("generateKotlinBindings", "compileRustAndroidWear", "compileRustAndroidPhone")
}

tasks.register<Exec>("generateKotlinBindings") {
    group = "rust"
    description = "Generate Kotlin bindings from the host build using uniffi-bindgen"
    dependsOn("compileRustHost")
    workingDir = file("core")
    environment("RUSTFLAGS", "")
    commandLine(
        "cargo", "run", "--bin", "uniffi-bindgen", "generate",
        "--library", "target/debug/$hostLibName",
        "--language", "kotlin",
        "--out-dir", "../bindings"
    )
}

tasks.register<Exec>("rustFmt") {
    group = "formatting"
    description = "Auto-format Rust core code using cargo fmt"
    workingDir = file("core")
    commandLine("cargo", "fmt", "--all")
}

tasks.register<Exec>("rustLint") {
    group = "verification"
    description = "Lint Rust core code using cargo clippy"
    workingDir = file("core")
    commandLine("cargo", "clippy", "--all-targets", "--", "-D", "warnings")
}

tasks.register("formatAll") {
    group = "formatting"
    description = "Auto-format both Kotlin and Rust codebases"
    dependsOn(":phone:ktfmtFormat", ":wear:ktfmtFormat", ":ankidroid-provider:ktfmtFormat", ":anki-collection:ktfmtFormat", ":architecture:ktfmtFormat", "rustFmt")
}

tasks.register("lintAll") {
    group = "verification"
    description = "Run linter checks on both Kotlin and Rust codebases"
    dependsOn(
        ":phone:ktfmtCheck",
        ":wear:ktfmtCheck",
        ":ankidroid-provider:ktfmtCheck",
        ":anki-collection:ktfmtCheck",
        ":architecture:ktfmtCheck",
        ":phone:ktlintCheck",
        ":wear:ktlintCheck",
        ":ankidroid-provider:ktlintCheck",
        ":anki-collection:ktlintCheck",
        ":architecture:ktlintCheck",
        ":phone:detekt",
        ":wear:detekt",
        ":ankidroid-provider:detekt",
        ":anki-collection:detekt",
        ":architecture:detekt",
        "rustLint"
    )
}
