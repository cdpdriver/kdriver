package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertTrue

/**
 * Behaviour of [KtorWebSocketTransport] without a real browser: the handshake, checked against a bare TCP listener
 * that records what the client sends, and the life of sessions and clients, against a [TestWebSocketServer].
 */
class KtorWebSocketTransportTest {

    /** First byte of a TLS record carrying a handshake message (the ClientHello). */
    private val tlsHandshakeRecord = 0x16

    private companion object {
        const val CYCLES = 30
        const val THREAD_SLACK = 8
    }

    @Test
    fun wssUrl_opensTheConnectionWithTls() = runBlocking {
        ServerSocket(0).use { server ->
            val transport = KtorWebSocketTransport("wss://127.0.0.1:${server.localPort}/devtools/browser/abc")
            val firstByte = async(Dispatchers.IO) {
                server.accept().use { it.getInputStream().read() }
            }
            val connecting = launch { runCatching { transport.connect() } }
            try {
                // A plain-text handshake would start with "GET" (0x47); a wss:// URL must start with TLS.
                assertEquals(tlsHandshakeRecord, withTimeout(10_000) { firstByte.await() })
            } finally {
                connecting.cancel()
                withContext(Dispatchers.IO) { runCatching { transport.close() } }
            }
        }
    }

    @Test
    fun connect_sendsTheExtraHeadersAndThePathPrefixInTheHandshake() = runBlocking {
        ServerSocket(0).use { server ->
            val transport = KtorWebSocketTransport(
                "ws://127.0.0.1:${server.localPort}/some/prefix/devtools/browser/abc",
                headers = mapOf("Authorization" to "Bearer secret", "X-Custom" to "value"),
            )
            val requestHead = async(Dispatchers.IO) {
                server.accept().use { readRequestHead(it.getInputStream()) }
            }
            val connecting = launch { runCatching { transport.connect() } }
            try {
                val head = withTimeout(10_000) { requestHead.await() }
                val lines = head.lines()
                assertEquals("GET /some/prefix/devtools/browser/abc HTTP/1.1", lines.first())
                assertTrue("Authorization: Bearer secret" in lines, "missing Authorization header in:\n$head")
                assertTrue("X-Custom: value" in lines, "missing X-Custom header in:\n$head")
            } finally {
                connecting.cancel()
                withContext(Dispatchers.IO) { runCatching { transport.close() } }
            }
        }
    }

    @Test
    fun sharedClient_closingOneTransport_leavesTheOthersAndTheClientOpen() = runBlocking {
        TestWebSocketServer().use { server ->
            val client = webSocketClient()
            val transports = List(3) { KtorWebSocketTransport(server.url(), emptyMap(), client) }
            try {
                transports.forEach { it.connect() }
                assertEquals(3, server.openSessions)

                transports[0].close()

                assertFalse(transports[0].isActive)
                assertTrue(client.isActive, "closing a transport closed the client it shares")
                for (transport in transports.drop(1)) {
                    assertTrue(transport.isActive)
                    assertEquals("""{"id":7,"result":{}}""", transport.roundTrip("""{"id":7,"method":"Page.enable"}"""))
                }
                awaitOpenSessions(server, 2)
                assertEquals(1, server.closeFramesReceived)
            } finally {
                transports.forEach { it.close() }
                client.close()
            }
        }
    }

