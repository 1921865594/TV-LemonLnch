package com.weekd.miracastreceiver.miracast

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Result for Channel 2's independent Root/system-UID command executor. */
internal data class RootCommandOutcome(
    val exitCode: Int?,
    val timedOut: Boolean,
    val output: String
) {
    val succeeded: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Drain merged stdout/stderr concurrently while polling the process. This avoids the
 * classic su pipe deadlock without changing Channel 1's BuildFix2 wait implementation.
 */
internal fun executeRootCommand(process: Process, timeoutMs: Long): RootCommandOutcome {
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
                        val remaining = 16 * 1024 - bytes.size()
                        if (remaining > 0) bytes.write(buffer, 0, minOf(count, remaining))
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            readerDone.set(true)
        }
    }, "WfdChannel2RootOutput")
    reader.isDaemon = true
    reader.start()

    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    var exitCode: Int? = null
    var timedOut = false
    try {
        while (System.nanoTime() < deadline) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            exitCode = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
            if (exitCode != null) break
            Thread.sleep(40L)
        }
        if (exitCode == null) {
            timedOut = true
            process.destroy()
            val destroyDeadline = System.nanoTime() + 250_000_000L
            while (System.nanoTime() < destroyDeadline) {
                exitCode = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
                if (exitCode != null) break
                Thread.sleep(20L)
            }
            if (exitCode == null) {
                // destroyForcibly() was added to Android's Process API after API 21.
                // Use reflection so this Channel 2 helper remains loadable on old SDKs.
                runCatching {
                    Process::class.java.getMethod("destroyForcibly").invoke(process)
                }.onFailure { process.destroy() }
            }
        }
    } catch (interrupted: InterruptedException) {
        process.destroy()
        Thread.currentThread().interrupt()
        throw interrupted
    } finally {
        if (timedOut) runCatching { process.inputStream.close() }
        runCatching { process.outputStream.close() }
        reader.join(300L)
    }
    val output = synchronized(bytes) { bytes.toString(Charsets.UTF_8.name()).trim() }
    return RootCommandOutcome(exitCode, timedOut, output)
}
