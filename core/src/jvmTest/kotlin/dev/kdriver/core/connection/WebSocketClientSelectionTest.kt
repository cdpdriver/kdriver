package dev.kdriver.core.connection

import dev.kdriver.cdp.CommandMode
import dev.kdriver.core.browser.Browser
import dev.kdriver.core.browser.Config
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Which client a [DefaultConnection] opens its WebSocket with, and that it never closes it.
 */
class WebSocketClientSelectionTest {

    @Test
    fun withoutAClientInTheConfig_connectionsShareTheProcessWideClient_andLeaveItOpen() = runBlocking {
        TestWebSocketServer().use { server ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val connections = List(2) { DefaultConnection(server.url("/devtools/page/$it"), scope) }
                connections.forEach { it.roundTrip() }
                assertEquals(2, server.openSessions)

                connections.forEach { it.close() }

                awaitOpenSessions(server, 0)
                assertSame(defaultWebSocketClient(), defaultWebSocketClient())
                assertTrue(defaultWebSocketClient().isActive, "closing a connection closed the shared client")
                // Still usable by the next connection.
                DefaultConnection(server.url(), scope).apply { roundTrip() }.close()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun aClientInTheConfig_isTheOneUsed_andIsNeverClosed() = runBlocking {
        TestWebSocketServer().use { server ->
            val client = HttpClient(CIO) {
                install(WebSockets)
                defaultRequest { headers.append("X-Client", "user-supplied") }
            }
            val config = Config(browserExecutablePath = Path("/usr/bin/chromium")).apply { webSocketClient = client }
            val browser = mockk<Browser>(relaxed = true)
            every { browser.config } returns config
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val connection = DefaultConnection(server.url(), scope, owner = browser)
                connection.roundTrip()
                connection.close()

                assertTrue("X-Client: user-supplied" in server.handshakeHeaders.single())
                assertTrue(client.isActive, "kdriver closed a client it was given")
                awaitOpenSessions(server, 0)
            } finally {
                scope.cancel()
                client.close()
            }
        }
    }

    private suspend fun DefaultConnection.roundTrip() {
        withTimeout(10_000) { callCommand("Runtime.evaluate", null, CommandMode.ONE_SHOT) }
    }

    private suspend fun awaitOpenSessions(server: TestWebSocketServer, expected: Int) {
        withTimeout(10_000) { while (server.openSessions != expected) delay(20) }
    }

}
