package com.weekd.miracastreceiver.miracast

import android.content.Context
import android.os.Build
import java.io.File
import kotlinx.coroutines.*
import timber.log.Timber
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import com.weekd.miracastreceiver.service.PlaybackSessions
import com.weekd.miracastreceiver.service.PlaybackSessionManager.Source

/**
 * Wi-Fi Display (Miracast) 会话发起器。
 *
 * 注意这里**不是** RTSP 服务器 —— WFD 规范里 Source 才是监听方。实测（Windows 11
 * MSMiracastSource）确认：Source 接入 P2P 组后会在自己的 7236 端口等待，Sink 必须
 * 主动连过去，否则双方互等到超时（约 60 秒）后断开。
 *
 * 因此本类的职责是：
 *   1. 在 P2P 网段里找出正在监听 7236 的 Source
 *   2. 连过去，交给 [WfdSessionHandler] 跑 M1–M7
 *   3. 会话期间用 [RtpReceiver] 收 RTP（MPEG-2 TS）
 *
 * 前置条件：Source 能发现本机，依赖 wpa_supplicant 广播 WFD IE，这需要 root 注入
 * （见 [WfdRootHelper]）—— 应用自身调 setWFDInfo 会被系统拒绝。
 *
 * @param port Source 的 RTSP 监听端口（WFD 标准 7236）
 * @param rtpPort 本机接收 RTP 的 UDP 端口
 */
