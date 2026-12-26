plugins { alias(libs.plugins.android.library) }

android {
  namespace = "fi.nikosavola.wearforankidroid.collection"
  compileSdk { version = release(37) { minorApiLevel = 2 } }

  defaultConfig {
    minSdk = 30
    consumerProguardFiles("consumer-rules.pro")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_27
    targetCompatibility = JavaVersion.VERSION_27
  }

  sourceSets { getByName("test") { kotlin.directories.add("../sync-testing") } }

  testOptions { unitTests { isIncludeAndroidResources = true } }
}

kotlin { jvmToolchain(27) }

dependencies {
  implementation(libs.anki.backend)

  testImplementation(libs.anki.backend.testing)
  testImplementation(libs.junit)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.test.core)
}
