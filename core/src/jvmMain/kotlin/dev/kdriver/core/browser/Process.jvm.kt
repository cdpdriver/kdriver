package dev.kdriver.core.browser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.WeakHashMap
import kotlin.io.bufferedReader
import kotlin.io.path.createTempDirectory
import kotlin.io.readText
import kotlin.use

actual typealias Process = java.lang.Process

actual suspend fun startProcess(
    exe: Path,
    params: List<String>,
): Process {
    val isPosix = isPosix()
    return withContext(Dispatchers.IO) {
        val command = listOf(exe.toString()) + params

        val builder = ProcessBuilder(command)
        builder.redirectInput(ProcessBuilder.Redirect.PIPE)
        // Nothing reads the browser's stdout: discarded, so it cannot fill up a pipe.
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.redirectError(ProcessBuilder.Redirect.PIPE)
        if (isPosix) builder.redirectErrorStream(false)

        val process = builder.start()
        // A pipe nobody reads fills up (16 KB to 64 KB), then the browser blocks on its next write to stderr and stops
        // answering, as long as it lives: stderr is read from the start, and its last bytes kept for the start failure
        // message (readStderrSnapshot).
        val tail = OutputTail(STDERR_TAIL_BYTES)
        stderrTails[process] = tail
        drain(process.errorStream, tail, "kdriver-stderr-${process.pid()}")
        process
    }
}

actual fun addShutdownHook(hook: suspend () -> Unit) {
    Runtime.getRuntime().addShutdownHook(Thread {
        runBlocking {
            hook()
        }
    })
}

actual fun isPosix(): Boolean {
    val os = System.getProperty("os.name").lowercase()
    return os.contains("nix") || os.contains("nux") || os.contains("mac")
}

actual fun isRoot(): Boolean {
    return try {
        val process = ProcessBuilder("id", "-u").start()
        val result = process.inputStream.bufferedReader().readText().trim()
        result == "0"
    } catch (_: Exception) {
        false
    }
}

actual fun tempProfileDir(): Path {
    return Path(createTempDirectory(prefix = "kdriver_").toFile().absolutePath)
}

actual fun exists(path: Path): Boolean {
    return try {
        val file = File(path.toString())
        file.exists() && file.canRead()
    } catch (_: Exception) {
        false
    }
}

actual fun getEnv(name: String): String? {
    return System.getenv(name)
}

/**
 * The last [maxBytes] the process wrote to its stderr so far, or null when it wrote nothing.
 *
 * Read from what [startProcess] keeps while it drains the stream, so it returns at once: [timeoutMillis] is not needed.
 */
actual suspend fun Process.readStderrSnapshot(maxBytes: Int, timeoutMillis: Long): String? =
    stderrTails[this]?.snapshot(maxBytes)?.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8)

// The stderr tails of the processes startProcess launched; weak keys, so a process forgotten by its browser goes too.
private val stderrTails: MutableMap<Process, OutputTail> = Collections.synchronizedMap(WeakHashMap())

private const val STDERR_TAIL_BYTES = 64 * 1024
private const val DRAIN_CHUNK_BYTES = 8 * 1024

/** Reads [stream] until it ends (the process exited), on a daemon thread of its own, into [tail]. */
private fun drain(stream: InputStream, tail: OutputTail, name: String) {
    Thread({
        try {
            stream.use { input ->
                val chunk = ByteArray(DRAIN_CHUNK_BYTES)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    tail.append(chunk, read)
                }
            }
        } catch (_: IOException) {
            // The stream was closed under the reader: the process is gone, nothing more to read.
        }
    }, name).apply { isDaemon = true }.start()
}

/** The last [capacity] bytes written to it. */
internal class OutputTail(private val capacity: Int) {

    private val buffer = ByteArray(capacity)
    private var written = 0L

    @Synchronized
    fun append(bytes: ByteArray, length: Int) {
        for (i in 0 until length) buffer[((written + i) % capacity).toInt()] = bytes[i]
        written += length
    }

    /** The last [maxBytes] bytes, at most [capacity]. */
    @Synchronized
    fun snapshot(maxBytes: Int): ByteArray {
        val size = minOf(written, capacity.toLong(), maxBytes.toLong()).toInt()
        return ByteArray(size) { i -> buffer[((written - size + i) % capacity).toInt()] }
    }
}

/**
 * Kills this process and every descendant.
 *
 * `Process.destroyForcibly()` on its own only reaches the top-level process; on Windows the browser's
 * renderer and GPU children outlive it and keep holding the profile's files. Descendants are snapshot
 * first, because killing the parent detaches them and they can no longer be enumerated.
 */
actual fun Process.killTree() {
    val descendants = runCatching { toHandle().descendants().toList() }.getOrDefault(emptyList())
    destroyForcibly()
    descendants.forEach { runCatching { it.destroyForcibly() } }
}

actual fun freePort(): Int? {
    ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { socket ->
        return socket.localPort
    }
}


actual fun defaultBrowserSearchConfig(): BrowserSearchConfig {
    val os = System.getProperty("os.name").lowercase()
    return when {
        os.contains("mac") -> BrowserSearchConfig(File.pathSeparator, searchMacosApplications = true)
        isPosix() -> BrowserSearchConfig(File.pathSeparator, searchLinuxCommonPaths = true)
        else -> BrowserSearchConfig(File.pathSeparator, searchWindowsProgramFiles = true)
    }
}

/**
 * Reads the exit status, or null while the process is still running.
 *
 * `exitValue()` throws `IllegalThreadStateException` rather than returning a sentinel when the
 * process is alive, which is exactly the "still running" case we report as null.
 */
actual fun Process.exitCodeOrNull(): Int? = runCatching { exitValue() }.getOrNull()
