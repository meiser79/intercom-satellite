package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import okhttp3.OkHttpClient

internal class Tls(private val config: Config) {
    /** Sockets into the relay's tunnel while it is up; kiosks found through it use them. */
    @Volatile var relay: SocketFactory? = null

    /** The tunnel's sockets for a kiosk reached through the relay, else null. */
    private fun relayFor(p: Peer): SocketFactory? {
        val r = if (p.viaRelay) relay else null
        if (p.viaRelay && r == null) throw IOException("relay not connected")
        return r
    }

    fun saved(p: Peer, admin: Boolean): String =
        config.prefs.getString("pin:" + p.host + ":" + (if (admin) p.adminPort else p.port), "")
            ?: ""

    fun trust(p: Peer) {
        config.prefs.edit {
            putString("pin:" + p.host + ":" + p.port, p.candidatePin)
            if (p.adminTls && p.adminPort == p.port)
                putString("pin:" + p.host + ":" + p.adminPort, p.candidatePin)
        }
    }

    /**
     * Kiosk certificates are self-signed, so no authority vouches for them: the trust manager takes
     * exactly the certificate whose SHA-256 fingerprint was confirmed, as SSH does, and nothing else.
     */
    @SuppressLint("CustomX509TrustManager")
    fun client(p: Peer, admin: Boolean): OkHttpClient {
        val b =
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
        val relay = relayFor(p)
        // No proxy of the Wi-Fi's: the sockets go into the tunnel, not to a proxy's address.
        if (relay != null) b.socketFactory(relay).dns(RelayClient.NAMES).proxy(Proxy.NO_PROXY)
        if (if (admin) p.adminTls else p.tls) {
            val expected = saved(p, admin)
            val tm =
                object : X509TrustManager {
                    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()

                    override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {
                        throw CertificateException("client")
                    }

                    override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                        val trusted =
                            try {
                                c.isNotEmpty() && expected.isNotEmpty() && expected == pin(c[0])
                            } catch (e: Exception) {
                                false
                            }
                        if (!trusted) throw CertificateException("Certificate needs confirmation")
                    }
                }
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            b.sslSocketFactory(ssl.socketFactory, tm).hostnameVerifier { hostname, _ ->
                hostname == p.host
            }
        }
        return b.build()
    }

    // This unauthenticated handshake collects a certificate only, to show its fingerprint for
    // confirmation; it never sends a key, token or audio.
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    fun inspect(p: Peer, admin: Boolean): String {
        var chain: Array<X509Certificate>? = null
        val tm =
            object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()

                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {
                    throw CertificateException("client certificates unsupported")
                }

                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                    chain = c
                }
            }
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        val relay = relayFor(p)
        val port = if (admin) p.adminPort else p.port
        (relay?.createSocket() ?: Socket()).use { raw ->
            raw.connect(
                if (relay == null) InetSocketAddress(p.host, port)
                else InetSocketAddress.createUnresolved(p.host, port),
                if (relay == null) 4000 else 12000,
            )
            raw.soTimeout = 4000
            (ssl.socketFactory.createSocket(raw, p.host, port, true) as SSLSocket).use { s ->
                s.startHandshake()
                return pin(chain!![0])
            }
        }
    }

    fun server(): SSLServerSocketFactory {
        // The TLS stack signs handshakes with raw RSA (it pads itself, PSS for TLS 1.3), which
        // needs digest NONE and padding NONE.
        val alias = "intercom-tls"
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        if (!store.containsAlias(alias)) {
            val now = System.currentTimeMillis()
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            gen.initialize(
                KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setKeySize(2048)
                    .setDigests(
                        KeyProperties.DIGEST_NONE,
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512,
                    )
                    .setSignaturePaddings(
                        KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                        KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                    )
                    .setEncryptionPaddings(
                        KeyProperties.ENCRYPTION_PADDING_NONE,
                        KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1,
                    )
                    // Raw RSA isn't randomized encryption; it only ever signs here.
                    .setRandomizedEncryptionRequired(false)
                    .setCertificateSubject(X500Principal("CN=Intercom Satellite"))
                    .setCertificateSerialNumber(BigInteger.valueOf(now))
                    .setCertificateNotBefore(Date(now - 86400000L))
                    .setCertificateNotAfter(Date(now + 10L * 365 * 86400000))
                    .build()
            )
            gen.generateKeyPair()
        }
        val privateKey = store.getKey(alias, null) as PrivateKey
        val cert = store.getCertificate(alias) as X509Certificate
        val km =
            object : X509ExtendedKeyManager() {
                override fun getClientAliases(t: String?, i: Array<Principal>?): Array<String>? =
                    null

                override fun chooseClientAlias(
                    t: Array<String>?,
                    i: Array<Principal>?,
                    s: Socket?,
                ): String? = null

                override fun getServerAliases(t: String?, i: Array<Principal>?): Array<String>? =
                    if ("RSA" == t) arrayOf(alias) else null

                override fun chooseServerAlias(t: String?, i: Array<Principal>?, s: Socket?): String? =
                    if ("RSA" == t) alias else null

                override fun getCertificateChain(a: String?): Array<X509Certificate> = arrayOf(cert)

                override fun getPrivateKey(a: String?): PrivateKey = privateKey
            }
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(arrayOf<KeyManager>(km), null, SecureRandom())
        return ssl.serverSocketFactory
    }

    companion object {
        fun pin(cert: X509Certificate): String =
            Wire.hex(MessageDigest.getInstance("SHA-256").digest(cert.encoded))
    }
}