class WfdServer(
    private val context: Context,
    private val port: Int = 7236,
    private val rtpPort: Int = 19000,
    private val subnetProvider: (() -> String?)? = null,
    private val sessionRunner: ((Socket) -> Unit)? = null,
    private val uibcEnabled: Boolean = false,
    /** Enable optimized P2P source probing only for the independently selected Channel 2. */
    private val optimizeChannel2: Boolean = false
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var isRunning = false
    @Volatile private var reconnectAfterMs = 0L
    @Volatile private var groupOwnerAddress: String? = null
    @Volatile private var peerDeviceMacs: Set<String> = emptySet()
    @Volatile private var localIsGroupOwner: Boolean? = null
    @Volatile private var lastFallbackScanMs = 0L
    private val arpRestrictedLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    private val connections = java.util.concurrent.ConcurrentHashMap<String, Socket>()
    private val playbacks = java.util.concurrent.ConcurrentHashMap<Socket, () -> Unit>()
    private val retryAfter = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val rtpPorts = mutableSetOf<Int>()

    // 与旧实现保持同样的回调签名，服务层无需改动
    var onConnectionRequested: ((clientName: String, clientAddress: String) -> Unit)? = null
    var onConnectionEstablished: ((sessionId: String) -> Unit)? = null
    var onStreamStarted: ((rtpPort: Int) -> Unit)? = null
    var onStreamStopped: (() -> Unit)? = null
    var onSenderDisconnected: (() -> Unit)? = null

    companion object {
        // Probe known P2P peers quickly, but never scan the P2P subnet while a stream
        // is active: hundreds of TCP SYNs per second contend with the RTP video link.
        // Channel 1 restores the exact BuildFix2 discovery cadence and socket timings.
        private const val SCAN_INTERVAL_MS = 700L
        private const val CHANNEL1_FALLBACK_SCAN_INTERVAL_MS = 4_000L
        private const val CHANNEL1_CONNECT_TIMEOUT_MS = 220
        private const val CHANNEL1_SCAN_CHUNK = 32
        // Channel 2 probes the known source addresses rapidly, but uses a less
        // aggressive per-socket timeout to tolerate current Android/OEM P2P stacks.
        private const val CHANNEL2_SCAN_INTERVAL_MS = 250L
        private const val CHANNEL2_PREFERRED_RETRY_MS = 450L
        private const val CHANNEL2_FALLBACK_SCAN_INTERVAL_MS = 3_000L
        private const val CHANNEL2_CONNECT_TIMEOUT_MS = 800
        private const val CHANNEL2_SCAN_CHUNK = 64
        private const val MAX_CONNECTIONS = 1
    }

    fun start() {
        if (isRunning) {
            Timber.w("WFD session starter already running")
            return
        }
        isRunning = true
        Timber.i("WFD session starter running (will dial source:$port, RTP on $rtpPort)")

        scope.launch {
            while (isRunning) {
                try {
                    if (android.os.SystemClock.elapsedRealtime() < reconnectAfterMs) {
                        delay(scanIntervalMs())
                        continue
                    }
                    scanSources()
                } catch (e: Exception) {
                    if (isRunning) Timber.e(e, "WFD session loop error")
                }
                if (isRunning) delay(scanIntervalMs())
            }
        }
    }

    private data class P2pAddress(val prefix: String, val localAddress: String, val interfaceName: String)

    /** Called by WifiDirectManager whenever P2P group/connection information changes. */
    fun updatePeerHints(
        groupOwnerIp: String? = groupOwnerAddress,
        peerMacAddresses: Collection<String>? = null,
        isLocalGroupOwner: Boolean? = null
    ) {
        val previousOwner = groupOwnerAddress
        val previousRole = localIsGroupOwner
        val normalizedOwner = groupOwnerIp?.substringBefore('%')?.takeIf {
            it.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))
        }
        groupOwnerAddress = normalizedOwner
        if (isLocalGroupOwner != null) localIsGroupOwner = isLocalGroupOwner
        if (optimizeChannel2 &&
            (previousOwner != groupOwnerAddress ||
                (isLocalGroupOwner != null && previousRole != localIsGroupOwner))
        ) {
            // Give the known GO/client pair a short direct-probe window before the
            // broader /24 fallback. This avoids a subnet sweep blocking early retries.
            lastFallbackScanMs = android.os.SystemClock.elapsedRealtime()
        }
        peerMacAddresses?.let { addresses ->
            peerDeviceMacs = addresses.mapNotNull { mac ->
                mac.trim().lowercase().takeIf { it.matches(Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) }
            }.toSet()
        }
        Timber.i("WFD: P2P peer hints updated (groupOwner=%s localIsGroupOwner=%s peers=%d)",
            groupOwnerAddress, localIsGroupOwner, peerDeviceMacs.size)
    }

    /**
     * Source is normally the P2P group owner. Use WifiP2pInfo.groupOwnerAddress first,
     * then ARP entries for the actual P2P client MACs. A /24 sweep is only a fallback
     * when Android does not expose a usable peer address.
     */
    private fun scanIntervalMs(): Long =
        if (optimizeChannel2) CHANNEL2_SCAN_INTERVAL_MS else SCAN_INTERVAL_MS

    private suspend fun scanSources() {
        if (optimizeChannel2) {
            scanSourcesChannel2()
            return
        }
        scanSourcesLegacy()
    }

    /** Original Channel 1/BuildFix2 subnet discovery path; kept isolated and unchanged. */
    private suspend fun scanSourcesLegacy() {
        // This is a single-source receiver. Background scans during RTSP/RTP are harmful:
        // the old code generated a TCP connect storm every second while video was playing.
        if (connections.isNotEmpty()) return

        val network = p2pAddress() ?: return
        val preferred = buildList {
            groupOwnerAddress?.takeIf { it.startsWith(network.prefix) && it != network.localAddress }?.let { add(it) }
            addAll(arpAddresses(network, peerDeviceMacs))
            addAll(arpAddresses(network, emptySet()))
            // Common group-owner address is a useful immediate fallback on Android P2P.
            val go = "${network.prefix}1"
            if (go != network.localAddress) add(go)
        }.distinct()

        val preferredConnected = connectCandidates(preferred)
        if (preferredConnected || !isRunning || connections.isNotEmpty()) return

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFallbackScanMs < CHANNEL1_FALLBACK_SCAN_INTERVAL_MS) return
        lastFallbackScanMs = now

        val fallbackHosts = (1..254).asSequence()
            .map { "${network.prefix}$it" }
            .filter { it != network.localAddress && it !in preferred }
            .toList()
        connectCandidates(fallbackHosts)
    }

    /**
     * Channel 2 fast path. The observed OnePlus/Android 16 topology is Sink GO
     * 192.168.49.1 and Source client 192.168.49.2. The GO address is our own address,
     * so treating it as the Source (or waiting for ARP) delays the RTSP dial. Probe
     * the expected client address immediately, while keeping a bounded /24 fallback.
     */
    private suspend fun scanSourcesChannel2() {
        if (connections.isNotEmpty()) return
        val network = p2pAddress() ?: p2pAddressFromGroupOwner() ?: return
        val localGo = localIsGroupOwner == true ||
            (localIsGroupOwner == null && groupOwnerAddress != null && groupOwnerAddress == network.localAddress)
        val preferred = buildList {
            if (localGo) {
                val owner = groupOwnerAddress ?: network.localAddress
                val prefix = owner.substringBeforeLast('.') + "."
                add("${prefix}2")
                add("${prefix}3")
                addAll(arpAddresses(network, peerDeviceMacs))
            } else {
                groupOwnerAddress
                    ?.takeIf { it.startsWith(network.prefix) && it != network.localAddress }
                    ?.let { add(it) }
                addAll(arpAddresses(network, peerDeviceMacs))
                addAll(arpAddresses(network, emptySet()))
                val go = "${network.prefix}1"
                if (go != network.localAddress) add(go)
            }
        }.filter { it != network.localAddress }.distinct()

        val preferredConnected = connectCandidates(preferred, CHANNEL2_PREFERRED_RETRY_MS)
        if (preferredConnected || !isRunning || connections.isNotEmpty()) return

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFallbackScanMs < CHANNEL2_FALLBACK_SCAN_INTERVAL_MS) return
        lastFallbackScanMs = now
        val fallbackHosts = (1..254).asSequence()
            .map { "${network.prefix}$it" }
            .filter { it != network.localAddress && it !in preferred }
            .toList()
        connectCandidates(fallbackHosts)
    }

    /** Build a prefix from the framework GO address if Android has not exposed p2p0 yet. */
    private fun p2pAddressFromGroupOwner(): P2pAddress? {
        val owner = groupOwnerAddress ?: return null
        val prefix = owner.substringBeforeLast('.') + "."
        val local = if (localIsGroupOwner == true) owner else ""
        return P2pAddress(prefix, local, "p2p-group")
    }

    /** Connect to candidates in small bounded batches; the successful socket becomes RTSP. */
    private suspend fun connectCandidates(
        addresses: List<String>,
        retryDelayMs: Long = 2_500L,
        connectTimeoutMs: Int = if (optimizeChannel2) CHANNEL2_CONNECT_TIMEOUT_MS else CHANNEL1_CONNECT_TIMEOUT_MS,
        scanChunk: Int = if (optimizeChannel2) CHANNEL2_SCAN_CHUNK else CHANNEL1_SCAN_CHUNK
    ): Boolean {
        if (addresses.isEmpty()) return false
        for (chunk in addresses.chunked(scanChunk)) {
            if (!isRunning || connections.isNotEmpty()) return false
            val connected = coroutineScope {
                chunk.map { ip ->
                    async {
                        if (connections.containsKey(ip) ||
                            android.os.SystemClock.elapsedRealtime() < (retryAfter[ip] ?: 0L)) null
                        else tryConnect(ip, retryDelayMs, connectTimeoutMs)
                    }
                }.awaitAll().filterNotNull()
            }
            for (socket in connected) {
                val ip = socket.inetAddress.hostAddress
                if (ip == null || !isRunning || connections.putIfAbsent(ip, socket) != null) {
                    runCatching { socket.close() }
                    continue
                }
                Timber.i("WFD: connected to source at $ip:$port")
                scope.launch {
                    try {
                        if (isRunning) {
                            if (sessionRunner != null) sessionRunner.invoke(socket) else runSession(socket)
                        }
                    } catch (error: Exception) {
                        if (isRunning) Timber.w(error, "WFD sender session failed: $ip")
                    } finally {
                        runCatching { socket.close() }
                        retryAfter[ip] = android.os.SystemClock.elapsedRealtime() + 2_000L
                        connections.remove(ip, socket)
                    }
                }
                return true
            }
        }
        return false
    }

    private fun tryConnect(ip: String, retryDelayMs: Long, connectTimeoutMs: Int): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(ip, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket
        } catch (_: Exception) {
            runCatching { socket.close() }
            retryAfter[ip] = android.os.SystemClock.elapsedRealtime() + retryDelayMs
            null
        }
    }

    /**
     * Resolve both the P2P /24 prefix and our own address. On common Android P2P
     * networks the group owner is .1, but this receiver is not guaranteed to be it.
     */
    private fun p2pAddress(): P2pAddress? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.name.startsWith("p2p") && it.isUp }
            .firstNotNullOfOrNull { networkInterface ->
                networkInterface.inetAddresses.toList()
                    .firstOrNull { !it.isLoopbackAddress && it.address.size == 4 }
                    ?.hostAddress
                    ?.let { address ->
                        P2pAddress(address.substringBeforeLast('.') + ".", address, networkInterface.name)
                    }
            }
    } catch (e: Exception) {
        Timber.e(e, "Failed to resolve P2P subnet")
        null
    }

    /** Resolve the supplied peer MACs to IPs first; empty set returns all P2P neighbours. */
    private fun arpAddresses(network: P2pAddress, onlyMacs: Set<String>): List<String> {
        // Android 10+ commonly blocks app-UID reads of /proc/net/arp. Repeating this
        // failed access for every probe cycle flooded logs without helping discovery;
        // P2P group-owner and subnet candidates remain the primary fallback.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (arpRestrictedLogged.compareAndSet(false, true)) {
                Timber.i("WFD: /proc/net/arp is restricted on Android 10+; using P2P/subnet peer discovery")
            }
            return emptyList()
        }
        return runCatching { File("/proc/net/arp").useLines { lines ->
            lines.drop(1).mapNotNull { line ->
                val columns = line.trim().split(Regex("\\s+"))
                if (columns.size < 6 || columns[5] != network.interfaceName) return@mapNotNull null
                val ip = columns[0]
                if (!ip.startsWith(network.prefix) || ip == network.localAddress) return@mapNotNull null
                val flags = columns[2].toIntOrNull(16) ?: 0
                if ((flags and 0x2) == 0) return@mapNotNull null // ATF_COM: complete entry
                val mac = columns[3].lowercase()
                if (onlyMacs.isNotEmpty() && mac !in onlyMacs) return@mapNotNull null
                ip
            }.distinct().toList()
        }
        }.onFailure { Timber.d(it, "WFD: legacy ARP fast-path unavailable") }.getOrDefault(emptyList())
    }

    /** Run one source session; discovery continues independently for replacement senders. */
    private fun runSession(socket: Socket) {
        var owner: com.weekd.miracastreceiver.service.PlaybackSessionManager.Session? = null
        val renderingAllowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val transportId = java.util.UUID.randomUUID().toString()
        // Concurrent handshakes must not bind the current sender's UDP port.
        val sessionRtpPort = synchronized(rtpPorts) {
            (rtpPort until rtpPort + MAX_CONNECTIONS * 2 step 2).first { rtpPorts.add(it) }
        }
        val sourceIp = socket.inetAddress.hostAddress ?: "unknown"
        var receiver: RtpReceiver? = null
        var playbackDisconnect: (() -> Unit)? = null
        try {
            onConnectionRequested?.invoke("Miracast Source", sourceIp)

            // Bind before any M3 response can advertise this port. If the port is not
            // available, fail this RTSP attempt instead of negotiating a dead RTP path.
            val activeReceiver = RtpReceiver(sessionRtpPort, {
                if (renderingAllowed.get()) com.weekd.miracastreceiver.ui.PlayerActivity.miracastSurface else null
            }).apply {
                onError = { error ->
                    Timber.e("Miracast RTP error: $error")
                    // A dead UDP path cannot recover inside the current RTSP session.
                    // Closing only this Source socket lets the normal retry loop rebuild it.
                    runCatching { socket.close() }
                }
            }
            receiver = activeReceiver
            if (!activeReceiver.start(publishActive = false)) {
                throw IllegalStateException("Unable to bind Miracast RTP port $sessionRtpPort")
            }

            val disconnect = {
                renderingAllowed.set(false)
                activeReceiver.stop()
                // Close just this source. Removing the entire P2P group would also
                // disconnect a replacement sender that has already joined it.
                runCatching { socket.close() }
                Unit
            }
            playbackDisconnect = disconnect
            playbacks[socket] = disconnect

            if (!isRunning) return
            val handler = WfdSessionHandler(context, socket, sessionRtpPort, uibcEnabled = uibcEnabled).apply {
                onSessionEstablished = { onConnectionEstablished?.invoke(it) }
                playbackSessionId = -1L // Bound server sessions must obtain ownership before opening a player.
                onStreamStart = { port ->
                    PlaybackSessions.onMain {
                        owner = PlaybackSessions.begin(context, Source.MIRACAST, transportId, disconnect)
                        owner?.let {
                            playbackSessionId = it.id
                            RtpReceiver.active = activeReceiver
                            renderingAllowed.set(true)
                            onStreamStarted?.invoke(port)
                        } ?: close()
                    }
                }
                onStreamStop = { onStreamStopped?.invoke() }
            }
            activeReceiver.onVideoRecoveryRequested = {
                scope.launch {
                    runCatching { handler.requestKeyFrame() }
                        .onFailure { Timber.w(it, "WFD: keyframe request failed") }
                }
            }

            handler.handleSession()          // 阻塞直到会话结束
        } finally {
            renderingAllowed.set(false)
            receiver?.onVideoRecoveryRequested = null
            receiver?.stop()
            if (playbackDisconnect != null) playbacks.remove(socket)
            synchronized(rtpPorts) { rtpPorts.remove(sessionRtpPort) }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                owner?.let { PlaybackSessions.end(it.id, disconnect = false) }
            }
        }
    }

    fun stop() {
        isRunning = false
        playbacks.values.toList().forEach { it.invoke() }
        connections.values.toList().forEach { runCatching { it.close() } }
        scope.cancel()
        Timber.i("WFD session starter stopped")
    }

    fun isRunning(): Boolean = isRunning

    fun disconnectSender() {
        reconnectAfterMs = android.os.SystemClock.elapsedRealtime() + 5000
        playbacks.values.toList().forEach { it.invoke() }
        connections.values.toList().forEach { runCatching { it.close() } }
        onSenderDisconnected?.invoke()
    }
}
