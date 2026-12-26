package com.weekd.miracastreceiver.miracast

import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.util.Log

/**
 * 以 uid 1000(system) 运行的入口：由 vendor 的 system 执行器通过 app_process 启动。
 *
 * 为什么这样做：`WifiP2pManager.setWFDInfo()` 需要 signature 级的
 * `CONFIGURE_WIFI_DISPLAY` 权限。普通应用拿不到，但 `android.uid.system`
 * （uid 1000，本 ROM 的 com.jmgo.systemapi 就在这个 shared uid 下）已被授予该权限
 * （`dumpsys package com.jmgo.systemapi` 可见 granted=true）。因此在 uid 1000 的
 * 进程里调这个 API 就能走框架正常路径，无需 root、无需直接和 supplicant socket 对话。
 *
 * 启动方式（由 WfdModernHelper 拼好交给 system 执行器）：
 *   app_process -Djava.class.path=<base.apk> /system/bin \
 *       com.weekd.miracastreceiver.miracast.WfdSystemMain modern <port> <token> <base64-name>
 */
object WfdSystemMain {
    private const val TAG = "WfdSystem"
    private const val RESULT_PROP = "debug.jmgo.wfd.framework"
    @Volatile private var diagnosticLogging = false

    @JvmStatic
    fun main(args: Array<String>) {
        diagnosticLogging = args.any { it == "--log" }
        if (args.firstOrNull() == "list") {
            listApi()
            System.exit(0)
            return
        }
        if (args.firstOrNull() == "name") {
            setDeviceName(args)
            return
        }
        if (args.firstOrNull() == "modern") {
            advertiseModern(args)
            return
        }
        val port = args.getOrNull(0)?.toIntOrNull() ?: 7236
        val token = args.getOrNull(1).orEmpty()
        val disable = args.getOrNull(2) == "disable"
        // One property per run, so a stale value from an earlier run can never be
        // mistaken for this run's result.
        val resultProp = if (token.isNotEmpty()) "$RESULT_PROP.$token" else RESULT_PROP
        try {
            runCatching { Looper.prepareMainLooper() }

            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val ctx = at.getMethod("getSystemContext").invoke(thread) as Context

            val mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            val callbackThread = android.os.HandlerThread("wfd-cb").apply { start() }
            val channel = mgr.initialize(ctx, callbackThread.looper, null)

            val wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val info = wfdCls.getDeclaredConstructor().newInstance()
            val enabled = !disable
            // 这台 ROM 用 setEnabled/isEnabled，AOSP 用 setWfdEnabled；两个都容错尝试。
            if (!invokeIfPresent(wfdCls, info, "setEnabled", Boolean::class.javaPrimitiveType, enabled)) {
                invokeIfPresent(wfdCls, info, "setWfdEnabled", Boolean::class.javaPrimitiveType, enabled)
            }
            val primarySink = runCatching { wfdCls.getField("DEVICE_TYPE_PRIMARY_SINK").getInt(null) }
                .getOrDefault(1)
            invokeIfPresent(wfdCls, info, "setDeviceType", Int::class.javaPrimitiveType, primarySink)
            invokeIfPresent(wfdCls, info, "setSessionAvailable", Boolean::class.javaPrimitiveType, enabled)
            invokeIfPresent(wfdCls, info, "setControlPort", Int::class.javaPrimitiveType, port)
            invokeIfPresent(wfdCls, info, "setMaxThroughput", Int::class.javaPrimitiveType, 50)
            if (enabled) setUibcBit(wfdCls, info)

            // 有的 ROM 是 setWFDInfo，有的是 setWfdInfo；两个都试。
            val signature = arrayOf(
                WifiP2pManager.Channel::class.java,
                wfdCls,
                WifiP2pManager.ActionListener::class.java
            )
            val method = runCatching { WifiP2pManager::class.java.getMethod("setWFDInfo", *signature) }
                .getOrElse { WifiP2pManager::class.java.getMethod("setWfdInfo", *signature) }

            // Report the actual asynchronous result, never a fixed sleep.
            val latch = java.util.concurrent.CountDownLatch(1)
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    setProp(resultProp, "success")
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    setProp(resultProp, "failure:$reason")
                    latch.countDown()
                }
            }
            method.invoke(mgr, channel, info, listener)
            // Callback is delivered on the HandlerThread looper; the helper process can
            // exit as soon as the result is known (or after the timeout).
            val done = latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) setProp(resultProp, "timeout")

            if (disable) {
                // Clearing the WFD info alone leaves the P2P group's probe responses
                // advertising the sink; mirror WifiDirectManager.stop().
                val cleanup = java.util.concurrent.CountDownLatch(2)
                val cleanupListener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        cleanup.countDown()
                    }

                    override fun onFailure(reason: Int) {
                        cleanup.countDown()
                    }
                }
                runCatching { mgr.clearLocalServices(channel, cleanupListener) }
                runCatching { mgr.removeGroup(channel, cleanupListener) }
                cleanup.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            runCatching { callbackThread.quitSafely() }
        } catch (t: Throwable) {
            setProp(resultProp, "error:${t.javaClass.simpleName}")
            logError("failed: $t", t)
        } finally {
            System.exit(0)
        }
    }

    /**
     * Channel 2 framework path. Run as uid 1000 through the vendor system executor,
     * set the P2P device name first, then publish the Wi-Fi Display Sink capabilities
     * and explicitly enter P2P listen state.
     */
    private fun advertiseModern(args: Array<String>) {
        // Always emit diagnostics for the privileged Channel 2 process. The app's
        // own permission snapshot is not authoritative for this isolated process.
        diagnosticLogging = true
        val port = args.getOrNull(1)?.toIntOrNull() ?: 7236
        val token = args.getOrNull(2).orEmpty()
        val encodedName = args.getOrNull(3).orEmpty()
        val disable = args.getOrNull(4) == "disable"
        val resultProp = if (token.isNotEmpty()) "$RESULT_PROP.$token" else RESULT_PROP
        var callbackThread: android.os.HandlerThread? = null
        try {
            val actualUid = android.os.Process.myUid()
            logInfo("modern helper process uid=$actualUid api=${android.os.Build.VERSION.SDK_INT} token=$token")
            if (actualUid != android.os.Process.SYSTEM_UID) {
                setProp(resultProp, "wrong_uid:$actualUid")
                throw SecurityException("Channel 2 framework backend must run as uid 1000; actual uid=$actualUid")
            }
            runCatching { Looper.prepareMainLooper() }
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val ctx = at.getMethod("getSystemContext").invoke(thread) as Context
            val hasWfdPermission = ctx.checkSelfPermission("android.permission.CONFIGURE_WIFI_DISPLAY") ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val hasNamePermission = listOf(
                "android.permission.NETWORK_SETTINGS",
                "android.permission.NETWORK_STACK",
                "android.permission.OVERRIDE_WIFI_CONFIG"
            ).any { permission ->
                ctx.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            logInfo("modern helper uid=${android.os.Process.myUid()} api=${android.os.Build.VERSION.SDK_INT} " +
                "CONFIGURE_WIFI_DISPLAY=$hasWfdPermission P2P_NAME_PERMISSION=$hasNamePermission")
            if (!disable && !hasNamePermission) {
                setProp(resultProp, "permission_P2P_device_name_denied")
                throw SecurityException("system executor UID lacks NETWORK_SETTINGS/NETWORK_STACK/OVERRIDE_WIFI_CONFIG")
            }
            if (!disable && !hasWfdPermission) {
                setProp(resultProp, "permission_CONFIGURE_WIFI_DISPLAY_denied")
                throw SecurityException("system executor UID lacks CONFIGURE_WIFI_DISPLAY")
            }
            val name = if (disable) "" else {
                val decoded = decodeName(encodedName) ?: throw IllegalArgumentException("invalid P2P device name")
                P2pDeviceName.fromDisplayName(decoded) ?: throw IllegalArgumentException("invalid P2P device name")
            }

            val mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            val handlerThread = android.os.HandlerThread("wfd-modern-cb").apply { start() }
            callbackThread = handlerThread
            val channel = mgr.initialize(ctx, handlerThread.looper, null)
                ?: throw IllegalStateException("WifiP2pManager.initialize returned null")

            if (!disable) {
                // Android 11+ protects setDeviceName with NETWORK_SETTINGS / NETWORK_STACK /
                // OVERRIDE_WIFI_CONFIG. Run this before WFD IE publication and before group
                // creation so the very first P2P probe response contains the selected name.
                val nameResult = awaitAction("setDeviceName") { listener ->
                    WifiP2pManager::class.java.getMethod(
                        "setDeviceName",
                        WifiP2pManager.Channel::class.java,
                        String::class.java,
                        WifiP2pManager.ActionListener::class.java
                    ).invoke(mgr, channel, name, listener)
                }
                if (nameResult != "success") {
                    setProp(resultProp, "name_$nameResult")
                    logError("modern channel failed to publish P2P device name: $nameResult")
                    return
                }
                logInfo("modern channel P2P device name set: $name")
            }

            // Driver hint: MIRACAST_SINK=2 reduces channel dwell/scan interference on
            // supported chipsets. It is an optimization hint, not the WFD advertisement.
            runCatching {
                WifiP2pManager::class.java.getMethod(
                    "setMiracastMode", Int::class.javaPrimitiveType
                ).invoke(mgr, if (disable) 0 else 2)
                logInfo("Miracast driver mode set to ${if (disable) "DISABLED" else "SINK"}")
            }.onFailure { logWarn("setMiracastMode unavailable/denied: ${it.message}") }

            val wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val info = wfdCls.getDeclaredConstructor().newInstance()
            val enabled = !disable
            val enableSetter = invokeIfPresent(
                wfdCls, info, "setEnabled", Boolean::class.javaPrimitiveType, enabled
            ) || invokeIfPresent(
                wfdCls, info, "setWfdEnabled", Boolean::class.javaPrimitiveType, enabled
            )
            if (!enableSetter) throw NoSuchMethodException("WifiP2pWfdInfo enable setter missing")
            val primarySink = runCatching {
                wfdCls.getField("DEVICE_TYPE_PRIMARY_SINK").getInt(null)
            }.getOrDefault(1)
            invokeIfPresent(wfdCls, info, "setDeviceType", Int::class.javaPrimitiveType, primarySink)
            invokeIfPresent(wfdCls, info, "setSessionAvailable", Boolean::class.javaPrimitiveType, enabled)
            invokeIfPresent(wfdCls, info, "setControlPort", Int::class.javaPrimitiveType, port)
            invokeIfPresent(wfdCls, info, "setMaxThroughput", Int::class.javaPrimitiveType, 50)
            if (enabled) setUibcBit(wfdCls, info)

            // API 34 introduced the public camel-case method. Keep the hidden legacy
            // spelling as a fallback for vendor builds that backport the framework API.
            val signature = arrayOf(
                WifiP2pManager.Channel::class.java,
                wfdCls,
                WifiP2pManager.ActionListener::class.java
            )
            val setInfo = runCatching {
                WifiP2pManager::class.java.getMethod("setWfdInfo", *signature)
            }.getOrElse {
                WifiP2pManager::class.java.getMethod("setWFDInfo", *signature)
            }
            val wfdResult = awaitAction("setWfdInfo") { listener ->
                setInfo.invoke(mgr, channel, info, listener)
            }
            if (wfdResult != "success") {
                logError("modern channel WFD information failed: $wfdResult")
                if (!disable) {
                    setProp(resultProp, "wfd_$wfdResult")
                    return
                }
                // During shutdown, still stop listening and clear services/groups even
                // if the framework refuses to clear the WFD element.
            }

            if (!disable) {
                // Merely storing WFDInfo is not sufficient on many Android 14 vendor
                // builds: the P2P interface must also remain in listen state to answer
                // discovery/probe requests from external Miracast sources.
                val listenMethod = WifiP2pManager::class.java.getMethod(
                    "startListening",
                    WifiP2pManager.Channel::class.java,
                    WifiP2pManager.ActionListener::class.java
                )
                val listenResult = awaitAction("startListening", 8_000L) { listener ->
                    listenMethod.invoke(mgr, channel, listener)
                }
                if (listenResult != "success") {
                    setProp(resultProp, "listen_$listenResult")
                    logError("modern channel could not enter P2P listen state: $listenResult")
                    return
                }
                logInfo("modern channel entered P2P listen state")
            } else {
                // Stop listening before removing the group; otherwise some vendor builds
                // keep answering P2P probes after the receiver service has stopped.
                runCatching {
                    val stop = WifiP2pManager::class.java.getMethod(
                        "stopListening",
                        WifiP2pManager.Channel::class.java,
                        WifiP2pManager.ActionListener::class.java
                    )
                    awaitAction("stopListening", 3_000L) { listener -> stop.invoke(mgr, channel, listener) }
                }.onFailure { logWarn("stopListening unavailable: ${it.message}") }
                val cleanup = java.util.concurrent.CountDownLatch(2)
                val cleanupListener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { cleanup.countDown() }
                    override fun onFailure(reason: Int) { cleanup.countDown() }
                }
                runCatching { mgr.clearLocalServices(channel, cleanupListener) }
                runCatching { mgr.removeGroup(channel, cleanupListener) }
                cleanup.await(3, java.util.concurrent.TimeUnit.SECONDS)
                if (wfdResult != "success") {
                    setProp(resultProp, "wfd_stop_$wfdResult")
                    return
                }
            }

            setProp(resultProp, "success")
            logInfo("modern channel ${if (disable) "stopped" else "advertised WFD primary sink"} on port $port")
        } catch (t: Throwable) {
            setProp(resultProp, "error:${t.javaClass.simpleName}:${t.message}")
            logError("modern WFD advertisement failed: $t", t)
        } finally {
            runCatching { callbackThread?.quitSafely() }
            System.exit(0)
        }
    }

    private fun awaitAction(
        label: String,
        timeoutMs: Long = 8_000L,
        invoke: (WifiP2pManager.ActionListener) -> Unit
    ): String {
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference("pending")
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                result.set("success")
                latch.countDown()
            }
            override fun onFailure(reason: Int) {
                result.set("failure:$reason")
                latch.countDown()
            }
        }
        invoke(listener)
        if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            result.compareAndSet("pending", "timeout")
        }
        logInfo("$label result=${result.get()}")
        return result.get()
    }

    /** UIBC support is WFD device-info bit 8; Android 16 exposes no public setter. */
    private fun setUibcBit(wfdCls: Class<*>, info: Any) {
        runCatching {
            val field = wfdCls.getDeclaredField("mDeviceInfo")
            field.isAccessible = true
            field.setInt(info, field.getInt(info) or 0x100)
            logInfo("deviceInfo=0x${Integer.toHexString(field.getInt(info))}")
        }.onFailure { logWarn("UIBC bit not set: ${it.message}") }
    }

    /**
     * Set the Wi-Fi Direct device name as uid 1000. Windows shows this name in
     * the wireless display list instead of the supplicant's Android_XXXX default.
     */
    private fun setDeviceName(args: Array<String>) {
        val token = args.getOrNull(1).orEmpty()
        val encoded = args.getOrNull(2).orEmpty()
        val resultProp = if (token.isNotEmpty()) "$RESULT_PROP.$token" else RESULT_PROP
        try {
            runCatching { Looper.prepareMainLooper() }

            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val ctx = at.getMethod("getSystemContext").invoke(thread) as Context

            val mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            val callbackThread = android.os.HandlerThread("wfd-name").apply { start() }
            val channel = mgr.initialize(ctx, callbackThread.looper, null)
            val name = decodeName(encoded) ?: throw IllegalArgumentException("bad name")
            val latch = java.util.concurrent.CountDownLatch(1)
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    setProp(resultProp, "success")
                    logInfo("device name set: $name")
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    setProp(resultProp, "failure:$reason")
                    logWarn("device name failed: $reason")
                    latch.countDown()
                }
            }
            WifiP2pManager::class.java.getMethod(
                "setDeviceName",
                WifiP2pManager.Channel::class.java,
                String::class.java,
                WifiP2pManager.ActionListener::class.java
            ).invoke(mgr, channel, name, listener)
            val done = latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) setProp(resultProp, "timeout")
            runCatching { callbackThread.quitSafely() }
        } catch (t: Throwable) {
            setProp(resultProp, "error:${t.javaClass.simpleName}")
            logError("set name failed: $t", t)
        } finally {
            System.exit(0)
        }
    }

    private fun decodeName(encoded: String): String? = runCatching {
        val bytes = android.util.Base64.decode(
            encoded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
        String(bytes, Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun listApi() {
        runCatching {
            val wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            wfdCls.declaredConstructors.forEach { c ->
                logInfo("ctor(${c.parameterTypes.joinToString { it.simpleName }})")
            }
            wfdCls.declaredFields.forEach { f ->
                logInfo("field ${f.name}: ${f.type.simpleName}")
            }
            wfdCls.declaredMethods.sortedBy { it.name }.forEach { m ->
                logInfo("method ${m.name}(${m.parameterTypes.joinToString { it.simpleName }})")
            }
        }
    }

    private fun invokeIfPresent(cls: Class<*>, target: Any, name: String, type: Class<*>?, value: Any): Boolean =
        runCatching { cls.getMethod(name, type).invoke(target, value); true }
            .onFailure { logWarn("skip $name: ${it.message}") }
            .getOrDefault(false)

    private fun logInfo(message: String) {
        if (diagnosticLogging) Log.i(TAG, message)
    }

    private fun logWarn(message: String, error: Throwable? = null) {
        if (!diagnosticLogging) return
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    }

    private fun logError(message: String, error: Throwable? = null) {
        if (!diagnosticLogging) return
        if (error != null) Log.e(TAG, message, error) else Log.e(TAG, message)
    }

    private fun setProp(key: String, value: String) {
        runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("set", String::class.java, String::class.java).invoke(null, key, value)
        }
    }
}
