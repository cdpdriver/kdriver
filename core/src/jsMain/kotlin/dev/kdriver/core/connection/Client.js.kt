package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.js.*
import io.ktor.client.plugins.websocket.*

actual fun getWebSocketClientEngine(): HttpClientEngineFactory<*> = Js
actual fun getHttpApiClientEngine(): HttpClientEngineFactory<*> = Js

internal actual fun createDefaultWebSocketClient(): HttpClient = HttpClient(Js) {
    install(WebSockets)
}
