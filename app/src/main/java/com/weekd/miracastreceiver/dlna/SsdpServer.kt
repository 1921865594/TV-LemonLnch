package com.weekd.miracastreceiver.dlna

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * SSDP (Simple Service Discovery Protocol) server for DLNA/UPnP discovery.
 *
 * Bind order is intentional: SO_REUSEADDR must be configured before binding UDP/1900.
 * Android TV firmware often has another UPnP implementation in the same process/user.
 * The multicast group is joined on the interface that owns the current LAN address so
 * Wi-Fi and Ethernet/VPN routes do not silently select the wrong interface.
 */
class SsdpServer(
    private val context: Context,
    private val deviceUuid: String,
    @Volatile private var localIp: String,
    @Volatile private var httpPort: Int = 8080
) {
    companion object {
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val SSDP_SEARCH_PATTERN = "M-SEARCH"

        private const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
        private const val SERVICE_TYPE_AV = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val SERVICE_TYPE_RC = "urn:schemas-upnp-org:service:RenderingControl:1"
        private const val SERVICE_TYPE_CM = "urn:schemas-upnp-org:service:ConnectionManager:1"
    }

    private var multicastSocket: MulticastSocket? = null
    private var serverJob: Job? = null
    private var notifyJob: Job? = null
    private var refreshJob: Job? = null
    @Volatile private var isListening = false
    private val scope = CoroutineScope(Dispatchers.IO)
    private val advertisedTargets = listOf(
        "upnp:rootdevice", "uuid:$deviceUuid", DEVICE_TYPE, SERVICE_TYPE_AV, SERVICE_TYPE_RC, SERVICE_TYPE_CM
    )

    fun updateEndpoint(newLocalIp: String, newHttpPort: Int) {
        if (newLocalIp.isNotBlank() && newLocalIp != "127.0.0.1") localIp = newLocalIp
        if (newHttpPort in 1..65535) httpPort = newHttpPort
        Timber.i("SSDP endpoint updated: http://$localIp:$httpPort/device.xml")
        if (isListening) refreshAdvertisement()
    }

    fun start(onStarted: ((Boolean) -> Unit)? = null) {
        if (serverJob?.isActive == true) {
            Timber.w("SSDP server start ignored: job is already active")
            onStarted?.invoke(isListening)
            return
        }

        serverJob = scope.launch {
            var socket: MulticastSocket? = null
            try {
                val group = InetAddress.getByName(SSDP_ADDRESS)
                val groupAddress = InetSocketAddress(group, SSDP_PORT)
                val activeSocket = MulticastSocket(null).apply {
                    // Set reuse before bind; MulticastSocket(1900) binds too early.
                    reuseAddress = true
                    bind(InetSocketAddress(SSDP_PORT))
                    soTimeout = 0
                }
                socket = activeSocket
                val iface = networkInterfaceFor(localIp)
                if (iface != null) {
                    try {
                        activeSocket.networkInterface = iface
                        activeSocket.joinGroup(groupAddress, iface)
                        Timber.i("SSDP joined $SSDP_ADDRESS:$SSDP_PORT on ${iface.name} ($localIp)")
                    } catch (interfaceError: Exception) {
                        Timber.w(interfaceError, "SSDP join on ${iface.name} failed; retrying default interface")
                        @Suppress("DEPRECATION")
                        activeSocket.joinGroup(group)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    activeSocket.joinGroup(group)
                    Timber.w("SSDP joined multicast group on default interface; no interface owns $localIp")
                }

                multicastSocket = activeSocket
                isListening = true
                Timber.i("SSDP server listening on UDP $SSDP_PORT")
                onStarted?.invoke(true)
                startPeriodicNotify()

                val buffer = ByteArray(2048)
                while (!activeSocket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    activeSocket.receive(packet)
                    val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (message.contains(SSDP_SEARCH_PATTERN, ignoreCase = true)) {
                        handleSearchRequest(message, packet.address, packet.port)
                    }
                }
            } catch (e: Exception) {
                isListening = false
                Timber.e(e, "SSDP server failed to bind/join/listen on UDP $SSDP_PORT")
                onStarted?.invoke(false)
            } finally {
                isListening = false
                runCatching { socket?.close() }
                if (multicastSocket === socket) multicastSocket = null
            }
        }
    }

    fun stop() {
        notifyJob?.cancel()
        notifyJob = null
        refreshJob?.cancel()
        refreshJob = null
        try {
            if (isListening) sendByebye()
            serverJob?.cancel()
            multicastSocket?.close()
            multicastSocket = null
            isListening = false
            Timber.i("SSDP server stopped")
        } catch (e: Exception) {
            Timber.e(e, "Error stopping SSDP server")
        }
    }

    private fun networkInterfaceFor(address: String): NetworkInterface? = runCatching {
        NetworkInterface.getByInetAddress(InetAddress.getByName(address))
            ?.takeIf { it.isUp && it.supportsMulticast() }
    }.getOrNull()

    private fun handleSearchRequest(message: String, address: InetAddress, port: Int) {
        val searchTarget = extractSearchTarget(message) ?: return
        Timber.d("SSDP search from ${address.hostAddress}:$port ST=$searchTarget")
        if (searchTarget == "ssdp:all") {
            advertisedTargets.forEach { sendSearchResponse(address, port, it) }
            return
        }

        val shouldRespond = when {
            searchTarget == "upnp:rootdevice" -> true
            searchTarget.contains("MediaRenderer") -> true
            searchTarget.contains("AVTransport") -> true
            searchTarget.contains("RenderingControl") -> true
            searchTarget.contains("ConnectionManager") -> true
            searchTarget == "uuid:$deviceUuid" -> true
            else -> false
        }
        if (shouldRespond) sendSearchResponse(address, port, searchTarget)
    }

    internal fun extractSearchTarget(message: String): String? {
        for (line in message.lineSequence()) {
            if (line.isBlank()) break
            if (line.startsWith("ST:", ignoreCase = true)) {
                return line.substring(3).trim().ifEmpty { null }
            }
        }
        return null
    }

    private fun currentLocation(): String = "http://$localIp:$httpPort/device.xml"

    private fun sendSearchResponse(address: InetAddress, port: Int, searchTarget: String) {
        val location = currentLocation()
        val response = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("CACHE-CONTROL: max-age=1800\r\n")
            append("EXT:\r\n")
            append("LOCATION: $location\r\n")
            append("SERVER: Android UPnP/1.0 TV-LemonLnch/1.0\r\n")
            append("ST: $searchTarget\r\n")
            append("USN: uuid:$deviceUuid")
            when {
                searchTarget == "upnp:rootdevice" -> append("::upnp:rootdevice")
                searchTarget.contains("device:") || searchTarget.contains("service:") -> append("::$searchTarget")
            }
            append("\r\n\r\n")
        }

        try {
            val socket = DatagramSocket(null)
            try {
                // Pin the response source address to the LAN receiving the M-SEARCH.
                runCatching { socket.bind(InetSocketAddress(InetAddress.getByName(localIp), 0)) }
                    .onFailure { Timber.w(it, "SSDP response bind to $localIp failed; using default route") }
                val data = response.toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(data, data.size, address, port))
                Timber.d("Sent SSDP response to ${address.hostAddress}:$port LOCATION=$location")
            } finally {
                socket.close()
            }
        } catch (e: Exception) {
            Timber.e(e, "Error sending SSDP response")
        }
    }

    private fun startPeriodicNotify() {
        notifyJob?.cancel()
        notifyJob = scope.launch {
            try {
                delay(2_000)
                sendNotify()
                while (true) {
                    delay(30 * 60 * 1000L)
                    sendNotify()
                }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    Timber.e(e, "Error in periodic SSDP notify")
                }
            }
        }
    }

    /** Ask clients to reload device.xml after endpoint/name changes. */
    fun refreshAdvertisement() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            sendByebye()
            delay(250)
            if (isListening) sendNotify()
        }
    }

    private fun createMulticastSendSocket(): MulticastSocket {
        val socket = MulticastSocket(null)
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(localIp), 0))
        } catch (error: Exception) {
            Timber.w(error, "SSDP multicast bind to $localIp failed; using wildcard bind")
            socket.bind(InetSocketAddress(0))
        }
        networkInterfaceFor(localIp)?.let { iface ->
            runCatching { socket.networkInterface = iface }
                .onFailure { Timber.w(it, "Unable to select SSDP multicast interface ${iface.name}") }
        }
        socket.timeToLive = 2
        return socket
    }

    private fun sendNotify() {
        val location = currentLocation()
        try {
            createMulticastSendSocket().use { socket ->
                val group = InetAddress.getByName(SSDP_ADDRESS)
                for (nt in advertisedTargets) {
                    val message = buildString {
                        append("NOTIFY * HTTP/1.1\r\n")
                        append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("LOCATION: $location\r\n")
                        append("NT: $nt\r\n")
                        append("NTS: ssdp:alive\r\n")
                        append("SERVER: Android UPnP/1.0 TV-LemonLnch/1.0\r\n")
                        append("USN: uuid:$deviceUuid")
                        if (nt != "uuid:$deviceUuid") append("::$nt")
                        append("\r\n\r\n")
                    }
                    val data = message.toByteArray(Charsets.UTF_8)
                    socket.send(DatagramPacket(data, data.size, group, SSDP_PORT))
                }
            }
            Timber.i("Sent SSDP NOTIFY messages LOCATION=$location")
        } catch (e: Exception) {
            Timber.e(e, "Error sending SSDP notify")
        }
    }

    private fun sendByebye() {
        try {
            createMulticastSendSocket().use { socket ->
                val group = InetAddress.getByName(SSDP_ADDRESS)
                for (nt in advertisedTargets) {
                    val message = buildString {
                        append("NOTIFY * HTTP/1.1\r\n")
                        append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
                        append("NT: $nt\r\n")
                        append("NTS: ssdp:byebye\r\n")
                        append("USN: uuid:$deviceUuid")
                        if (nt != "uuid:$deviceUuid") append("::$nt")
                        append("\r\n\r\n")
                    }
                    val data = message.toByteArray(Charsets.UTF_8)
                    socket.send(DatagramPacket(data, data.size, group, SSDP_PORT))
                }
            }
            Timber.i("Sent SSDP byebye messages")
        } catch (e: Exception) {
            Timber.e(e, "Error sending SSDP byebye")
        }
    }
}
