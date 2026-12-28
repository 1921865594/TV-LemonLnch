package com.weekd.miracastreceiver.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaLoopbackUriTest {
    @Test
    fun rewritesSenderLoopbackMediaUriToSoapPeerAndKeepsPortAndPath() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI(
            "http://127.0.0.1:9978/live/channel.m3u8?token=a%2Fb&quality=hd",
            "",
            "192.168.1.23"
        )

        assertEquals(
            "http://192.168.1.23:9978/live/channel.m3u8?token=a%2Fb&quality=hd",
            renderer.getState().uri
        )
    }

    @Test
    fun rewritesLoopbackResourceUrisInsideDidlPlaylistMetadata() {
        val renderer = DlnaMediaRenderer()
        val metadata = """<DIDL-Lite><container><item><res protocolInfo="http-get:*:video/mp4:*">http://localhost:9978/episode.mp4</res></item></container></DIDL-Lite>"""
        renderer.setAVTransportURI("http://127.0.0.1:9978/master.m3u8", metadata, "192.168.1.23")

        val state = renderer.getState()
        assertEquals("http://192.168.1.23:9978/master.m3u8", state.uri)
        assertTrue(state.metadata.contains("http://192.168.1.23:9978/episode.mp4"))
        assertTrue(state.playlist.contains("http://192.168.1.23:9978/episode.mp4"))
    }

    @Test
    fun rewritesLocalhostWildcardAndIpv6LoopbackButNotNormalLanUrls() {
        assertEquals(
            "https://192.168.1.23:9978/a",
            rewriteLoopbackMediaUrl("https://localhost:9978/a", "192.168.1.23")
        )
        assertEquals(
            "http://192.168.1.23:9978/a",
            rewriteLoopbackMediaUrl("http://0.0.0.0:9978/a", "192.168.1.23")
        )
        assertEquals(
            "http://192.168.1.23:9978/a",
            rewriteLoopbackMediaUrl("http://[::1]:9978/a", "192.168.1.23")
        )
        assertEquals(
            "http://192.168.1.23?token=x",
            rewriteLoopbackMediaUrl("http://localhost?token=x", "192.168.1.23")
        )
        assertEquals(
            "http://192.168.1.88:9978/a",
            rewriteLoopbackMediaUrl("http://192.168.1.88:9978/a", "192.168.1.23")
        )
    }

    @Test
    fun doesNotRewriteLoopbackWhenSenderAddressIsUnavailableOrNotRoutable() {
        val original = "http://127.0.0.1:9978/a"
        assertEquals(original, rewriteLoopbackMediaUrl(original, null))
        assertEquals(original, rewriteLoopbackMediaUrl(original, "127.0.0.1"))
        assertEquals(original, rewriteLoopbackMediaUrl(original, "169.254.2.3"))
    }

    @Test
    fun retainsSoapPeerAndRewritesDirectDidlItemsWithoutContainerWrapper() {
        val renderer = DlnaMediaRenderer()
        val metadata = """<DIDL-Lite><item><res protocolInfo="http-get:*:video/mp4:*">http://127.0.0.1:9978/next.mp4</res></item></DIDL-Lite>"""
        renderer.setAVTransportURI("http://127.0.0.1:9978/master.m3u8", metadata, "192.168.1.51")

        val state = renderer.getState()
        assertEquals("192.168.1.51", state.senderAddress)
        assertEquals("http://192.168.1.51:9978/master.m3u8", state.uri)
        assertTrue(state.playlist.contains("http://192.168.1.51:9978/master.m3u8"))
        assertTrue(state.playlist.contains("http://192.168.1.51:9978/next.mp4"))
    }

    @Test
    fun nextTransportUriUsesPreviouslyRememberedSoapPeerWhenPeerArgumentIsMissing() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI("http://192.168.1.51/start.mp4", "", "192.168.1.51")
        renderer.setQualityUri("http://127.0.0.1:9978/next.mp4")
        assertEquals("http://192.168.1.51:9978/next.mp4", renderer.getState().uri)
    }

    @Test
    fun sameDeviceControllerUsesAdvertisedTvLanAddressForItsLoopbackMediaProxy() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI(
            "http://127.0.0.1:9978/live/local.m3u8",
            "",
            "127.0.0.1",
            "192.168.1.10"
        )

        assertEquals("192.168.1.10", renderer.getState().senderAddress)
        assertEquals("http://192.168.1.10:9978/live/local.m3u8", renderer.getState().uri)
    }

    @Test
    fun sameDeviceControllerDoesNotReplaceLoopbackWhenNoLanAddressIsAvailable() {
        val renderer = DlnaMediaRenderer()
        val original = "http://127.0.0.1:9978/live/local.m3u8"
        renderer.setAVTransportURI(original, "", "::1", "127.0.0.1")
        assertEquals(original, renderer.getState().uri)
        assertEquals(null, renderer.getState().senderAddress)
    }

    @Test
    fun recognizesCommonLoopbackHttpUrisForPlayerSafetyCheck() {
        assertTrue(isLoopbackMediaUrl("http://127.0.0.1:9978/a"))
        assertTrue(isLoopbackMediaUrl("http://localhost:9978/a"))
        assertTrue(isLoopbackMediaUrl("http://[::1]:9978/a"))
    }

    @Test
    fun qualityUriUsesTheSameSenderAddressFallback() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI("http://192.168.1.23/start.mp4", "")
        renderer.setQualityUri("http://127.0.0.1:9978/hd.mp4", "192.168.1.23")
        assertEquals("http://192.168.1.23:9978/hd.mp4", renderer.getState().uri)
    }
}
