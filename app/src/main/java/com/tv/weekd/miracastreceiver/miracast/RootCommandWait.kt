package com.weekd.miracastreceiver.miracast

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Result of a Channel 1 su command. Kept separate from Channel 2's executor. */
internal data class Channel1RootCommandOutcome(
    val exitCode: Int?,
    val timedOut: Boolean,
    val output: String
) {
    val succeeded: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Drain su stdout/stderr while the process is running. This is Channel 1-only code:
 * Channel 2 continues to use ModernRootCommandWait.kt and its independent executor.
 */
internal fun executeChannel1RootCommand(
    process: Process,
    timeoutMs: Long = 12_000L
): Channel1RootCommandOutcome {
    val bytes = ByteArrayOutputStream()
    val readerDone = AtomicBoolean(false)
    val reader = Thread({
        try {
            process.inputStream.use { input ->
                val buffer = ByteArray(1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    synchronized(bytes) {
                        val remaining = 32 * 1024 - bytes.size()
                        if (remaining > 0) bytes.write(buffer, 0, minOf(count, remaining))
                    }
                }
            }
        } catch (_: Exception) {
            // Process shutdown closes the pipe; the exit status remains authoritative.
        } finally {
            readerDone.set(true)
        }
    }, "WfdChannel1RootOutput")
    reader.isDaemon = true
    reader.start()

    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    var exitCode: Int? = null
    var timedOut = false
    try {
        while (System.nanoTime() < deadline) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            exitCode = try {
                process.exitValue()
            } catch (_: IllegalThreadStateException) {
                null
            }
            if (exitCode != null) break
            Thread.sleep(40L)
        }
        if (exitCode == null) {
            timedOut = true
            process.destroy()
            val destroyDeadline = System.nanoTime() + 250_000_000L
            while (System.nanoTime() < destroyDeadline) {
                exitCode = try {
                    process.exitValue()
                } catch (_: IllegalThreadStateException) {
                    null
                }
                if (exitCode != null) break
                Thread.sleep(20L)
            }
            if (exitCode == null) {
                runCatching {
                    Process::class.java.getMethod("destroyForcibly").invoke(process)
                }.onFailure { process.destroy() }
            }
        }
    } catch (interrupted: InterruptedException) {
        process.destroy()
        runCatching { process.inputStream.close() }
        reader.join(300L)
        Thread.currentThread().interrupt()
        throw interrupted
    } finally {
        if (timedOut) runCatching { process.inputStream.close() }
        runCatching { process.outputStream.close() }
        reader.join(500L)
    }

    // Read the bytes even when the reader is just finishing after process exit.
    if (!readerDone.get()) reader.join(200L)
    val output = synchronized(bytes) { bytes.toString(Charsets.UTF_8.name()).trim() }
    return Channel1RootCommandOutcome(exitCode, timedOut, output)
}
