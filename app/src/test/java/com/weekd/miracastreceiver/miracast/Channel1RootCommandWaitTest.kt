package com.weekd.miracastreceiver.miracast

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class Channel1RootCommandWaitTest {
    private class CompletedProcess(
        private val code: Int,
        private val text: String
    ) : Process() {
        var destroyed = false
        override fun getInputStream() = ByteArrayInputStream(text.toByteArray())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("Must poll su process exit")
        override fun exitValue(): Int = code
        override fun destroy() { destroyed = true }
    }

    private class RunningProcess : Process() {
        var destroyed = false
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("Must not wait indefinitely")
        override fun exitValue(): Int = throw IllegalThreadStateException()
        override fun destroy() { destroyed = true }
    }

    @Test fun capturesNativeSupplicantDiagnostics() {
        val process = CompletedProcess(1, "connected socket\nPING -> no reply (Connection refused)\n")
        val result = executeChannel1RootCommand(process, 500)
        assertEquals(1, result.exitCode)
        assertFalse(result.timedOut)
        assertTrue(result.output.contains("PING -> no reply"))
        assertTrue(process.destroyed)
    }

    @Test(timeout = 2000) fun timeoutIsDifferentFromNonzeroExit() {
        val process = RunningProcess()
        val result = executeChannel1RootCommand(process, 60)
        assertTrue(result.timedOut)
        assertNull(result.exitCode)
        assertTrue(process.destroyed)
    }
}
