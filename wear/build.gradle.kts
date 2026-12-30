import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  // No kotlin.android plugin: AGP 9 built-in Kotlin, with the version pinned in the root
  // buildscript classpath.
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.ksp)
}

val mockAgent: Configuration by configurations.creating { isTransitive = false }

android {
  namespace = "fi.nikosavola.wearforankidroid.wear"
  // Compose 1.13 needs the 37.1+ minor SDK.
  compileSdk { version = release(37) { minorApiLevel = 2 } }
  // Match the NDK that cargo-ndk uses (ndk.dir) so AGP can strip the bundled .so and doesn't warn.
  ndkVersion = "30.0.16248370"

  defaultConfig {
    applicationId = "fi.nikosavola.wearforankidroid"
    minSdk = 30
    targetSdk = 37
    // Play requires distinct versionCodes per form factor within one listing (same applicationId
    // as phone/build.gradle.kts). Scheme: versionCode = release * 10 + formFactor (0 = phone, 1 =
    // wear), so bumping "release" together on both sides keeps them numerically ordered and never
    // collides. Release 9 gives phone 90, wear 91.
    versionCode = 91
    versionName = "1.2.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    // The ABIs generateBindings builds. Dependencies bring more, which would install and then
    // crash without the core.
    ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
  }

  signingConfigs {
    // Present only where an upload key has been set up, so a clone with no key (CI, contributors)
    // still builds and stays unsigned.
    val keyProperties = rootProject.file("keystore.properties")
    if (keyProperties.exists()) {
      create("upload") {
        val key = Properties()
        keyProperties.inputStream().use { key.load(it) }
        storeFile = rootProject.file(requireNotNull(key.getProperty("storeFile")))
        storePassword = key.getProperty("storePassword")
        keyAlias = key.getProperty("keyAlias")
        keyPassword = key.getProperty("keyPassword")
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Same upload key as the phone module; Play requires one certificate per listing.
      signingConfigs.findByName("upload")?.let { signingConfig = it }
    }
    // Release code (R8, no debuggable) signed with the debug key, for frame timing and baseline
    // profiles. Debug Compose is too slow to profile meaningfully.
    create("benchmark") {
      initWith(getByName("release"))
      signingConfig = signingConfigs.getByName("debug")
      matchingFallbacks += "release"
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_27
    targetCompatibility = JavaVersion.VERSION_27
  }
  buildFeatures { compose = true }
  // The engine package brings AnkiDroid's web pages. Its licence lists stay.
  androidResources { ignoreAssetsPatterns += listOf("!sveltekit", "!js", "!css") }
  // ../bindings is generated UniFFI Kotlin. AGP 9 built-in Kotlin compiles only the kotlin source
  // set, so java.srcDirs would be ignored.
  sourceSets {
    getByName("main") { kotlin.directories.add("../bindings") }
    getByName("test") { kotlin.directories.addAll(listOf("../ui-testing", "../sync-testing")) }
  }

  testOptions {
    unitTests {
      // Robolectric needs the merged Android resources; Compose-under-Robolectric needs them too.
      isIncludeAndroidResources = true
      all {
        // Point JNA at the host-built libwearos_core.so so the Rust core is callable from JVM
        // tests.
        it.systemProperty("jna.library.path", rootProject.file("core/target/debug").absolutePath)
        // Build the host .so before running tests that call into the core.
        it.dependsOn(":compileRustHost")
        // MockK would attach its agent to the running process, which fails now and then.
        val agent: FileCollection = mockAgent
        it.jvmArgumentProviders.add { agent.map { jar -> "-javaagent:$jar" } }
        // The app loads Anki's engine by name, as on the watch.
        it.systemProperty("java.library.path", hostEngine.get().destinationDir.absolutePath)
        it.dependsOn(hostEngine)
        // The tests with a sync server skip themselves without this Python.
        it.inputs.property("ankiPython", providers.environmentVariable("ANKI_PYTHON").orElse(""))
        it.inputs.file(rootProject.file("scripts/anki-sync-client.py"))
      }
    }
  }
}

// No watch has an x86 processor. Anki's engine alone takes 26 MB for it.
androidComponents {
  onVariants(selector().withBuildType("release")) {
    it.packaging.jniLibs.excludes.add("lib/x86_64/**")
  }
}

kotlin { jvmToolchain(27) }

// Anki's engine for this computer, from the jar that carries it for every system.
val hostEngineJar = configurations.detachedConfiguration(libs.anki.backend.testing.get())

hostEngineJar.isTransitive = false

val hostEngine =
  tasks.register<Sync>("extractHostEngine") {
    from(hostEngineJar.elements.map { zipTree(it.single()) }) {
      include(System.mapLibraryName("rsdroid"))
    }
    into(layout.buildDirectory.dir("host-engine"))
  }

// The ../bindings UniFFI Kotlin must exist before Kotlin compiles. Match by task name, because the
// KGP KotlinCompile type is not on the classpath under AGP 9 built-in Kotlin.
tasks
  .matching {
    (it.name.startsWith("compile") || it.name.startsWith("ksp")) && it.name.endsWith("Kotlin")
  }
  .configureEach { dependsOn(":generateKotlinBindings") }

// Only packaging needs the Android libraries, so unit tests and lint skip the NDK builds.
tasks
  .matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
  .configureEach { dependsOn(":compileRustAndroidWear") }

ksp { arg("appfunctions:aggregateAppFunctions", "true") }

dependencies {
  implementation(project(":anki-collection"))
  implementation(libs.kotlin.stdlib)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // The widget libraries bring a newer Compose UI than Wear's own, and foundation has to match it.
  implementation(libs.compose.foundation)
  implementation(libs.wear.compose.material3)
  implementation(libs.wear.compose.foundation)
  implementation(libs.wear.compose.navigation3)
  implementation(libs.navigation3.runtime)
  implementation(libs.navigation3.ui)
  implementation(libs.wear.ongoing)
  implementation(libs.wear.remote.interactions)
  implementation(libs.wear.phone.interactions)
  implementation(libs.androidx.core.splashscreen)
  implementation(libs.wear.tiles)
  implementation(libs.wear.protolayout)
  implementation(libs.wear.protolayout.core)
  implementation(libs.wear.watchface.complications.data.source)
  implementation(libs.glance.wear)
  implementation(libs.glance.wear.core)
  implementation(libs.remote.creation.compose)
  implementation(libs.remote.core)
  implementation(libs.wear.compose.remote.material3)
  // Pulls ui-tooling (and its exported PreviewActivity), so keep it out of release builds.
  debugImplementation(libs.glance.wear.tooling.preview)
  testImplementation(libs.glance.wear.tooling.preview)

  implementation(libs.play.services.wearable)
  implementation(libs.androidx.work.runtime)
  implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.play.services)
  implementation(libs.androidx.appfunctions)
  ksp(libs.androidx.appfunctions.compiler)

  testImplementation(libs.anki.backend)
  testImplementation(libs.anki.backend.testing)
  testImplementation(libs.junit)
  testImplementation(libs.robolectric)
  testImplementation(libs.mockk)
  mockAgent(libs.byte.buddy.agent)
  testImplementation(libs.androidx.test.core)
  testImplementation(libs.androidx.test.ext.junit)
  testImplementation(libs.androidx.work.testing)
  testImplementation(libs.wear.tiles.testing)
  // Plain desktop JNA jar so uniffi's Native.load works under the host test JVM.
  testImplementation(libs.jna.jvm)
  // Compose UI testing (runs under Robolectric).
  testImplementation(libs.compose.ui.test.junit4)
  debugImplementation(libs.compose.ui.test.manifest)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
}
