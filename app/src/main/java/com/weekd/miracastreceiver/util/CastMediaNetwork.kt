package com.weekd.miracastreceiver.util

import android.content.Context
import androidx.media3.common.PlaybackException
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.weekd.miracastreceiver.dlna.rewriteLoopbackMediaUrl
import okhttp3.Dns
import okhttp3.OkHttpClient
import timber.log.Timber
import java.net.InetAddress
import java.util.concurrent.TimeUnit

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
    @OptIn(UnstableApi::class)
    fun mediaSourceFactory(
        context: Context,
        dlna: Boolean = false,
        dlnaSenderAddress: String? = null
    ): DefaultMediaSourceFactory {
        val usablePeer = dlnaSenderAddress?.takeIf { dlna && it.isNotBlank() }
        if (dlna && usablePeer == null) {
            Timber.e("DLNA media source factory has no routable SOAP sender address; sender-local loopback URLs cannot be repaired")
        }
        val httpFactory: HttpDataSource.Factory = if (usablePeer != null) {
            // OkHttp's DNS hook is also used for HTTP redirect follow-ups. This closes
            // a hole in rewriting only the original SOAP URI: a 301/302 Location or
            // an HLS child manifest can independently point back at 127.0.0.1:9978.
            val peerInetAddress = runCatching { InetAddress.getByName(usablePeer) }.getOrNull()
            val client = OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                // Rewrite Location headers before OkHttp follows a redirect. This
                // changes the redirected URL itself (not just its DNS resolution),
                // so HTTP Host and TLS hostname verification use the sender IP.
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val location = response.header("Location")
                    val resolvedLocation = location?.let { response.request.url.resolve(it) }
                    val rewrittenLocation = resolvedLocation?.let {
                        rewriteLoopbackMediaUrl(it.toString(), usablePeer)
                    }
                    if (resolvedLocation != null && rewrittenLocation != null &&
                        rewrittenLocation != resolvedLocation.toString()) {
                        Timber.w("DLNA redirect loopback URI repaired: ${resolvedLocation} -> $rewrittenLocation (peer=$usablePeer)")
                        response.newBuilder().header("Location", rewrittenLocation).build()
                    } else response
                }
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val host = hostname.removeSurrounding("[", "]").substringBefore('%').lowercase()
                        val isLoopback = host == "localhost" || host.endsWith(".localhost") ||
                            host == "0.0.0.0" || host.startsWith("127.") ||
                            host == "::1" || host == "0:0:0:0:0:0:0:1" ||
                            (host.contains(':') && runCatching {
                                InetAddress.getByName(host).isLoopbackAddress
                            }.getOrDefault(false))
                        if (isLoopback && peerInetAddress != null) {
                            Timber.w("DLNA loopback DNS redirected: $hostname -> $usablePeer")
                            return listOf(peerInetAddress)
                        }
                        return Dns.SYSTEM.lookup(hostname)
                    }
                })
                .build()
            OkHttpDataSource.Factory(client)
        } else {
            DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
                .setReadTimeoutMs(READ_TIMEOUT_MS)
                .setAllowCrossProtocolRedirects(true)
        }
        val baseFactory = DefaultDataSource.Factory(context.applicationContext, httpFactory)
        val mediaDataSourceFactory = if (usablePeer != null) {
            // Media3 opens a new DataSpec for the master manifest, variant playlists,
            // segments, subtitles and byte-range requests. Resolve each one, not only
            // the CurrentURI SOAP field, because HLS child resources may contain their
            // own absolute 127.0.0.1 URLs.
            ResolvingDataSource.Factory(baseFactory, object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    val original = dataSpec.uri.toString()
                    val rewritten = rewriteLoopbackMediaUrl(original, usablePeer)
                    if (rewritten != original) {
                        Timber.w("DLNA DataSpec loopback URI repaired: $original -> $rewritten (peer=$usablePeer)")
                        return dataSpec.buildUpon().setUri(Uri.parse(rewritten)).build()
                    }
                    return dataSpec
                }

                override fun resolveReportedUri(uri: Uri): Uri {
                    val rewritten = rewriteLoopbackMediaUrl(uri.toString(), usablePeer)
                    return if (rewritten == uri.toString()) uri else Uri.parse(rewritten)
                }
            })
        } else {
            baseFactory
        }
        return DefaultMediaSourceFactory(mediaDataSourceFactory)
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
