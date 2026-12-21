package com.bnyro.clock

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ManifestComponentsTest {
    @Test
    fun everyManifestComponentResolvesToAClass() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).first { it.exists() }.readText()
        val names = Regex("""android:name="\.([A-Za-z0-9_.]+)"""")
            .findAll(manifest).map { it.groupValues[1] }.toSet()
        assertTrue(names.isNotEmpty())
        val srcRoot = listOf(File("src/main/java"), File("app/src/main/java"))
            .first { it.exists() }
        val sources = srcRoot.walkTopDown()
            .filter { it.extension in setOf("kt", "java") }
            .joinToString("\n") { it.readText() }
        for (name in names) {
            val simple = name.substringAfterLast('.')
            val pkg = "com.bnyro.clock" +
                name.substringBeforeLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            val declared = Regex("""(?m)^package ${Regex.escape(pkg)}\s*$""")
                .containsMatchIn(sources) &&
                Regex("""\b(class|object)\s+$simple\b""").containsMatchIn(sources)
            assertTrue("Manifest component .$name has no class", declared)
        }
    }
}
