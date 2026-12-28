package com.weekd.miracastreceiver.miracast

import android.content.Context
import android.net.wifi.p2p.WifiP2pGroup
import android.os.Handler
import android.os.Looper
import com.weekd.miracastreceiver.discovery.DeviceInfoProvider
import java.util.concurrent.Executors
import timber.log.Timber

/**
 * Isolated Channel 1 runtime migrated from the source app's legacy Root/Supplicant path.
 * It owns Channel1WifiDirectManager, Channel1WfdServer and Channel1WfdRootHelper only.
 * It never calls Channel 2's system-UID executor, modern helper or native binary.
 *
 * Startup order intentionally matches the source implementation: publish the Channel 1
 * WFD IE first, then initialize/create the P2P group. If the first publication attempt
 * fails, P2P remains alive and this Channel 1 runtime may retry after the group is ready.
 */
class Channel1MiracastRuntime(
    context: Context,
    displayName: String,
    private val callbacks: MiracastChannelCallbacks = MiracastChannelCallbacks()
) : MiracastChannelRuntime {
    private val appContext = context.applicationContext
    private val manager = Channel1WifiDirectManager(appContext, displayName)
    private val server = Channel1WfdServer(
        appContext,
        port = 7236,
        uibcEnabled = com.LemonLnch.BuildConfig.UIBC_ENABLED
    )
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var stopped = false
    @Volatile private var advertisingActive = false
    @Volatile private var advertisingPending = false
    @Volatile private var advertisingAttempted = false
    private val publicationCallbacks = mutableListOf<(WfdAdvertiseResult) -> Unit>()
    @Volatile private var pendingGroupName: String? = null
    @Volatile private var reportedGroupName: String? = null

    companion object {
        private const val ROOT_COMMAND_TIMEOUT_LOG_TAG = "Miracast Channel 1"
        private val rootExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "miracast-channel1-root").apply { isDaemon = true }
        }
    }

    init {
        manager.onStartupState = { state -> callbacks.onStartupState(state.name) }
        manager.onWfdConfigured = {
            callbacks.onWfdConfigured()
            reportGroupIfPublicationReady()
        }
        manager.onGroupCreated = { group: WifiP2pGroup ->
            if (!stopped) {
                server.updatePeerHints(peerMacAddresses = group.clientList.map { it.deviceAddress })
                pendingGroupName = group.networkName
                reportGroupIfPublicationReady()
                // Mirrors the source service: when the early WFD publication did not
                // succeed, a ready P2P group triggers a retry on Channel 1 only.
                if (!isPublicationReady()) ensureAdvertisement()
            }
        }
        manager.onGroupOwnerAddressChanged = { ownerIp ->
            server.updatePeerHints(groupOwnerIp = ownerIp)
        }
        manager.onDeviceConnected = { device -> callbacks.onDeviceConnected(device.deviceName.orEmpty()) }

        server.onSenderDisconnected = { manager.disconnectSender() }
        server.onConnectionRequested = { name, address ->
            Timber.i("Miracast Channel 1 connection requested: %s from %s", name, address)
        }
        server.onConnectionEstablished = { id ->
            Timber.i("Miracast Channel 1 session established: %s", id)
        }
        server.onStreamStarted = { port ->
            Timber.i("Miracast Channel 1 stream started on RTP port: %d", port)
        }
        server.onStreamStopped = { Timber.i("Miracast Channel 1 stream stopped") }
    }

    override fun start(onPublicationComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) resetForStart()
        server.start()
        publishThenStartP2p(onPublicationComplete)
    }

    override fun retry(onPublicationComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) {
            start(onPublicationComplete)
            return
        }
        server.start()
        if (isPublicationReady()) {
            val managerReady = startP2pManager()
            onPublicationComplete(
                if (managerReady) WfdAdvertiseResult.COMMAND_SENT else WfdAdvertiseResult.COMMAND_FAILED
            )
        } else {
            // If retrying an already-running P2P manager, the publication is still
            // attempted first; start() is idempotent and will refresh the group.
            publishThenStartP2p(onPublicationComplete)
        }
    }

    private fun resetForStart() {
        stopped = false
        advertisingActive = false
        advertisingPending = false
        advertisingAttempted = false
        pendingGroupName = null
        reportedGroupName = null
        synchronized(publicationCallbacks) { publicationCallbacks.clear() }
    }

    /** Source-project sequence: WFD IE first, Android P2P group second. */
    private fun publishThenStartP2p(onComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) {
            onComplete(WfdAdvertiseResult.COMMAND_FAILED)
            return
        }
        publish { publicationResult ->
            if (stopped) {
                onComplete(WfdAdvertiseResult.COMMAND_FAILED)
                return@publish
            }
            val managerReady = startP2pManager()
            val result = if (managerReady) publicationResult else WfdAdvertiseResult.COMMAND_FAILED
            onComplete(result)
            reportGroupIfPublicationReady()
        }
    }

    private fun startP2pManager(): Boolean = runCatching {
        manager.start()
        manager.isRunning()
    }.onFailure {
        Timber.e(it, "Miracast Channel 1 Wi-Fi Direct startup failed")
    }.getOrDefault(false)

    private fun isPublicationReady(): Boolean = advertisingActive || manager.isWfdConfigured

    private fun reportGroupIfPublicationReady() {
        if (stopped || !isPublicationReady()) return
        val name = pendingGroupName ?: return
        if (reportedGroupName == name) return
        reportedGroupName = name
        callbacks.onGroupCreated(name)
    }

    private fun ensureAdvertisement() {
        if (stopped || isPublicationReady() || advertisingPending) return
        publish { result ->
            if (result == WfdAdvertiseResult.COMMAND_SENT) {
                reportGroupIfPublicationReady()
            }
        }
    }

    /**
     * All publication requests share one Channel 1 command in flight. Concurrent
     * callers are queued and receive the same authoritative Supplicant result.
     */
    private fun publish(onComplete: (WfdAdvertiseResult) -> Unit) {
        if (stopped) {
            onComplete(WfdAdvertiseResult.COMMAND_FAILED)
            return
        }
        if (isPublicationReady()) {
            onComplete(WfdAdvertiseResult.COMMAND_SENT)
            return
        }

        synchronized(publicationCallbacks) {
            publicationCallbacks += onComplete
            if (advertisingPending) {
                Timber.d("WFD Channel 1 publication already in progress; queued completion")
                return
            }
            advertisingPending = true
            advertisingAttempted = true
        }

        val name = DeviceInfoProvider(appContext).getDeviceName()
        rootExecutor.execute {
            val result = runCatching {
                Channel1WfdRootHelper.advertiseLegacySinkResult(appContext, 7236, name)
            }.onFailure {
                Timber.e(it, "$ROOT_COMMAND_TIMEOUT_LOG_TAG Supplicant publication threw")
            }.getOrDefault(WfdAdvertiseResult.COMMAND_FAILED)

            mainHandler.post {
                val completedResult = if (stopped) {
                    WfdAdvertiseResult.COMMAND_FAILED
                } else if (manager.isWfdConfigured) {
                    WfdAdvertiseResult.COMMAND_SENT
                } else {
                    result
                }
                advertisingPending = false
                advertisingActive = !stopped && result == WfdAdvertiseResult.COMMAND_SENT

                if (!stopped && advertisingActive) {
                    syncDeviceName(name)
                    callbacks.onWfdConfigured()
                }
                Timber.i("WFD Channel 1 publication result: %s", completedResult)
                reportGroupIfPublicationReady()

                val waiting = synchronized(publicationCallbacks) {
                    publicationCallbacks.toList().also { publicationCallbacks.clear() }
                }
                waiting.forEach { callback ->
                    runCatching { callback(completedResult) }
                        .onFailure { Timber.e(it, "Channel 1 publication callback failed") }
                }
            }
        }
    }

    private fun syncDeviceName(name: String) {
        rootExecutor.execute {
            if (!stopped && !Channel1WfdRootHelper.setDeviceName(appContext, name)) {
                Timber.w("WFD Channel 1 device-name synchronization failed")
            }
        }
    }

    override fun updateDeviceName(name: String) {
        manager.updateDeviceName(name)
        if (advertisingActive && !stopped) syncDeviceName(name)
    }

    override fun stop() {
        stopped = true
        advertisingActive = false
        pendingGroupName = null
        reportedGroupName = null
        val waiting = synchronized(publicationCallbacks) {
            publicationCallbacks.toList().also { publicationCallbacks.clear() }
        }
        waiting.forEach { callback ->
            runCatching { callback(WfdAdvertiseResult.COMMAND_FAILED) }
                .onFailure { Timber.e(it, "Channel 1 stop callback failed") }
        }

        server.stop()
        manager.stop()
        if (advertisingAttempted) {
            advertisingAttempted = false
            rootExecutor.execute {
                runCatching { Channel1WfdRootHelper.stopAdvertising(appContext) }
                    .onFailure { Timber.w(it, "WFD Channel 1 advertisement cleanup failed") }
            }
        }
    }

    override fun debugEdidValue(): String? = Channel1WfdDisplayEdid.toM3Value(appContext)
}
