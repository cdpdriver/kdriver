package dev.kdriver.core.connection

import dev.kdriver.cdp.*
import dev.kdriver.cdp.domain.*
import dev.kdriver.core.browser.Browser
import dev.kdriver.core.browser.Config.Defaults
import dev.kdriver.core.browser.DevToolsEndpoint
import dev.kdriver.core.exceptions.ConnectionClosedException
import io.ktor.util.logging.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.reflect.KClass
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Default implementation of the [Connection] interface.
 */
open class DefaultConnection(
    private val websocketUrl: String,
    private val messageListeningScope: CoroutineScope,
    override var targetInfo: Target.TargetInfo? = null,
    override var owner: Browser? = null,
) : OwnedConnection {

    companion object {
        // One initial send plus one resend after a transparent reconnect. The resend is only ever reached
        // when a send fails (bytes never left the client), so it cannot double-execute a command.
        private const val SEND_ATTEMPTS = 2

        // How often idleness is re-read while waiting. Only bounds how quickly `wait` notices the
        // connection went quiet; it is not itself a wait.
        private const val IDLE_POLL_INTERVAL_MS = 50L

        // Commands after which the node ids the browser handed out no longer hold: the browser forgets them before it
        // answers.
        private val NODE_ID_RESETTING_COMMANDS = setOf("DOM.getDocument", "DOM.getFlattenedDocument", "DOM.disable")
        private const val DOM_EVENT_PREFIX = "DOM."
    }

    private val logger = KtorSimpleLogger("dev.kdriver.core.connection.DefaultConnection")

    // Recreated on every (re)connect. A dropped socket can keep reporting a stale `isActive` for a
    // short window, so once the receive loop has observed a disconnect we throw the whole transport
    // away and build a fresh one rather than trusting it (see [connect]). @Volatile because it is
    // read off-lock on the fast path of [connect], from the receive-loop coroutine in [onTransportGone],
    // and in [close].
    @Volatile
    private var transport: WebSocketTransport? = null

    @Volatile
    private var disconnected = false

    // Set once [close] has run; terminal. [connect] refuses to re-open a closed connection so a
    // command issued after close fails instead of silently resurrecting the socket.
    @Volatile
    private var closed = false

    private var socketSubscription: Job? = null

    private val connectMutex = Mutex()
    private val prepareMutex = Mutex()

    private val currentIdMutex = Mutex()
    private var currentId = 0L

    private val pendingRequestsMutex = Mutex()
    private val pendingRequests = mutableMapOf<Long, CompletableDeferred<Message.Response>>()

    /**
     * The WebSocket URL the current connection is opened on, or the next one will be.
     *
     * The URL the connection was created with, unless the owner's
     * [dev.kdriver.core.browser.Config.browserUrlResolver] is set: then, right before each new transport is created,
     * this URL is moved onto the address the resolver returns at that moment, keeping its DevTools path.
     */
    @Volatile
    protected var currentWebSocketUrl: String = websocketUrl
        private set

    /**
     * Creates the [WebSocketTransport] used to talk to the browser, on [currentWebSocketUrl].
     *
     * Called for the first connection and again for each new one, after the previous transport went away (see
     * [WebSocketTransport] for what an implementation must guarantee). Overridable so tests can inject a fake
     * transport without a real browser. The owner's
     * [dev.kdriver.core.browser.Config.connectionHeaders] are sent with the handshake, through the owner's
     * [dev.kdriver.core.browser.Config.webSocketClient], or else the client shared by the whole process. Neither
     * is closed with the connection.
     */
    protected open fun createTransport(): WebSocketTransport =
        KtorWebSocketTransport(
            currentWebSocketUrl,
            owner?.config?.connectionHeaders.orEmpty(),
            owner?.config?.webSocketClient ?: defaultWebSocketClient(),
            ownsClient = false,
        )

    /**
     * Current time in epoch millis, used to measure how long the connection has been quiet.
     *
     * Overridable for the same reason as [createTransport]: it lets a test drive idleness off the
     * scheduler's virtual clock, so "traffic kept arriving" and "nothing arrived" are decided
     * deterministically instead of by how fast the machine happens to run.
     */
    protected open fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

    private var prepareHeadlessDone = false
    private var prepareExpertDone = false

    // Session state to re-apply after a reconnect (a new CDP session loses enabled domains, overrides,
    // injected scripts, …). Guarded by [reconnectRestoreMutex]; [needsRestore] flips true on reconnect.
    private val reconnectRestoreMutex = Mutex()
    private val reconnectRestores = LinkedHashMap<Any, suspend () -> Unit>()

    @Volatile
    private var needsRestore = false

    // Epoch millis of the last frame the receive loop saw, so idleness can be *read* instead of
    // guessed. The previous check re-subscribed to `events` on every poll and only observed the
    // 100 ms window it had just opened, so a connection that had genuinely been quiet for a while
    // still looked busy, and a busy one could look quiet. Null means nothing has ever arrived,
    // which is idle too — a sentinel rather than an epoch value, so it stays correct whatever the
    // clock starts at.
    @Volatile
    private var lastMessageAt: Long? = null

    @OptIn(ExperimentalAtomicApi::class)
    private val documentEpochCounter = AtomicLong(0)

    /**
     * Grows every time a document read earlier with `DOM.getDocument` may stop matching the page or its node ids: on
     * every `DOM.*` event received (once the document was read, the browser reports each change to it), on every
     * command sent that makes the browser forget the node ids it handed out (`DOM.getDocument`,
     * `DOM.getFlattenedDocument`, `DOM.disable`), and on every reconnect (a new session knows none of the old ids).
     *
     * The receive loop counts an event before it delivers any reply that follows it, so a value read after a reply
     * already counts every event the browser sent before that reply.
     */
    @OptIn(ExperimentalAtomicApi::class)
    protected val documentEpoch: Long
        get() = documentEpochCounter.load()

    @OptIn(ExperimentalAtomicApi::class)
    private fun documentMayHaveChanged() {
        documentEpochCounter.incrementAndFetch()
    }

    private val allMessages = MutableSharedFlow<Message>(extraBufferCapacity = Channel.UNLIMITED)

    @InternalCdpApi
    override val events: Flow<Message.Event> = allMessages.filterIsInstance()

    @InternalCdpApi
    override val responses: Flow<Message.Response> = allMessages.filterIsInstance()

    @InternalCdpApi
    override val generatedDomains: MutableMap<KClass<out Domain>, Domain> = mutableMapOf()

    /**
     * Whether [t] can still carry a command.
     *
     * An open socket is not enough: the receive loop has to be alive too, because it is what
     * completes the waiters. The loop runs in a scope owned by the caller, so it can be cancelled
     * while the socket stays open — leaving a transport that reports `isActive`, no disconnect ever
     * observed, and every later command waiting out its timeout for a reply nobody will deliver.
     */
    private fun isUsable(t: WebSocketTransport): Boolean =
        t.isActive && !disconnected && socketSubscription?.isActive == true

    private suspend fun connect(): WebSocketTransport {
        if (closed) throw ConnectionClosedException("Connection closed")
        transport?.let { if (isUsable(it)) return it }
        // Guard so concurrent first commands don't each open a session (which would leak the
        // duplicate sockets/listeners). Double-checked: skip the lock once connected (ISSUE-4).
        return connectMutex.withLock {
            if (closed) throw ConnectionClosedException("Connection closed")
            transport?.let { if (isUsable(it)) return@withLock it }
            // Reached only when the current transport is unusable, so it is never a healthy socket
            // being thrown away. Two ways to get here: the receive loop reported a disconnect — whose
            // `isActive` can lag the real socket close, so it is not to be trusted — or the loop died
            // without reporting anything. Either way the fix is the same: dispose and rebuild, so a
            // command lands on a working socket instead of failing or waiting out its timeout.
            if (transport != null) {
                // Clear `transport` and cancel the old receive loop *before* closing the old transport,
                // so the loop ending on that close sees `transport !== old` and no-ops instead of
                // spuriously re-flagging `disconnected` (which would cascade into extra reconnects).
                val old = transport
                transport = null
                socketSubscription?.cancel()
                socketSubscription = null
                old?.let { runCatching { it.close() } }
                disconnected = false
                // A reconnect opens a *new* CDP session, so all session state applied on the old one
                // is gone. Re-run the built-in preparation, and flag the registered restorers (enabled
                // domains, overrides, …) to be replayed before the next command proceeds.
                prepareHeadlessDone = false
                prepareExpertDone = false
                needsRestore = true
                documentMayHaveChanged()
            }
            val t = transport ?: run {
                currentWebSocketUrl = resolveWebSocketUrl()
                createTransport()
            }.also { transport = it }
            if (!t.isActive) {
                t.connect()
                startListening(t)
            }
            t
        }
    }

    /**
     * The URL to open the next transport on: the one this connection was created with, moved onto the address the
     * owner's [dev.kdriver.core.browser.Config.browserUrlResolver] returns now, when it is set.
     */
    private suspend fun resolveWebSocketUrl(): String {
        val resolver = owner?.config?.browserUrlResolver ?: return websocketUrl
        return DevToolsEndpoint.fromBrowserUrl(resolver()).moveWebSocketUrl(websocketUrl)
    }

    private fun startListening(t: WebSocketTransport) {
        socketSubscription?.cancel()
        socketSubscription = messageListeningScope.launch {
            try {
                t.incoming().collect { text ->
                    lastMessageAt = currentTimeMillis()
                    try {
                        logger.debug("WS < CDP: ${text.take(owner?.config?.debugStringLimit ?: Defaults.DEBUG_STRING_LIMIT)}")
                        val received = Serialization.json.decodeFromString<Message>(text)
                        if (received is Message.Event && received.method.startsWith(DOM_EVENT_PREFIX)) {
                            documentMayHaveChanged()
                        }
                        if (received is Message.Response) {
                            pendingRequestsMutex.withLock { pendingRequests.remove(received.id) }
                                ?.complete(received)
                        }
                        allMessages.emit(received)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.debug("WebSocket exception while receiving message: {}", e)
                    }
                }
                // incoming() completed without error => the socket was closed. Fail any in-flight
                // commands so their callers observe the disconnect instead of hanging (ISSUE-3).
                onTransportGone(t, ConnectionClosedException())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("WebSocket receive loop terminated: {}", e)
                onTransportGone(t, ConnectionClosedException(cause = e))
            }
        }
    }

    /**
     * Reacts to a receive loop ending because its socket went away: marks the connection for a
     * reconnect and fails any in-flight commands. Ignored if [t] is no longer the current transport
     * (a stale loop from a transport we've already replaced must not disturb the new one).
     */
    private suspend fun onTransportGone(t: WebSocketTransport, cause: Throwable) {
        if (transport !== t) return
        disconnected = true
        failPendingRequests(cause)
    }

    /**
     * Completes every in-flight request waiter exceptionally and clears the registry, so callers
     * parked in [callCommand] observe a failure rather than hanging when the connection goes away.
     */
    private suspend fun failPendingRequests(cause: Throwable) {
        val pending = pendingRequestsMutex.withLock {
            val snapshot = pendingRequests.values.toList()
            pendingRequests.clear()
            snapshot
        }
        pending.forEach { it.completeExceptionally(cause) }
    }

    override suspend fun registerReconnectRestore(key: Any, restore: suspend () -> Unit) {
        reconnectRestoreMutex.withLock { reconnectRestores[key] = restore }
    }

    override suspend fun unregisterReconnectRestore(key: Any) {
        reconnectRestoreMutex.withLock { reconnectRestores.remove(key) }
    }

    /**
     * Re-applies the registered session state once after a reconnect. Snapshots the restorers and
     * clears [needsRestore] under the lock, then runs them *outside* it: a restorer only re-issues
     * CDP commands (whose [callCommand] sees [needsRestore] already false and so won't recurse here),
     * and running off-lock avoids a deadlock if one of those commands itself triggers a reconnect.
     */
    private suspend fun runReconnectRestores() {
        val restores = reconnectRestoreMutex.withLock {
            if (!needsRestore) return
            needsRestore = false
            reconnectRestores.values.toList()
        }
        for (restore in restores) {
            try {
                restore()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Reconnect restore failed: {}", e)
            }
        }
    }

    /**
     * Runs the built-in browser-side preparation for a DEFAULT command, on the current session.
     * prepare* issue ONE_SHOT commands, which skip this step, so [prepareMutex] isn't re-entered.
     * Serialized so concurrent first commands run it once, not N times (ISSUE-4).
     */
    private suspend fun ensurePrepared(mode: CommandMode) {
        if (mode != CommandMode.DEFAULT) return
        owner?.let { browser ->
            prepareMutex.withLock {
                if (browser.config.expert) prepareExpert()
                if (browser.config.headless) prepareHeadless()
            }
        }
    }

    @InternalCdpApi
    override suspend fun callCommand(method: String, parameter: JsonElement?, mode: CommandMode): JsonElement? =
        sendCommand(method, parameter, mode).await()

    /**
     * Writes a CDP command to the socket and returns as soon as it is sent, without waiting for its reply.
     *
     * The reply is read later with [PendingCommand.await]. Several commands sent one after the other from the same
     * coroutine reach the browser in that order, so a caller can put a sequence on the wire back to back (input events
     * paced by its own delays, for instance) and pay a single round trip for the whole sequence. [callCommand] is
     * `sendCommand(...).await()`: everything else (reconnect, restore, preparation, timeout) is the same.
     *
     * @param method The CDP method, e.g. `Input.dispatchMouseEvent`.
     * @param parameter The parameters of the command, or null.
     * @param mode Whether the built-in preparation of the session runs first ([CommandMode.DEFAULT]) or not.
     * @return the command in flight.
     * @throws ConnectionClosedException when the command could not be written (connection closed or gone).
     */
    @InternalCdpApi
    suspend fun sendCommand(method: String, parameter: JsonElement?, mode: CommandMode): PendingCommand {
        val requestId = currentIdMutex.withLock { currentId++ }
        val jsonString = Serialization.json.encodeToString(Request(requestId, method, parameter))
        val timeout = owner?.config?.commandTimeout ?: Defaults.COMMAND_TIMEOUT

        // A dropped socket can still report itself active for a short window, so the send below can
        // fail (or the next command can land on a dead transport). A failed send means the bytes
        // never left the client, so reconnecting and resending is safe — no risk of executing the
        // command twice. We only retry the *send*: once a reply is awaited we never resend, because
        // the command may already have run (that case surfaces as a ConnectionClosedException).
        var sendError: Throwable? = null
        repeat(SEND_ATTEMPTS) {
            connect()
            // Restore + prepare the (possibly freshly reconnected) session *before* sending on it, so
            // the command always runs against a fully re-established session — this covers a reconnect
            // that happens here in the retry loop, not just one detected before it.
            //
            // Restore MUST run before (and outside of) ensurePrepared: prepare* issue their own inner
            // commands, which would otherwise trigger the restore while prepareMutex is held, and a
            // restorer's DEFAULT command re-entering the non-reentrant prepareMutex would deadlock.
            // Running restore first is also correct precedence-wise — a restorer's own DEFAULT command
            // re-runs prepare internally, so e.g. a user user-agent override still lands last.
            if (needsRestore) runReconnectRestores()
            ensurePrepared(mode)
            // Fetch the transport only now: prepare/restore issue their own commands, which may have
            // reconnected, so a transport captured before them could be the stale, disposed one.
            val transport = connect()
            // Register the response waiter *before* sending, so a reply that arrives before we start
            // awaiting is still captured (the receive loop completes this deferred). Awaiting the
            // response via a replay-0 shared flow after sending could miss it and hang (ISSUE-1).
            val deferred = CompletableDeferred<Message.Response>()
            pendingRequestsMutex.withLock { pendingRequests[requestId] = deferred }

            if (method in NODE_ID_RESETTING_COMMANDS) documentMayHaveChanged()
            val sent = try {
                transport.send(jsonString)
                true
            } catch (e: CancellationException) {
                // A send on a dead Ktor session surfaces as a channel CancellationException even
                // though *this* coroutine isn't cancelled; only the latter must propagate.
                if (!currentCoroutineContext().isActive) throw e
                sendError = e
                false
            } catch (e: Exception) {
                sendError = e
                false
            }
            if (!sent) {
                // Treat the failed send as this transport going away: mark it for reconnect and fail
                // any *other* commands in flight on it (ISSUE-3), but only if it is still the current
                // transport — a send that fails late on an already-replaced transport must not tear
                // down the healthy one that superseded it. onTransportGone clears our own just-added
                // waiter too; we resend on the next iteration.
                onTransportGone(transport, ConnectionClosedException(cause = sendError))
                pendingRequestsMutex.withLock { pendingRequests.remove(requestId) }
                return@repeat // reconnect and resend on the next iteration
            }

            logger.debug("WS > CDP: ${jsonString.take(owner?.config?.debugStringLimit ?: Defaults.DEBUG_STRING_LIMIT)}")
            return PendingCommand(method, requestId, deferred, timeout) {
                pendingRequestsMutex.withLock { pendingRequests.remove(requestId) }
            }
        }
        // Every send attempt failed: the connection is gone. Surface it as a ConnectionClosedException
        // (never the raw send failure, which may be a CancellationException a caller would mistake for
        // its own cancellation), keeping the original send error as the cause.
        throw ConnectionClosedException(cause = sendError)
    }

    @InternalCdpApi
    override suspend fun close() {
        // Take connectMutex so close is ordered against an in-progress (re)connect: without it, a
        // concurrent connect() could reassign `transport`/`socketSubscription` right after we cleared
        // them, resurrecting a live socket and receive loop that outlive close().
        connectMutex.withLock {
            closed = true
            transport?.close()
            transport = null
            socketSubscription?.cancel()
            socketSubscription = null
        }
        // Fail any commands still awaiting a reply that will now never come (ISSUE-3).
        failPendingRequests(ConnectionClosedException("Connection closed"))
    }

    override suspend fun updateTarget() {
        val targetInfo = target.getTargetInfo(targetId)
        this.targetInfo = targetInfo.targetInfo
    }

    override suspend fun wait(t: Long?, idleTimeout: Long) {
        updateTarget()
        awaitIdle(t, idleTimeout)
    }

    /**
     * The idle part of [wait], without [updateTarget]: watches for the connection to settle (never longer than
     * [idleTimeout]), then honours the floor [t] measured from the call.
     *
     * Lets a caller that needs both a settled page and fresh target info overlap [updateTarget] with its own next
     * command instead of paying a round trip before the watching starts.
     *
     * @param t Minimum time in milliseconds to wait, or null for no minimum.
     * @param idleTimeout Upper bound in milliseconds on watching for idleness.
     */
    protected suspend fun awaitIdle(t: Long?, idleTimeout: Long) {
        val start = currentTimeMillis()

        // Watch for the connection to settle, but never longer than `idleTimeout`: a page can keep
        // streaming forever, and that is not a failure to report — it just means we stop waiting.
        withTimeoutOrNull(idleTimeout.milliseconds) {
            while (!isIdle()) delay(IDLE_POLL_INTERVAL_MS.milliseconds)
        }

        // `t` is a floor, not a deadline: callers that pass it want the page left alone for at
        // least that long, whether or not it settled sooner.
        if (t != null) {
            val elapsed = currentTimeMillis() - start
            if (elapsed < t) delay((t - elapsed).milliseconds)
        }
    }

    private fun isIdle(): Boolean {
        val last = lastMessageAt ?: return true
        val quietFor = currentTimeMillis() - last
        return quietFor >= (owner?.config?.timeBeforeConsideredIdle ?: Defaults.TIME_BEFORE_CONSIDERED_IDLE)
    }

    override suspend fun sleep(t: Long) {
        // The target info is refreshed while the delay runs rather than before it: the call lasts the longer of the
        // two instead of their sum, and still returns with fresh target info (or the refresh's failure).
        coroutineScope {
            val refresh = async { updateTarget() }
            delay(t.milliseconds)
            refresh.await()
        }
    }

    private suspend fun prepareHeadless() {
        try {
            if (prepareHeadlessDone) return
            val response = runtime.evaluate(
                Runtime.EvaluateParameter(
                    expression = "navigator.userAgent",
                    userGesture = true,
                    awaitPromise = true,
                    returnByValue = true,
                    allowUnsafeEvalBlockedByCSP = true
                ),
                CommandMode.ONE_SHOT
            )
            response.result.value?.jsonPrimitive?.content?.let { ua ->
                network.setUserAgentOverride(
                    Network.SetUserAgentOverrideParameter(
                        userAgent = ua.replace("Headless", "")
                    ),
                    CommandMode.ONE_SHOT
                )
            }
            prepareHeadlessDone = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun prepareExpert() {
        try {
            if (prepareExpertDone) return
            owner?.let {
                page.addScriptToEvaluateOnNewDocument(
                    Page.AddScriptToEvaluateOnNewDocumentParameter(
                        source = """
                        Element.prototype._attachShadow = Element.prototype.attachShadow;
                        Element.prototype.attachShadow = function () {
                            return this._attachShadow( { mode: "open" } );
                        };
                        """.trimIndent()
                    ),
                    CommandMode.ONE_SHOT
                )
                page.enable(
                    Page.EnableParameter(),
                    CommandMode.ONE_SHOT
                )
            }
            prepareExpertDone = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override fun toString(): String {
        return "Connection: ${targetInfo?.toString() ?: "no target"}"
    }

}
