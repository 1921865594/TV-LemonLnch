package com.weekd.miracastreceiver.miracast

import android.content.Context
import android.util.Base64
import com.weekd.miracastreceiver.util.AppLog
import timber.log.Timber
import java.io.File

/**
 * Miracast Channel 2 (Android 13 and above).
 *
 * The preferred path is WifiP2pManager under the vendor's system UID executor. On ROMs
 * without that executor, this channel has its own Root/supplicant path and binary; it
 * does not call, delegate to, or fall back to Channel 1.
 */
object WfdModernHelper {
    private const val BINARY_NAME = "libwfdctl_modern.so"
    private const val ROOT_PROBE_TIMEOUT_MS = 2_500L
    private const val ROOT_COMMAND_TIMEOUT_MS = 10_000L
    private const val ROOT_SYSTEM_FRAMEWORK_TIMEOUT_MS = 15_000L
    private const val RESULT_PROP = "debug.jmgo.wfd.framework"

    @Volatile private var lastFrameworkPort: Int = 7236
    @Volatile private var lastRootFrameworkUsed: Boolean = false

    private val CTRL_SOCKET_CANDIDATES = listOf(
        // Android init may expose the supplicant global control endpoint as an
        // abstract UNIX socket. It is the path used by Android's WifiNative on
        // several Android 9/10 Qualcomm and OEM builds.
        P2pDeviceName.quote("@android:wpa_wlan0"),
        P2pDeviceName.quote("@android:wpa_p2p0"),
        P2pDeviceName.quote("/dev/socket/wpa_wlan0"),
        P2pDeviceName.quote("/dev/socket/wpa_p2p0"),
        P2pDeviceName.quote("/data/vendor/wifi/wpa/sockets/p2p-dev-wlan0"),
        P2pDeviceName.quote("/data/misc/wifi/sockets/p2p-dev-wlan0"),
        P2pDeviceName.quote("/data/vendor/wifi/wpa/sockets/p2p0"),
        P2pDeviceName.quote("/data/misc/wifi/sockets/p2p0"),
        P2pDeviceName.quote("/data/vendor/wifi/wpa/sockets/wlan0"),
        P2pDeviceName.quote("/data/misc/wifi/sockets/wlan0"),
        "/data/vendor/wifi/wpa/sockets/p2p-*",
        "/data/misc/wifi/sockets/p2p-*",
        "/data/vendor/wifi/wpa/sockets/wlan*",
        "/data/misc/wifi/sockets/wlan*",
        "/data/vendor/wifi/wpa/sockets/wifi*",
        "/data/misc/wifi/sockets/wifi*",
        "/data/vendor/wifi/wpa/sockets/*",
        "/data/misc/wifi/sockets/*"
    )

    // WFD_SUBELEM_SET expects the six-byte Device Info payload only. Supplicant
    // adds the subelement ID and length itself; including a leading 0006 here would
    // shift the fields and make receivers parse the control port/throughput incorrectly.
    private fun subelementHex(controlPort: Int, maxThroughputMbps: Int = 50): String =
        "0011" + "%04x".format(controlPort) + "%04x".format(maxThroughputMbps)

    fun advertiseSinkResult(
        context: Context,
        controlPort: Int = 7236,
        displayName: String
    ): WfdAdvertiseResult {
        val name = P2pDeviceName.fromDisplayName(displayName)
            ?: return WfdAdvertiseResult.COMMAND_FAILED

        // Preferred Channel 2 backend: real framework callbacks under system UID.
        if (SystemExecClient.isInstalled(context)) {
            val frameworkResult = advertiseViaSystemExecutor(context, controlPort, name)
            if (frameworkResult == WfdAdvertiseResult.COMMAND_SENT) {
                lastRootFrameworkUsed = false
                return frameworkResult
            }
            Timber.w("WFD: Channel 2 framework path failed ($frameworkResult); trying Channel 2 Root backend")
        } else {
            Timber.i("WFD: Channel 2 system-UID executor is absent; using its independent Root backend")
        }

        // Dedicated Channel 2 Root backend. Try the framework API once more as uid 1000
        // on rooted ROMs without the vendor Binder executor. This remains Channel 2's
        // own path and does not invoke Channel 1's helper or lifecycle.
        if (!isRootAvailable()) return WfdAdvertiseResult.ROOT_UNAVAILABLE
        val rootFrameworkResult = advertiseViaRootSystemUid(context, controlPort, name)
        if (rootFrameworkResult == WfdAdvertiseResult.COMMAND_SENT) return rootFrameworkResult
        Timber.w("WFD: Channel 2 root-launched system framework path failed ($rootFrameworkResult); trying its supplicant backend")

        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) {
            Timber.w("WFD: Channel 2 helper $BINARY_NAME is missing")
            return WfdAdvertiseResult.HELPER_MISSING
        }

