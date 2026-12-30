package me.meiser79.intercomsatellite

import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocketFactory
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** A self-signed certificate as a kiosk or a phone has one, for servers in tests. */
object TestTls {
    private val held = HeldCertificate.Builder().commonName("Intercom Satellite").build()
    private val handshake = HandshakeCertificates.Builder().heldCertificate(held).build()

    /** For MockWebServer.useHttps. */
    val sockets: SSLSocketFactory = handshake.sslSocketFactory()

    /** For the phone's baby monitor server. */
    val server: SSLServerSocketFactory = handshake.sslContext().serverSocketFactory
}
