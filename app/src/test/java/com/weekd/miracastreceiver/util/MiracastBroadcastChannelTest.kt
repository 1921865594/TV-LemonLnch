package com.weekd.miracastreceiver.util

import org.junit.Assert.assertEquals
import org.junit.Test

class MiracastBroadcastChannelTest {
    @Test fun api32AndBelowUseChannel1() {
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY, AppSettings.selectMiracastBroadcastChannel(21))
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY, AppSettings.selectMiracastBroadcastChannel(32))
    }

    @Test fun api33AndAboveUseChannel2() {
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN, AppSettings.selectMiracastBroadcastChannel(33))
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN, AppSettings.selectMiracastBroadcastChannel(34))
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN, AppSettings.selectMiracastBroadcastChannel(36))
    }
    @Test fun savedManualChannelOverridesApiDefault() {
        assertEquals(
            AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY,
            AppSettings.resolveMiracastBroadcastChannel(33, AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY)
        )
        assertEquals(
            AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN,
            AppSettings.resolveMiracastBroadcastChannel(32, AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN)
        )
    }

    @Test fun missingOrInvalidManualChannelKeepsApiDefault() {
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY, AppSettings.resolveMiracastBroadcastChannel(32, 0))
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN, AppSettings.resolveMiracastBroadcastChannel(33, 0))
        assertEquals(AppSettings.MIRACAST_BROADCAST_CHANNEL_MODERN, AppSettings.resolveMiracastBroadcastChannel(33, 99))
    }

}
