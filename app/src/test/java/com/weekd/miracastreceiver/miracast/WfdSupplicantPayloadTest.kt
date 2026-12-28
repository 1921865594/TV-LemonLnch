package com.weekd.miracastreceiver.miracast

import org.junit.Assert.assertEquals
import org.junit.Test

/** Regression coverage for the raw six-byte WFD Device Info payload accepted by supplicant. */
class WfdSupplicantPayloadTest {
    @Test
    fun channel1UsesSourceProjectsCompleteDeviceInfoSubelement() {
        assertEquals("000600111c440032", invokePayloadFormatter(Channel1WfdRootHelper))
    }

    @Test
    fun channel2FallbackUsesPayloadWithoutSubelementLengthHeader() {
        assertEquals("00111c440032", invokePayloadFormatter(WfdModernHelper))
    }

    private fun invokePayloadFormatter(helper: Any): String {
        val method = helper.javaClass.getDeclaredMethod(
            "subelementHex",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        method.isAccessible = true
        return method.invoke(helper, 7236, 50) as String
    }
}
