package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.apache.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*

actual fun getWebSocketClientEngine(): HttpClientEngineFactory<*> = CIO
actual fun getHttpApiClientEngine(): HttpClientEngineFactory<*> = Apache

internal actual fun createDefaultWebSocketClient(): HttpClient = HttpClient(CIO) {
    install(WebSockets)
    engine {
        // A WebSocket holds its connection for as long as it is open, and every connection of a browser goes to
        // the same host and port. CIO's default caps (1000 in total, 100 per host and port) would make the
        // connection past the cap wait for a free slot until its connect timeout, then fail.
        maxConnectionsCount = Int.MAX_VALUE
        endpoint.maxConnectionsPerRoute = Int.MAX_VALUE
    }
}
