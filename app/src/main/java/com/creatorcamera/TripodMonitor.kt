package com.creatorcamera

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.NetworkInterface
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** One explicitly approved viewer. Frames are pulled only as fast as the viewer can consume them. */
internal class TripodMonitor(
    private val activity: ComponentActivity,
    private val preview: PreviewView,
    private val status: () -> String,
    private val onChange: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var viewer: SSLSocket? = null
    @Volatile private var stopped = false
    private var worker: Thread? = null

    fun start() {
        val connectivity = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val wifi = connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        // Tethering interfaces need not be the default network (often cellular).
        val choices = linkedMapOf<Inet4Address, String>()
        if (wifi == true) {
            connectivity.getLinkProperties(network)?.linkAddresses?.forEach {
                val ip = it.address as? Inet4Address
                if (ip != null && ip.isSiteLocalAddress) choices[ip] = "Wi-Fi"
            }
        }
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nic ->
                if (isWifiInterface(nic.name) && nic.isUp && !nic.isLoopback) {
                    nic.inetAddresses.toList().filterIsInstance<Inet4Address>()
                        .filter { it.isSiteLocalAddress }
                        .forEach { choices.putIfAbsent(it, nic.name) }
                }
            }
        } catch (_: java.net.SocketException) {
            // The default Wi-Fi address may still be available.
        }
        val ips = choices.keys.toList()
        when (ips.size) {
            0 -> onChange("Enable hotspot or join Wi-Fi first")
            1 -> listen(ips.first())
            else -> {
                onChange("Choose IP")
                dialog = AlertDialog.Builder(activity)
                    .setTitle("Choose the IP matching your PC’s Wi-Fi gateway for hotspot")
                    .setItems(ips.map { "${choices[it]}   ·   ${it.hostAddress}" }.toTypedArray()) { _, i -> listen(ips[i]) }
                    .setOnCancelListener { onChange("Monitor cancelled") }
                    .show()
            }
        }
    }

    private fun listen(address: Inet4Address) {
        onChange("Starting…")
        worker = Thread({
            try {
                val (context, certificate) = identity()
                context.serverSocketFactory.createServerSocket().use { server ->
                    listener = server
                    if (stopped) return@use
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(address, 49531), 1)
                    val ip = address.hostAddress.orEmpty()
                    post { onChange(ip) }
                    while (!stopped) {
                        (server.accept() as SSLSocket).use connection@{ client ->
                            viewer = client
                            if (stopped) return@connection
                            try {
                                client.enabledProtocols = arrayOf("TLSv1.2")
                                client.soTimeout = 8_000
                                client.tcpNoDelay = true
                                client.startHandshake()
                                val input = DataInputStream(client.inputStream)
                                if (input.read() != 1) return@connection
                                val challenge = ByteArray(16)
                                input.readFully(challenge)
                                val digest = MessageDigest.getInstance("SHA-256").digest(certificate + challenge)
                                val code = digest.take(6).joinToString("") { "%02X".format(it) }
                                    .chunked(4).joinToString("-")
                                if (approve(client, code)) {
                                    post { onChange("PC live · Stop") }
                                    stream(client)
                                }
                            } catch (_: java.io.IOException) {
                                // The viewer disconnected or the TLS handshake failed.
                            } finally {
                                viewer = null
                                post { onChange(ip) }
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                post {
                    android.util.Log.w("TripodMonitor", "Monitor stopped", error)
                    onChange("Monitor unavailable")
                }
            }
        }, "Tripod monitor").apply { start() }
    }

    private fun post(action: () -> Unit) {
        main.post { if (!stopped && !activity.isDestroyed) action() }
    }

    private fun approve(client: SSLSocket, code: String): Boolean {
        val response = CountDownLatch(1)
        var accepted = false
        post {
            dialog = AlertDialog.Builder(activity)
                .setTitle("Allow this Windows monitor?")
                .setMessage("Check that your PC shows $code.\n\nOnly approve a matching code. The PC will see your live camera preview.")
                .setNegativeButton("Decline", null)
                .setPositiveButton("Allow") { _, _ -> accepted = true }
                .setOnDismissListener { response.countDown() }
                .show()
        }
        val answered = response.await(45, TimeUnit.SECONDS)
        post { dialog?.dismiss() }
        return answered && accepted && !stopped && client === viewer
    }

    private fun stream(client: SSLSocket) {
        val output = DataOutputStream(client.outputStream.buffered())
        val jpeg = ByteArrayOutputStream()
        while (!stopped && client.inputStream.read() == 2) {
            val captured = CountDownLatch(1)
            var picture: Bitmap? = null
            var info = ""
            post {
                try {
                    if (preview.previewStreamState.value == PreviewView.StreamState.STREAMING) {
                        picture = runCatching { preview.bitmap }.getOrNull()
                    }
                    info = status()
                } finally {
                    captured.countDown()
                }
            }
            if (!captured.await(2, TimeUnit.SECONDS) || stopped) break
            jpeg.reset()
            picture?.let { original ->
                val scaled = if (original.width > 800 && original.height > 1) {
                    Bitmap.createScaledBitmap(original, 800, (800 * original.height / original.width).coerceAtLeast(1), true)
                } else original
                scaled.compress(Bitmap.CompressFormat.JPEG, 78, jpeg)
                if (scaled !== original) scaled.recycle()
                original.recycle()
            }
            val metadata = info.toByteArray(Charsets.UTF_8)
            output.writeInt(metadata.size)
            output.write(metadata)
            output.writeInt(jpeg.size())
            jpeg.writeTo(output)
            output.flush()
            Thread.sleep(110)
        }
    }

    fun stop() {
        stopped = true
        dialog?.dismiss()
        worker?.interrupt()
        Thread {
            runCatching { listener?.close() }
            runCatching { viewer?.close() }
        }.start()
    }

    private fun identity(): Pair<SSLContext, ByteArray> {
        val alias = "CreatorCameraMonitor"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .build())
            generator.generateKeyPair()
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, null)
        val context = SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, null, null)
        return context to store.getCertificate(alias).encoded
    }
}
