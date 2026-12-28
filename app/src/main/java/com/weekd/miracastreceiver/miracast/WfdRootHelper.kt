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
object WfdRootHelper {
    private const val BINARY_NAME = "libwfdctl.so"
    private const val ROOT_PROBE_TIMEOUT_MS = 5_000L
    private const val ROOT_COMMAND_TIMEOUT_MS = 12_000L

    // Keep the known BuildFix2 filesystem endpoints first. Several Android 10
    // vendor supplicants expose socket files that accept commands but do not
    // implement/respond to the optional PING probe. Abstract endpoints remain
    // a Channel 1-only fallback after the legacy paths.
    private val CTRL_SOCKET_PATHS = listOf(
        "/data/vendor/wifi/wpa/sockets/p2p-dev-wlan0",
        "/data/misc/wifi/sockets/p2p-dev-wlan0",
        "/data/vendor/wifi/wpa/sockets/p2p0",
        "/data/misc/wifi/sockets/p2p0",
        "/data/vendor/wifi/wpa/sockets/wlan0",
        "/data/misc/wifi/sockets/wlan0"
    )

    private val ABSTRACT_CTRL_SOCKETS = listOf(
        "@android:wpa_p2p0",
        "@android:wpa_wlan0"
    )

    private val CTRL_SOCKET_DIRECTORIES = listOf(
        "/data/vendor/wifi/wpa/sockets",
        "/data/misc/wifi/sockets",
        "/data/vendor/wifi/sockets"
    )

    @Volatile private var lastWorkingControlSocket: String? = null

