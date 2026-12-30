package com.creatorcamera

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** One explicitly approved viewer. Frames are pulled only as fast as the viewer can consume them. */
internal class TripodMonitor(
    private val activity: ComponentActivity,
    private val preview: PreviewView,
    private val panel: (String) -> Unit,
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
                val tls = MonitorTls()
                tls.listen(address).use { server ->
                    listener = server
                    if (stopped) return@use
                    val ip = address.hostAddress.orEmpty()
                    post {
                        onChange(ip)
                        panel("PC monitor    ·    $ip\nEnter this IP on Windows and select Connect. Tap here to hide.")
                    }
                    while (!stopped) {
                        val socket = server.accept() as SSLSocket
                        viewer = socket
                        var paired = false
                        try {
                            socket.use { client ->
                                if (stopped) return@Thread
                                post { panel("PC reached    ·    Securing connection…") }
                                val code = tls.pair(client)
                                paired = true
                                if (approve(client, code)) {
                                    post { panel(""); onChange("PC live · Stop") }
                                    stream(client)
                                    post { panel("PC disconnected    ·    $ip\nSelect Connect on Windows to resume.") }
                                } else {
                                    post { panel("Approval ended    ·    $ip\nSelect Connect on Windows to try again.") }
                                }
                            }
                        } catch (error: Exception) {
                            if (!stopped) {
                                android.util.Log.w("TripodMonitor", "Viewer session ended", error)
                                post {
                                    val stage = if (paired) "PC disconnected" else "Secure pairing failed"
                                    val cause = error.cause ?: error
                                    val detail = cause.message?.take(90).orEmpty()
                                    panel("$stage    ·    $ip\n${cause.javaClass.simpleName} $detail\nSelect Retry on Windows. Tap here to hide.")
                                }
                            }
                        } finally {
                            viewer = null
                            post { onChange(ip) }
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
            val digits = android.widget.TextView(activity).apply {
                text = code
                textSize = 26f
                typeface = android.graphics.Typeface.MONOSPACE
                gravity = android.view.Gravity.CENTER
                setTextColor(0xFFFFBF29.toInt())
                setPadding(0, 18, 0, 18)
            }
            dialog = AlertDialog.Builder(activity)
                .setTitle("Pair Windows monitor")
                .setMessage("Allow live preview only if this code matches the one on your PC.")
                .setView(digits)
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
}
