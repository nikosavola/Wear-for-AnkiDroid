plugins { alias(libs.plugins.android.library) }

// Source-level architecture rules checked with Konsist. The module holds only tests.
android {
  namespace = "fi.nikosavola.architecture"
  compileSdk { version = release(37) { minorApiLevel = 2 } }

  defaultConfig { minSdk = 26 }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }
}

kotlin { jvmToolchain(21) }

dependencies {
  testImplementation(libs.junit)
  testImplementation(libs.konsist)
}
