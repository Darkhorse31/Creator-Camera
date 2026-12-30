package com.creatorcamera

import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.MessageDigest
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** An ephemeral software key avoids vendor keystore signing and alias selection. */
internal class MonitorTls {
    private val identity = HeldCertificate.Builder().rsa2048()
        .commonName("CreatorCamera").addSubjectAlternativeName("CreatorCamera").build()
    private val context = HandshakeCertificates.Builder().heldCertificate(identity).build().sslContext()

    fun listen(address: Inet4Address, port: Int = 49531): SSLServerSocket {
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        try {
            server.useClientMode = false
            server.enabledProtocols = arrayOf("TLSv1.2")
            server.enabledCipherSuites = server.supportedCipherSuites.filter {
                it == "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256" ||
                    it == "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"
            }.toTypedArray().also { check(it.isNotEmpty()) }
            server.reuseAddress = true
            server.bind(InetSocketAddress(address, port), 1)
            return server
        } catch (e: Exception) {
            server.close()
            throw e
        }
    }

    fun pair(client: SSLSocket): String {
        client.soTimeout = 12000
        client.tcpNoDelay = true
        client.startHandshake()
        val input = DataInputStream(client.inputStream)
        if (input.read() != 1) throw java.io.IOException("Unknown viewer version")
        val challenge = ByteArray(16)
        input.readFully(challenge)
        val certificate = client.session.localCertificates.first().encoded
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate + challenge)
        return digest.take(6).joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")
    }
}
