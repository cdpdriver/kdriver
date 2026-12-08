package dev.kdriver.core.connection

import kotlinx.coroutines.flow.Flow

/**
 * Abstraction over the raw WebSocket connection used to talk to the browser.
 *
 * Extracting this lets [DefaultConnection]'s message plumbing (request/response correlation,
 * event dispatch) be exercised without a real browser, by injecting a fake transport in tests.
 * A custom implementation is injected by overriding [DefaultConnection.createTransport]. To follow
 * [dev.kdriver.core.browser.Config.browserUrlResolver], it asks [DefaultConnection.resolveWebSocketUrl]
 * for the URL to open in [connect], as the default transport does.
 *
 * ## Lifecycle
 *
 * A transport carries one session with the browser. [DefaultConnection] asks for a transport when it
 * first needs one and, if [isActive] is false, calls [connect], then collects [incoming]. It keeps
 * using that transport for every command while it is usable: [isActive] is true and the collection
 * of [incoming] is still running.
 *
 * Nothing is reopened in the background. The next command that finds the transport unusable
 * replaces it: it cancels the collection of [incoming], calls [close] (ignoring what it throws),
 * and asks [DefaultConnection.createTransport] for a new transport, opened the same way. Returning
 * the same instance again is allowed, provided it reports [isActive] false once closed and can be
 * connected again.
 *
 * ## What a new session means
 *
 * Each new transport is a new CDP session: whatever the previous one enabled in the browser (domains,
 * overrides, injected scripts, node ids…) is gone. When a transport replaces a previous one,
 * [DefaultConnection] re-runs its own preparation and the restorers registered with
 * [Connection.registerReconnectRestore] before it sends the command that needed the new transport.
 * If the transport is replaced again in the short window between that step and the send, the
 * command goes out first and the restorers run before the next command. A new transport is only
 * ever created for a command: after [DefaultConnection.close], none is, and commands fail with a
 * [dev.kdriver.core.exceptions.ConnectionClosedException].
 *
 * ## Commands lost with a transport
 *
 * When the transport goes away (the collection of [incoming] ends, normally or with an error, or
 * [send] throws) or the connection is closed, every command still waiting for its reply fails with a
 * [dev.kdriver.core.exceptions.ConnectionClosedException], and a reply arriving later is dropped.
 * A transport replaced while its [incoming] was still being collected (it reported [isActive] false
 * first, or the collection was cancelled from outside) does not fail them: they wait out the command
 * timeout and fail with a [dev.kdriver.core.exceptions.CommandTimeoutException]. So [incoming]
 * should end as soon as the connection is lost.
 *
 * Either way, such a command is never sent again: it may already have run in the browser, so the
 * caller decides. The only message sent twice is one whose [send] threw, since the browser never
 * received it.
 */
interface WebSocketTransport {

    /**
     * Whether the underlying connection is currently open.
     *
     * Must be false until [connect] succeeds: a transport that is already active when
     * [DefaultConnection] gets it is neither connected nor listened to, so it is discarded as
     * unusable, and the reply to anything sent on it is never read. Must become false once the
     * connection is closed. Read before every command; reporting true for a moment after the socket dropped is
     * tolerated, as the end of [incoming] marks the transport unusable anyway.
     */
    val isActive: Boolean

    /**
     * Opens the connection. Must be called before [send] or [incoming]. No-op if already open.
     *
     * Called at most once per session, by the command that needs the connection: what it throws is
     * thrown by that command, and the transport is replaced on the next one. When the calling coroutine
     * is cancelled, it must not leave a connection open.
     */
    suspend fun connect()

    /**
     * Sends a raw text payload to the browser.
     *
     * Called only after [connect], possibly from several coroutines at once. Messages sent by one
     * coroutine must reach the browser in the order of the calls.
     *
     * Must throw only when the message was not handed over to the connection: [DefaultConnection] then
     * treats the transport as gone, fails the other commands waiting for their reply on it, and sends
     * this message once more on a new transport. Throwing after the message may have reached the
     * browser could therefore run the command twice. A [kotlin.coroutines.cancellation.CancellationException]
     * thrown while the caller is not cancelled counts as such a failure.
     */
    suspend fun send(message: String)

    /**
     * Cold stream of raw text payloads received from the browser. Collecting it starts consuming
     * frames; the flow completes when the connection is closed.
     *
     * Collected once per session, right after [connect], in the scope the [DefaultConnection] was
     * created with. Each element must be one whole CDP message (a JSON object); one that cannot be
     * parsed is ignored. Completing, or throwing anything but a cancellation, means the connection is
     * gone (see "Commands lost with a transport" above). [DefaultConnection] cancels the collection
     * when it replaces the transport or closes; if that scope cancels it instead, the transport is
     * replaced on the next command.
     */
    fun incoming(): Flow<String>

    /**
     * Closes the connection.
     *
     * Called when [DefaultConnection] replaces this transport, including one whose [connect] failed or
     * was cancelled, and when it is closed itself. Should not throw, and should release the connection
     * even when the calling coroutine is cancelled.
     */
    suspend fun close()

}
