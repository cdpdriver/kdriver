package dev.kdriver.core.browser

import io.ktor.http.*

/**
 * Where the browser's DevTools endpoints are reached: the HTTP base used for `/json/…` requests,
 * and the base the WebSocket connections are opened on.
 *
 * Built from [Config.browserUrl] when it is set — a browser behind a reverse proxy, possibly over
 * TLS and under a path prefix — or else from [Config.host] and [Config.port], as before. Built from
 * the address [Config.browserUrlResolver] returns when that is set, each time it is asked.
 */
internal class DevToolsEndpoint private constructor(
    /** HTTP(S) base address, always ending with `/`. */
    val httpBaseUrl: String,
    /** WS(S) base address without a trailing `/`. */
    private val webSocketBaseUrl: String,
    /** Whether the `webSocketDebuggerUrl` advertised by the browser must be moved onto [webSocketBaseUrl]. */
    private val rewritesAdvertisedUrls: Boolean,
) {

    /**
     * The WebSocket URL of a DevTools [path] (`/devtools/page/<id>`, …) on this endpoint.
     */
    fun webSocketUrl(path: String): String = webSocketBaseUrl + "/" + path.trimStart('/')

    /**
     * Moves the `webSocketDebuggerUrl` advertised by the browser onto this endpoint.
     *
     * The browser builds that URL from its own listening address, which a client behind a reverse
     * proxy cannot reach: only its path (and query, if any) is kept. Without [Config.browserUrl] the
     * advertised URL is returned unchanged, and so is one already on this endpoint.
     */
    fun rewriteWebSocketDebuggerUrl(advertised: String): String =
        // Already on this endpoint, e.g. rewritten by the proxy itself: prefixing again would break it.
        if (!rewritesAdvertisedUrls || advertised.startsWith("$webSocketBaseUrl/")) advertised
        else webSocketUrl(Url(advertised).encodedPathAndQuery)

    /**
     * Moves [webSocketUrl], a DevTools WebSocket URL on any address, onto this endpoint.
     *
     * Only its DevTools path (from the last `/devtools/` on, so a path prefix of the old address is
     * dropped rather than repeated) and its query are kept. A URL without `/devtools/` keeps its
     * whole path.
     */
    fun moveWebSocketUrl(webSocketUrl: String): String {
        // Read off the text rather than a parsed URL: the address being left may not even parse (no host or port).
        val devToolsPath = webSocketUrl.substringBefore('?').lastIndexOf(DEVTOOLS_PATH)
        return webSocketUrl(
            if (devToolsPath >= 0) webSocketUrl.substring(devToolsPath)
            else Url(webSocketUrl).encodedPathAndQuery
        )
    }

    companion object {

        private const val DEVTOOLS_PATH = "/devtools/"

        /**
         * Checks that [browserUrl] can serve as a base address: `http` or `https`, and nothing the
         * appended `json/…` and `devtools/…` paths would end up inside of (query, fragment), nor
         * credentials, which belong in [Config.connectionHeaders].
         *
         * @throws IllegalArgumentException if it cannot.
         */
        fun validateBrowserUrl(browserUrl: String) {
            val scheme = browserUrl.substringBefore("://", missingDelimiterValue = "").lowercase()
            require(scheme == "http" || scheme == "https") {
                "browserUrl must be an http:// or https:// URL, got \"$browserUrl\""
            }
            val url = Url(browserUrl)
            require(url.encodedQuery.isEmpty() && url.fragment.isEmpty()) {
                "browserUrl must not have a query or a fragment, got \"$browserUrl\""
            }
            require(url.user == null && url.password == null) {
                "browserUrl must not embed credentials, pass them in connectionHeaders instead"
            }
        }

        fun from(config: Config): DevToolsEndpoint =
            config.browserUrl?.let(::fromBrowserUrl) ?: DevToolsEndpoint(
                httpBaseUrl = "http://${config.host}:${config.port}/",
                webSocketBaseUrl = "ws://${config.host}:${config.port}",
                rewritesAdvertisedUrls = false,
            )

        /**
         * The endpoint of a browser reached at [browserUrl], in the format of [Config.browserUrl].
         *
         * @throws IllegalArgumentException if [browserUrl] is not a valid base address (see [validateBrowserUrl]).
         */
        fun fromBrowserUrl(browserUrl: String): DevToolsEndpoint {
            validateBrowserUrl(browserUrl)
            val http = URLBuilder(browserUrl.trimEnd('/'))
            val webSocket = URLBuilder(http).apply {
                protocol = if (http.protocol == URLProtocol.HTTPS) URLProtocol.WSS else URLProtocol.WS
            }
            return DevToolsEndpoint(
                httpBaseUrl = http.buildString() + "/",
                webSocketBaseUrl = webSocket.buildString(),
                rewritesAdvertisedUrls = true,
            )
        }

    }

}
