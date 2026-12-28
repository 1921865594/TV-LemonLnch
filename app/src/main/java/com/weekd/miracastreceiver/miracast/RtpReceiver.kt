package com.weekd.miracastreceiver.miracast

import android.view.Surface
import kotlinx.coroutines.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Miracast RTP 接收器。
 *
 * 实测确认（对 Windows 11 的 MSMiracastSource）：Miracast 的 RTP 负载类型是 33 = MP2T，
 * 也就是 **H.264 封装在 MPEG-2 传输流里**，而不是裸 H.264 分片。每个 RTP 包 1328 字节 =
 * 12 字节 RTP 头 + 7 × 188 字节 TS 包。
 *
 * 所以这里剥掉 RTP 头后交给 [TsDemuxer] 解复用，解出的 H.264 访问单元由
 * [MiracastVideoRenderer] 直接送进 MediaCodec，音频 PES 交给 [MiracastAudioPlayer] 播放。
 *
 * 刻意不经过 ExoPlayer：播放器的缓冲策略对第二屏幕这种实时用途会引入 10 秒以上延迟，
 * 而这条路径「收到即解码、解完即送显」，延迟只剩编码 + 传输 + 解码的固有开销。
 *
 * @param surfaceProvider 送显目标，应用切后台时返回 null
 */
