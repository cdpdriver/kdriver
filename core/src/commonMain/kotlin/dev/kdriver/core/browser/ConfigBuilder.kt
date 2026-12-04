package dev.kdriver.core.browser

import dev.kdriver.core.browser.Config.Defaults
import io.ktor.client.*
import kotlinx.io.files.Path

/**
 * Builder class for creating Config instances using Kotlin DSL syntax.
 *
 * Example usage:
 * ```
 * val config = config {
 *     headless = true
 *     userAgent = "Custom Agent"
 *     sandbox = false
 * }
 * ```
 */
class ConfigBuilder {

    var userDataDir: Path? = null
    var headless: Boolean = Defaults.HEADLESS
    var userAgent: String? = null
    var browserExecutablePath: Path? = null
    var browserArgs: List<String>? = null
    var sandbox: Boolean = Defaults.SANDBOX
    var lang: String? = null
    var host: String? = null
    var port: Int? = null
    var expert: Boolean = Defaults.EXPERT
    var browserConnectionTimeout: Long = Defaults.BROWSER_CONNECTION_TIMEOUT
    var browserConnectionMaxTries: Int = Defaults.BROWSER_CONNECTION_MAX_TRIES
    var commandTimeout: Long = Defaults.COMMAND_TIMEOUT
    /**
     * How long, in milliseconds, the connection must receive nothing before it counts as idle.
     */
    var timeBeforeConsideredIdle: Long = Defaults.TIME_BEFORE_CONSIDERED_IDLE
    var autoDiscoverTargets: Boolean = Defaults.AUTO_DISCOVER_TARGETS
    var debugStringLimit: Int = Defaults.DEBUG_STRING_LIMIT

    /**
     * Address of an already running browser to connect to. See [Config.browserUrl].
     */
    var browserUrl: String? = null

    /**
     * Extra HTTP headers sent to the browser's DevTools endpoints. See [Config.connectionHeaders].
     */
    var connectionHeaders: Map<String, String> = emptyMap()

    /**
     * Client the WebSocket connections to the browser are opened with. See [Config.webSocketClient].
     */
    var webSocketClient: HttpClient? = null

    /**
     * Where the browser is reached, asked again each time kdriver connects to it. See [Config.browserUrlResolver].
     */
    var browserUrlResolver: (suspend () -> String)? = null

    /**
     * Builds the Config instance with the configured parameters.
     */
    fun build(): Config {
        return Config(
            userDataDir = userDataDir,
            headless = headless,
            userAgent = userAgent,
            browserExecutablePath = browserExecutablePath,
            browserArgs = browserArgs,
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
        ).also {
            it.webSocketClient = webSocketClient
            it.browserUrlResolver = browserUrlResolver
        }
    }
}
