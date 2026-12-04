package dev.kdriver.core.browser

import dev.kdriver.core.exceptions.ConnectionClosedException
import dev.kdriver.core.tab.evaluate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Attaching to an already running browser through a reverse proxy, then detaching from it, against a
 * real browser. The proxy ([PrefixProxy]) serves the browser under a path prefix and requires an
 * authentication header, like a typical reverse proxy in front of a remote browser.
 */
class RemoteBrowserTest {

    private val prefix = "/remote/browser"
    private val auth = "Authorization" to "Bearer secret"

    private suspend fun httpStatus(url: String, headers: Map<String, String> = emptyMap()): Int =
        withContext(Dispatchers.IO) {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }

    @Test
    fun attachThroughPrefixedProxy_thenDetach_leavesTheBrowserRunning() = runBlocking {
        // The browser something else owns: launched here, but only ever reached through the proxy.
        val owner = createBrowser(this, headless = true, sandbox = false)
        val proxy = PrefixProxy("127.0.0.1", owner.config.port!!, prefix, auth, this).also { it.start() }
        val proxyUrl = "http://127.0.0.1:${proxy.port}$prefix"

        try {
            val attached = createBrowser(this) {
                browserUrl = proxyUrl
                connectionHeaders = mapOf(auth)
            }

            // Attached to the existing browser rather than launching one, through the proxy only.
            assertEquals(null, attached.pid, "attaching must not launch a browser")
            assertTrue(
                attached.websocketUrl.startsWith("ws://127.0.0.1:${proxy.port}$prefix/devtools/browser/"),
                "the advertised debugger URL must be moved onto the browser URL, was ${attached.websocketUrl}",
            )
            val tab = assertNotNull(attached.mainTab, "the existing page must be discovered")
            assertEquals(2, tab.evaluate<Int>("1 + 1"))
            assertTrue(
                proxy.webSocketPaths.any { it.startsWith("$prefix/devtools/browser/") } &&
                    proxy.webSocketPaths.any { it.startsWith("$prefix/devtools/page/") },
                "browser and page connections must go through the proxy, saw ${proxy.webSocketPaths}",
            )
            assertEquals(emptyList(), proxy.refusedPaths, "every request must carry the prefix and the header")

            attached.detach()

            // The browser is still there and still answers, directly and through the proxy.
            assertEquals(200, httpStatus("http://127.0.0.1:${owner.config.port}/json/version"))
            assertEquals(200, httpStatus("$proxyUrl/json/version", mapOf(auth)))
            assertTrue(owner.testConnection())
            assertEquals(4, assertNotNull(owner.mainTab).evaluate<Int>("2 + 2"))
        } finally {
            proxy.stop()
            owner.stop()
        }
    }

    @Test
    fun attachThroughResolvedAddress_followsTheAddressWhenItChanges() = runBlocking {
        val owner = createBrowser(this, headless = true, sandbox = false)
        val first = PrefixProxy("127.0.0.1", owner.config.port!!, "/first", auth, this).also { it.start() }
        val second = PrefixProxy("127.0.0.1", owner.config.port!!, "/second", auth, this).also { it.start() }
        val current = AtomicReference("http://127.0.0.1:${first.port}/first")

        try {
            val attached = createBrowser(this) {
                browserUrlResolver = { current.get() }
                connectionHeaders = mapOf(auth)
            }
            assertEquals(null, attached.pid, "attaching must not launch a browser")
            val tab = assertNotNull(attached.mainTab, "the existing page must be discovered")
            assertEquals(2, tab.evaluate<Int>("1 + 1"))

            // The relay moves: the old address goes away with every connection through it.
            current.set("http://127.0.0.1:${second.port}/second")
            first.stop()

            // A command in flight when its connection drops is never resent, so the first one may fail.
            val result = retryOnClosedConnection { tab.evaluate<Int>("2 + 3") }
            assertEquals(5, result)
            retryOnClosedConnection { attached.updateTargets() }
            assertTrue(
                second.webSocketPaths.any { it.startsWith("/second/devtools/page/") } &&
                    second.webSocketPaths.any { it.startsWith("/second/devtools/browser/") },
                "the page and browser connections must reconnect through the new address, saw ${second.webSocketPaths}",
            )
            assertEquals(emptyList(), second.refusedPaths)

            attached.detach()
        } finally {
            first.stop()
            second.stop()
            owner.stop()
        }
    }

    private suspend fun <T> retryOnClosedConnection(block: suspend () -> T): T {
        repeat(2) {
            try {
                return block()
            } catch (_: ConnectionClosedException) {
                // The connection noticed the drop; the next attempt opens a new one.
            }
        }
        return block()
    }

}
