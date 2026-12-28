package com.weekd.miracastreceiver.service

import android.app.Notification
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import com.weekd.miracastreceiver.dlna.isImageUri
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.content.BroadcastReceiver
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.LemonLnch.R
import com.weekd.miracastreceiver.cast.CastPlayerBridge
import com.weekd.miracastreceiver.ui.CastActivityLauncher
import com.weekd.miracastreceiver.cast.GoogleCastReceiver
import com.weekd.miracastreceiver.airplay.AirPlayCapabilities
import com.weekd.miracastreceiver.airplay.fitMirrorResolution
import com.weekd.miracastreceiver.airplay.orientMirrorResolution
import com.weekd.miracastreceiver.airplay.AirPlayReceiver
import com.weekd.miracastreceiver.discovery.DeviceInfoProvider
import com.weekd.miracastreceiver.discovery.MdnsAdvertiser
import com.weekd.miracastreceiver.dlna.DlnaMediaRenderer
import com.weekd.miracastreceiver.dlna.SsdpServer
import com.weekd.miracastreceiver.dlna.UpnpHttpServer
import com.LemonLnch.BuildConfig
import com.weekd.miracastreceiver.miracast.MiracastChannelCallbacks
import com.weekd.miracastreceiver.miracast.MiracastChannelRuntime
import com.weekd.miracastreceiver.miracast.Channel1MiracastRuntime
import com.weekd.miracastreceiver.miracast.Channel2MiracastRuntime
import com.weekd.miracastreceiver.miracast.MiracastUibcRouter
import com.weekd.miracastreceiver.miracast.WfdAdvertiseResult
import com.weekd.miracastreceiver.util.AppLanguage
import com.weekd.miracastreceiver.util.AppSettings
import android.content.SharedPreferences
import com.weekd.miracastreceiver.utils.NetworkUtils
import timber.log.Timber
import java.util.UUID
import com.weekd.miracastreceiver.service.PlaybackSessionManager.Source

/**
 * 投屏接收后台服务
 * 保持应用在后台持续监听投屏连接
 */
class CastReceiverService : Service() {

    companion object {
        /** 由 BootReceiver 设置：标记这次启动来自开机广播。 */
        const val EXTRA_FROM_BOOT = "from_boot"

        private const val ACTION_STOP_CAST = "com.weekd.miracastreceiver.STOP_CAST"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cast_receiver_service"
        private const val ACTION_UPDATE_POSITION = "com.weekd.miracastreceiver.ACTION_UPDATE_POSITION"
        private const val ACTION_PLAYBACK_STOPPED = "com.weekd.miracastreceiver.ACTION_PLAYBACK_STOPPED"

        /** 局域网接收器等待 IP 的轮询间隔。 */
        private const val NETWORK_RETRY_INTERVAL_MS = 5_000L
    }

    private lateinit var airPlayReceiver: AirPlayReceiver
    private lateinit var dlnaRenderer: DlnaMediaRenderer
    private lateinit var castPlayerBridge: CastPlayerBridge
    private lateinit var googleCastReceiver: GoogleCastReceiver
    private lateinit var castPlusReceiver: com.weekd.miracastreceiver.castplus.CastPlusReceiver
    private lateinit var ssdpServer: SsdpServer
    private lateinit var upnpHttpServer: UpnpHttpServer
    private var customMiracastAdvertiser: MdnsAdvertiser? = null
    /** Only one API-level-selected Miracast runtime is instantiated; its internals are channel-private. */
    private var activeWfdRuntime: MiracastChannelRuntime? = null
    private val selectedMiracastChannel: Int by lazy(LazyThreadSafetyMode.NONE) {
        AppSettings.getMiracastBroadcastChannel(this)
    }
    /** Individual start flags prevent one failed protocol from suppressing the others. */
    private var airPlayStarted = false
    private var upnpHttpStarted = false
    private var upnpHttpStarting = false
    private var activeUpnpHttpPort: Int? = null
    private var ssdpStarted = false
    private var ssdpStarting = false
    @Volatile private var lanLocalIp: String = "127.0.0.1"
    private var googleCastStarted = false
    private var castPlusStartApplied = false
    private var servicesStarted = false
    private var miracastStarted = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private lateinit var deviceUuid: String
    private var airPlayPlayerStarted = false
    private var airPlaySession: PlaybackSessionManager.Session? = null

