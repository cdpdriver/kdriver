package dev.kdriver.core.browser

import dev.kdriver.cdp.CommandMode
import dev.kdriver.cdp.Serialization
import dev.kdriver.cdp.domain.Target
import dev.kdriver.core.connection.AnsweringTransport
import dev.kdriver.core.connection.Connection
import dev.kdriver.core.connection.DefaultConnection
import dev.kdriver.core.connection.WebSocketTransport
import dev.kdriver.core.exceptions.FailedToConnectToBrowserException
import dev.kdriver.core.tab.DefaultTab
import dev.kdriver.core.tab.Tab
import io.ktor.util.logging.Logger
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.io.InputStream
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [Config.browserUrl], [Config.browserUrlResolver] and [Config.connectionHeaders] reach the connections
 * [DefaultBrowser] opens. Driven without a real browser.
 */
class BrowserUrlWiringTest {

    private val chrome = Path("/fake/chrome")

    private fun pageInfo(id: String) = Target.TargetInfo(
        targetId = id,
        type = "page",
        title = "",
        url = "about:blank",
        attached = true,
        canAccessOpener = false,
    )

    private class FakeConnection(
        scope: CoroutineScope,
        val targetInfos: List<Target.TargetInfo>,
    ) : DefaultConnection("ws://stub/devtools/browser/stub", scope) {
        override suspend fun callCommand(method: String, parameter: JsonElement?, mode: CommandMode): JsonElement? =
            when (method) {
                "Target.getTargets" ->
                    Serialization.json.encodeToJsonElement(Target.GetTargetsReturn(targetInfos = targetInfos))
                else -> null
            }
    }

    /** Records the WebSocket URL each tab would be opened on, without opening it. */
    private class RecordingBrowser(scope: CoroutineScope, config: Config) : DefaultBrowser(scope, config) {
        val tabUrls = mutableListOf<String>()
        override fun createTab(websocketUrl: String, targetInfo: Target.TargetInfo): Tab {
            tabUrls += websocketUrl
            return super.createTab(websocketUrl, targetInfo)
        }
    }

    /** A tab that records the URL each of its sessions is opened on, over an [AnsweringTransport]. */
    private class RecordingTab(
        websocketUrl: String,
        scope: CoroutineScope,
        targetInfo: Target.TargetInfo,
        owner: Browser,
    ) : DefaultTab(websocketUrl, scope, targetInfo, owner) {
        val openedUrls = mutableListOf<String>()

        override fun createTransport(): WebSocketTransport =
            AnsweringTransport(onConnect = { openedUrls += resolveWebSocketUrl() })
    }

    /** Records the URL each target would be opened on, and the tabs it creates. */
    private class ResolvingBrowser(scope: CoroutineScope, config: Config) : DefaultBrowser(scope, config) {
        val createdTabs = mutableListOf<RecordingTab>()
        var browserConnection: Connection? = null

        override fun createConnection(websocketUrl: String, targetInfo: Target.TargetInfo?): Connection =
            browserConnection ?: super.createConnection(websocketUrl, targetInfo)

        override fun createTab(websocketUrl: String, targetInfo: Target.TargetInfo): Tab =
            RecordingTab(websocketUrl, coroutineScope, targetInfo, this).also { createdTabs += it }
    }

    @Test
    fun targets_areOpenedOnTheBrowserUrl() = runTest {
        val browser = RecordingBrowser(
            this,
            Config(
                browserExecutablePath = chrome,
                browserUrl = "https://example.com/team/one",
                autoDiscoverTargets = false,
            ),
        )
        browser.connection = FakeConnection(this, listOf(pageInfo("t1")))

        browser.updateTargets()

        assertEquals(listOf("wss://example.com/team/one/devtools/page/t1"), browser.tabUrls)
    }

    @Test
    fun targets_withoutBrowserUrl_stayOnHostAndPort() = runTest {
        val browser = RecordingBrowser(
            this,
            Config(browserExecutablePath = chrome, host = "127.0.0.1", port = 9222, autoDiscoverTargets = false),
        )
        browser.connection = FakeConnection(this, listOf(pageInfo("t1")))

        browser.updateTargets()

        assertEquals(listOf("ws://127.0.0.1:9222/devtools/page/t1"), browser.tabUrls)
    }

    @Test
    fun targets_askTheResolverWhenTheyConnect_eachOnItsOwnPath() = runTest {
        var asked = 0
        val browser = ResolvingBrowser(
            backgroundScope,
            Config(browserExecutablePath = chrome, autoDiscoverTargets = false).apply {
                browserUrlResolver = {
                    asked++
                    "https://relay$asked.example.com/team/one"
                }
            },
        )
        browser.connection = FakeConnection(this, listOf(pageInfo("t1"), pageInfo("t2")))

        browser.updateTargets()
        assertEquals(0, asked, "discovering a target must not connect to it")

        browser.createdTabs.forEach { it.callCommand("Runtime.enable", null, CommandMode.ONE_SHOT) }

        assertEquals(2, asked)
        assertEquals(
            listOf(
                listOf("wss://relay1.example.com/team/one/devtools/page/t1"),
                listOf("wss://relay2.example.com/team/one/devtools/page/t2"),
            ),
            browser.createdTabs.map { it.openedUrls },
        )
    }

