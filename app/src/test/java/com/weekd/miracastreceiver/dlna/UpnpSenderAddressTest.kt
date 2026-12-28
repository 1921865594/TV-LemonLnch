package com.weekd.miracastreceiver.dlna

import android.content.ContextWrapper
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class UpnpSenderAddressTest {
    @Test
    fun setAvTransportUriUsesSoapPeerToRepairSenderLocalhostUrl() {
        val renderer = DlnaMediaRenderer()
        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device", "Test receiver", "Test", "Test", "192.168.1.10"
        )
        val body = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                <CurrentURI>http://127.0.0.1:9978/media/video.mp4</CurrentURI>
                <CurrentURIMetaData></CurrentURIMetaData>
              </u:SetAVTransportURI></s:Body>
            </s:Envelope>
        """.trimIndent()
        val method = UpnpHttpServer::class.java.getDeclaredMethod(
            "handleAvTransportControl", OutputStream::class.java, String::class.java,
            Map::class.java, String::class.java
        ).apply { isAccessible = true }

        method.invoke(
            server,
            ByteArrayOutputStream(),
            body,
            mapOf("SOAPAction" to "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\""),
            "192.168.1.44"
        )

        assertEquals("http://192.168.1.44:9978/media/video.mp4", renderer.getState().uri)
        assertEquals("192.168.1.44", renderer.getState().senderAddress)
    }

    @Test
    fun sameDeviceSoapPeerFallsBackToAdvertisedLanAddress() {
        val renderer = DlnaMediaRenderer()
        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device", "Test receiver", "Test", "Test", "192.168.1.10"
        )
        val body = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                <CurrentURI>http://127.0.0.1:9978/media/video.mp4</CurrentURI>
                <CurrentURIMetaData></CurrentURIMetaData>
              </u:SetAVTransportURI></s:Body>
            </s:Envelope>
        """.trimIndent()
        val method = UpnpHttpServer::class.java.getDeclaredMethod(
            "handleAvTransportControl", OutputStream::class.java, String::class.java,
            Map::class.java, String::class.java
        ).apply { isAccessible = true }

        method.invoke(
            server,
            ByteArrayOutputStream(),
            body,
            mapOf("SOAPAction" to "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\""),
            "127.0.0.1"
        )

        assertEquals("http://192.168.1.10:9978/media/video.mp4", renderer.getState().uri)
        assertEquals("192.168.1.10", renderer.getState().senderAddress)
    }

}
