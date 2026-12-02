package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.curl.*
import io.ktor.client.plugins.websocket.*

actual fun getWebSocketClientEngine(): HttpClientEngineFactory<*> = Curl
actual fun getHttpApiClientEngine(): HttpClientEngineFactory<*> = Curl

internal actual fun createDefaultWebSocketClient(): HttpClient = HttpClient(Curl) {
    install(WebSockets)
}
