package com.weekd.miracastreceiver.miracast

import android.content.Context
import timber.log.Timber
import java.io.File

/**
 * Miracast Channel 1 (Android 12 and below).
 *
 * This channel is intentionally isolated from Channel 2: it publishes the WFD Sink
 * subelement directly through the wpa_supplicant control socket under su. It never
 * invokes the system-UID framework executor and never switches to Channel 2.
 */
object Channel1WfdRootHelper {
    private const val BINARY_NAME = "libwfdctl.so"
    private const val ROOT_PROBE_TIMEOUT_MS = 5_000L
    private const val ROOT_COMMAND_TIMEOUT_MS = 12_000L

    private val CTRL_SOCKET_PATHS = listOf(
        "/data/vendor/wifi/wpa/sockets/p2p-dev-wlan0",
        "/data/misc/wifi/sockets/p2p-dev-wlan0",
        "/data/vendor/wifi/wpa/sockets/p2p0",
        "/data/misc/wifi/sockets/p2p0",
        "/data/vendor/wifi/wpa/sockets/wlan0",
        "/data/misc/wifi/sockets/wlan0"
    )

    /** WFD Device Info subelement: primary sink, session available, RTSP port, 50 Mbps. */
    private fun subelementHex(controlPort: Int, maxThroughputMbps: Int = 50): String =
        "0006" + "0011" + "%04x".format(controlPort) + "%04x".format(maxThroughputMbps)

    fun advertiseSink(context: Context, controlPort: Int = 7236): Boolean =
        advertiseLegacySinkResult(context, controlPort) == WfdAdvertiseResult.COMMAND_SENT

    fun advertiseSinkResult(context: Context, controlPort: Int = 7236): WfdAdvertiseResult =
        advertiseLegacySinkResult(context, controlPort)

    /** Publish a real WFD IE; no custom/non-standard supplicant commands are used. */
    fun advertiseLegacySinkResult(
        context: Context,
        controlPort: Int = 7236,
        displayName: String? = null
    ): WfdAdvertiseResult {
        if (!isRootAvailable()) return WfdAdvertiseResult.ROOT_UNAVAILABLE

        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) {
            Timber.w("WFD: Channel 1 helper $BINARY_NAME is missing")
            return WfdAdvertiseResult.HELPER_MISSING
        }

        // The P2P name is best-effort and must not prevent publication of the WFD IE.
        if (!displayName.isNullOrBlank() && !setDeviceName(context, displayName)) {
            Timber.w("WFD: Channel 1 could not set the P2P device name; publishing WFD IE anyway")
        }

        val commands = listOf(
            "SET wifi_display 1",
            "WFD_SUBELEM_SET 0 ${subelementHex(controlPort)}"
        )
        val accepted = runAsRoot(rootSocketCommand(binary.absolutePath, commands), ROOT_COMMAND_TIMEOUT_MS)
        return if (accepted) {
            Timber.i("WFD: Channel 1 WFD_SUBELEM_SET accepted by supplicant (port=$controlPort)")
            WfdAdvertiseResult.COMMAND_SENT
        } else {
            Timber.w("WFD: Channel 1 supplicant rejected or did not acknowledge WFD publication")
            WfdAdvertiseResult.COMMAND_FAILED
        }
    }

    /** Set the native P2P name through Channel 1's own supplicant route. */
    fun setDeviceName(context: Context, displayName: String): Boolean {
        val name = Channel1P2pDeviceName.fromDisplayName(displayName) ?: return false
        if (!isRootAvailable()) return false
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) return false

        val nativeNameSet = runAsRoot(
            rootSocketCommand(binary.absolutePath, listOf("SET device_name $name")),
            ROOT_COMMAND_TIMEOUT_MS
        )

        // Keep Android's stored P2P name in sync too; some ROMs apply this value
        // when WifiP2pManager is initialized even when live supplicant SET is restricted.
        val persistentNameSet = runAsRoot(
            "settings put global wifi_p2p_device_name ${Channel1P2pDeviceName.quote(name)}",
            ROOT_COMMAND_TIMEOUT_MS
        )
        if (!nativeNameSet && !persistentNameSet) {
            Timber.w("WFD: Channel 1 could not update either live or persistent P2P device name")
            return false
        }
        if (!nativeNameSet) {
            Timber.w("WFD: Channel 1 persistent P2P name saved; live supplicant name was not acknowledged")
        }
        return true
    }

    /** Stop only Channel 1's supplicant publication. Channel 2 is not touched. */
    fun stopAdvertising(context: Context): Boolean {
        if (!isRootAvailable()) return false
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) return false
        val commands = listOf("SET wifi_display 0", "WFD_SUBELEM_SET 0")
        val stopped = runAsRoot(rootSocketCommand(binary.absolutePath, commands), ROOT_COMMAND_TIMEOUT_MS)
        Timber.i("WFD: Channel 1 supplicant stop %s", if (stopped) "ok" else "failed")
        return stopped
    }

    fun isRootAvailable(): Boolean = runAsRoot(
        "test \"$(id -u)\" = 0",
        timeoutMs = ROOT_PROBE_TIMEOUT_MS
    )

    private fun rootSocketCommand(binary: String, arguments: List<String>): String {
        val binaryArg = Channel1P2pDeviceName.quote(binary)
        val commandArgs = arguments.joinToString(" ") { Channel1P2pDeviceName.quote(it) }
        val checks = CTRL_SOCKET_PATHS.joinToString("; ") { path ->
            "if [ -S ${Channel1P2pDeviceName.quote(path)} ]; then " +
                "if $binaryArg ${Channel1P2pDeviceName.quote(path)} $commandArgs; then exit 0; fi; fi"
        }
        return "$checks; exit 1"
    }

    private fun runAsRoot(command: String, timeoutMs: Long = ROOT_COMMAND_TIMEOUT_MS): Boolean = try {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val outcome = executeChannel1RootCommand(process, timeoutMs)
        if (!outcome.succeeded) {
            Timber.w(
                "WFD: Channel 1 root command failed/timed out (${timeoutMs}ms, " +
                    "exit=${outcome.exitCode}, timedOut=${outcome.timedOut}, output=${outcome.output.take(1600)})"
            )
        }
        outcome.succeeded
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        Timber.d("WFD: Channel 1 root unavailable: ${e.message}")
        false
    }
}
