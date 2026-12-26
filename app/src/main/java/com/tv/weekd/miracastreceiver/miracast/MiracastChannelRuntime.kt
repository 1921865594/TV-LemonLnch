package com.weekd.miracastreceiver.miracast

/**
 * Minimal dispatcher contract used by CastReceiverService. Each implementation owns
 * its own P2P manager, source scanner, RTSP session handler, UIBC transport and WFD
 * publication backend. The only shared downstream surface is PlaybackSessions/RTP.
 */
interface MiracastChannelRuntime {
    fun start(onPublicationComplete: (WfdAdvertiseResult) -> Unit)
    fun retry(onPublicationComplete: (WfdAdvertiseResult) -> Unit)
    fun updateDeviceName(name: String)
    fun stop()
    fun debugEdidValue(): String?
}

/** Lifecycle notifications flowing from one selected channel to the service dispatcher. */
data class MiracastChannelCallbacks(
    val onStartupState: (String) -> Unit = {},
    val onWfdConfigured: () -> Unit = {},
    val onGroupCreated: (String) -> Unit = {},
    val onDeviceConnected: (String) -> Unit = {}
)
