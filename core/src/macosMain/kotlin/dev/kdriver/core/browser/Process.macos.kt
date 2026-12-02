package dev.kdriver.core.browser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import platform.Foundation.NSFileHandle
import platform.Foundation.NSPipe
import platform.Foundation.fileHandleWithNullDevice
import platform.Foundation.NSTask
import platform.Foundation.launch
import platform.Foundation.launchPath

private class NSTaskProcess(private val task: NSTask) : Process() {
    override val processIdentifier: Int
        get() = task.processIdentifier

    /** NSTask reaps its own child, and knows when it has exited. */
    override fun hasExited(): Boolean = !task.isRunning()

    override fun destroy() {
        if (task.isRunning()) {
            task.terminate()
        }
    }
}

actual suspend fun startProcess(
    exe: Path,
    params: List<String>,
): Process = withContext(Dispatchers.IO) {
    val task = NSTask()
    task.launchPath = exe.toString()
    task.arguments = params

    // Nothing reads the browser's output: a pipe nobody reads fills up, then the browser blocks on its next write and
    // stops answering. Its stdout and stderr are discarded instead.
    task.standardInput = NSPipe()
    task.standardOutput = NSFileHandle.fileHandleWithNullDevice()
    task.standardError = NSFileHandle.fileHandleWithNullDevice()

    task.launch()
    NSTaskProcess(task)
}

actual fun defaultBrowserSearchConfig(): BrowserSearchConfig {
    return BrowserSearchConfig(":", searchMacosApplications = true)
}
