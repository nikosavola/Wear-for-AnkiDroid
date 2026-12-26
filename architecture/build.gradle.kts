plugins { alias(libs.plugins.android.library) }

// Source-level architecture rules checked with Konsist. The module holds only tests.
android {
  namespace = "fi.nikosavola.architecture"
  compileSdk { version = release(37) { minorApiLevel = 2 } }

  defaultConfig { minSdk = 26 }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_27
    targetCompatibility = JavaVersion.VERSION_27
  }
}

kotlin { jvmToolchain(27) }

dependencies {
  testImplementation(libs.junit)
  testImplementation(libs.konsist)
}
