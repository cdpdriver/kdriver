package dev.kdriver.core.browser

import dev.kdriver.core.tab.evaluate
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserOutputTest {

    @Test
    fun aBrowserThatWritesALotToItsOutputKeepsAnswering() = runBlocking {
        val browser = createBrowser(
            this,
            Config(
                headless = true,
                sandbox = false,
                // Verbose logging: the browser writes far more than a pipe holds within seconds.
                browserArgs = listOf("--enable-logging=stderr", "--v=1"),
                commandTimeout = 10_000,
            )
        )
        try {
            val tab = browser.mainTab ?: error("Main tab is not available")
            repeat(20) { i ->
                assertEquals(i, tab.evaluate<Int>("$i"))
                tab.get("about:blank#$i")
            }
        } finally {
            browser.stop()
        }
    }
}