    /**
     * WFD_SUBELEM_SET takes only the six-byte Device Info payload. Supplicant adds
     * the subelement ID and length while constructing the actual WFD Information Element.
     */
    private fun subelementHex(controlPort: Int, maxThroughputMbps: Int = 50): String =
        "0011" + "%04x".format(controlPort) + "%04x".format(maxThroughputMbps)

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
        val result = runRootSocketCommands(binary, commands)
        return if (result.succeeded) {
            Timber.i("WFD: Channel 1 WFD_SUBELEM_SET accepted by supplicant (port=$controlPort socket=${result.socket})")
            WfdAdvertiseResult.COMMAND_SENT
        } else {
            Timber.w(
                "WFD: Channel 1 WFD publication failed (exit=${result.outcome.exitCode}, " +
                    "timeout=${result.outcome.timedOut}, socket=${result.socket}, output=${result.outcome.output.take(1800)})"
            )
            WfdAdvertiseResult.COMMAND_FAILED
        }
    }

    /** Set the native P2P name through Channel 1's own supplicant route. */
    fun setDeviceName(context: Context, displayName: String): Boolean {
        val name = P2pDeviceName.fromDisplayName(displayName) ?: return false
        if (!isRootAvailable()) return false
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) return false

        val nativeNameResult = runRootSocketCommands(binary, listOf("SET device_name $name"))
        val nativeNameSet = nativeNameResult.succeeded

        // Keep Android's stored P2P name in sync too; some ROMs apply this value
        // when WifiP2pManager is initialized even when live supplicant SET is restricted.
        val persistentNameSet = runAsRoot(
            "settings put global wifi_p2p_device_name ${P2pDeviceName.quote(name)}",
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
        val result = runRootSocketCommands(binary, commands)
        Timber.i(
            "WFD: Channel 1 supplicant stop %s (exit=%s timeout=%s output=%s)",
            if (result.succeeded) "ok" else "failed",
            result.outcome.exitCode,
            result.outcome.timedOut,
            result.outcome.output.take(1000)
        )
        return result.succeeded
    }

    fun isRootAvailable(): Boolean = runAsRoot(
        "test \"$(id -u)\" = 0",
        timeoutMs = ROOT_PROBE_TIMEOUT_MS
    )

    private data class SocketCommandResult(
        val succeeded: Boolean,
        val socket: String?,
        val outcome: Channel1RootCommandOutcome
    )

    /** Try Channel 1's own abstract and filesystem control endpoints, reporting why each failed. */
    private fun runRootSocketCommands(binary: File, arguments: List<String>): SocketCommandResult {
        val command = rootSocketCommand(binary.absolutePath, arguments)
        val outcome = runRootCommand(command, ROOT_COMMAND_TIMEOUT_MS)
        val socket = Regex("WFD_CHANNEL1_SOCKET=([^\\s]+)")
            .find(outcome.output)?.groupValues?.getOrNull(1)
        if (outcome.succeeded && !socket.isNullOrBlank()) lastWorkingControlSocket = socket
        return SocketCommandResult(outcome.succeeded, socket, outcome)
    }

    private fun rootSocketCommand(binary: String, arguments: List<String>): String {
        val binaryArg = P2pDeviceName.quote(binary)
        // Do not gate commands on PING. Some OEM Android 10 supplicant control
        // sockets accept SET/WFD commands but do not answer PING; the actual
        // command's OK/FAIL response is the authoritative capability check.
        val commandArgs = arguments.joinToString(" ") { P2pDeviceName.quote(it) }
        val preferred = lastWorkingControlSocket
        val knownFilePaths = buildList {
            if (!preferred.isNullOrBlank() && !preferred.startsWith("@")) add(preferred)
            addAll(CTRL_SOCKET_PATHS.filterNot { it == preferred })
        }
        val knownFileAttempts = knownFilePaths.joinToString("; ") { socket ->
            val socketArg = P2pDeviceName.quote(socket)
            "if [ -S $socketArg ] && $binaryArg $socketArg $commandArgs; then echo WFD_CHANNEL1_SOCKET=$socket; exit 0; fi"
        }
        val directoryArgs = CTRL_SOCKET_DIRECTORIES.joinToString(" ") { P2pDeviceName.quote(it) }
        val skipKnownPaths = knownFilePaths.joinToString("\n") { socket ->
            "[ \"${'$'}socket\" = ${P2pDeviceName.quote(socket)} ] && continue"
        }
        val fileScan = """
            for dir in $directoryArgs; do
              for socket in "${'$'}dir"/p2p* "${'$'}dir"/wpa_supplicant "${'$'}dir"/wlan* "${'$'}dir"/wifi*; do
                [ -S "${'$'}socket" ] || continue
                $skipKnownPaths
                if $binaryArg "${'$'}socket" $commandArgs; then
                  echo WFD_CHANNEL1_SOCKET="${'$'}socket"
                  exit 0
                fi
              done
            done
        """.trimIndent()
        val abstractCandidates = mutableListOf<String>().apply {
            if (!preferred.isNullOrBlank() && preferred.startsWith("@")) add(preferred)
            addAll(ABSTRACT_CTRL_SOCKETS.filterNot { it == preferred })
        }
        val abstractAttempts = abstractCandidates.joinToString("; ") { socket ->
            val socketArg = P2pDeviceName.quote(socket)
            "if $binaryArg $socketArg $commandArgs; then echo WFD_CHANNEL1_SOCKET=$socket; exit 0; fi"
        }
        return "$knownFileAttempts; $fileScan; $abstractAttempts; exit 1"
    }

    private fun runAsRoot(command: String, timeoutMs: Long = ROOT_COMMAND_TIMEOUT_MS): Boolean =
        runRootCommand(command, timeoutMs).succeeded

    private fun runRootCommand(command: String, timeoutMs: Long): Channel1RootCommandOutcome = try {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val outcome = executeChannel1RootCommand(process, timeoutMs)
        if (outcome.timedOut) {
            Timber.w("WFD: Channel 1 root command timed out after ${timeoutMs}ms: ${outcome.output.take(1200)}")
        } else if (outcome.exitCode != 0) {
            Timber.w("WFD: Channel 1 root command exited ${outcome.exitCode}: ${outcome.output.take(1800)}")
        }
        outcome
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        Timber.w("WFD: Channel 1 root command could not start: ${e.message}")
        Channel1RootCommandOutcome(exitCode = null, timedOut = false, output = e.message.orEmpty())
    }

}
