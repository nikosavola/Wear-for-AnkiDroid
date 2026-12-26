package fi.nikosavola.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.ext.list.withNameEndingWith
import com.lemonappdev.konsist.api.verify.assertFalse
import com.lemonappdev.konsist.api.verify.assertTrue
import org.junit.Test

class ArchitectureTest {
  private val production = Konsist.scopeFromProduction()

  @Test
  fun `the provider library does not depend on the apps or on Compose`() {
    production.files
      .filter { it.path.contains("/ankidroid-provider/") }
      .assertFalse(testName = "provider imports") { file ->
        file.hasImport { it.name.startsWith("fi.nikosavola.wearforankidroid") } ||
          file.hasImport { it.name.startsWith("androidx.") }
      }
  }

  @Test
  fun `the phone app does not depend on the watch app`() {
    production.files
      .filter { it.path.contains("/phone/src/main/") }
      .assertFalse(testName = "phone imports wear") { file ->
        file.hasImport { it.name.startsWith("fi.nikosavola.wearforankidroid.wear") }
      }
  }

  @Test
  fun `the watch app does not depend on the phone app`() {
    production.files
      .filter { it.path.contains("/wear/src/main/") }
      .assertFalse(testName = "wear imports phone") { file ->
        file.hasImport { it.name.startsWith("fi.nikosavola.wearforankidroid.phone") }
      }
  }

  @Test
  fun `classes that extend a Service end in Service`() {
    production
      .classes()
      .filter { clazz -> clazz.parents().any { it.name.endsWith("Service") } }
      .assertTrue(testName = "service names") { it.name.endsWith("Service") }
  }

  @Test
  fun `view models end in ViewModel and extend AndroidViewModel`() {
    production.classes().withNameEndingWith("ViewModel").assertTrue(
      testName = "view model parent",
    ) { clazz ->
      clazz.hasParent { it.name == "AndroidViewModel" }
    }
  }

  @Test
  fun `test classes end in Test`() {
    Konsist.scopeFromTest()
      .classes()
      // These prepare a device for a script, through the instrumentation runner.
      .filterNot { it.name in listOf("DemoDeckSeeder", "SyncServerSignIn") }
      .filter { clazz -> clazz.functions().any { fn -> fn.hasAnnotationWithName("Test") } }
      .assertTrue(testName = "test class names") { it.name.endsWith("Test") }
  }
}
