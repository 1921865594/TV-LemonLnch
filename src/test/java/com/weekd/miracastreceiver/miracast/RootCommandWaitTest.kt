package com.weekd.miracastreceiver.miracast

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class RootCommandWaitTest {
    private class Child(private val exit: Int?) : Process() {
        var destroyed = false
        override fun getInputStream() = object : ByteArrayInputStream(byteArrayOf()) {
            override fun read(): Int = error("Must not block on root authorization output")
        }
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("Must not wait indefinitely for root authorization")
        override fun exitValue(): Int = exit ?: throw IllegalThreadStateException()
        override fun destroy() { destroyed = true }
    }

    @Test fun successfulCommandIsAcceptedAndCleanedUp() {
        val child = Child(0)
        assertTrue(executeRootCommand(child).succeeded)
        assertTrue(child.destroyed)
    }

    private class OutputChild(private val exit: Int, private val output: String) : Process() {
        var destroyed = false
        override fun getInputStream() = ByteArrayInputStream(output.toByteArray())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("Must not wait indefinitely for root authorization")
        override fun exitValue(): Int = exit
        override fun destroy() { destroyed = true }
    }

    @Test fun rootOutputIsCapturedForSupplicantDiagnostics() {
        val child = OutputChild(1, "PING -> PONG\nWFD_SUBELEM_SET -> FAIL\n")
        val result = executeRootCommand(child)
        assertEquals(1, result.exitCode)
        assertFalse(result.timedOut)
        assertTrue(result.output.contains("WFD_SUBELEM_SET -> FAIL"))
        assertTrue(child.destroyed)
    }

    @Test fun deniedRootIsNotReportedAsSuccessAndKeepsExitCodeDistinctFromTimeout() {
        val child = Child(1)
        val result = executeRootCommand(child)
        assertFalse(result.succeeded)
        assertEquals(1, result.exitCode)
        assertFalse(result.timedOut)
        assertTrue(child.destroyed)
    }

    @Test(timeout = 2000) fun unansweredAuthorizationCannotHangStartup() {
        val child = Child(null)
        val result = executeRootCommand(child, timeoutMs = 60)
        assertFalse(result.succeeded)
        assertTrue(result.timedOut)
        assertEquals(null, result.exitCode)
        assertTrue(child.destroyed)
    }

    @Test fun cancellationStillDestroysTheChild() {
        val child = Child(null)
        Thread.currentThread().interrupt()
        try {
            executeRootCommand(child)
            fail("Expected interruption")
        } catch (_: InterruptedException) {
            assertTrue(child.destroyed)
        } finally {
            Thread.interrupted()
        }
    }
}
