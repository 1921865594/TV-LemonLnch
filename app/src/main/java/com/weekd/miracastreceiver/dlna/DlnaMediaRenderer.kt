package com.weekd.miracastreceiver.dlna

import timber.log.Timber
import java.util.regex.Pattern
import java.net.InetAddress

internal fun isImageUri(uri: String): Boolean {
    val clean = uri.substringBefore('?').lowercase()
    return clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png") ||
        clean.endsWith(".gif") || clean.endsWith(".webp") || clean.endsWith(".bmp") ||
        clean.startsWith("content://") && clean.contains("image")
}

/**
 * DLNA 媒体渲染器状态管理
 */
class DlnaMediaRenderer {

    enum class TransportState {
        STOPPED,
        PLAYING,
        PAUSED_PLAYBACK,
        TRANSITIONING,
        NO_MEDIA_PRESENT
    }

    data class MediaState(
        var uri: String = "",
        var metadata: String = "",
        var transportState: TransportState = TransportState.NO_MEDIA_PRESENT,
        var volume: Int = 50,
        var muted: Boolean = false,
        var position: Long = 0L,
        var duration: Long = 0L,
        var playlist: List<String> = emptyList(),
        var currentIndex: Int = 0,
        var playbackSpeed: Float = 1f,
        /** IP address of the DLNA controller that submitted SetAVTransportURI. */
        var senderAddress: String? = null
    )

    private var state = MediaState()
    private var mediaSessionId = 0L

    @Synchronized
    fun getMediaSessionId(): Long = mediaSessionId

