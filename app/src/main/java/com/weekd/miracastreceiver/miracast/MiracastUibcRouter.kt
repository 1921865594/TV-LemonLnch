package com.weekd.miracastreceiver.miracast

/**
 * Playback-UI boundary for UIBC. The channel implementations keep their own
 * transports and sender state. This router only adapts the active channel to the
 * shared player controls; it never owns or mutates either transport.
 */
object MiracastUibcRouter {
    @Volatile private var selectedChannel: Int = 2
    @Volatile private var channel2Listener: ((MiracastUibcSender?) -> Unit)? = null

    private class Channel2SenderAdapter(
        private val delegate: UibcSender
    ) : MiracastUibcSender {
        override val connected: Boolean
            get() = delegate.connected

        override fun takeStats(): IntArray = delegate.takeStats()
    }

    private val channel2ListenerAdapter: (UibcSender?) -> Unit = { sender ->
        channel2Listener?.invoke(sender?.let(::Channel2SenderAdapter))
    }

    /** Select exactly one UIBC transport for the current Miracast runtime/player. */
    @Synchronized
    fun selectChannel(channel: Int) {
        val next = if (channel == 1) 1 else 2
        if (next == selectedChannel) return
        // Detach stale player callbacks from the previously selected transport.
        if (selectedChannel == 1) Channel1UibcBridge.onSenderChanged = null
        else {
            UibcBridge.onSenderChanged = null
            channel2Listener = null
        }
        selectedChannel = next
    }

    var onSenderChanged: ((MiracastUibcSender?) -> Unit)?
        get() = if (selectedChannel == 1) Channel1UibcBridge.onSenderChanged else channel2Listener
        set(value) {
            if (selectedChannel == 1) {
                Channel1UibcBridge.onSenderChanged = value
            } else {
                channel2Listener = value
                UibcBridge.onSenderChanged = channel2ListenerAdapter
            }
        }

    val sender: MiracastUibcSender?
        get() = if (selectedChannel == 1) {
            Channel1UibcBridge.sender
        } else {
            UibcBridge.sender?.let(::Channel2SenderAdapter)
        }

    fun key(androidKeyCode: Int, down: Boolean) {
        if (selectedChannel == 1) Channel1UibcBridge.key(androidKeyCode, down)
        else UibcBridge.key(androidKeyCode, down)
    }

    fun mouse(dx: Int, dy: Int, wheel: Int = 0) {
        if (selectedChannel == 1) Channel1UibcBridge.mouse(dx, dy, wheel)
        else UibcBridge.mouse(dx, dy, wheel)
    }

    fun mouseButton(button: Int, down: Boolean) {
        if (selectedChannel == 1) Channel1UibcBridge.mouseButton(button, down)
        else UibcBridge.mouseButton(button, down)
    }

    fun wheel(delta: Int) {
        if (selectedChannel == 1) Channel1UibcBridge.wheel(delta)
        else UibcBridge.wheel(delta)
    }

    fun touch(x: Int, y: Int, down: Boolean) {
        if (selectedChannel == 1) Channel1UibcBridge.touch(x, y, down)
        else UibcBridge.touch(x, y, down)
    }

    fun stats(): IntArray? = if (selectedChannel == 1) {
        Channel1UibcBridge.stats()
    } else {
        UibcBridge.stats()
    }
}
