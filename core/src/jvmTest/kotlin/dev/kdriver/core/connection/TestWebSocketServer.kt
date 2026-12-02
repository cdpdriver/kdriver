package dev.kdriver.core.connection

import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * A minimal WebSocket server standing in for a browser's DevTools endpoint in tests.
 *
 * It answers every text frame carrying a CDP request (`{"id":N,…}`) with an empty result for the same id
 * (`{"id":N,"result":{}}`), so a [DefaultConnection] gets a reply to every command. It runs on plain threads of its
 * own, never on a coroutine dispatcher, so that it cannot take threads away from the client it is measuring.
 *
 * @param handshakeGate When set, the server reads each handshake request but only answers it once the latch is
 * released, which leaves the client in the middle of its handshake for as long as the test needs.
 */
class TestWebSocketServer(
    private val handshakeGate: CountDownLatch? = null,
) : Closeable {

    private val server = ServerSocket(0, 1024, InetAddress.getLoopbackAddress())
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())

    private val handshakesReceivedCount = AtomicInteger()
    private val openSessionsCount = AtomicInteger()
    private val closeFramesReceivedCount = AtomicInteger()
    private val requestHeaders = Collections.synchronizedList(mutableListOf<List<String>>())

    /** Handshake requests read so far, answered or not. */
    val handshakesReceived: Int get() = handshakesReceivedCount.get()

    /** Sessions whose handshake was answered and whose socket the client has not closed yet. */
    val openSessions: Int get() = openSessionsCount.get()

    /** Close frames received from clients. */
    val closeFramesReceived: Int get() = closeFramesReceivedCount.get()

    /** The header lines of every handshake request read so far. */
    val handshakeHeaders: List<List<String>> get() = synchronized(requestHeaders) { requestHeaders.toList() }

    init {
        thread("test-ws-accept") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets.add(socket)
                thread("test-ws-session") { serve(socket) }
            }
        }
    }

    /** A `ws://` URL to this server with the given path. */
    fun url(path: String = "/devtools/page/test"): String = "ws://127.0.0.1:${server.localPort}$path"

    override fun close() {
        server.close()
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }

    private fun serve(socket: Socket) {
        var open = false
        try {
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readRequestHead(input) ?: return
            handshakesReceivedCount.incrementAndGet()
            requestHeaders.add(head)
            handshakeGate?.await()
            val key = head.firstNotNullOf { line ->
                line.takeIf { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }?.substringAfter(':')?.trim()
            }
            output.write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"
                    ).toByteArray()
            )
            output.flush()
            open = true
            openSessionsCount.incrementAndGet()
            while (true) {
                val (opcode, payload) = readFrame(input) ?: break
                when (opcode) {
                    OPCODE_TEXT -> reply(output, String(payload))
                    OPCODE_PING -> writeFrame(output, OPCODE_PONG, payload)
                    OPCODE_CLOSE -> {
                        closeFramesReceivedCount.incrementAndGet()
                        runCatching { writeFrame(output, OPCODE_CLOSE, payload) }
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // The client went away: nothing to do but close.
        } finally {
            if (open) openSessionsCount.decrementAndGet()
            runCatching { socket.close() }
            sockets.remove(socket)
        }
    }

    private fun reply(output: OutputStream, request: String) {
        val id = ID.find(request)?.groupValues?.get(1) ?: return
        writeFrame(output, OPCODE_TEXT, """{"id":$id,"result":{}}""".toByteArray())
    }

    private fun readRequestHead(input: InputStream): List<String>? {
        val bytes = StringBuilder()
        while (!bytes.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return null
            bytes.append(b.toChar())
        }
        return bytes.toString().trimEnd().split("\r\n")
    }

    /** Reads one client frame (always masked), or null at the end of the stream. */
    private fun readFrame(input: DataInputStream): Pair<Int, ByteArray>? {
        val first = input.read()
        if (first < 0) return null
        val second = input.readUnsignedByte()
        val length = when (val len = second and 0x7F) {
            126 -> input.readUnsignedShort().toLong()
            127 -> input.readLong()
            else -> len.toLong()
        }
        val mask = ByteArray(4).also { input.readFully(it) }
        val payload = ByteArray(length.toInt()).also { input.readFully(it) }
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return (first and 0x0F) to payload
    }

    /** Writes one unmasked, unfragmented server frame. */
    private fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val header = when {
            payload.size < 126 -> byteArrayOf((0x80 or opcode).toByte(), payload.size.toByte())
            else -> byteArrayOf(
                (0x80 or opcode).toByte(),
                126.toByte(),
                (payload.size shr 8).toByte(),
                payload.size.toByte(),
            )
        }
        synchronized(output) {
            output.write(header + payload)
            output.flush()
        }
    }

    private fun acceptKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray())
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun thread(name: String, block: () -> Unit) {
        Thread(block, name).apply { isDaemon = true }.start()
    }

    private companion object {
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val OPCODE_TEXT = 0x1
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA
        val ID = Regex(""""id"\s*:\s*(\d+)""")
    }

}
