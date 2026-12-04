package dev.kdriver.core.browser

import dev.kdriver.cdp.domain.Target
import dev.kdriver.cdp.domain.browser
import dev.kdriver.cdp.domain.page
import dev.kdriver.cdp.domain.target
import dev.kdriver.core.connection.Connection
import dev.kdriver.core.connection.DefaultConnection
import dev.kdriver.core.connection.OwnedConnection
import dev.kdriver.core.exceptions.BrowserExecutableNotFoundException
import dev.kdriver.core.exceptions.ConnectionClosedException
import dev.kdriver.core.exceptions.FailedToConnectToBrowserException
import dev.kdriver.core.tab.DefaultTab
import dev.kdriver.core.tab.Tab
import io.ktor.util.logging.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

/**
 * Default implementation of the [Browser] interface.
 */
open class DefaultBrowser(
    val coroutineScope: CoroutineScope,
    config: Config,
) : Browser {

    /**
     * This browser's own copy of the configuration it was created with.
     *
     * [start] resolves runtime state onto it — it assigns [Config.host] / [Config.port] and appends
     * launch arguments — so it must not be the caller's instance. Mutating a shared config would
     * make any later browser built from it take the `connectExisting` branch of [start]: it would
     * skip launching a browser process entirely and try to reach the previous port, which is dead.
     * Copying here makes reusing (and retrying with) the same [Config] safe by construction.
     */
    override val config: Config = config.copy()

    /** Internal so tests can observe what is logged, such as a profile left on disk. */
    internal var logger: Logger = KtorSimpleLogger("dev.kdriver.core.browser.DefaultBrowser")
    private val updateTargetInfoMutex = Mutex()

    private var process: Process? = null

    /**
     * The temporary profile this browser created and must delete, or null if it uses a custom
     * [Config.userDataDir], has not launched a process, or already deleted it.
     */
    private var temporaryProfile: Path? = null

    /**
     * The process that runs on [temporaryProfile]. Unlike [process], it is kept after [stop] and
     * [detach]: the profile may only be deleted once this process has exited.
     */
    private var temporaryProfileUser: Process? = null

    /**
     * Whether this instance launched a browser process (rather than connecting to one), even if it
     * has been stopped since: a failed start may have stopped it already, and must not then be
     * treated as a browser it only connected to.
     */
    internal var launchedProcess: Boolean = false
        private set
    private val temporaryProfileMutex = Mutex()

    /** How long [cleanupTemporaryProfile] waits for the browser process to exit; shortened by tests. */
    internal var profileReleaseTimeoutMillis: Long = PROFILE_RELEASE_TIMEOUT_MS

    /** Deletes the temporary profile, with retries; replaced by tests to simulate a locked profile. */
    internal var deleteProfile: suspend (Path) -> Boolean = { deleteTemporaryProfile(it) }
    private var http: HTTPApi? = null
    private var _cookies: CookieJar? = null

    override var connection: Connection? = null

    override var info: ContraDict? = null

    /** Last error from [testConnection], surfaced if the browser never opens its debug port. */
    private var lastConnectionError: Exception? = null

    // The canonical registry: mutated only while holding [updateTargetInfoMutex]. After each
    // mutation an immutable copy is published to [targetsSnapshot] so the non-suspend getters
    // below can read a consistent view without the lock (ISSUE-5).
    private val mutableTargets = mutableListOf<Connection>()

    @Volatile
    private var targetsSnapshot: List<Connection> = emptyList()

    // Set by [detach], under [updateTargetInfoMutex]: from then on no target is registered anymore,
    // so a target event or poll racing the detach cannot open a connection that would never be closed.
    private var detached = false

    override val targets: List<Connection>
        get() = targetsSnapshot

    override val websocketUrl: String
        get() = info?.webSocketDebuggerUrl ?: error("Browser not yet started. Call start() first")

    override val mainTab: Tab?
        get() = targetsSnapshot.filterIsInstance<Tab>().maxByOrNull { it.type == "page" }

    override val tabs: List<Tab>
        get() = targetsSnapshot.filterIsInstance<Tab>().filter { it.type == "page" }

    override val cookies: CookieJar
        get() = _cookies ?: DefaultCookieJar(this).also { _cookies = it }

    override val pid: Long?
        get() = process?.pid()

    override val stopped: Boolean
        get() = process?.isAlive()?.not() ?: true

    /** What [Config.browserUrlResolver] returned when [start] last asked it, if it is set. */
    private var resolvedBrowserUrl: String? = null

    /**
     * Where the DevTools endpoints are reached: the address [Config.browserUrlResolver] returned at
     * [start], or else [Config.browserUrl], or else host and port. Each connection asks the resolver
     * again when it opens.
     */
    private val endpoint: DevToolsEndpoint
        get() = resolvedBrowserUrl?.let(DevToolsEndpoint::fromBrowserUrl) ?: DevToolsEndpoint.from(config)

    companion object {

        private const val TARGET_WAIT_TIMEOUT_MS = 10_000L
        private const val TARGET_POLL_INTERVAL_MS = 50L

        /**
         * How long [cleanupTemporaryProfile] waits for the browser process to exit before giving up on
         * deleting its profile. [stop] has already waited for it by then; this bounds the wait when
         * [cleanupTemporaryProfile] is called on its own.
         */
        private const val PROFILE_RELEASE_TIMEOUT_MS = 5_000L

        /**
         * The entry point for creating a new Browser instance.
         *
         * This function initializes a new Browser instance with the provided configuration.
         * It sets up the necessary parameters such as user data directory, headless mode, browser executable path, and more.
         * It also handles the creation of a coroutine scope for the browser instance and sets up a shutdown hook to clean up resources when the application exits.
         *
         * @param coroutineScope The parent CoroutineScope, in which the browser will run.
         * @param config Optional configuration for the browser. If not provided, a default configuration will be used.
         *
         * @return A new instance of the Browser class.
         */
        suspend fun create(coroutineScope: CoroutineScope, config: Config): Browser =
            create(coroutineScope, config, ::DefaultBrowser)

        /**
         * Runs [cleanup] after [cause] made an operation fail, without being cancelled. A failure of
         * the cleanup itself is attached to [cause] as suppressed, so it never replaces the root cause.
         */
        @Suppress("TooGenericExceptionCaught")
        private suspend fun cleanUpAfter(cause: Throwable, cleanup: suspend () -> Unit) {
            try {
                withContext(NonCancellable) { cleanup() }
            } catch (e: Throwable) {
                cause.addSuppressed(e)
            }
        }

        /**
         * Runs every one of [steps], even after one of them fails. The first failure is rethrown once
         * they have all run, with the later ones attached to it as suppressed.
         */
        @Suppress("TooGenericExceptionCaught") // collects every failure, then rethrows the first one
        private suspend fun runEach(vararg steps: suspend () -> Unit) {
            var failure: Throwable? = null
            for (step in steps) {
                try {
                    step()
                } catch (e: Throwable) {
                    val first = failure
                    if (first == null) failure = e else first.addSuppressed(e)
                }
            }
            failure?.let { throw it }
        }

        /** [create], with the instance built by [factory]: tests use it to make the start fail. */
        @Suppress("TooGenericExceptionCaught") // cleans up whatever made the start fail, then rethrows it
        internal suspend fun create(
            coroutineScope: CoroutineScope,
            config: Config,
            factory: (CoroutineScope, Config) -> DefaultBrowser,
        ): DefaultBrowser {
            val browserScope = CoroutineScope(coroutineScope.coroutineContext + SupervisorJob())
            val instance = factory(browserScope, config)
            // start() registers the browser with StartedBrowsers, whose shutdown hook stops it and
            // deletes its temporary profile if the host process exits without calling stop().
            try {
                instance.start()
            } catch (e: Throwable) {
                // On failure the caller never gets this instance, so it could never stop the browser
                // it launched. A browser it only connected to (connect-existing) is not ours to close:
                // it may be shared, so only the client side is torn down.
                cleanUpAfter(e) { if (instance.launchedProcess) instance.stop() else instance.detach() }
                throw e
            }
            return instance
        }

    }

    protected open fun createConnection(websocketUrl: String, targetInfo: Target.TargetInfo? = null): Connection =
        DefaultConnection(websocketUrl, coroutineScope, targetInfo, this)

    protected open fun createTab(websocketUrl: String, targetInfo: Target.TargetInfo): Tab =
        DefaultTab(websocketUrl, coroutineScope, targetInfo, this)

    /**
     * Adds the target if unknown — page targets become [Tab]s, everything else a plain connection —
     * or updates the [Target.TargetInfo] of the existing entry. Dedupes by `targetId` so a target
     * discovered by both [updateTargets] and a `targetCreated` event can't appear twice, and so page
     * targets are consistently [Tab]s (ISSUE-6).
     *
     * Must be called while holding [updateTargetInfoMutex].
     */
    private fun upsertTarget(targetInfo: Target.TargetInfo) {
        if (detached) return
        val existing = mutableTargets.firstOrNull { it.targetId == targetInfo.targetId }
        if (existing != null) {
            existing.targetInfo = targetInfo
        } else {
            val wsUrl = endpoint.webSocketUrl("/devtools/${targetInfo.type}/${targetInfo.targetId}")
            val created = if (targetInfo.type == "page") createTab(wsUrl, targetInfo)
            else createConnection(wsUrl, targetInfo)
            mutableTargets.add(created)
            logger.debug("target added => $created")
        }
        publishTargetsSnapshot()
    }

    /** Publishes an immutable copy of [mutableTargets]. Must be called while holding the mutex. */
    private fun publishTargetsSnapshot() {
        targetsSnapshot = mutableTargets.toList()
    }

    private fun findPageTab(predicate: (Tab) -> Boolean): Tab? =
        targetsSnapshot.filterIsInstance<Tab>().firstOrNull { it.type == "page" && predicate(it) }

    /**
     * Waits for a page [Tab] matching [predicate] to appear in the registry, instead of assuming it
     * is already present. The matching `Tab` is only registered once the asynchronous `targetCreated`
     * event is processed, which races `createTarget()` returning (ISSUE-8).
     */
    private suspend fun awaitPageTab(timeoutMillis: Long, predicate: (Tab) -> Boolean): Tab =
        withTimeoutOrNull(timeoutMillis) {
            var found = findPageTab(predicate)
            while (found == null) {
                delay(TARGET_POLL_INTERVAL_MS)
                found = findPageTab(predicate)
            }
            found
        } ?: throw IllegalStateException("Timed out waiting for a page target after ${timeoutMillis}ms")

    /**
     * Best-effort wait, during [start], for the initial page [Tab] to be registered, so `mainTab`
     * (and tests built on `browser.mainTab`) are ready when `start()` returns instead of racing the
     * asynchronous target discovery (ISSUE-6 residual). Re-runs [updateTargets] each poll so it
     * works whether or not auto-discovery events are enabled. Does NOT throw on timeout — a browser
     * may legitimately have no page yet, in which case `mainTab` stays null as before.
     */
    internal suspend fun awaitInitialPageTab() {
        withTimeoutOrNull(TARGET_WAIT_TIMEOUT_MS) {
            while (findPageTab { true } == null) {
                delay(TARGET_POLL_INTERVAL_MS)
                updateTargets()
            }
        }
    }

    override suspend fun wait(timeout: Long): Browser {
        delay(timeout)
        return this
    }

    override suspend fun get(url: String, newTab: Boolean, newWindow: Boolean): Tab {
        val connection = connection ?: error("Browser not yet started. Call start() first")

        val future = CompletableDeferred<Target.TargetInfoChangedParameter>()

        val job = coroutineScope.launch {
            connection.target.targetInfoChanged.collect {
                if (future.isCompleted) return@collect
                if (it.targetInfo.url != "about:blank" || (url == "about:blank" && it.targetInfo.url == "about:blank")) {
                    future.complete(it)
                }
            }
        }

        val connectionTab = if (newTab || newWindow) {
            val targetId = connection.target.createTarget(
                url = url,
                newWindow = newWindow,
                enableBeginFrameControl = true
            )
            awaitPageTab(TARGET_WAIT_TIMEOUT_MS) { it.targetId == targetId.targetId }.also {
                if (it is OwnedConnection) it.owner = this
            }
        } else {
            awaitPageTab(TARGET_WAIT_TIMEOUT_MS) { true }.also {
                it.page.navigate(url)
                if (it is OwnedConnection) it.owner = this
            }
        }

        // Wait for the target info to be updated (but with a timeout so we don't block indefinitely nor crash)
        withTimeoutOrNull(10_000) {
            future.await()
        }
        job.cancel()

        return connectionTab
    }

    override suspend fun start(): Browser {
        process?.let {
            if (process?.isAlive() == false) return restart()
            logger.warn("Ignored! Browser is already running.")
            return this
        }

        val connectExisting = config.browserUrl != null || config.browserUrlResolver != null ||
            (config.host != null && config.port != null)

        if (!connectExisting) {
            config.host = "127.0.0.1"
            config.port = freePort()
        }

        // handle extensions if any
        config.extensions.takeIf { it.isNotEmpty() }?.let {
            config.addArgument("--load-extension=${it.joinToString(",")}")
        }

        config.lang?.let {
            config.addArgument("--lang=$it")
        }

        if (!connectExisting) {
            val exe = config.browserExecutablePath

            logger.info("BROWSER EXECUTABLE PATH: $exe")
            if (!exists(exe)) throw BrowserExecutableNotFoundException()

            val params = config().toMutableList()
            params.add("about:blank")

            logger.info("starting\n\texecutable :$exe\n\narguments:\n${params.joinToString("\n\t")}")

            // config() above created the temporary profile, if any: from here on it is ours to delete.
            if (config.createdTemporaryProfile) temporaryProfile = config.userDataDir
            @Suppress("TooGenericExceptionCaught") // cleans up whatever made the launch fail, then rethrows it
            val launched = try {
                startProcess(exe, params)
            } catch (e: Throwable) {
                cleanUpAfter(e) { cleanupTemporaryProfile() }
                throw e
            }
            process = launched
            temporaryProfileUser = launched
            launchedProcess = true
            // Only a browser kdriver launched: one it merely connected to (browserUrl, or host and
            // port) may be shared or owned by something else, so the exit hook must not close it.
            StartedBrowsers.register(this)
        }

        logger.info("Browser process started with PID: ${process?.pid()}")
        resolvedBrowserUrl = config.browserUrlResolver?.invoke()?.also(DevToolsEndpoint::validateBrowserUrl)
        if (resolvedBrowserUrl == null && config.browserUrl == null && config.port == null) error("Port not set")
        http = HTTPApi(endpoint.httpBaseUrl, config.connectionHeaders)

        delay(config.browserConnectionTimeout)
        val connected = awaitConnection(config.browserConnectionMaxTries, config.browserConnectionTimeout) {
            testConnection()
        }
        if (connected) logger.info("Connection to browser established")

        val info = info ?: run {
            // Say what actually failed. Without this the only visible symptom is a 30s wait and a
            // generic exception, which cannot distinguish "nothing is listening on that port" (the
            // browser never opened it) from "something answers but not what we expect" (a stale or
            // foreign process holds it) — two very different causes.
            val waitedMs = config.browserConnectionTimeout * (config.browserConnectionMaxTries + 1)
            val stderr = process?.readStderrSnapshot()
            logger.error(
                browserStartFailureMessage(
                    endpoint = resolvedBrowserUrl ?: config.browserUrl ?: "${config.host}:${config.port}",
                    waitedMs = waitedMs,
                    fate = processFate(process?.pid(), process?.isAlive() ?: false, process?.exitCodeOrNull()),
                    lastConnectionError = lastConnectionError,
                    stderr = stderr,
                )
            )
            stop()
            throw FailedToConnectToBrowserException()
        }

        logger.info("Connected to browser at ${info.webSocketDebuggerUrl}")
        val connection = createConnection(info.webSocketDebuggerUrl)
        this.connection = connection

        if (config.autoDiscoverTargets) {
            logger.info("Enabling autodiscover targets")
            // Resolved once, before the collectors start: on a multi-threaded dispatcher they would otherwise
            // all build and cache the domain at the same time, on a map that is not thread-safe.
            val target = connection.target
            coroutineScope.launch {
                target.targetInfoChanged.collect(::handleTargetUpdate)
            }
            coroutineScope.launch {
                target.targetCreated.collect(::handleTargetUpdate)
            }
            coroutineScope.launch {
                target.targetDestroyed.collect(::handleTargetUpdate)
            }
            coroutineScope.launch {
                target.targetCrashed.collect(::handleTargetUpdate)
            }

            target.setDiscoverTargets(discover = true)
            // The event collectors above survive a reconnect (they read the connection's shared flow),
            // but the new CDP session won't emit target events until discovery is re-enabled on it.
            connection.registerReconnectRestore("targetDiscovery") {
                target.setDiscoverTargets(discover = true)
            }
        }

        updateTargets()
        // Ensure the initial page target is registered before returning, so mainTab is ready
        // (closes the residual ISSUE-6 startup race that flakes browser.mainTab ?: error(...)).
        awaitInitialPageTab()
        return this
    }

    /**
     * Starts a new browser on the same configuration, because this one's process has died.
     *
     * The new browser runs on the same profile, so it takes over deleting it (its configuration, a
     * copy of this one, says the profile is a temporary one kdriver created): this one must no longer
     * delete it, nor be stopped on exit.
     */
    @Suppress("TooGenericExceptionCaught") // cleans up whatever made the relaunch fail, then rethrows it
    private suspend fun restart(): Browser {
        val inherited = temporaryProfile
        temporaryProfile = null
        temporaryProfileUser = null
        StartedBrowsers.unregister(this)
        val restarted = try {
            relaunch(config.copy().apply {
                // The host and port start() assigned to the dead process: the new browser gets its own.
                // Kept, they would make it connect to that dead port instead of launching a browser.
                host = null
                port = null
            })
        } catch (e: Throwable) {
            // Nothing runs on the profile anymore: this browser's process is dead and the new one failed.
            temporaryProfile = inherited
            cleanUpAfter(e) { cleanupTemporaryProfile() }
            throw e
        }
        return restarted
    }

    /** Launches the browser that replaces this one in [restart]; overridden by tests to make it fail. */
    internal open suspend fun relaunch(config: Config): DefaultBrowser =
        create(coroutineScope, config, ::DefaultBrowser)

    private suspend fun handleTargetUpdate(event: Any) = updateTargetInfoMutex.withLock {
        when (event) {
            // Both create and info-changed go through the same dedupe-by-targetId upsert, so an
            // info-changed for an as-yet-unregistered target registers it rather than being dropped.
            is Target.TargetInfoChangedParameter -> upsertTarget(event.targetInfo)
            is Target.TargetCreatedParameter -> upsertTarget(event.targetInfo)

            is Target.TargetDestroyedParameter -> {
                val current = mutableTargets.firstOrNull { it.targetId == event.targetId } ?: run {
                    logger.warn("TargetDestroyedParameter: Target with ID ${event.targetId} not found in current targets.")
                    return@withLock
                }
                logger.debug("target removed => $current")
                mutableTargets.remove(current)
                publishTargetsSnapshot()
            }

            is Target.TargetCrashedParameter -> {
                logger.warn("target crashed: ${event.targetId}")
            }
        }
    }

    override suspend fun testConnection(): Boolean {
        val http = http ?: error("HTTPApi not initialized")
        return try {
            val version = http.get<ContraDict>("version")
            // The browser advertises its own listening address, unreachable behind a reverse proxy.
            info = version.copy(
                webSocketDebuggerUrl = endpoint.rewriteWebSocketDebuggerUrl(version.webSocketDebuggerUrl)
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastConnectionError = e
            logger.debug("Could not start: ${e.message}")
            false
        }
    }

    override suspend fun stop() {
        logger.info("Stopping browser process with PID: ${process?.pid()}")
        // Each step runs even if an earlier one failed or was cancelled: a graceful close that throws
        // must not leave the process running nor its profile on disk. The first failure is rethrown.
        runEach(
            { closeGracefully() },
            {
                // Not cancellable, so a stop() called from the `finally` of a cancelled coroutine still
                // kills the process and deletes the profile.
                withContext(NonCancellable) {
                    runEach(
                        { killProcess() },
                        { connection?.also { connection = null }?.close() },
                        { http?.also { http = null }?.close() },
                        { deleteProfileOnStop() },
                    )
                }
            },
            {
                // Last, since it may be the caller's own scope.
                logger.debug("Canceling coroutine scope...")
                coroutineScope.cancel()
            },
        )
        logger.info("Browser process stopped")
    }

    private suspend fun closeGracefully() {
        logger.debug("Closing browser gracefully...")
        try {
            withTimeoutOrNull(5.seconds) { connection?.browser?.close() }
        } catch (e: IOException) {
            // Nothing answers: the browser already died (crashed, or killed from outside). Its process
            // and its profile are still dealt with afterwards.
            logger.debug("Could not close the browser gracefully: ${e.message}")
        } catch (e: ConnectionClosedException) {
            // The same, once the connection has given up on every send attempt.
            logger.debug("Could not close the browser gracefully: ${e.message}")
        }
    }

    private suspend fun killProcess() {
        logger.debug("Killing browser process...")
        // Wait for it to actually be gone, don't just ask. destroy() returns immediately and does not
        // reach the browser's child processes, which keep open handles on the profile directory — a
        // browser started on the same --user-data-dir right after would hang before opening its debug
        // port, and the start would time out for no visible reason.
        val process = process ?: return
        if (!process.destroyAndAwaitExit()) {
            // Kept, so that a later stop() (the exit hook's, since the browser stays registered with
            // its profile) tries to kill it again.
            logger.warn("Browser process ${process.pid()} still alive after kill")
            return
        }
        this.process = null
    }

    private suspend fun deleteProfileOnStop() {
        // No further wait: the process has just been waited for, and killed if it lingered. If the
        // kill failed, the profile is kept, since the process may still be writing to it.
        cleanupTemporaryProfile(releaseTimeoutMillis = 0)
        // Still registered if the profile could not be deleted, so the exit hook tries again.
        if (temporaryProfile == null) StartedBrowsers.unregister(this)
    }

    override suspend fun detach() {
        logger.info("Detaching from browser at ${info?.webSocketDebuggerUrl}")
        // Only client-side teardown: no Browser.close, no process kill. Forgetting the process also
        // keeps the shutdown hook from stopping a browser we chose to leave running. Its temporary
        // profile is kept too, since the browser still runs on it.
        process = null
        StartedBrowsers.unregister(this)
        val targets = updateTargetInfoMutex.withLock {
            detached = true
            mutableTargets.toList().also {
                mutableTargets.clear()
                publishTargetsSnapshot()
            }
        }
        targets.forEach { it.close() }
        connection?.close()
        connection = null
        http?.close()
        http = null
        coroutineScope.cancel()
        logger.info("Detached from browser")
    }

    override suspend fun cleanupTemporaryProfile() = cleanupTemporaryProfile(profileReleaseTimeoutMillis)

    private suspend fun cleanupTemporaryProfile(releaseTimeoutMillis: Long) = temporaryProfileMutex.withLock {
        val profile = temporaryProfile ?: return@withLock
        // The browser keeps writing to its profile while it shuts down: deleting it earlier would race
        // those writes, and leave files (or recreated directories) behind.
        val user = temporaryProfileUser
        if (user != null && !user.awaitExit(releaseTimeoutMillis)) {
            logger.warn("Not deleting temporary profile $profile: browser process ${user.pid()} is still running")
            return@withLock
        }
        if (deleteProfile(profile)) {
            logger.debug("Deleted temporary profile $profile")
            temporaryProfile = null
            temporaryProfileUser = null
        } else {
            logger.warn("Could not delete temporary profile $profile")
        }
    }

    private suspend fun getTargets(): List<Target.TargetInfo> {
        val connection = this.connection
            ?: error("Browser not yet started. Use browser.start() first.")
        val info = connection.target.getTargets()
        return info.targetInfos
    }

    override suspend fun updateTargets() {
        // Fetch outside the lock (it's a network round-trip), then apply atomically (ISSUE-5).
        val targetInfos = getTargets()
        updateTargetInfoMutex.withLock {
            targetInfos.forEach { upsertTarget(it) }
        }

        yield() // equivalent to asyncio.sleep(0)
    }

}
