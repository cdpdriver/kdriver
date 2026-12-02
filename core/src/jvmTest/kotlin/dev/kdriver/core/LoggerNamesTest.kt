package dev.kdriver.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Logger names are what users target in their logging configuration (for example
 * `<logger name="dev.kdriver" level="WARN"/>` in logback), so each one must be the fully qualified
 * name of the class that owns it.
 */
class LoggerNamesTest {

    private val loggerRegex = Regex("""KtorSimpleLogger\("([^"]*)"\)""")
    private val packageRegex = Regex("""^package\s+(\S+)""", RegexOption.MULTILINE)

    @Test
    fun loggersAreNamedAfterTheirQualifiedClassName() {
        val sources = File("src/commonMain/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        var found = 0
        for (file in sources) {
            val text = file.readText()
            val names = loggerRegex.findAll(text).map { it.groupValues[1] }.toList()
            if (names.isEmpty()) continue
            val pkg = packageRegex.find(text)!!.groupValues[1]
            for (name in names) {
                found++
                assertTrue(name.startsWith("dev.kdriver."), "Logger \"$name\" in ${file.name} is not under dev.kdriver")
                assertEquals(pkg, name.substringBeforeLast('.'), "Logger \"$name\" does not match the package of ${file.name}")
                assertTrue(
                    Regex("""\b(class|object)\s+${name.substringAfterLast('.')}\b""").containsMatchIn(text),
                    "Logger \"$name\" does not match a class declared in ${file.name}",
                )
            }
        }
        assertTrue(found > 0, "No logger found, the test is looking at the wrong directory")
    }
}
