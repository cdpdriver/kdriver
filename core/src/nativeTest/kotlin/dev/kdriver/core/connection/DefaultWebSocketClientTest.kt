package dev.kdriver.core.connection

import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import kotlinx.coroutines.isActive
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DefaultWebSocketClientTest {

    @Test
    fun theDefaultClientHasTheWebSocketsPlugin_andIsOneForTheWholeProcess() {
        val client = defaultWebSocketClient()
        assertNotNull(client.pluginOrNull(WebSockets))
        assertSame(client, defaultWebSocketClient())
        assertTrue(client.isActive)
    }

    @Test
    fun createDefaultWebSocketClient_installsTheWebSocketsPlugin() {
        val client = createDefaultWebSocketClient()
        try {
            assertNotNull(client.pluginOrNull(WebSockets))
        } finally {
            client.close()
        }
    }

}
