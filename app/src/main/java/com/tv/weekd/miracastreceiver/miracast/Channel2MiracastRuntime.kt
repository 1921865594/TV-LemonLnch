package com.weekd.miracastreceiver.miracast

import android.content.Context
import android.net.wifi.p2p.WifiP2pGroup
import android.os.Handler
import android.os.Looper
import com.weekd.miracastreceiver.discovery.DeviceInfoProvider
import java.util.concurrent.Executors
import timber.log.Timber

/**
 * Complete modern Channel 2 runtime. It owns only Channel2* classes, WfdModernHelper,
 * ModernRootCommandWait and the modern native helper. It never calls Channel 1's
 * supplicant helper or its source-discovery/session implementation.
 */
class Channel2MiracastRuntime(
    context: Context,
    displayName: String,
    private val callbacks: MiracastChannelCallbacks = MiracastChannelCallbacks()
) : MiracastChannelRuntime {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val manager = Channel2WifiDirectManager(appContext, displayName)
    private val server = Channel2WfdServer(
        appContext,
        port = 7236,
        uibcEnabled = com.LemonLnch.BuildConfig.UIBC_ENABLED
    )

    @Volatile private var stopped = false
    @Volatile private var advertisingActive = false
    @Volatile private var advertisingPending = false
    @Volatile private var advertisingAttempted = false

    companion object {
        private val rootExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "miracast-channel2-framework").apply { isDaemon = true } }
    }

    init {
        manager.onStartupState = { callbacks.onStartupState(it.name) }
        manager.onGroupCreated = { group: WifiP2pGroup ->
            server.updatePeerHints(
                peerMacAddresses = group.clientList.map { it.deviceAddress },
                isLocalGroupOwner = group.isGroupOwner
            )
            callbacks.onGroupCreated(group.networkName)
            ensureAdvertisement()
        }
        manager.onGroupOwnerAddressChanged = { ownerIp, localIsGroupOwner ->
            server.updatePeerHints(groupOwnerIp = ownerIp, isLocalGroupOwner = localIsGroupOwner)
        }
        manager.onDeviceConnected = { device -> callbacks.onDeviceConnected(device.deviceName.orEmpty()) }
        server.onSenderDisconnected = { manager.disconnectSender() }
        server.onConnectionRequested = { name, address -> Timber.i("Miracast Channel 2 connection requested: %s from %s", name, address) }
        server.onConnectionEstablished = { id -> Timber.i("Miracast Channel 2 session established: %s", id) }
        server.onStreamStarted = { port -> Timber.i("Miracast Channel 2 stream started on RTP port: %d", port) }
        server.onStreamStopped = { Timber.i("Miracast Channel 2 stream stopped") }
    }

    override fun start(onPublicationComplete: (WfdAdvertiseResult) -> Unit) {
        stopped = false
        server.start()
        // Channel 2's system-UID framework path requires P2P framework initialization
        // before advertising. This preparation exists only in this runtime.
        if (!manager.prepareForWfdAdvertisement()) {
            server.stop()
            onPublicationComplete(WfdAdvertiseResult.COMMAND_FAILED)
            return
        }
        publish { published ->
            if (stopped) {
                onPublicationComplete(WfdAdvertiseResult.COMMAND_FAILED)
            } else if (published == WfdAdvertiseResult.COMMAND_SENT) {
                val started = runCatching { manager.start() }
                    .onFailure { Timber.e(it, "Miracast Channel 2 Wi-Fi Direct startup failed") }
                    .isSuccess
                onPublicationComplete(if (started) published else WfdAdvertiseResult.COMMAND_FAILED)
            } else {
                manager.stop()
                server.stop()
                onPublicationComplete(published)
            }
        }
    }

    override fun retry(onPublicationComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) return start(onPublicationComplete)
        if (advertisingActive) {
            runCatching { manager.start() }
                .onSuccess { onPublicationComplete(WfdAdvertiseResult.COMMAND_SENT) }
                .onFailure {
                    Timber.e(it, "Miracast Channel 2 Wi-Fi Direct retry failed")
                    onPublicationComplete(WfdAdvertiseResult.COMMAND_FAILED)
                }
        } else {
            if (!manager.prepareForWfdAdvertisement()) {
                onPublicationComplete(WfdAdvertiseResult.COMMAND_FAILED)
                return
            }
            publish { published ->
                if (stopped) onPublicationComplete(WfdAdvertiseResult.COMMAND_FAILED)
                else if (published == WfdAdvertiseResult.COMMAND_SENT) {
                    val started = runCatching { manager.start() }
                        .onFailure { Timber.e(it, "Miracast Channel 2 Wi-Fi Direct retry failed") }
                        .isSuccess
                    onPublicationComplete(if (started) published else WfdAdvertiseResult.COMMAND_FAILED)
                } else {
                    manager.stop()
                    server.stop()
                    onPublicationComplete(published)
                }
            }
        }
    }

    private fun ensureAdvertisement() {
        if (!stopped && !advertisingActive && !advertisingPending) publish { }
    }

    private fun publish(onComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) {
            onComplete(WfdAdvertiseResult.COMMAND_FAILED)
            return
        }
        if (advertisingActive) {
            onComplete(WfdAdvertiseResult.COMMAND_SENT)
            return
        }
        if (advertisingPending) {
            onComplete(WfdAdvertiseResult.COMMAND_FAILED)
            return
        }
        advertisingPending = true
        advertisingAttempted = true
        val name = DeviceInfoProvider(appContext).getDeviceName()
        rootExecutor.execute {
            val result = runCatching { WfdModernHelper.advertiseSinkResult(appContext, 7236, name) }
                .getOrDefault(WfdAdvertiseResult.COMMAND_FAILED)
            mainHandler.post {
                advertisingPending = false
                if (!stopped) {
                    advertisingActive = result == WfdAdvertiseResult.COMMAND_SENT
                    if (!advertisingActive) Timber.w("WFD Channel 2 publication was not acknowledged: %s", result)
                    Timber.i("WFD Channel 2 publication result: %s", result)
                    onComplete(result)
                } else onComplete(WfdAdvertiseResult.COMMAND_FAILED)
            }
        }
    }

    override fun updateDeviceName(name: String) {
        manager.updateDeviceName(name)
        if (advertisingActive && !stopped) {
            rootExecutor.execute {
                if (!stopped && !WfdModernHelper.setDeviceName(appContext, name)) {
                    Timber.w("WFD Channel 2 device-name synchronization failed")
                }
            }
        }
    }

    override fun stop() {
        stopped = true
        server.stop()
        manager.stop()
        advertisingActive = false
        if (advertisingAttempted) {
            advertisingAttempted = false
            rootExecutor.execute {
                runCatching { WfdModernHelper.stopAdvertising(appContext) }
                    .onFailure { Timber.w(it, "WFD Channel 2 advertisement cleanup failed") }
            }
        }
    }

    override fun debugEdidValue(): String? = WfdDisplayEdid.toM3Value(appContext)
}