    var onSetUri: ((String, String) -> Unit)? = null
    var onPlay: (() -> Unit)? = null
    var onPause: (() -> Unit)? = null
    var onStop: (() -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null
    var onSpeedChanged: ((Float) -> Unit)? = null
    var onQualityUriChanged: ((String) -> Unit)? = null
    var onVolumeChanged: ((Int) -> Unit)? = null
    var onMuteChanged: ((Boolean) -> Unit)? = null

    @Synchronized
    fun setAVTransportURI(
        uri: String,
        metadata: String,
        senderAddress: String? = null,
        localAddressFallback: String? = null
    ) {
        mediaSessionId++
        val decodedUri = decodeXmlEntities(uri)
        val remoteSender = normalizeDlnaSenderAddress(senderAddress)
        // Some DLNA controller apps run beside the renderer on the same Android TV.
        // Their SOAP TCP peer is therefore 127.0.0.1/::1 as well. That peer cannot
        // be used as a remote media host; route the sender's local proxy through the
        // TV's advertised LAN address instead (when the proxy listens on LAN).
        val sameDeviceSender = isLoopbackAddress(senderAddress)
        val localFallback = if (sameDeviceSender) normalizeDlnaSenderAddress(localAddressFallback) else null
        state.senderAddress = remoteSender ?: localFallback
        state.uri = rewriteLoopbackMediaUrl(decodedUri, state.senderAddress)
        // DIDL-Lite may contain additional <res> entries (alternate qualities or
        // playlist tracks). Rewrite both metadata and the parsed list before they
        // leave the renderer; PlayerActivity applies a second guard at request time.
        state.metadata = rewriteLoopbackMediaUrl(metadata, state.senderAddress)
        state.playlist = parsePlaylist(state.uri, state.metadata)
            .map { rewriteLoopbackMediaUrl(it, state.senderAddress) }
            .distinct()
        state.currentIndex = state.playlist.indexOf(state.uri).takeIf { it >= 0 } ?: 0
        state.transportState = TransportState.STOPPED
        if (state.uri != decodedUri) {
            Timber.w("DLNA sender advertised a loopback media URL; SOAP peer=$senderAddress, mediaHost=${state.senderAddress}, rewritten=$decodedUri -> ${state.uri}")
        } else if (isLoopbackMediaUrl(decodedUri)) {
            Timber.e("DLNA media URI is still loopback; SOAP peer=$senderAddress resolvedMediaHost=${state.senderAddress} localFallback=$localAddressFallback uri=$decodedUri")
        }
        if (sameDeviceSender && localFallback != null) {
            Timber.w("DLNA controller is local to this TV; loopback media URLs will be routed via TV LAN address $localFallback")
        }
        Timber.i("DLNA SetAVTransportURI: ${state.uri}, soapPeer=$senderAddress mediaHost=${state.senderAddress}, playlist size=${state.playlist.size}")
        onSetUri?.invoke(state.uri, state.metadata)
    }

    @Synchronized
    fun play() {
        if (state.uri.isNotBlank()) {
            state.transportState = TransportState.PLAYING
            Timber.i("DLNA Play")
            onPlay?.invoke()
        }
    }

    @Synchronized
    fun pause() {
        if (state.uri.isBlank()) return
        state.transportState = TransportState.PAUSED_PLAYBACK
        Timber.i("DLNA Pause")
        onPause?.invoke()
    }

    fun stop() {
        setStopped()
        Timber.i("DLNA Stop")
        onStop?.invoke()
    }

    @Synchronized
    fun seek(target: String) {
        if (state.uri.isBlank()) return
        val position = parseTimeToMs(target)
        state.position = position
        Timber.i("DLNA Seek: $target -> $position ms")
        onSeek?.invoke(position)
    }

    fun setPlaybackSpeed(speed: String) {
        val value = speed.toFloatOrNull()?.coerceIn(0.25f, 4f) ?: 1f
        state.playbackSpeed = value
        Timber.i("DLNA SetSpeed: $value")
        onSpeedChanged?.invoke(value)
    }

    @Synchronized
    fun setQualityUri(uri: String, senderAddress: String? = null) {
        if (state.uri.isBlank()) return
        val peerAddress = normalizeDlnaSenderAddress(senderAddress) ?: state.senderAddress
        val decoded = rewriteLoopbackMediaUrl(decodeXmlEntities(uri), peerAddress)
        if (decoded.isNotBlank()) {
            state.uri = decoded
            Timber.i("DLNA SetQualityURI: $decoded (peer=$peerAddress)")
            onQualityUriChanged?.invoke(decoded)
        }
    }

    fun setVolume(volume: Int) {
        state.volume = volume.coerceIn(0, 100)
        Timber.i("DLNA SetVolume: ${state.volume}")
        onVolumeChanged?.invoke(state.volume)
    }

    fun setMute(muted: Boolean) {
        state.muted = muted
        Timber.i("DLNA SetMute: $muted")
        onMuteChanged?.invoke(muted)
    }

    @Synchronized
    fun getState(): MediaState = state.copy()

    @Synchronized
    fun onPlayerStopped(sessionId: Long, releaseMedia: Boolean): Boolean {
        if (sessionId != mediaSessionId) return false
        if (releaseMedia) {
            // A previously active sender must observe an explicit Stop when the
            // TV exits or another protocol takes over. Some controllers keep
            // their playing UI when we jump straight to NO_MEDIA_PRESENT.
            state = MediaState(transportState = TransportState.STOPPED,
                volume = state.volume, muted = state.muted)
            mediaSessionId++
        } else {
            updatePosition(0L, 0L)
            setStopped()
        }
        return releaseMedia
    }

    @Synchronized
    fun onPlayerPosition(sessionId: Long, position: Long, duration: Long, isPlaying: Boolean) {
        // Photos use ImageView. The idle video player must not undo Play or Stop.
        if (sessionId != mediaSessionId || state.uri.isBlank() || isImageUri(state.uri)) return
        updatePosition(position, duration)
        if (isPlaying) setPlaying() else setPaused()
    }

    fun updatePosition(position: Long, duration: Long) {
        state.position = position
        state.duration = duration
    }

    fun setPlaying() {
        state.transportState = TransportState.PLAYING
    }

    fun setStopped() {
        if (state.uri.isNotBlank() || state.transportState != TransportState.NO_MEDIA_PRESENT) {
            state.transportState = TransportState.STOPPED
        }
    }

    fun setPaused() {
        state.transportState = TransportState.PAUSED_PLAYBACK
    }

    private fun parseTimeToMs(time: String): Long {
        return try {
            val parts = time.split(":")
            if (parts.size == 3) {
                val hours = parts[0].toLong()
                val minutes = parts[1].toLong()
                val seconds = parts[2].toDouble()
                ((hours * 3600 + minutes * 60 + seconds) * 1000).toLong()
            } else {
                0L
            }
        } catch (e: Exception) {
            Timber.e(e, "Error parsing time: $time")
            0L
        }
    }

    private fun decodeXmlEntities(value: String): String {
        return value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
    }

    private fun parsePlaylist(currentUri: String, metadata: String): List<String> {
        val uris = mutableListOf<String>()
        // SetAVTransportURI metadata is commonly XML-escaped inside the SOAP body.
        // Decode it before looking for DIDL-Lite items, including namespace-prefixed tags.
        val decodedMetadata = decodeXmlEntities(metadata)
        // A number of senders put DIDL-Lite <item> nodes directly under
        // <DIDL-Lite> without a <container> or the word "playlist". Parse every
        // resource URI rather than relying on those optional wrapper elements.
        val itemPattern = Pattern.compile(
            "<(?:\\w+:)?item\\b[^>]*>.*?<(?:\\w+:)?res\\b[^>]*>(.*?)</(?:\\w+:)?res>.*?</(?:\\w+:)?item>",
            Pattern.DOTALL or Pattern.CASE_INSENSITIVE
        )
        val matcher = itemPattern.matcher(decodedMetadata)
        while (matcher.find()) {
            matcher.group(1)?.trim()?.let { uri ->
                if (uri.isNotBlank()) uris.add(decodeXmlEntities(uri))
            }
        }
        // Ensure the requested current resource remains the first item when a
        // DIDL playlist describes subsequent resources only.
        if (currentUri.isNotBlank() && uris.none { it == currentUri }) uris.add(0, currentUri)
        return uris.distinct()
    }
}

/**
 * 修复部分 DLNA 发送端把自己的本地媒体代理错误地发布成 localhost/127.0.0.1。
 * 对电视接收器来说，loopback 指向电视本机，而媒体代理实际运行在发出
 * SetAVTransportURI SOAP 请求的手机/电脑上。仅当地址确实是 loopback/wildcard
 * 且取得了有效的请求对端 IP 时才替换，普通公网/局域网媒体地址不受影响。
 */
internal fun isLoopbackAddress(senderAddress: String?): Boolean {
    if (senderAddress.isNullOrBlank()) return false
    return runCatching {
        val raw = senderAddress.trim().removeSurrounding("[", "]").substringBefore('%')
        InetAddress.getByName(raw).isLoopbackAddress
    }.getOrDefault(false)
}

internal fun normalizeDlnaSenderAddress(senderAddress: String?): String? {
    if (senderAddress.isNullOrBlank()) return null
    return runCatching {
        val raw = senderAddress.trim().removeSurrounding("[", "]").substringBefore('%')
        InetAddress.getByName(raw).takeUnless {
            it.isLoopbackAddress || it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress
        }?.hostAddress?.substringBefore('%')
    }.getOrNull()
}

internal fun isLoopbackMediaUrl(value: String): Boolean {
    if (value.isBlank()) return false
    val match = Regex("(?i)^https?://(\\[[^]]+]|[^/:?#]+)").find(value.trim()) ?: return false
    val host = match.groupValues[1].removeSurrounding("[", "]").substringBefore('%')
    return when {
        host.equals("localhost", ignoreCase = true) -> true
        host == "0.0.0.0" -> true
        host == "::1" || host == "0:0:0:0:0:0:0:1" -> true
        host.startsWith("127.") -> true
        else -> runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)
    }
}