    /** initReceivers() 是否已经跑过：没跑过时那些 lateinit 字段不能碰。 */
    private var initialized = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkWaitRunnable: Runnable? = null
    @Volatile private var stopping = false
    private var p2pFailure: ReceiverStatus.Miracast? = null
    private var p2pGroupReady = false
    private var airPlayLandscapeResolution = 1920 to 1080
    private val nameListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_RECEIVER_NAME && miracastStarted && !stopping) {
            activeWfdRuntime?.updateDeviceName(DeviceInfoProvider(this).getDeviceName())
        }
        if (key == AppSettings.KEY_RECEIVER_NAME && initialized && !stopping) {
            val name = DeviceInfoProvider(this).getDeviceName()
            if (::airPlayReceiver.isInitialized) runCatching { airPlayReceiver.updateDisplayName(name) }
                .onFailure { Timber.e(it, "AirPlay rename failed") }
            if (::upnpHttpServer.isInitialized) runCatching { upnpHttpServer.updateDisplayName(name) }
                .onFailure { Timber.e(it, "UPnP rename failed") }
            if (::ssdpServer.isInitialized) runCatching { ssdpServer.refreshAdvertisement() }
                .onFailure { Timber.e(it, "SSDP refresh failed") }
            if (::googleCastReceiver.isInitialized) runCatching { googleCastReceiver.updateDisplayName(name) }
                .onFailure { Timber.e(it, "Google Cast rename failed") }
            if (::castPlusReceiver.isInitialized) runCatching { castPlusReceiver.updateDisplayName(name) }
                .onFailure { Timber.e(it, "Cast+ rename failed") }
            refreshCustomMiracastAdvertising()
        }
        if (key == AppSettings.KEY_AIRPLAY_PORTRAIT_DISPLAY && initialized && !stopping &&
            ::airPlayReceiver.isInitialized) {
            val (width, height) = orientMirrorResolution(airPlayLandscapeResolution.first,
                airPlayLandscapeResolution.second, AppSettings.isAirPlayPortraitDisplay(this))
            runCatching { airPlayReceiver.updateDisplayResolution(width, height) }
                .onFailure { Timber.e(it, "AirPlay resolution refresh failed") }
        }
    }

    private val playerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                CastPlayerBridge.ACTION_STATE -> {
                    if (::castPlayerBridge.isInitialized) castPlayerBridge.onState(intent)
                }
                "com.weekd.miracastreceiver.DISCONNECT_SENDER" -> {
                    val owner = intent.getLongExtra(PlaybackSessions.EXTRA_SESSION, -1L)
                    if (owner == -1L || !PlaybackSessions.isCurrent(owner)) return
                    PlaybackSessions.end(owner)
                }
                ACTION_UPDATE_POSITION -> {
                    if (!::dlnaRenderer.isInitialized) return
                    val position = intent.getLongExtra("position", 0L)
                    val duration = intent.getLongExtra("duration", 0L)
                    val isPlaying = intent.getBooleanExtra("is_playing", false)
                    val sessionId = intent.getLongExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, -1L)
                    dlnaRenderer.onPlayerPosition(sessionId, position, duration, isPlaying)
                    Timber.d("Player position updated: $position / $duration")
                }
                ACTION_PLAYBACK_STOPPED -> {
                    if (!::dlnaRenderer.isInitialized) return
                    val sessionId = intent.getLongExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, -1L)
                    val releaseMedia = intent.getBooleanExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_RELEASE_DLNA_MEDIA, false)
                    if (dlnaRenderer.onPlayerStopped(sessionId, releaseMedia) && ::upnpHttpServer.isInitialized) {
                        upnpHttpServer.notifyAvTransportChanged()
                    }
                }
            }
        }
    }

    /** 通知、DLNA 默认标题等文案跟随应用内选择的语言 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate() {
        ReceiverStatus.service = ReceiverStatus.Service.STARTING
        ReceiverStatus.miracast = ReceiverStatus.Miracast.CHECKING
        super.onCreate()
        AppSettings.observe(this, nameListener)
        runCatching { registerPlayerStateReceiver() }
            .onFailure { Timber.e(it, "Player state broadcast registration failed; receiver protocols will continue") }
        Timber.i("CastReceiverService created package=$packageName sdk=${Build.VERSION.SDK_INT}")
        runCatching { createNotificationChannel() }
            .onFailure { Timber.e(it, "Notification channel creation failed") }
        // startForeground 放在 onStartCommand 里：前台服务类型要看这次是不是开机拉起的
        // （Android 15 起 BOOT_COMPLETED 不允许启动 mediaPlayback 类型）。
    }

    /**
     * 局域网接收器初始化。开机启动时网络还没就绪，DLNA/SSDP 需要本机 IP 才能正确绑定，
     * 所以推迟到 [startWhenNetworkReady] 拿到 IP 之后再做，且只做一次。
     */
    private fun initReceivers() {
        if (!::deviceUuid.isInitialized) deviceUuid = generateDeviceUuid()
        val deviceName = runCatching { DeviceInfoProvider(this).getDeviceName() }
            .getOrDefault("Android TV")

        // Every receiver is constructed independently. A vendor crypto/codec/API failure
        // in one protocol must never prevent AirPlay, DLNA, Google Cast or Cast+ from
        // registering its own discovery records.
        if (!::airPlayReceiver.isInitialized) {
            try {
                val displayResolution = getBestDisplayResolution()
                airPlayLandscapeResolution = if (AirPlayCapabilities.hardwareHevc4k) {
                    displayResolution
                } else {
                    fitMirrorResolution(displayResolution.first, displayResolution.second, 1920, 1080)
                }
                val mirrorResolution = orientMirrorResolution(airPlayLandscapeResolution.first,
                    airPlayLandscapeResolution.second, AppSettings.isAirPlayPortraitDisplay(this))
                Timber.i("AirPlay mirror advertised resolution: ${mirrorResolution.first}x${mirrorResolution.second}")
                airPlayReceiver = AirPlayReceiver(
                    context = this,
                    displayName = deviceName,
                    mirrorWidth = mirrorResolution.first,
                    mirrorHeight = mirrorResolution.second,
                    audioEnabled = true,
                    onPlaybackRequested = {
                        PlaybackSessions.onMain {
                            if (PlaybackSessions.current(Source.AIRPLAY) == null) {
                                airPlaySession = PlaybackSessions.begin(this, Source.AIRPLAY) {
                                    airPlaySession = null
                                    airPlayPlayerStarted = false
                                    airPlayReceiver.disconnectSender()
                                }
                            }
                            airPlaySession?.id ?: -1L
                        }
                    },
                    videoSurfaceProvider = { com.weekd.miracastreceiver.ui.PlayerActivity.airPlaySurface },
                    onStateChanged = { state ->
                        Timber.i("AirPlay state: $state")
                        if (state == com.weekd.miracastreceiver.airplay.AirPlayState.CONNECTED && !airPlayPlayerStarted &&
                            airPlaySession?.id?.let { PlaybackSessions.isCurrent(it) } == true) {
                            airPlayPlayerStarted = true
                            val playerIntent = Intent(this, com.weekd.miracastreceiver.ui.PlayerActivity::class.java).apply {
                                putExtra(PlaybackSessions.EXTRA_SESSION, airPlaySession?.id ?: -1L)
                                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_TITLE, getString(R.string.title_iphone_mirror))
                                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_IS_AIRPLAY_MIRROR, true)
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            }
                            CastActivityLauncher.launch(this, playerIntent, "AirPlay mirror")
                        }
                    },
                    onSessionEnded = { ended ->
                        PlaybackSessions.end(ended, disconnect = false)
                        if (airPlaySession?.id == ended) {
                            airPlaySession = null
                            airPlayPlayerStarted = false
                        }
                    },
                    onSenderNameChanged = { sender -> Timber.i("AirPlay sender: $sender") }
                )
                Timber.i("AirPlay receiver constructed")
            } catch (error: Throwable) {
                Timber.e(error, "AirPlay receiver initialization failed; continuing with other protocols")
            }
        }

        if (!::dlnaRenderer.isInitialized || !::upnpHttpServer.isInitialized || !::ssdpServer.isInitialized) {
            try {
                initDlnaServices()
                Timber.i("DLNA/UPnP receiver constructed")
            } catch (error: Throwable) {
                Timber.e(error, "DLNA receiver initialization failed; continuing with other protocols")
            }
        }

        if (!::castPlayerBridge.isInitialized) {
            try {
                castPlayerBridge = CastPlayerBridge(this)
                Timber.i("Cast player bridge constructed")
            } catch (error: Throwable) {
                Timber.e(error, "Google Cast player bridge initialization failed")
            }
        }
        if (!::googleCastReceiver.isInitialized && ::castPlayerBridge.isInitialized) {
            try {
                googleCastReceiver = GoogleCastReceiver(this, deviceName, deviceUuid, castPlayerBridge.session)
                Timber.i("Google Cast receiver constructed")
            } catch (error: Throwable) {
                Timber.e(error, "Google Cast receiver initialization failed; continuing with other protocols")
            }
        }
        if (!::castPlusReceiver.isInitialized) {
            try {
                castPlusReceiver = com.weekd.miracastreceiver.castplus.CastPlusReceiver(this)
                Timber.i("Huawei Cast+ receiver constructed")
            } catch (error: Throwable) {
                Timber.e(error, "Huawei Cast+ initialization failed; continuing with other protocols")
            }
        }
        initialized = true
    }

    private fun registerPlayerStateReceiver() {
        val playerStateFilter = IntentFilter().apply {
            addAction(CastPlayerBridge.ACTION_STATE)
            addAction("com.weekd.miracastreceiver.DISCONNECT_SENDER")
            addAction(ACTION_UPDATE_POSITION)
            addAction(ACTION_PLAYBACK_STOPPED)
        }
        // ContextCompat 而非直接调用：带 flags 的重载是 API 26 才有的，
        // 老电视（Android 5/6/7）上直接调会 NoSuchMethodError 闪退。
        ContextCompat.registerReceiver(
            this, playerStateReceiver, playerStateFilter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun getBestDisplayResolution(): Pair<Int, Int> {
        // Display.getSupportedModes / getMode 是 API 23 起才有的，而 minSdk 是 21。
        // 这个方法在服务 onCreate 里调用，低版本上直接调会 NoSuchMethodError 闪退，
        // 所以 Android 5.x 直接用 displayMetrics（精度略低但够用）。
        var width = resources.displayMetrics.widthPixels
        var height = resources.displayMetrics.heightPixels

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val display = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
            val mode = display?.supportedModes
                ?.maxByOrNull { it.physicalWidth * it.physicalHeight }
                ?: display?.mode
            if (mode != null) {
                width = mode.physicalWidth
                height = mode.physicalHeight
            }
        }
        val longSide = maxOf(width, height).coerceIn(1280, 3840)
        val shortSide = minOf(width, height).coerceIn(720, 2160)
        return longSide to shortSide
    }

    private fun initWfdServer() {
        val callbacks = MiracastChannelCallbacks(
            onStartupState = { state ->
                if (!stopping) {
                    p2pFailure = when (state) {
                        "STARTING" -> null
                        "UNSUPPORTED" -> ReceiverStatus.Miracast.UNSUPPORTED
                        "PERMISSION_REQUIRED" -> ReceiverStatus.Miracast.PERMISSION_REQUIRED
                        "WIFI_DISABLED" -> ReceiverStatus.Miracast.WIFI_DISABLED
                        "FAILED" -> ReceiverStatus.Miracast.SETUP_FAILED
                        else -> ReceiverStatus.Miracast.SETUP_FAILED
                    }
                    ReceiverStatus.miracast = p2pFailure ?: ReceiverStatus.Miracast.CHECKING
                }
            },
            onWfdConfigured = {
                if (!stopping && p2pGroupReady && p2pFailure == null) {
                    ReceiverStatus.miracast = ReceiverStatus.Miracast.ADVERTISING
                }
            },
            onGroupCreated = { groupName ->
                Timber.i("Wi-Fi Direct group created for Miracast: %s", groupName)
                p2pGroupReady = true
                p2pFailure = null
                if (!stopping) ReceiverStatus.miracast = ReceiverStatus.Miracast.ADVERTISING
            },
            onDeviceConnected = { deviceName ->
                Timber.i("Miracast device connected: %s", deviceName)
            }
        )

        // The service is only a dispatcher. The selected runtime owns its complete
        // discovery/RTSP/Root/P2P lifecycle and no inactive channel is constructed.
        MiracastUibcRouter.selectChannel(selectedMiracastChannel)
        activeWfdRuntime = when (selectedMiracastChannel) {
            AppSettings.MIRACAST_BROADCAST_CHANNEL_LEGACY -> {
                Timber.i("Miracast Channel 1 selected: creating isolated legacy runtime")
                Channel1MiracastRuntime(this, DeviceInfoProvider(this).getDeviceName(), callbacks)
            }
            else -> {
                Timber.i("Miracast Channel 2 selected: creating isolated modern runtime")
                Channel2MiracastRuntime(this, DeviceInfoProvider(this).getDeviceName(), callbacks)
            }
        }
    }

    private fun initDlnaServices() {
        val deviceInfoProvider = DeviceInfoProvider(this)
        val localIp = lanLocalIp.takeIf { it != "127.0.0.1" }
            ?: NetworkUtils.getLocalIpAddress(this) ?: "127.0.0.1"

        // 创建 DLNA MediaRenderer
        dlnaRenderer = DlnaMediaRenderer()

        // 设置回调
        dlnaRenderer.onSetUri = { uri, metadata ->
            Timber.i("DLNA SetURI: $uri")
            val state = dlnaRenderer.getState()
            // 启动 PlayerActivity 并播放
            val intent = Intent(this, com.weekd.miracastreceiver.ui.PlayerActivity::class.java).apply {
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_SOURCE_TYPE, "DLNA")
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, dlnaRenderer.getMediaSessionId())
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SENDER_ADDRESS, state.senderAddress)
                if (state.playlist.size > 1) {
                    putStringArrayListExtra(
                        com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_URIS,
                        ArrayList(state.playlist)
                    )
                    putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_START_INDEX, state.currentIndex)
                } else {
                    putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_URI, uri)
                }
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_TITLE, extractTitle(metadata))
                extractMimeType(metadata)?.let {
                    putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_MIME_TYPE, it)
                }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            // SOAP invokes this callback under the renderer lock. Queue arbitration
            // rather than blocking that lock while the main thread stops the old owner.
            val mediaSession = dlnaRenderer.getMediaSessionId()
            mainHandler.post {
                if (stopping || mediaSession != dlnaRenderer.getMediaSessionId()) return@post
                val transport = if (isImageUri(uri)) PlaybackSessionManager.DLNA_PHOTOS else null
                val session = PlaybackSessions.begin(this, Source.DLNA, transport) {
                    dlnaRenderer.onPlayerStopped(mediaSession, releaseMedia = true)
                    upnpHttpServer.notifyAvTransportChanged()
                } ?: return@post
                intent.putExtra(PlaybackSessions.EXTRA_SESSION, session.id)
                CastActivityLauncher.launch(this, intent, "DLNA playback")
            }
        }

        dlnaRenderer.onPlay = {
            Timber.i("DLNA Play")
            // 发送播放广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_PLAY).apply {
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onPause = {
            Timber.i("DLNA Pause")
            // 发送暂停广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_PAUSE).apply {
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onStop = {
            Timber.i("DLNA Stop")
            // 发送停止广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_STOP).apply {
                setPackage(packageName)
            }
            // Gallery senders often send Stop immediately before the next URI.
            // The renderer already reports STOPPED. Defer only dismissing the photo.
            if (isImageUri(dlnaRenderer.getState().uri)) {
                val mediaSession = dlnaRenderer.getMediaSessionId()
                mainHandler.postDelayed({
                    if (!stopping && mediaSession == dlnaRenderer.getMediaSessionId() &&
                        dlnaRenderer.getState().transportState == DlnaMediaRenderer.TransportState.STOPPED) {
                        sendDlnaCommand(intent)
                    }
                }, 500L)
            } else {
                sendDlnaCommand(intent)
            }
        }

        dlnaRenderer.onSeek = { position ->
            Timber.i("DLNA Seek: $position")
            // 发送跳转广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_SEEK).apply {
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_SEEK_POSITION, position)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onVolumeChanged = { volume ->
            Timber.i("DLNA Volume: $volume")
            // 发送音量广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_SET_VOLUME).apply {
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_VOLUME, volume)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onSpeedChanged = { speed ->
            Timber.i("DLNA Speed: $speed")
            // 发送播放速度广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_SET_SPEED).apply {
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_SPEED, speed)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onQualityUriChanged = { uri ->
            Timber.i("DLNA Quality URI: $uri")
            // 发送画质 URI 变化广播到 PlayerActivity
            val intent = Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_SET_QUALITY_URL).apply {
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_QUALITY_URI, uri)
                putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SENDER_ADDRESS, dlnaRenderer.getState().senderAddress)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        // 创建 UPnP HTTP 服务器
        upnpHttpServer = UpnpHttpServer(
            context = this,
            renderer = dlnaRenderer,
            deviceUuid = deviceUuid,
            deviceName = deviceInfoProvider.getDeviceName(),
            manufacturer = Build.MANUFACTURER,
            modelName = Build.MODEL,
            localIp = localIp,
            port = 8080
        )

        // 创建 SSDP 服务器
        ssdpServer = SsdpServer(
            context = this,
            deviceUuid = deviceUuid,
            localIp = localIp,
            httpPort = 8080
        )
    }

    private fun sendDlnaCommand(intent: Intent) {
        val mediaSession = dlnaRenderer.getMediaSessionId()
        mainHandler.post {
            val owner = PlaybackSessions.current(Source.DLNA) ?: return@post
            if (mediaSession != dlnaRenderer.getMediaSessionId()) return@post
            intent.putExtra(PlaybackSessions.EXTRA_SESSION, owner.id)
            intent.putExtra(com.weekd.miracastreceiver.ui.PlayerActivity.EXTRA_SOURCE_TYPE, "DLNA")
            sendBroadcast(intent)
        }
    }

    private fun decodeDlnaMetadata(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    private fun extractTitle(metadata: String): String {
        val decoded = decodeDlnaMetadata(metadata)
        val titlePattern = Regex("(?is)<(?:\\w+:)?title[^>]*>(.*?)</(?:\\w+:)?title>")
        return titlePattern.find(decoded)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: getString(R.string.title_dlna)
    }

    /** MIME type is part of the DLNA DIDL-Lite res protocolInfo field. */
    private fun extractMimeType(metadata: String): String? {
        val decoded = decodeDlnaMetadata(metadata)
        val protocolInfo = Regex("(?i)protocolInfo\\s*=\\s*[\"']([^\"']+)[\"']")
            .find(decoded)?.groupValues?.getOrNull(1) ?: return null
        val mimeType = protocolInfo.split(':').getOrNull(2)?.trim()?.lowercase() ?: return null
        return mimeType.takeIf {
            it.startsWith("video/") || it.startsWith("audio/") ||
                it == "application/vnd.apple.mpegurl" || it == "application/x-mpegurl"
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAST) {
            PlaybackSessions.stop()
            // Stop the service as well as the player: audio can outlive its Surface/Activity.
            airPlayPlayerStarted = false
            sendBroadcast(Intent(com.weekd.miracastreceiver.ui.PlayerActivity.ACTION_STOP).apply {
                setPackage(packageName)
            })
            stopSelf()
            return START_NOT_STICKY
        }
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) ?: false
        Timber.i("CastReceiverService started (fromBoot=$fromBoot)")

        // Keep protocol startup isolated. A WFD/root/framework exception must not prevent
        // the independent LAN discovery protocols from starting (or vice versa).
        try {
            startForegroundCompat(fromBoot)
        } catch (error: Throwable) {
            // Android may terminate a started foreground service that does not call
            // startForeground successfully. Do not continue with sockets and then
            // report a false-running receiver; record the actual blocker explicitly.
            ReceiverStatus.service = ReceiverStatus.Service.STOPPED
            Timber.e(error, "Foreground service promotion failed; receiver startup aborted")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runCatching { acquireWifiMulticastLock() }
            .onFailure { Timber.w(it, "Could not acquire Wi-Fi multicast lock") }
        try {
            startMiracast()
        } catch (error: Throwable) {
            ReceiverStatus.miracast = ReceiverStatus.Miracast.SETUP_FAILED
            Timber.e(error, "Miracast startup failed; LAN protocols will still be started")
        }
        try {
            startWhenNetworkReady()
        } catch (error: Throwable) {
            Timber.e(error, "LAN receiver startup failed; scheduling retry")
            scheduleNetworkRetry()
        }

        return START_STICKY
    }

    /**
     * 前台服务类型：
     * - 正常从界面启动用 mediaPlayback（投屏播放）；
     * - 开机自启必须避开 mediaPlayback —— Android 15 起从 BOOT_COMPLETED 启动该类型
     *   会抛 ForegroundServiceStartNotAllowedException，改用 connectedDevice
     *   （本来也符合"接收局域网设备投屏"的语义，CHANGE_WIFI_STATE 已满足前提条件）。
     */
    private fun startForegroundCompat(fromBoot: Boolean) {
        val type = if (fromBoot) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        // ServiceCompat：type 参数在 API 29 以下会被忽略，老电视上不会崩。
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), type)
    }

    /**
     * 等到拿得到局域网 IP 再启动 AirPlay/DLNA/Google Cast 等局域网接收器。
     * Miracast 已独立启动，不受此处的 IP 等待影响。
     *
     * 开机自启时 Wi-Fi 往往还在连，这时候启动 SSDP/mDNS 会绑到错误的地址，
     * 结果就是服务活着但手机搜不到设备。这里每 5 秒看一次，直到 IP 就绪或服务停止。
     */
    private fun startWhenNetworkReady() {
        if (stopping) return
        networkWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        networkWaitRunnable = null

        val localIp = NetworkUtils.getLocalIpAddress(this)
        if (localIp == null || localIp == "127.0.0.1") {
            Timber.i("LAN network not ready (no usable IPv4 address); retry in ${NETWORK_RETRY_INTERVAL_MS}ms")
            ReceiverStatus.service = ReceiverStatus.Service.WAITING_NETWORK
            scheduleNetworkRetry()
            return
        }
        lanLocalIp = localIp
        if (::upnpHttpServer.isInitialized) upnpHttpServer.updateLocalAddress(localIp)
        if (::ssdpServer.isInitialized) {
            ssdpServer.updateEndpoint(localIp, activeUpnpHttpPort ?: 8080)
        }
        Timber.i("LAN receiver network ready: local IPv4=$localIp")
        startLanServices()
    }

    private fun scheduleNetworkRetry() {
        if (stopping || networkWaitRunnable != null) return
        val runnable = Runnable {
            networkWaitRunnable = null
            runCatching { startWhenNetworkReady() }
                .onFailure { Timber.e(it, "LAN receiver retry failed") }
        }
        networkWaitRunnable = runnable
        mainHandler.postDelayed(runnable, NETWORK_RETRY_INTERVAL_MS)
    }

    /** Publish the source project's custom Android-sender discovery record separately
     * from AirPlay's _airplay._tcp and only after the UPnP HTTP endpoint is initialized. */
    private fun refreshCustomMiracastAdvertising() {
        if (stopping || !upnpHttpStarted) return
        val advertiser = customMiracastAdvertiser ?: MdnsAdvertiser(this).also {
            customMiracastAdvertiser = it
        }
        advertiser.stopMiracastAdvertising()
        val deviceInfo = DeviceInfoProvider(this)
        val discoveryPort = activeUpnpHttpPort ?: 8080
        advertiser.startAdvertising(
            serviceName = deviceInfo.getDeviceName(),
            port = discoveryPort,
            deviceInfo = deviceInfo.getDeviceInfo()
        )
    }

    private fun stopCustomMiracastAdvertising() {
        runCatching { customMiracastAdvertiser?.stopMiracastAdvertising() }
            .onFailure { Timber.w(it, "Custom Miracast mDNS stop failed") }
        customMiracastAdvertiser = null
    }

    private fun startLanServices() {
        if (stopping) return
        initReceivers()
        if (::airPlayReceiver.isInitialized && !airPlayStarted) {
            try {
                airPlayReceiver.start()
                com.weekd.miracastreceiver.ui.PlayerActivity.mirrorSurfaceListener = {
                    airPlayReceiver.onVideoSurfaceChanged()
                }
                airPlayStarted = true
                Timber.i("AirPlay start requested")
            } catch (error: Throwable) {
                Timber.e(error, "AirPlay start failed; other LAN protocols will continue")
            }
        }

        if (::upnpHttpServer.isInitialized && !upnpHttpStarted && !upnpHttpStarting) {
            upnpHttpStarting = true
            try {
                upnpHttpServer.updateLocalAddress(lanLocalIp)
                upnpHttpServer.start { boundPort ->
                    mainHandler.post {
                        upnpHttpStarting = false
                        if (stopping) return@post
                        if (boundPort != null && boundPort in 1..65535) {
                            upnpHttpStarted = true
                            activeUpnpHttpPort = boundPort
                            if (::ssdpServer.isInitialized) {
                                ssdpServer.updateEndpoint(lanLocalIp, boundPort)
                            }
                            Timber.i("UPnP HTTP endpoint ready on TCP $boundPort")
                            runCatching { refreshCustomMiracastAdvertising() }
                                .onFailure { Timber.e(it, "Custom Miracast mDNS registration failed") }
                            startSsdpWhenHttpReady()
                        } else {
                            upnpHttpStarted = false
                            activeUpnpHttpPort = null
                            ssdpStarted = false
                            if (::ssdpServer.isInitialized) runCatching { ssdpServer.stop() }
                            stopCustomMiracastAdvertising()
                            Timber.e("UPnP HTTP bind/listen failed; DLNA SSDP will not advertise a dead URL")
                            scheduleNetworkRetry()
                        }
                        updateLanServiceStatus()
                    }
                }
            } catch (error: Throwable) {
                upnpHttpStarting = false
                upnpHttpStarted = false
                Timber.e(error, "UPnP HTTP start failed synchronously")
            }
        }

        // If the HTTP listener is already active, keep its advertised address in sync
        // with the current Wi-Fi/Ethernet IPv4 address and start SSDP if it was not ready.
        if (upnpHttpStarted) {
            val actualPort = activeUpnpHttpPort ?: upnpHttpServer.listeningPort ?: 8080
            upnpHttpServer.updateLocalAddress(lanLocalIp)
            if (::ssdpServer.isInitialized) {
                ssdpServer.updateEndpoint(lanLocalIp, actualPort)
                startSsdpWhenHttpReady()
            }
            runCatching { refreshCustomMiracastAdvertising() }
                .onFailure { Timber.e(it, "Custom Miracast mDNS registration failed") }
        }

        if (::googleCastReceiver.isInitialized && !googleCastStarted) {
            try {
                googleCastReceiver.start()
                googleCastStarted = true
                Timber.i("Google Cast discovery/listener start requested")
            } catch (error: Throwable) {
                Timber.e(error, "Google Cast start failed")
            }
        }

        if (::castPlusReceiver.isInitialized) {
            try {
                updateCastPlus()
                castPlusStartApplied = true
                Timber.i("Huawei Cast+ startup request applied (enabled=${AppSettings.isCastPlusEnabled(this)})")
            } catch (error: Throwable) {
                Timber.e(error, "Huawei Cast+ start failed")
            }
        }

        updateLanServiceStatus()
    }

    /** SSDP must never advertise LOCATION until the UPnP HTTP socket has really bound. */
    private fun startSsdpWhenHttpReady() {
        if (stopping || !upnpHttpStarted || ssdpStarted || ssdpStarting || !::ssdpServer.isInitialized) return
        ssdpStarting = true
        try {
            ssdpServer.start { started ->
                mainHandler.post {
                    ssdpStarting = false
                    if (stopping) return@post
                    ssdpStarted = started
                    if (started) {
                        Timber.i("SSDP discovery listening on UDP 1900; LOCATION=http://$lanLocalIp:${activeUpnpHttpPort ?: 8080}/device.xml")
                    } else {
                        Timber.e("SSDP listener failed; DLNA discovery will retry")
                        scheduleNetworkRetry()
                    }
                    updateLanServiceStatus()
                }
            }
        } catch (error: Throwable) {
            ssdpStarting = false
            ssdpStarted = false
            Timber.e(error, "SSDP start failed synchronously")
            scheduleNetworkRetry()
        }
    }

    private fun updateLanServiceStatus() {
        servicesStarted = airPlayStarted || upnpHttpStarted || ssdpStarted || googleCastStarted || castPlusStartApplied
        if (servicesStarted) {
            ReceiverStatus.service = ReceiverStatus.Service.RUNNING
            Timber.i("LAN receiver start summary: AirPlay=$airPlayStarted UPnP_HTTP=$upnpHttpStarted(port=${activeUpnpHttpPort ?: "none"}) SSDP=$ssdpStarted GoogleCast=$googleCastStarted CastPlus=$castPlusStartApplied")
        } else {
            ReceiverStatus.service = ReceiverStatus.Service.STARTING
            Timber.e("No LAN protocol could be started; will retry initialization")
        }

        val needsRetry = !airPlayStarted || !upnpHttpStarted || !ssdpStarted ||
            !googleCastStarted || !castPlusStartApplied ||
            !::airPlayReceiver.isInitialized || !::dlnaRenderer.isInitialized ||
            !::upnpHttpServer.isInitialized || !::ssdpServer.isInitialized ||
            !::googleCastReceiver.isInitialized || !::castPlayerBridge.isInitialized ||
            !::castPlusReceiver.isInitialized
        if (needsRetry) {
            Timber.w("Some receiver modules are not initialized/listening; retrying after network/service stabilization")
            scheduleNetworkRetry()
        } else {
            networkWaitRunnable?.let { mainHandler.removeCallbacks(it) }
            networkWaitRunnable = null
        }
    }

    private fun acquireWifiMulticastLock() {
        val current = multicastLock
        if (current?.isHeld == true) return
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: throw IllegalStateException("WifiManager unavailable")
        multicastLock = wifi.createMulticastLock("TV-LemonLnch-Cast-Discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
        Timber.i("Wi-Fi multicast lock acquired for SSDP/mDNS discovery")
    }

    /** Wi-Fi Direct 可在没有路由器连接或局域网 IP 时工作。 */
    private fun startMiracast() {
        if (stopping) return
        if (activeWfdRuntime == null) initWfdServer()
        val runtime = activeWfdRuntime ?: run {
            ReceiverStatus.miracast = ReceiverStatus.Miracast.SETUP_FAILED
            Timber.e("Miracast runtime could not be created")
            return
        }

        if (miracastStarted) {
            runtime.retry { result ->
                if (stopping) return@retry
                if (result == WfdAdvertiseResult.COMMAND_SENT) {
                    ReceiverStatus.miracast = p2pFailure ?: ReceiverStatus.Miracast.ADVERTISING
                } else {
                    ReceiverStatus.miracast = p2pFailure ?: if (result == WfdAdvertiseResult.ROOT_UNAVAILABLE) {
                        ReceiverStatus.Miracast.ROOT_REQUIRED
                    } else ReceiverStatus.Miracast.SETUP_FAILED
                    Timber.e("Miracast retry aborted: Channel %d publication failed (%s)", selectedMiracastChannel, result)
                }
            }
            return
        }

        miracastStarted = true
        p2pGroupReady = false
        p2pFailure = null
        ReceiverStatus.miracast = ReceiverStatus.Miracast.CHECKING
        runtime.start { result ->
            if (stopping) return@start
            if (result == WfdAdvertiseResult.COMMAND_SENT) {
                ReceiverStatus.miracast = p2pFailure ?: ReceiverStatus.Miracast.ADVERTISING
                Timber.i("Miracast Channel %d publication acknowledged", selectedMiracastChannel)
            } else {
                miracastStarted = false
                ReceiverStatus.miracast = p2pFailure ?: if (result == WfdAdvertiseResult.ROOT_UNAVAILABLE) {
                    ReceiverStatus.Miracast.ROOT_REQUIRED
                } else ReceiverStatus.Miracast.SETUP_FAILED
                Timber.e("Miracast Channel %d startup aborted: publication failed (%s)", selectedMiracastChannel, result)
            }
        }
        mainHandler.postDelayed({
            if (!stopping && ReceiverStatus.miracast == ReceiverStatus.Miracast.CHECKING) {
                ReceiverStatus.miracast = ReceiverStatus.Miracast.SETUP_FAILED
            }
        }, 30_000L)
        Timber.i("Miracast/WFD Channel %d runtime started independently of LAN readiness", selectedMiracastChannel)
        if (BuildConfig.DEBUG) {
            runCatching {
                Timber.i("EDID check: %s", runtime.debugEdidValue())
            }.onFailure { Timber.w(it, "EDID check failed") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateCastPlus() {
        if (!::castPlusReceiver.isInitialized) return
        if (com.weekd.miracastreceiver.util.AppSettings.isCastPlusEnabled(this)) castPlusReceiver.start()
        else castPlusReceiver.stop()
    }

    /** 用户从最近任务里划掉应用时也要断开投屏，否则发送端会以为连接还在。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Android can prune an older player task while a newer one is on screen.
        val tasks = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        if (runCatching { tasks.appTasks.any {
                it.taskInfo.topActivity?.className == com.weekd.miracastreceiver.ui.PlayerActivity::class.java.name
            } }.getOrDefault(false)) {
            Timber.i("Ignoring removed task while a player task is still active")
            return
        }
        Timber.i("Task removed, tearing down cast sessions")
        if (activeWfdRuntime != null) shutdownMiracast()
        super.onTaskRemoved(rootIntent)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        PlaybackSessions.stop()
        AppSettings.unobserve(this, nameListener)
        ReceiverStatus.service = ReceiverStatus.Service.STOPPED
        super.onDestroy()
        Timber.i("CastReceiverService destroyed")

        networkWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        networkWaitRunnable = null

        // 即使仍在等待局域网，也必须释放已启动的 WFD/P2P 及系统广播。
        if (activeWfdRuntime != null) shutdownMiracast()

        try {
            unregisterReceiver(playerStateReceiver)
        } catch (e: Exception) {
            Timber.e(e, "Error unregistering playerStateReceiver")
        }

        // Stop each protocol that was actually initialized; partial startup must still
        // release sockets, listeners and the global multicast lock.
        stopCustomMiracastAdvertising()
        com.weekd.miracastreceiver.ui.PlayerActivity.mirrorSurfaceListener = null
        if (::airPlayReceiver.isInitialized) runCatching { airPlayReceiver.stop() }
        if (::ssdpServer.isInitialized) runCatching { ssdpServer.stop() }
        if (::upnpHttpServer.isInitialized) runCatching { upnpHttpServer.stop() }
        if (::googleCastReceiver.isInitialized) runCatching { googleCastReceiver.stop() }
        if (::castPlusReceiver.isInitialized) runCatching { castPlusReceiver.stop() }
        if (::castPlayerBridge.isInitialized) runCatching { castPlayerBridge.stop() }
        multicastLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
            multicastLock = null
        }
    }

    /**
     * 断开 Miracast 并停止对外广播。
     *
     * 注意 WFD IE 和 P2P 组都存在 wpa_supplicant（系统进程）里，**不随应用退出而消失**。
     * 不主动撤销的话，应用关掉之后 Windows 依然能搜到这台设备并尝试连接。
     */
    private fun shutdownMiracast() {
        stopping = true
        miracastStarted = false
        p2pGroupReady = false
        activeWfdRuntime?.stop()
        activeWfdRuntime = null
    }

    private fun generateDeviceUuid(): String {
        // 使用设备信息生成一致的 UUID
        val deviceId = "${Build.MANUFACTURER}-${Build.MODEL}-${Build.SERIAL}"
        return UUID.nameUUIDFromBytes(deviceId.toByteArray()).toString()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                // 渠道已存在时再次创建只会更新名称和描述，切换系统语言后重启服务即可跟着变
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, com.LemonLnch.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopCast = PendingIntent.getService(
            this, 1, Intent(this, CastReceiverService::class.java).setAction(ACTION_STOP_CAST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_waiting))
            .setSmallIcon(R.drawable.ic_stat_miracast)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.notification_stop_cast), stopCast)
            .build()
    }
}
