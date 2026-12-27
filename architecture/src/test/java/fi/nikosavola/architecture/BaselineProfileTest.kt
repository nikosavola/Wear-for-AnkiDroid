package fi.nikosavola.architecture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** A rule for a package that doesn't exist is ignored without a word, and the app starts slower. */
class BaselineProfileTest {
  private val root =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "settings.gradle.kts").exists() }

  @Test
  fun `the startup profiles name the packages of the apps`() {
    for (app in listOf("wear", "phone")) {
      val packages =
        File(root, "$app/src/main/java")
          .walk()
          .filter { it.extension == "kt" }
          .map { file -> file.useLines { it.first { line -> line.startsWith("package ") } } }
          .map { it.removePrefix("package ").replace('.', '/') + "/" }
          .toSet()
      val profiled =
        File(root, "$app/src/main/baseline-prof.txt").readLines().mapNotNull {
          OWN_RULE.find(it)?.groupValues?.get(1)
        }

      val unmatched = profiled.filter { rule -> packages.none { it.startsWith(rule) } }
      assertEquals(app, emptyList<String>(), unmatched)
      val uncovered = packages.filter { name -> profiled.none(name::startsWith) }
      assertEquals(app, emptyList<String>(), uncovered)
    }
  }

  private companion object {
    val OWN_RULE = Regex("^[HSP]*L(fi/nikosavola/[^*]*)")
  }
}