internal fun rewriteLoopbackMediaUrl(value: String, senderAddress: String?): String {
    if (value.isBlank()) return value
    val senderHost = normalizeDlnaSenderAddress(senderAddress) ?: return value
    val formattedSenderHost = if (senderHost.contains(':')) "[$senderHost]" else senderHost
    val loopbackUrl = Regex(
        "(?i)(https?://)(localhost|127(?:\\.\\d{1,3}){1,3}|0\\.0\\.0\\.0|\\[::1]|\\[0:0:0:0:0:0:0:1])(?=[:/?#]|$)"
    )
    return loopbackUrl.replace(value) { match ->
        "${match.groupValues[1]}$formattedSenderHost"
    }
}

/**
 * SOAP 请求解析工具
 */
object SoapParser {
    fun extractAction(soapAction: String?): String {
        if (soapAction.isNullOrBlank()) return ""
        return soapAction
            .trim('"')
            .substringAfterLast('#')
            .trim()
    }

    fun extractTagValue(xml: String, tagName: String): String {
        // 尝试多种模式匹配，提高兼容性
        val patterns = listOf(
            // 标准格式：<tagName>value</tagName>
            Pattern.compile("<$tagName>(.*?)</$tagName>", Pattern.DOTALL or Pattern.CASE_INSENSITIVE),
            // 命名空间格式：<prefix:tagName>value</prefix:tagName>
            Pattern.compile("<[^:>]+:$tagName>(.*?)</[^:>]+:$tagName>", Pattern.DOTALL or Pattern.CASE_INSENSITIVE),
            // CDATA 格式：<tagName><![CDATA[value]]></tagName>
            Pattern.compile("<$tagName><!\\[CDATA\\[(.*?)\\]\\]></$tagName>", Pattern.DOTALL or Pattern.CASE_INSENSITIVE),
            // 属性格式（有些客户端把值放在属性里）
            Pattern.compile("<$tagName[^>]*>\\s*<!\\[CDATA\\[(.*?)\\]\\]>\\s*</$tagName>", Pattern.DOTALL or Pattern.CASE_INSENSITIVE)
        )

        for (pattern in patterns) {
            val matcher = pattern.matcher(xml)
            if (matcher.find()) {
                val value = matcher.group(1)?.trim().orEmpty()
                if (value.isNotEmpty()) {
                    return value
                }
            }
        }

        // 如果都没匹配到，尝试直接搜索标签名（不区分大小写）
        val fallbackPattern = Pattern.compile("<[^>]*${tagName}[^>]*>(.*?)</[^>]*>", Pattern.DOTALL or Pattern.CASE_INSENSITIVE)
        val fallbackMatcher = fallbackPattern.matcher(xml)
        if (fallbackMatcher.find()) {
            return fallbackMatcher.group(1)?.trim().orEmpty()
        }

        return ""
    }

    fun escapeXml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format("%02d:%02d:%02d", hours, minutes, seconds)
    }
}