    @Test
    fun sharedClient_isNotClosedWithTheLastTransport_andCanOpenNewSessions() = runBlocking {
        TestWebSocketServer().use { server ->
            val client = webSocketClient()
            try {
                repeat(3) {
                    val transport = KtorWebSocketTransport(server.url(), emptyMap(), client)
                    transport.connect()
                    transport.close()
                    assertTrue(client.isActive)
                }
                awaitOpenSessions(server, 0)
                assertEquals(3, server.handshakesReceived)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun ownedClient_isClosedWithTheTransport_overManyCycles() = runBlocking {
        TestWebSocketServer().use { server ->
            suspend fun cycle(): HttpClient {
                val transport = KtorWebSocketTransport(server.url())
                transport.connect()
                val client = transport.client
                assertTrue(client.isActive)
                transport.close()
                return client
            }
            repeat(5) { cycle() } // warm-up: thread pools grow to their working size
            val threadsBefore = Thread.activeCount()
            val clients = List(CYCLES) { cycle() }
            // A closed client completes once what runs in it has stopped; one left open never does.
            withTimeout(10_000) { clients.forEach { it.coroutineContext[Job]!!.join() } }
            // Threads that were busy with the last cycles may take a moment to go back to their pool.
            val threadsAfter = withTimeoutOrNull(10_000) {
                while (Thread.activeCount() > threadsBefore + THREAD_SLACK) delay(50)
            }.let { Thread.activeCount() }
            assertTrue(
                threadsAfter <= threadsBefore + THREAD_SLACK,
                "threads grew from $threadsBefore to $threadsAfter over $CYCLES create/close cycles",
            )
            awaitOpenSessions(server, 0)
        }
    }

    @Test
    fun connect_failsClearly_whenTheClientHasNoWebSocketsPlugin() = runBlocking {
        val client = HttpClient(CIO)
        try {
            val transport = KtorWebSocketTransport("ws://127.0.0.1:1/devtools/page/x", emptyMap(), client)
            val error = assertFailsWith<IllegalStateException> { transport.connect() }
            assertTrue("WebSockets" in error.message.orEmpty(), error.message)
        } finally {
            client.close()
        }
    }

    @Test
    fun connect_reportsTheHandshakeFailure() = runBlocking {
        val port = ServerSocket(0).use { it.localPort } // nothing listens there any more
        val client = webSocketClient()
        try {
            val transport = KtorWebSocketTransport("ws://127.0.0.1:$port/devtools/page/x", emptyMap(), client)
            val error = assertFails { withTimeout(10_000) { transport.connect() } }
            assertIsNot<TimeoutCancellationException>(error, "connect() hung instead of failing")
            assertIsNot<CancellationException>(error, "a failed connect() must not look like a cancellation")
            assertFalse(transport.isActive)
            assertTrue(client.isActive)
        } finally {
            client.close()
        }
    }

    @Test
    fun connect_failsPromptly_whenTheClientIsClosed() = runBlocking {
        TestWebSocketServer().use { server ->
            val client = webSocketClient().apply { close() }
            val transport = KtorWebSocketTransport(server.url(), emptyMap(), client)
            val error = assertFails { withTimeout(10_000) { transport.connect() } }
            assertIs<IllegalStateException>(error, "expected a failure, got $error")
            assertFalse(transport.isActive)
        }
    }

    @Test
    fun connect_failsAsAFailure_whenTheClientIsClosedDuringTheHandshake() = runBlocking {
        val gate = CountDownLatch(1)
        TestWebSocketServer(handshakeGate = gate).use { server ->
            val client = webSocketClient()
            val transport = KtorWebSocketTransport(server.url(), emptyMap(), client)
            try {
                val connecting = async { runCatching { transport.connect() } }
                withTimeout(10_000) { while (server.handshakesReceived == 0) delay(10) }

                client.close()
                // Closing a client lets its calls finish: end the one in flight, as closing its engine would.
                client.coroutineContext[Job]!!.cancel()

                val error = withTimeout(10_000) { connecting.await() }.exceptionOrNull()
                assertIs<IllegalStateException>(error, "expected a failure, not a cancellation: $error")
                assertTrue(this.isActive)
            } finally {
                gate.countDown()
            }
        }
    }

    @Test
    fun close_fromACoroutineBeingCancelled_stillClosesTheSessionAndItsClient() = runBlocking {
        TestWebSocketServer().use { server ->
            val transport = KtorWebSocketTransport(server.url())
            transport.connect()
            val closing = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    transport.close()
                }
            }

            closing.cancelAndJoin()

            awaitOpenSessions(server, 0)
            assertEquals(1, server.closeFramesReceived, "the session should be closed, not just dropped")
            withTimeout(10_000) { transport.client.coroutineContext[Job]!!.join() }
        }
    }

    private fun webSocketClient(): HttpClient = HttpClient(CIO) { install(WebSockets) }

    private suspend fun KtorWebSocketTransport.roundTrip(message: String): String = withTimeout(10_000) {
        val reply = async { incoming().first() }
        send(message)
        reply.await()
    }


    private suspend fun awaitOpenSessions(server: TestWebSocketServer, expected: Int) {
        withTimeout(10_000) { while (server.openSessions != expected) delay(20) }
    }

    /** Reads an HTTP request up to (excluding) the blank line that ends its headers. */
    private fun readRequestHead(input: InputStream): String {
        val bytes = StringBuilder()
        while (!bytes.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) break
            bytes.append(b.toChar())
        }
        return bytes.toString().trimEnd().replace("\r\n", "\n")
    }

}
