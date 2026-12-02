package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.engine.*

expect fun getWebSocketClientEngine(): HttpClientEngineFactory<*>
expect fun getHttpApiClientEngine(): HttpClientEngineFactory<*>

/**
 * Creates the client behind [defaultWebSocketClient]: the platform engine with the WebSockets plugin,
 * configured so that it does not cap how many WebSocket connections are open at once.
 */
internal expect fun createDefaultWebSocketClient(): HttpClient

private val sharedWebSocketClient: HttpClient by lazy { createDefaultWebSocketClient() }

/**
 * The client every connection opens its WebSocket with when [dev.kdriver.core.browser.Config.webSocketClient]
 * is not set.
 *
 * Created on first use and shared by the whole process; it is never closed. Sharing it means one engine (one
 * selector loop and its thread on the JVM) for all the connections, instead of one per connection: a browser with
 * many tabs opens a connection per tab, and with one engine each, they end up waiting for each other's threads.
 */
internal fun defaultWebSocketClient(): HttpClient = sharedWebSocketClient
