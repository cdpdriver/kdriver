package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.darwin.*
import io.ktor.client.plugins.websocket.*

actual fun getWebSocketClientEngine(): HttpClientEngineFactory<*> = Darwin
actual fun getHttpApiClientEngine(): HttpClientEngineFactory<*> = Darwin

internal actual fun createDefaultWebSocketClient(): HttpClient = HttpClient(Darwin) {
    install(WebSockets)
    engine {
        // Every connection of a browser goes to the same host: do not cap how many are open at once.
        configureSession {
            HTTPMaximumConnectionsPerHost = Int.MAX_VALUE.toLong()
        }
    }
}
