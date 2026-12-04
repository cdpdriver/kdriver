package dev.kdriver.core.browser

import dev.kdriver.core.exceptions.NoBrowserExecutablePathException
import io.ktor.client.*
import io.ktor.util.logging.*
import kotlinx.io.files.Path

class Config(
    userDataDir: Path? = null,
    val headless: Boolean = Defaults.HEADLESS,
    val userAgent: String? = null,
    browserExecutablePath: Path? = null,
    browserArgs: List<String>? = null,
    sandbox: Boolean = Defaults.SANDBOX,
    val lang: String? = null,
    var host: String? = null,
    var port: Int? = null,
    val expert: Boolean = Defaults.EXPERT,
    val browserConnectionTimeout: Long = Defaults.BROWSER_CONNECTION_TIMEOUT,
    val browserConnectionMaxTries: Int = Defaults.BROWSER_CONNECTION_MAX_TRIES,
    val commandTimeout: Long = Defaults.COMMAND_TIMEOUT,
    /**
     * How long, in milliseconds, the connection must receive nothing before it counts as idle.
     */
    val timeBeforeConsideredIdle: Long = Defaults.TIME_BEFORE_CONSIDERED_IDLE,
    val autoDiscoverTargets: Boolean = Defaults.AUTO_DISCOVER_TARGETS,
    val debugStringLimit: Int = Defaults.DEBUG_STRING_LIMIT,
    /**
     * Address of an already running browser to connect to, instead of launching one — typically a
     * browser reached through a reverse proxy, possibly over TLS and under a path prefix:
     * `https://example.com/browser`.
     *
     * The DevTools HTTP endpoints are requested below it (`https://example.com/browser/json/version`)
     * and the WebSocket connections use the same address with the matching scheme (`ws` for `http`,
     * `wss` for `https`). The `webSocketDebuggerUrl` the browser advertises (which names its own,
     * internal, host and port) is rewritten onto this address, keeping only its path.
     *
     * Must be an `http://` or `https://` URL, without query, fragment or credentials (put those in
     * [connectionHeaders]). Takes precedence over [host] and [port]. When null (the
     * default), [host] and [port] are used as before.
     *
     * A browser executable is still looked up when the configuration is created; on a machine
     * without one, pass any [browserExecutablePath]: it is only used to launch a browser.
     */
    val browserUrl: String? = null,
    /**
     * Extra HTTP headers sent with every request to the browser's DevTools endpoints: the HTTP
     * `/json/…` requests and the WebSocket handshakes. Useful to authenticate against a reverse proxy
     * in front of the browser, e.g. `mapOf("Authorization" to "Bearer …")`. Empty by default.
     */
    val connectionHeaders: Map<String, String> = emptyMap(),
) {

    private val logger = KtorSimpleLogger("dev.kdriver.core.browser.Config")

    private var _userDataDir: Path? = null
    private var _customDataDir: Boolean = false

    /**
     * True when [userDataDir] is a temporary profile kdriver created (no directory was given), and it
     * has been created already.
     *
     * Carried over by [copy], like [userDataDir] itself: the browser kdriver launches on such a
     * profile deletes it when it stops, whichever copy of the configuration created it. Otherwise a profile
     * created before the browser copied its configuration (for instance by reading [userDataDir]
     * first) would never be deleted.
     */
    internal val createdTemporaryProfile: Boolean
        get() = _userDataDir != null && !_customDataDir

    private val _browserArgs: MutableList<String> = browserArgs?.toMutableList() ?: mutableListOf()
    internal val _extensions: MutableList<Path> = mutableListOf()

    val browserExecutablePath: Path = browserExecutablePath
        ?: defaultBrowserSearchConfig().findBrowserExecutable()
        ?: throw NoBrowserExecutablePathException()

    var sandbox: Boolean = sandbox
        private set

    init {
        browserUrl?.let(DevToolsEndpoint::validateBrowserUrl)
        if (isPosix() && isRoot() && sandbox) {
            logger.info("Detected root usage, auto disabling sandbox mode")
            this.sandbox = false
        }
        userDataDir?.let {
            this.userDataDir = it
        }
    }

    /**
     * The browser profile directory.
     *
     * When none is given, the first read creates a temporary `kdriver_*` directory, which the browser
     * kdriver launches on it deletes when it stops. A directory given here is never deleted.
     */
    var userDataDir: Path
        get() {
            if (_userDataDir == null) {
                _userDataDir = tempProfileDir()
                _customDataDir = false
            }
            return _userDataDir!!
        }
        set(value) {
            _userDataDir = value
            _customDataDir = true
        }

    val usesCustomDataDir: Boolean
        get() = _customDataDir

    /**
     * Client the WebSocket connections to the browser are opened with. It must have the
     * [io.ktor.client.plugins.websocket.WebSockets] plugin installed.
     *
     * When null (the default), every connection uses one client shared by the whole process, created on first use
     * and never closed. A client set here is shared by all the connections of the browser, and never closed by
     * kdriver: close it yourself once you no longer need it.
     */
    var webSocketClient: HttpClient? = null

    /**
     * Where the browser is reached, asked again each time kdriver connects to it: for a browser
     * behind a proxy or a relay whose address can change while the browser keeps running.
     *
     * When set, kdriver calls it for the address of the browser, in the format of [browserUrl], and
     * uses what it returns at that moment:
     * - once when [DefaultBrowser.start] reaches the DevTools HTTP endpoint (`/json/version`);
     * - before every WebSocket connection, of the browser itself and of each of its targets (pages,
     *   iframes, workers…): the first one, and each new one opened after the previous one went away.
     *
     * Each connection keeps its DevTools path (`/devtools/page/<id>`, …) and moves to the returned
     * address. An open connection is never moved: a new address only applies to the next connection.
     * A transport injected by overriding [dev.kdriver.core.connection.DefaultConnection.createTransport]
     * follows it by asking [dev.kdriver.core.connection.DefaultConnection.resolveWebSocketUrl] when it
     * connects.
     * Like [browserUrl], setting it means connecting to an already running browser rather than
     * launching one, and it takes precedence over [browserUrl], [host] and [port].
     *
     * The address must lead to the same browser: the DevTools paths kdriver keeps name its targets.
     * [Browser.testConnection] keeps using the address [DefaultBrowser.start] got.
     *
     * What it throws is thrown by the command that needed the connection, and it is asked again on the
     * next one. An address that is not a valid [browserUrl] fails the same way, with an
     * [IllegalArgumentException]. It may be called concurrently, by several connections at once, and
     * should return promptly: it runs while a connection is being opened, which holds back every
     * command of that connection.
     *
     * Null by default: the address is fixed when the configuration is created, as before.
     */
    var browserUrlResolver: (suspend () -> String)? = null

    private val defaultBrowserArgs: List<String> = listOf(
        "--remote-allow-origins=*",
        "--no-first-run",
        "--no-service-autorun",
        "--no-default-browser-check",
        "--homepage=about:blank",
        "--no-pings",
        "--password-store=basic",
        "--disable-infobars",
        "--disable-breakpad",
        "--disable-component-update",
        "--disable-backgrounding-occluded-windows",
        "--disable-renderer-backgrounding",
        "--disable-background-networking",
        "--disable-dev-shm-usage",
        "--disable-features=IsolateOrigins,DisableLoadExtensionCommandLineSwitch,site-per-process",
        "--disable-session-crashed-bubble",
        "--disable-search-engine-choice-screen"
    )

    val browserArgs: List<String>
        get() = (defaultBrowserArgs + _browserArgs).distinct().sorted()

    val extensions: List<Path>
        get() = _extensions.toList()

    operator fun invoke(): List<String> {
        val args = mutableListOf<String>()
        args.addAll(defaultBrowserArgs)
        args.add("--user-data-dir=$userDataDir")
        if (expert) {
            args.addAll(listOf("--disable-web-security", "--disable-site-isolation-trials"))
        }
        args.addAll(_browserArgs.filter { it !in args })
        if (headless) args.add("--headless=new")
        if (!sandbox) args.add("--no-sandbox")
        userAgent?.let { args.add("--user-agent=$it") }
        host?.let { args.add("--remote-debugging-host=$it") }
        port?.let { args.add("--remote-debugging-port=$it") }
        return args
    }

    /**
     * Returns an independent copy of this configuration.
     *
     * [DefaultBrowser.start] resolves and stores runtime state on the config it is given — it writes
     * [host] and [port], and appends `--load-extension` / `--lang` arguments. Handing the same
     * instance to a second browser would therefore make that browser take the `connectExisting`
     * branch: it would never launch a browser process at all, and would instead try to talk to the
     * previous one's now-dead port. [DefaultBrowser] copies its config on construction so that
     * callers can safely reuse (and retry with) the same [Config] instance.
     *
     * The copy is deep where it matters: the argument and extension lists are duplicated, so
     * mutating one config never affects the other.
     *
     * A temporary profile this config already created is shared with the copy, not duplicated: the
     * browser kdriver launches on it deletes it when it stops (see [Browser.cleanupTemporaryProfile]).
     */
    fun copy(): Config = Config(
        // Pass the already-resolved executable so the copy does not re-run the disk search.
        browserExecutablePath = browserExecutablePath,
        headless = headless,
        userAgent = userAgent,
        // _browserArgs, not the browserArgs getter: the getter prepends defaultBrowserArgs, which
        // would end up duplicated into the copy's own arg list.
        browserArgs = _browserArgs.toList(),
        sandbox = sandbox,
        lang = lang,
        host = host,
        port = port,
        expert = expert,
        browserConnectionTimeout = browserConnectionTimeout,
        browserConnectionMaxTries = browserConnectionMaxTries,
        commandTimeout = commandTimeout,
        timeBeforeConsideredIdle = timeBeforeConsideredIdle,
        autoDiscoverTargets = autoDiscoverTargets,
        debugStringLimit = debugStringLimit,
        browserUrl = browserUrl,
        connectionHeaders = connectionHeaders,
    ).also { copy ->
        // Copy the backing field, never the userDataDir getter: reading it would materialise a
        // temporary profile directory on a config that may never be started.
        copy._userDataDir = _userDataDir
        copy._customDataDir = _customDataDir
        copy._extensions.addAll(_extensions)
        copy.webSocketClient = webSocketClient
        copy.browserUrlResolver = browserUrlResolver
    }

    fun addArgument(arg: String) {
        val forbiddenArgs = listOf("headless", "data-dir", "data_dir", "no-sandbox", "no_sandbox", "lang")
        if (forbiddenArgs.any { arg.contains(it, ignoreCase = true) }) {
            throw IllegalArgumentException("\"$arg\" not allowed. Please use one of the attributes of the Config object to set it")
        }
        _browserArgs.add(arg)
    }

    object Defaults {
        const val HEADLESS: Boolean = false
        const val SANDBOX: Boolean = true
        const val EXPERT: Boolean = false
        const val BROWSER_CONNECTION_TIMEOUT: Long = 500
        const val BROWSER_CONNECTION_MAX_TRIES: Int = 60

        /**
         * Default maximum time, in milliseconds, to wait for a CDP command response before
         * throwing a [dev.kdriver.core.exceptions.CommandTimeoutException]. A value <= 0 disables
         * the timeout (wait indefinitely).
         */
        const val COMMAND_TIMEOUT: Long = 30_000

        /**
         * How long, in milliseconds, the connection must receive nothing before it counts as idle.
         */
        const val TIME_BEFORE_CONSIDERED_IDLE: Long = 100

        /**
         * Default upper bound, in milliseconds, on how long
         * [dev.kdriver.core.connection.Connection.wait] will watch for the connection to go idle.
         *
         * A page can stream events indefinitely (polling, server-sent events, ads, a refreshing
         * interstitial), in which case idleness never arrives. That is not an error — waiting is
         * best-effort — so past this bound `wait` simply stops watching and returns.
         */
        const val IDLE_WAIT_TIMEOUT: Long = 10_000
        const val AUTO_DISCOVER_TARGETS: Boolean = true
        const val DEBUG_STRING_LIMIT: Int = 128
    }

}
