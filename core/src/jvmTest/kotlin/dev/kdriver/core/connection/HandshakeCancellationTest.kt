package dev.kdriver.core.connection

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A [KtorWebSocketTransport.connect] whose caller is cancelled must not leave a session open behind it: nobody would
 * ever read or close it, and with a client shared by the whole process it would stay open for good.
 */
class HandshakeCancellationTest {

    @Test
    fun connectCancelledDuringTheHandshake_leavesNoSessionOpen() = runBlocking {
        val gate = CountDownLatch(1)
        TestWebSocketServer(handshakeGate = gate).use { server ->
            val transport = KtorWebSocketTransport(server.url())
            try {
                val connecting = launch { transport.connect() }
                withTimeout(10_000) { while (server.handshakesReceived == 0) delay(10) }

                connecting.cancel()
                connecting.join()
                // Let the server answer the handshake that was abandoned.
                gate.countDown()

                assertNoSessionStaysOpen(server)
            } finally {
                gate.countDown()
                transport.close()
            }
        }
    }

    @Test
    fun connectCancelledOnceTheHandshakeIsAnswered_closesTheSession() = runBlocking {
        TestWebSocketServer().use { server ->
            val transport = KtorWebSocketTransport(server.url())
            val sessionOpened = CountDownLatch(1)
            transport.onSessionOpened = { sessionOpened.countDown() }
            try {
                // Started on this thread, which the test then keeps busy: the handshake completes on the client's
                // own threads, but connect() cannot resume until the thread is free, and by then it is cancelled.
                val connecting = launch(start = CoroutineStart.UNDISPATCHED) { transport.connect() }
                assertTrue(sessionOpened.await(10, TimeUnit.SECONDS), "the session never opened")

                connecting.cancel()
                connecting.join()

                assertNoSessionStaysOpen(server)
                assertEquals(1, server.closeFramesReceived, "the session should be closed, not just dropped")
            } finally {
                transport.close()
            }
        }
    }

    /** Waits for the server to see every session closed, then checks that none opens again. */
    private suspend fun assertNoSessionStaysOpen(server: TestWebSocketServer) {
        val deadline = System.currentTimeMillis() + 5_000
        while (server.openSessions != 0 && System.currentTimeMillis() < deadline) delay(20)
        delay(300)
        assertEquals(0, server.openSessions, "a session was left open after connect() was cancelled")
    }

}