    @Test
    fun start_withResolverOnly_connectsToTheResolvedAddressWithoutLaunching() = runBlocking {
        JsonVersionServer().use { server ->
            val scope = CoroutineScope(Dispatchers.Default)
            var asked = 0
            val browser = ResolvingBrowser(
                scope,
                Config(
                    browserExecutablePath = chrome,
                    autoDiscoverTargets = false,
                    browserConnectionTimeout = 1,
                ).apply {
                    browserUrlResolver = {
                        asked++
                        "http://127.0.0.1:${server.port}/relay"
                    }
                },
            )
            browser.browserConnection = FakeConnection(scope, listOf(pageInfo("t1")))
            try {
                withTimeout(10_000) { browser.start() }

                assertNull(browser.pid, "a resolved address means an already running browser")
                assertEquals(1, asked, "start asks once, for the DevTools HTTP endpoint")
                assertEquals(listOf("/relay/json/version"), server.paths)
                assertEquals(
                    "ws://127.0.0.1:${server.port}/relay/devtools/browser/abc",
                    browser.websocketUrl,
                    "the advertised address must be moved onto the resolved one",
                )
                assertEquals(1, browser.createdTabs.size)
            } finally {
                browser.detach()
                scope.coroutineContext[Job]?.cancel()
            }
        }
    }

    @Test
    fun start_withResolver_reportsTheResolvedAddressWhenNothingAnswers() = runBlocking {
        val unused = ServerSocket(0).use { it.localPort }
        val browser = DefaultBrowser(
            CoroutineScope(Dispatchers.Default),
            Config(
                browserExecutablePath = chrome,
                browserConnectionTimeout = 1,
                browserConnectionMaxTries = 1,
            ).apply { browserUrlResolver = { "http://127.0.0.1:$unused/relay" } },
        )
        val logger = mockk<Logger>(relaxed = true)
        browser.logger = logger

        assertFailsWith<FailedToConnectToBrowserException> { browser.start() }

        verify { logger.error(match<String> { "http://127.0.0.1:$unused/relay" in it }) }
    }

    @Test
    fun start_withResolverReturningAnInvalidAddress_failsWithIllegalArgumentException() = runBlocking {
        val browser = DefaultBrowser(
            CoroutineScope(Dispatchers.Default),
            Config(browserExecutablePath = chrome).apply { browserUrlResolver = { "ws://127.0.0.1:9222" } },
        )

        assertFailsWith<IllegalArgumentException> { browser.start() }
        assertNull(browser.pid, "nothing is launched for a resolved address")
    }

    @Test
    fun connections_sendTheConnectionHeadersInTheirHandshake() = runBlocking {
        ServerSocket(0).use { server ->
            val browser = DefaultBrowser(
                this,
                Config(browserExecutablePath = chrome, connectionHeaders = mapOf("Authorization" to "Bearer secret")),
            )
            val connection = DefaultConnection(
                "ws://127.0.0.1:${server.localPort}/devtools/page/t1",
                this,
                owner = browser,
            )
            val requestHead = async(Dispatchers.IO) {
                server.accept().use { readHead(it.getInputStream()) }
            }
            val command = launch {
                runCatching { connection.callCommand("Runtime.enable", null, CommandMode.ONE_SHOT) }
            }
            try {
                val lines = withTimeout(10_000) { requestHead.await() }.lines()
                assertTrue("Authorization: Bearer secret" in lines, "missing Authorization header in:\n$lines")
            } finally {
                command.cancel()
                withContext(Dispatchers.IO) { runCatching { connection.close() } }
            }
        }
    }

    /** Answers `/json/version` below any prefix, advertising the browser's own internal address. */
    private class JsonVersionServer : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort

        /** Paths of the requests received. */
        val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        val head = readHead(it.getInputStream())
                        paths += head.lineSequence().first().split(" ")[1]
                        val body = """{"webSocketDebuggerUrl":"ws://127.0.0.1:9222/devtools/browser/abc"}"""
                        it.getOutputStream().write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray()
                        )
                    }
                }
            }
        }

        override fun close() = server.close()
    }

}

/** Reads an HTTP request head, up to the blank line, with `\n` line ends. */
private fun readHead(input: InputStream): String {
    val bytes = StringBuilder()
    while (!bytes.endsWith("\r\n\r\n")) {
        val b = input.read()
        if (b < 0) break
        bytes.append(b.toChar())
    }
    return bytes.toString().trimEnd().replace("\r\n", "\n")
}
