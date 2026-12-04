package dev.kdriver.core.connection

import dev.kdriver.cdp.CommandMode
import dev.kdriver.core.browser.Browser
import dev.kdriver.core.browser.Config
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * [Config.browserUrlResolver] is asked for the browser's address before every WebSocket connection a
 * [DefaultConnection] opens — the first one and each one replacing a transport that went away — and the
 * connection moves to what it returns. Without it, every connection reuses the URL it was created with.
 */
class BrowserUrlResolverTest {

    /**
     * Opens a fresh [AnsweringTransport] for each session which, like the default transport, asks
     * [resolveWebSocketUrl] for its URL when it connects; records each URL.
     */
    private class RecordingConnection(
        websocketUrl: String,
        scope: CoroutineScope,
        owner: Browser?,
    ) : DefaultConnection(websocketUrl, scope, owner = owner) {
        val openedUrls = mutableListOf<String>()
        val transports = mutableListOf<AnsweringTransport>()

        override fun createTransport(): WebSocketTransport =
            AnsweringTransport(onConnect = { openedUrls += resolveWebSocketUrl() }).also { transports += it }

        suspend fun command() = callCommand("Runtime.enable", null, CommandMode.ONE_SHOT)
    }

    private fun owner(resolver: (suspend () -> String)?): Browser {
        val config = Config(browserExecutablePath = Path("/fake/chrome"))
        config.browserUrlResolver = resolver
        return mockk<Browser>(relaxed = true).also { every { it.config } returns config }
    }

    @Test
    fun resolverIsAskedBeforeEveryConnection_andTheConnectionMovesToWhatItReturns() =
        runTest(UnconfinedTestDispatcher()) {
            val addresses = ArrayDeque(listOf("http://first.example.com:9222", "https://second.example.com/team/one/"))
            var asked = 0
            val connection = RecordingConnection(
                "ws://127.0.0.1:9222/devtools/page/t1",
                backgroundScope,
                owner {
                    asked++
                    addresses.removeFirst()
                },
            )

            connection.command()
            connection.command()
            assertEquals(1, asked, "a healthy connection must not ask again")

            connection.transports.last().drop()
            connection.command()

            assertEquals(2, asked)
            assertEquals(
                listOf(
                    "ws://first.example.com:9222/devtools/page/t1",
                    "wss://second.example.com/team/one/devtools/page/t1",
                ),
                connection.openedUrls,
            )
        }

    @Test
    fun movingToAnotherAddress_dropsThePathPrefixOfThePreviousOne() = runTest(UnconfinedTestDispatcher()) {
        val connection = RecordingConnection(
            "wss://old.example.com/team/one/devtools/browser/abc",
            backgroundScope,
            owner { "https://new.example.com/team/two" },
        )

        connection.command()

        assertEquals(listOf("wss://new.example.com/team/two/devtools/browser/abc"), connection.openedUrls)
    }

    @Test
    fun withoutResolver_everyConnectionReusesTheUrlItWasCreatedWith() = runTest(UnconfinedTestDispatcher()) {
        val url = "ws://127.0.0.1:9222/devtools/page/t1"
        val connection = RecordingConnection(url, backgroundScope, owner(null))

        connection.command()
        connection.transports.last().drop()
        connection.command()

        assertEquals(listOf(url, url), connection.openedUrls)
    }

    @Test
    fun withoutOwner_everyConnectionReusesTheUrlItWasCreatedWith() = runTest(UnconfinedTestDispatcher()) {
        val url = "ws://127.0.0.1:9222/devtools/page/t1"
        val connection = RecordingConnection(url, backgroundScope, owner = null)

        connection.command()
        connection.transports.last().drop()
        connection.command()

        assertEquals(listOf(url, url), connection.openedUrls)
    }

    @Test
    fun resolverFailure_failsTheCommand_andIsAskedAgainOnTheNextOne() = runTest(UnconfinedTestDispatcher()) {
        val failure = IllegalStateException("relay unreachable")
        var asked = 0
        val connection = RecordingConnection(
            "ws://127.0.0.1:9222/devtools/page/t1",
            backgroundScope,
            owner {
                asked++
                if (asked == 1) throw failure
                "http://relay.example.com:8080"
            },
        )

        assertSame(failure, assertFailsWith<IllegalStateException> { connection.command() })
        assertEquals(emptyList(), connection.openedUrls, "nothing is opened without an address")

        connection.command()

        assertEquals(2, asked)
        assertEquals(listOf("ws://relay.example.com:8080/devtools/page/t1"), connection.openedUrls)
    }

    @Test
    fun invalidAddress_failsTheCommandWithIllegalArgumentException() = runTest(UnconfinedTestDispatcher()) {
        val connection = RecordingConnection(
            "ws://127.0.0.1:9222/devtools/page/t1",
            backgroundScope,
            owner { "ftp://relay.example.com" },
        )

        assertFailsWith<IllegalArgumentException> { connection.command() }
        assertEquals(emptyList(), connection.openedUrls)
    }

    @Test
    fun defaultTransport_opensTheResolvedAddress() = runBlocking {
        TestWebSocketServer().use { server ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // Nothing listens on the address the connection was created with: only the resolved one answers.
                val connection = DefaultConnection(
                    "ws://127.0.0.1:1/devtools/page/t1",
                    scope,
                    owner = owner { server.url("").replaceFirst("ws://", "http://") },
                )

                withTimeout(10_000) { connection.callCommand("Runtime.enable", null, CommandMode.ONE_SHOT) }
                connection.close()

                assertEquals(1, server.handshakesReceived)
            } finally {
                scope.cancel()
            }
        }
    }

}
