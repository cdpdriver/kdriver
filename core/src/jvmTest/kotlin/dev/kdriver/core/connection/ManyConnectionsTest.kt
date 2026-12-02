package dev.kdriver.core.connection

import dev.kdriver.cdp.CommandMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

/**
 * Many connections open at once to one browser, as with a browser that has many tabs: every connection goes to the
 * same host and port.
 */
class ManyConnectionsTest {

    // Above both the 64 threads of Dispatchers.IO and CIO's default cap of 100 connections per host and port.
    private val connectionCount = 150

    @Test
    fun manyConnectionsToOneHost_allConnect_andAnswerWithoutDelay() = runBlocking {
        TestWebSocketServer().use { server ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val connections = List(connectionCount) { DefaultConnection(server.url("/devtools/page/$it"), scope) }
            try {
                // A few at a time, as a browser's tabs open: a burst of them all at once would overflow the
                // server's listen backlog (128 at most on macOS) before it could accept them.
                val opening = Semaphore(OPENED_AT_ONCE)
                withTimeout(60_000) {
                    connections.map { async(Dispatchers.Default) { opening.withPermit { it.roundTrip() } } }.awaitAll()
                }
                assertEquals(connectionCount, server.openSessions)

                // Every connection open, one command after the other on each of them.
                val roundTrips = withTimeout(60_000) {
                    connections.map { connection ->
                        async(Dispatchers.Default) { List(ROUND_TRIPS) { measureTime { connection.roundTrip() } } }
                    }.awaitAll().flatten().sorted()
                }
                val median = roundTrips[roundTrips.size / 2]
                assertTrue(
                    median < MAX_MEDIAN_ROUND_TRIP,
                    "median round trip $median over $connectionCount open connections " +
                        "(slowest ${roundTrips.last()}), expected under $MAX_MEDIAN_ROUND_TRIP on a local socket",
                )
            } finally {
                connections.forEach { runCatching { it.close() } }
                scope.cancel()
            }
        }
    }

    private suspend fun DefaultConnection.roundTrip() {
        callCommand("Runtime.evaluate", null, CommandMode.ONE_SHOT)
    }

    private companion object {
        const val ROUND_TRIPS = 5
        const val OPENED_AT_ONCE = 10

        // Far above a local round trip (a few milliseconds), far below the half second of a starved selector loop.
        val MAX_MEDIAN_ROUND_TRIP = 250.milliseconds
    }

}
