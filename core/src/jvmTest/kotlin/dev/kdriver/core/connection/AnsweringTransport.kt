package dev.kdriver.core.connection

import dev.kdriver.cdp.Serialization
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A [WebSocketTransport] that answers every command at once with an empty result, for tests that only
 * need commands to go through. [drop] ends the session as a lost socket would.
 *
 * @param onConnect Runs at the start of [connect]; what it throws fails the connection.
 */
class AnsweringTransport(
    private val onConnect: suspend () -> Unit = {},
) : WebSocketTransport {
    private val channel = Channel<String>(Channel.UNLIMITED)

    @Volatile
    override var isActive: Boolean = false
        private set

    override suspend fun connect() {
        onConnect()
        isActive = true
    }

    override suspend fun send(message: String) {
        val id = Serialization.json.parseToJsonElement(message).jsonObject["id"]!!.jsonPrimitive.content
        channel.trySend("""{"id":$id,"result":{}}""")
    }

    override fun incoming(): Flow<String> = channel.receiveAsFlow()

    override suspend fun close() {
        isActive = false
        channel.close()
    }

    /** Ends the session without being asked to, as a dropped socket would. */
    fun drop() {
        isActive = false
        channel.close()
    }
}
