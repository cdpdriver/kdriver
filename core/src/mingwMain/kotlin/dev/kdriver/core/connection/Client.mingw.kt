package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.winhttp.*
import io.ktor.client.plugins.websocket.*

actual fun getWebSocketClientEngine(): HttpClientEngineFactory<*> = WinHttp
actual fun getHttpApiClientEngine(): HttpClientEngineFactory<*> = WinHttp

internal actual fun createDefaultWebSocketClient(): HttpClient = HttpClient(WinHttp) {
    install(WebSockets)
}