        val liveNameSet = runRootCommands(binary, listOf("SET device_name $name"))
        val persistentNameSet = runAsRoot(
            "settings put global wifi_p2p_device_name ${P2pDeviceName.quote(name)}",
            ROOT_COMMAND_TIMEOUT_MS
        )
        if (!liveNameSet && !persistentNameSet) {
            Timber.w("WFD: Channel 2 could not update either live or persistent P2P name; continuing with WFD publication")
        } else if (!liveNameSet) {
            Timber.w("WFD: Channel 2 persistent P2P name saved; live supplicant name was not acknowledged")
        }
        val commands = listOf(
            "SET wifi_display 1",
            "WFD_SUBELEM_SET 0 ${subelementHex(controlPort)}",
            // Channel 2's Root fallback must reproduce startListening() itself.
            "P2P_LISTEN"
        )
        val accepted = runRootCommands(binary, commands)
        return if (accepted) {
            Timber.i("WFD: Channel 2 WFD IE accepted by supplicant (port=$controlPort)")
            WfdAdvertiseResult.COMMAND_SENT
        } else {
            Timber.w("WFD: Channel 2 supplicant rejected or did not acknowledge WFD publication")
            WfdAdvertiseResult.COMMAND_FAILED
        }
    }

    /** Set the visible P2P device name using Channel 2 backends only. */
    fun setDeviceName(context: Context, displayName: String): Boolean {
        val name = P2pDeviceName.fromDisplayName(displayName) ?: return false
        val encoded = Base64.encodeToString(
            name.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

        // The system executor's dedicated name entry uses WifiP2pManager.setDeviceName.
        if (SystemExecClient.isInstalled(context)) {
            val apk = context.applicationInfo?.sourceDir
            if (apk != null) {
                val token = System.nanoTime().toString()
                val resultProp = "$RESULT_PROP.$token"
                val logArg = if (AppLog.isRecordingEnabled(context)) " --log" else ""
                val command = "/system/bin/app_process -Djava.class.path=${P2pDeviceName.quote(apk)} /system/bin " +
                    "com.weekd.miracastreceiver.miracast.WfdSystemMain name $token $encoded$logArg"
                val accepted = SystemExecClient.exec(context, command, 10_000)
                val value = readSystemProperty(resultProp)
                if (accepted && value == "success") return true
                Timber.w("WFD: Channel 2 system executor name update failed (accepted=$accepted result=$value)")
            }
        }

        if (!isRootAvailable()) return false
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.isFile) return false
        val liveNameSet = runRootCommands(binary, listOf("SET device_name $name"))
        val persistentNameSet = runAsRoot(
            "settings put global wifi_p2p_device_name ${P2pDeviceName.quote(name)}",
            3_000L
        )
        if (!liveNameSet && !persistentNameSet) {
            Timber.w("WFD: Channel 2 could not update live or persistent P2P name")
        } else if (!liveNameSet) {
            Timber.w("WFD: Channel 2 persistent P2P name saved; live name was not acknowledged")
        }
        return liveNameSet || persistentNameSet
    }

    private fun advertiseViaSystemExecutor(
        context: Context,
        controlPort: Int,
        displayName: String
    ): WfdAdvertiseResult {
        val apk = context.applicationInfo?.sourceDir
            ?: return WfdAdvertiseResult.COMMAND_FAILED
        val encoded = Base64.encodeToString(
            displayName.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        val token = System.nanoTime().toString()
        val resultProp = "$RESULT_PROP.$token"
        val logArg = if (AppLog.isRecordingEnabled(context)) " --log" else ""
        val command = "/system/bin/app_process -Djava.class.path=$apk /system/bin " +
            "com.weekd.miracastreceiver.miracast.WfdSystemMain modern $controlPort $token $encoded$logArg"
        val accepted = SystemExecClient.exec(context, command, 20_000)
        val value = readSystemProperty(resultProp)
        val success = accepted && value == "success"
        if (success) lastFrameworkPort = controlPort
        Timber.i("WFD: Channel 2 system framework %s (accepted=%s result=%s)",
            if (success) "ok" else "failed", accepted, value)
        return if (success) WfdAdvertiseResult.COMMAND_SENT
        else WfdAdvertiseResult.COMMAND_FAILED
    }

    /** Stop Channel 2 only; try both of its own backends to remove stale state. */
    fun stopAdvertising(context: Context): Boolean {
        var stopped = false
        if (SystemExecClient.isInstalled(context)) {
            val apk = context.applicationInfo?.sourceDir
            if (apk != null) {
                val token = System.nanoTime().toString()
                val resultProp = "$RESULT_PROP.$token"
                val logArg = if (AppLog.isRecordingEnabled(context)) " --log" else ""
                val command = "/system/bin/app_process -Djava.class.path=$apk /system/bin " +
                    "com.weekd.miracastreceiver.miracast.WfdSystemMain modern $lastFrameworkPort $token - disable$logArg"
                val accepted = SystemExecClient.exec(context, command, 25_000)
                val value = readSystemProperty(resultProp)
                val frameworkStopped = accepted && value == "success"
                stopped = stopped || frameworkStopped
                Timber.i("WFD: Channel 2 framework stop %s (accepted=%s result=%s)",
                    if (frameworkStopped) "ok" else "failed", accepted, value)
            }
        }

        val rootAvailable = isRootAvailable()
        if (rootAvailable && lastRootFrameworkUsed) {
            val rootFrameworkStopped = stopViaRootSystemUid(context)
            stopped = stopped || rootFrameworkStopped
            lastRootFrameworkUsed = false
        }
        if (rootAvailable) {
            val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
            if (binary.isFile) {
                val rootStopped = runRootCommands(
                    binary,
                    listOf("P2P_STOP_FIND", "SET wifi_display 0", "WFD_SUBELEM_SET 0")
                )
                stopped = stopped || rootStopped
                Timber.i("WFD: Channel 2 Root stop %s", if (rootStopped) "ok" else "failed")
            }
        }
        return stopped
    }

    /**
     * Channel 2 fallback for rooted AOSP/OEM devices which lack com.jmgo.systemapi.
     * `su 1000 -c` starts app_process as Android's system UID so WifiP2pManager can
     * enforce the same privileged permission checks as the framework executor.
     * If the ROM/SELinux policy refuses the UID transition, the dedicated supplicant
     * backend below is attempted instead.
     */
    private fun advertiseViaRootSystemUid(
        context: Context,
        controlPort: Int,
        displayName: String
    ): WfdAdvertiseResult {
        val apk = context.applicationInfo?.sourceDir
            ?: return WfdAdvertiseResult.COMMAND_FAILED
        val encoded = Base64.encodeToString(
            displayName.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        val token = System.nanoTime().toString()
        val resultProp = "$RESULT_PROP.$token"
        val logArg = if (AppLog.isRecordingEnabled(context)) " --log" else ""
        val appProcess = "/system/bin/app_process -Djava.class.path=${P2pDeviceName.quote(apk)} " +
            "/system/bin com.weekd.miracastreceiver.miracast.WfdSystemMain modern " +
            "$controlPort $token $encoded$logArg"
        return try {
            val process = ProcessBuilder("su", "1000", "-c", appProcess)
                .redirectErrorStream(true)
                .start()
            val outcome = executeRootCommand(process, ROOT_SYSTEM_FRAMEWORK_TIMEOUT_MS)
            val value = readSystemProperty(resultProp)
            val success = outcome.succeeded && value == "success"
            Timber.i("WFD: Channel 2 root system-UID framework %s (exit=%s timeout=%s result=%s output=%s)",
                if (success) "ok" else "failed", outcome.exitCode, outcome.timedOut, value, outcome.output)
            if (success) {
                lastFrameworkPort = controlPort
                lastRootFrameworkUsed = true
                WfdAdvertiseResult.COMMAND_SENT
            } else {
                WfdAdvertiseResult.COMMAND_FAILED
            }
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            Timber.w(e, "WFD: Channel 2 could not launch framework helper as uid 1000")
            WfdAdvertiseResult.COMMAND_FAILED
        }
    }

    private fun stopViaRootSystemUid(context: Context): Boolean {
        val apk = context.applicationInfo?.sourceDir ?: return false
        val token = System.nanoTime().toString()
        val resultProp = "$RESULT_PROP.$token"
        val logArg = if (AppLog.isRecordingEnabled(context)) " --log" else ""
        val appProcess = "/system/bin/app_process -Djava.class.path=${P2pDeviceName.quote(apk)} " +
            "/system/bin com.weekd.miracastreceiver.miracast.WfdSystemMain modern " +
            "$lastFrameworkPort $token - disable$logArg"
        return try {
            val process = ProcessBuilder("su", "1000", "-c", appProcess)
                .redirectErrorStream(true)
                .start()
            val outcome = executeRootCommand(process, ROOT_SYSTEM_FRAMEWORK_TIMEOUT_MS)
            val value = readSystemProperty(resultProp)
            val success = outcome.succeeded && value == "success"
            Timber.i("WFD: Channel 2 root system-UID stop %s (exit=%s timeout=%s result=%s output=%s)",
                if (success) "ok" else "failed", outcome.exitCode, outcome.timedOut, value, outcome.output)
            success
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            Timber.w(e, "WFD: Channel 2 could not stop root-launched system framework advertisement")
            false
        }
    }

    private fun readSystemProperty(key: String): String? = runCatching {
        val properties = Class.forName("android.os.SystemProperties")
        properties.getMethod("get", String::class.java).invoke(null, key) as? String
    }.getOrNull()

    private fun isRootAvailable(): Boolean = runAsRoot(
        "test \"$(id -u)\" = 0",
        ROOT_PROBE_TIMEOUT_MS
    )

    private fun runRootCommands(binary: File, commands: List<String>): Boolean =
        runAsRoot(rootSocketCommand(binary.absolutePath, commands), ROOT_COMMAND_TIMEOUT_MS)

    private fun rootSocketCommand(binary: String, arguments: List<String>): String {
        val binaryArg = P2pDeviceName.quote(binary)
        val commandArgs = arguments.joinToString(" ") { P2pDeviceName.quote(it) }
        val candidates = CTRL_SOCKET_CANDIDATES.joinToString(" ")
        return "for wfd_socket in $candidates; do " +
            "case \"\$wfd_socket\" in @*) ;; *) [ -S \"\$wfd_socket\" ] || continue ;; esac; " +
            "echo WFD_CTRL_TRY=\$wfd_socket; " +
            "if $binaryArg \"\$wfd_socket\" $commandArgs; then exit 0; fi; " +
            "done; echo WFD_CTRL_NO_SOCKET_ACCEPTED_COMMANDS; exit 1"
    }

    private fun runAsRoot(command: String, timeoutMs: Long): Boolean = try {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val outcome = executeRootCommand(process, timeoutMs)
        when {
            outcome.succeeded -> true
            outcome.timedOut -> {
                Timber.w("WFD: Channel 2 Root command timed out after ${timeoutMs}ms; output=${outcome.output}")
                false
            }
            else -> {
                Timber.w("WFD: Channel 2 Root command exited ${outcome.exitCode}; output=${outcome.output}")
                false
            }
        }
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        Timber.d("WFD: Channel 2 Root unavailable: ${e.message}")
        false
    }
}
