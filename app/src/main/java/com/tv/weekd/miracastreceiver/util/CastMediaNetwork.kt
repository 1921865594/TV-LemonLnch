package com.weekd.miracastreceiver.util

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** Shared HTTP transport and diagnostics for URL-based cast playback. */
object CastMediaNetwork {
    // Keep a bounded connect/read policy without changing the HTTP identity or
    // adding protocol headers that the sender's media server did not request.
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 30_000

    /**
     * Keep the same default User-Agent and request headers as the original player.
     * A number of DLNA servers apply ACLs to the request identity and respond 403
     * when they see an unexpected User-Agent or unsolicited DLNA extension headers.
     */
    fun mediaSourceFactory(context: Context, dlna: Boolean = false): DefaultMediaSourceFactory {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
            .setAllowCrossProtocolRedirects(true)
        return DefaultMediaSourceFactory(
            DefaultDataSource.Factory(context.applicationContext, httpFactory)
        )
    }

    /** ExoPlayer often reports only "Source error" at the top level; expose the root I/O cause. */
    fun describe(error: PlaybackException): String {
        var cause: Throwable? = error
        var root: Throwable = error
        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Throwable, Boolean>()
        )
        while (cause != null && seen.add(cause)) {
            root = cause
            cause = cause.cause
        }
        val detail = root.message?.takeIf { it.isNotBlank() }
            ?: root.javaClass.simpleName.takeIf { it.isNotBlank() }
            ?: error.message
            ?: "Unknown media source error"
        return "${error.errorCodeName}: $detail"
    }
}