class RtpReceiver(
    private val port: Int,
    private val surfaceProvider: () -> Surface?
) {

    @Volatile private var socket: DatagramSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var isRunning = false

    @Volatile var onVideoRecoveryRequested: (() -> Unit)? = null
    private val renderer = MiracastVideoRenderer(surfaceProvider) { onVideoRecoveryRequested?.invoke() }
    private val audioPlayer = MiracastAudioPlayer()
    private val demuxer = TsDemuxer(
        onAccessUnit = renderer::onAccessUnit,
        onDiscontinuity = renderer::onDiscontinuity,
        // 和视频保持一致：播放页不在前台（没有 Surface）时不出声
        onAudioPes = { codec, data, pts -> if (surfaceProvider() != null) audioPlayer.onAudioPes(codec, data, pts) },
        onAudioDiscontinuity = audioPlayer::onDiscontinuity
    )

    /**
     * 接收线程与解码线程之间的缓冲。
     *
     * 不能在接收线程上直接解码：MediaCodec 一旦卡顿就会反压到 UDP 接收，内核缓冲区溢出
     * 丢包，而丢包必然花屏。这里让接收线程只做「收包 + 入队」，保证它永远跑得飞快。
     * 有限缓冲吸收短暂的解码停顿。真正溢出后由消费线程按 RTP 序号定位缺口，
     * 接收线程不能跨线程修改解码器或正在拼装的 PES。
     */
    private data class Payload(val sequence: Int, val data: ByteArray, val arrivedMs: Long)
    // Keep the BuildFix2 low-latency queue size. The Channel 2 logs show the decoder
    // sustained ~60 fps with queueDrops=0, so doubling this queue only risks latency.
    private val payloadQueue = ArrayBlockingQueue<Payload>(128)
    private val decoderStopped = CountDownLatch(1)
    @Volatile var queueDrops = 0L

    @Volatile
    var packetsLost = 0L
        private set

    // 统计量，供视频信息面板做差分（累加即可，UI 侧换算速率）
    @Volatile
    var packetsReceived = 0L
        private set

    @Volatile
    var bytesReceived = 0L
        private set

    var onError: ((String) -> Unit)? = null

    companion object {
        /** 当前会话的接收器，供视频信息面板读取统计量。 */
        @Volatile
        var active: RtpReceiver? = null
    }

    /**
     * Bind the UDP socket synchronously before RTSP M3 advertises [port]. The old
     * implementation launched the bind on Dispatchers.IO and returned immediately;
     * a fast Source could complete SETUP/PLAY and send its first IDR before the socket
     * existed. Losing that one-shot IDR can add an entire GOP interval to first picture.
     */
    @Synchronized fun start(publishActive: Boolean = true): Boolean {
        if (isRunning) {
            Timber.w("RTP Receiver already running")
            return true
        }

        val receivingSocket = DatagramSocket(null)
        try {
            runCatching { receivingSocket.receiveBufferSize = 1024 * 1024 }
            receivingSocket.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            runCatching { receivingSocket.close() }
            Timber.e(e, "Failed to bind RTP Receiver on UDP $port")
            onError?.invoke("RTP 接收端口绑定失败: ${e.message}")
            return false
        }

        socket = receivingSocket
        if (publishActive) active = this
        isRunning = true
        Timber.i("RTP Receiver bound on UDP $port (recvBuf=${receivingSocket.receiveBufferSize})")
        scope.launch { runDecoder() }
        scope.launch { receiveLoop(receivingSocket) }
        return true
    }

    private fun receiveLoop(receivingSocket: DatagramSocket) {
        try {
            Timber.i("RTP Receiver listening on UDP $port (expecting MPEG-2 TS, PT=33), " +
                "recvBuf=${receivingSocket.receiveBufferSize}")

            val buffer = ByteArray(65536)
            val packet = DatagramPacket(buffer, buffer.size)
            var loggedFirst = false
            var loggedUnsupportedPayload = false

            while (isRunning && !receivingSocket.isClosed) {
                try {
                    packet.length = buffer.size    // receive() shortens length; reset for every packet
                    receivingSocket.receive(packet)
                    if (packet.length <= 0) continue

                    packetsReceived++
                    bytesReceived += packet.length

                    val payloadOffset = rtpHeaderLength(packet.data, packet.length)
                    if (payloadOffset <= 0 || payloadOffset >= packet.length) continue
                    val payloadType = packet.data[1].toInt() and 0x7f
                    if (!loggedFirst) {
                        loggedFirst = true
                        Timber.i("First RTP packet: ${packet.length}B payloadType=$payloadType " +
                            "payload=${packet.length - payloadOffset}B")
                    }
                    if (payloadType != 33) {
                        if (!loggedUnsupportedPayload) {
                            loggedUnsupportedPayload = true
                            Timber.w("Miracast RTP payload type $payloadType is unsupported; expected MPEG-2 TS PT=33")
                        }
                        continue
                    }
                    val padding = if ((packet.data[0].toInt() and 0x20) != 0)
                        packet.data[packet.length - 1].toInt() and 0xff else 0
                    if ((packet.data[0].toInt() and 0x20) != 0 && padding == 0) continue
                    val payloadEnd = packet.length - padding
                    if (payloadEnd <= payloadOffset) continue

                    val seq = ((packet.data[2].toInt() and 0xFF) shl 8) or
                        (packet.data[3].toInt() and 0xFF)
                    val payload = Payload(
                        seq,
                        packet.data.copyOfRange(payloadOffset, payloadEnd),
                        android.os.SystemClock.elapsedRealtime()
                    )
                    enqueueFreshPayload(payload)

                    if (packetsReceived % 1000L == 0L) {
                        Timber.i("RTP stats: $packetsReceived packets, ${bytesReceived / 1024}KB, " +
                            "lost=$packetsLost, queue=${payloadQueue.size}, queueDrops=$queueDrops")
                    }
                } catch (e: Exception) {
                    if (isRunning && !receivingSocket.isClosed) Timber.e(e, "Error receiving RTP packet")
                }
            }
        } catch (e: Exception) {
            if (isRunning) {
                Timber.e(e, "RTP receive loop failed")
                onError?.invoke("RTP 接收异常: ${e.message}")
            }
        } finally {
            runCatching { receivingSocket.close() }
            if (socket === receivingSocket) socket = null
            if (isRunning) {
                // An unexpected receive-loop exit must also stop the decoder cleanly.
                isRunning = false
                renderer.requestStop()
                scope.cancel()
            }
            if (active === this) active = null
        }
    }

    /**
     * A slow codec must not make the receiver play old packets long after they arrived.
     * Keep the freshness ceiling at 200 ms; the larger queue absorbs short decoder/GC
     * bursts, while age-based pruning prevents sustained backlog and A/V latency.
     */
    private fun enqueueFreshPayload(payload: Payload) {
        val now = payload.arrivedMs
        while (true) {
            val oldest = payloadQueue.peek() ?: break
            if (!RealtimeRtpQueuePolicy.isStale(oldest.arrivedMs, now)) break
            if (payloadQueue.poll() != null) queueDrops++
        }
        if (RealtimeRtpQueuePolicy.offerLatest(payloadQueue, payload)) queueDrops++
    }

    /** 解码线程：从队列取 TS 负载做解复用，解出的访问单元由 renderer 送进 MediaCodec。 */
    private fun runDecoder() {
        val reorder = RtpReorderBuffer(
            onPayload = { demuxer.feed(it, 0, it.size) },
            onGap = { lost ->
                packetsLost += lost
                Timber.w("RTP: confirmed gap=%d, lost=%d, queueDrops=%d", lost, packetsLost, queueDrops)
                // One lost RTP packet may contain audio/null TS only. Let each PID's
                // TS continuity counter decide which stream actually needs recovery.
            })
        try {
            while (scope.isActive && isRunning) {
                try {
                    val payload = payloadQueue.poll(20, TimeUnit.MILLISECONDS)
                    if (payload != null) {
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (RealtimeRtpQueuePolicy.isStale(payload.arrivedMs, nowMs)) {
                            queueDrops++
                            continue
                        }
                        reorder.offer(payload.sequence, payload.data, payload.arrivedMs)
                    } else reorder.drain(android.os.SystemClock.elapsedRealtime())
                } catch (e: Exception) {
                    if (isRunning) Timber.e(e, "Error demuxing TS payload")
                    demuxer.onTransportDiscontinuity()
                }
            }
        } finally {
            try {
                renderer.release()
                audioPlayer.release()
                demuxer.reset()
                Timber.i("RTP decode stopped: lost=%d, queueDrops=%d, lateOrDuplicate=%d",
                    packetsLost, queueDrops, reorder.ignoredPackets)
            } finally { decoderStopped.countDown() }
        }
    }

    /**
     * 计算 RTP 头长度：固定 12 字节 + CSRC 列表 + 可选扩展头。
     * @return 负载起始偏移；包不合法时返回 -1
     */
    private fun rtpHeaderLength(data: ByteArray, length: Int): Int {
        if (length < 12) return -1
        val version = (data[0].toInt() shr 6) and 0x03
        if (version != 2) return -1

        val csrcCount = data[0].toInt() and 0x0F
        val hasExtension = ((data[0].toInt() shr 4) and 0x01) == 1
        var headerLength = 12 + csrcCount * 4

        if (hasExtension) {
            if (length < headerLength + 4) return -1
            val extWords = ((data[headerLength + 2].toInt() and 0xFF) shl 8) or
                (data[headerLength + 3].toInt() and 0xFF)
            headerLength += 4 + extWords * 4
        }
        return if (headerLength < length) headerLength else -1
    }

    @Synchronized fun stop() {
        if (!isRunning && socket == null) {
            if (active === this) active = null
            return
        }
        isRunning = false
        renderer.requestStop()
        runCatching { socket?.close() }
        scope.cancel()
        audioPlayer.release()
        if (!decoderStopped.await(1, TimeUnit.SECONDS)) Timber.w("RTP decoder shutdown still pending")
        if (active === this) active = null
        socket = null
        Timber.i("RTP Receiver stopped: $packetsReceived packets, ${bytesReceived / 1024}KB")
    }

    fun isRunning(): Boolean = isRunning
}
