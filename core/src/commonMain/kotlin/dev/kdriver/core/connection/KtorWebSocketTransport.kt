package dev.kdriver.core.connection

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * Default [WebSocketTransport] backed by a Ktor WebSocket session.
 *
 * @param websocketUrl Gives the `ws://` or `wss://` URL to open, asked on each [connect].
 * @param headers Extra HTTP headers sent with the WebSocket handshake, for instance credentials
 * expected by a reverse proxy in front of the browser.
 * @param client The client the session is opened with. It must have the [WebSockets] plugin installed. Several
 * transports can share one client.
 * @param ownsClient Whether [close] also closes [client]. Leave it false for a client shared with other
 * transports.
 */
class KtorWebSocketTransport internal constructor(
    private val websocketUrl: suspend () -> String,
    private val headers: Map<String, String>,
    internal val client: HttpClient,
    private val ownsClient: Boolean,
) : WebSocketTransport {

    /**
     * Opens the session with [client].
     *
     * @param websocketUrl The `ws://` or `wss://` URL to open.
     * @param headers Extra HTTP headers sent with the WebSocket handshake.
     * @param client The client the session is opened with. It must have the [WebSockets] plugin installed.
     * @param ownsClient Whether [close] also closes [client].
     */
    constructor(
        websocketUrl: String,
        headers: Map<String, String>,
        client: HttpClient,
        ownsClient: Boolean = false,
    ) : this({ websocketUrl }, headers, client, ownsClient)

    /**
     * Opens the session with a client of its own, created for this transport and closed by [close].
     *
     * @param websocketUrl The `ws://` or `wss://` URL to open.
     * @param headers Extra HTTP headers sent with the WebSocket handshake.
     */
    constructor(
        websocketUrl: String,
        headers: Map<String, String> = emptyMap(),
    ) : this(
        websocketUrl,
        headers,
        HttpClient(getWebSocketClientEngine()) { install(WebSockets) },
        ownsClient = true,
    )

    private var session: ClientWebSocketSession? = null

    // The coroutine that holds the HTTP call the session lives in. Cancelling it ends the call, and with it the
    // session and its socket.
    private var sessionJob: Job? = null

    // Called on the client's coroutine as soon as the session is open, before connect() resumes. Lets a test
    // cancel connect() at that exact point.
    internal var onSessionOpened: () -> Unit = {}

    override val isActive: Boolean
        get() = session?.isActive == true

    override suspend fun connect() {
        if (isActive) return
        // A session that died on its own may still hold its call: end it before opening another.
        sessionJob?.cancel()
        sessionJob = null
        // Fails with a message naming the missing plugin, rather than later with an obscure error on the response.
        client.plugin(WebSockets)
        val address = websocketUrl()
        val statement = client.prepareRequest {
            // Take the whole URL as given — scheme included — so a wss:// endpoint (for instance a
            // browser reached through a TLS-terminating reverse proxy) is opened over TLS.
            url.takeFrom(address)
            this@KtorWebSocketTransport.headers.forEach { (name, value) -> header(name, value) }
        }
        val opened = CompletableDeferred<DefaultClientWebSocketSession>()
        // Same as Ktor's `webSocketSession`, except that the coroutine holding the call is kept, so that a
        // handshake abandoned by a cancelled caller can be stopped. Ktor's own coroutine cannot be reached: it
        // would finish the handshake and keep the session open, unused, until the client is closed — never, for
        // a client shared by the whole process.
        val job = client.launch {
            try {
                statement.body<DefaultClientWebSocketSession, Unit> { session ->
                    val sessionClosed = CompletableDeferred<Unit>()
                    opened.complete(session)
                    onSessionOpened()
                    session.outgoing.invokeOnClose { sessionClosed.complete(Unit) }
                    sessionClosed.await()
                }
            } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                // Whatever ended the call, connect() reports it. Not as a CancellationException, though: the caller
                // was not cancelled, and would take it for its own cancellation.
                opened.completeExceptionally(cause.asCallFailure())
            }
        }
        // A closed client starts the coroutine already cancelled, without running it: report that too, instead of
        // waiting forever. A no-op when the session opened or the call failed first.
        job.invokeOnCompletion { cause -> opened.completeExceptionally(cause.asCallFailure()) }
        try {
            session = opened.await()
            sessionJob = job
        } catch (cause: CancellationException) {
            // The session may have opened just as the caller was cancelled: close it before ending its call.
            if (opened.isCompleted) {
                withContext(NonCancellable) {
                    runCatching { opened.await().close() }
                    job.endAfterClose()
                }
            }
            job.cancel() // when the session never opened
            throw cause
        }
    }

    /**
     * Ends the call of a session that was just closed: lets it finish on its own first, so that the close frame is
     * sent and answered, then cancels whatever is left after [CLOSE_TIMEOUT].
     */
    private suspend fun Job.endAfterClose() {
        try {
            withTimeoutOrNull(CLOSE_TIMEOUT) { join() }
        } finally {
            cancel()
        }
    }

    private fun Throwable?.asCallFailure(): Throwable = when (this) {
        null -> IllegalStateException("The WebSocket call ended before the session opened")
        is CancellationException ->
            IllegalStateException("The WebSocket call was cancelled before the session opened", this)
        else -> this
    }

    override suspend fun send(message: String) {
        // Fail loudly instead of silently succeeding when there is no session: a false success would
        // make the caller wait for a reply to a frame that was never sent.
        val session = session ?: throw IllegalStateException("WebSocket session is not connected")
        session.send(message)
    }

    override fun incoming(): Flow<String> = flow {
        val session = session ?: return@flow
        for (frame in session.incoming) {
            val text = (frame as? Frame.Text)?.readText() ?: continue
            emit(text)
        }
    }

    override suspend fun close() = withContext(NonCancellable) {
        // NonCancellable: a caller that is being cancelled (a `finally` block, for instance) must still close
        // everything below; the wait in it is bounded by CLOSE_TIMEOUT.
        session?.let { runCatching { it.close() } }
        session = null
        // End the call the session lived in, so that nothing of it outlives the transport, even when the client
        // is shared and stays open.
        sessionJob?.endAfterClose()
        sessionJob = null
        // Close the client too when it is this transport's own, otherwise its threads and connection pool leak
        // across browser create/stop cycles (ISSUE-9). A shared client is left to its owner.
        if (ownsClient) client.close()
    }

    private companion object {
        val CLOSE_TIMEOUT = 1.seconds
    }

}
