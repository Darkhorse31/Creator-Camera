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
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import com.creatorcamera.ProjectTransfer.writeText

/** One explicitly approved viewer. Frames are pulled only as fast as the viewer can consume them. */
internal class TripodMonitor(
    private val activity: ComponentActivity,
    private val preview: PreviewView,
    private val panel: (String) -> Unit,
    private val isReviewing: () -> Boolean,
    private val control: (Int, Float, Float) -> String,
    private val projectForExport: () -> Project?,
    private val projects: Projects,
    private val selection: () -> List<Clip>,
    private val sync: (Int, String) -> Unit,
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
                .setMessage("Allow the PC to view and control recording and copy project clips. Approve only if this code matches the one on your PC.")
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
        val input = DataInputStream(client.inputStream)
        val jpeg = ByteArrayOutputStream()
        var awaitingSave = false
        var listedProject: Project? = null
        var listedClips = emptyList<Clip>()
        while (!stopped) {
            val request = input.read()
            if (awaitingSave) {
                if (request != 7) throw IOException("Expected save confirmation")
                post { sync(100, "Saved on PC") }
                awaitingSave = false
                continue
            }
            when (request) {
                -1 -> return
                4 -> {
                    val action = input.readUnsignedByte()
                    val x = if (action == 3) input.readUnsignedShort() / 65535f else .5f
                    val y = if (action == 3) input.readUnsignedShort() / 65535f else .5f
                    val response = onMain { control(action, x, y) } ?: "Phone unavailable"
                    writeText(output, response)
                    output.flush()
                    continue
                }
                5, 6, 8, 9 -> {
                    val index = if (request == 9) input.readUnsignedShort() else null
                    val project = onMain(projectForExport)
                    val clips = export(output, project, request, listedProject, index?.let { listedClips.getOrNull(it) })
                    if (request == 8) {
                        listedProject = project
                        listedClips = clips.orEmpty()
                    }
                    awaitingSave = request == 6 && clips != null
                    output.flush()
                    continue
                }
                2, 3 -> Unit
                else -> throw IOException("Unknown monitor request")
            }
            val captured = CountDownLatch(1)
            var picture: Bitmap? = null
            var info = ""
            post {
                try {
                    if (request == 2 && !isReviewing() && preview.previewStreamState.value == PreviewView.StreamState.STREAMING) {
                        picture = runCatching { preview.bitmap }.getOrNull()
                    }
                    val count = selection().size
                    info = status() + "   |   CC_CLIPS_1"
                    if (count > 0) info += "   |   CC_PICK_" + count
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
            writeText(output, "$info   |   CC_REMOTE_1")
            output.writeInt(jpeg.size())
            jpeg.writeTo(output)
            output.flush()
            Thread.sleep(110)
        }
    }

    private fun <T> onMain(action: () -> T): T? {
        val task = java.util.concurrent.FutureTask<T?> { if (stopped || activity.isDestroyed) null else action() }
        main.post(task)
        return try {
            task.get(2, TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            task.cancel(false)
            null
        }
    }

    private fun export(output: DataOutputStream, project: Project?, request: Int,
                       listedProject: Project?, chosen: Clip?): List<Clip>? {
        val selected = request == 6
        if (!selected && onMain { selection().isNotEmpty() } == true) {
            output.writeInt(-1)
            writeText(output, "Use Copy selected in the updated Windows monitor, or cancel the request on Android.")
            return null
        }
        // Snapshot the selection on the UI thread. A cancelled selection must never fall back to all clips.
        val available = when {
            project == null -> null
            selected -> onMain(selection)
            else -> runCatching { projects.clips(project) }.getOrNull()
        }
        val clips = if (request == 9) available?.filter { project == listedProject && it == chosen } else available
        val refusal = when {
            project == null -> "Select a project and finish recording before exporting."
            clips == null -> "The phone could not read this project."
            request == 9 && clips.size != 1 -> "Project or clip changed. Choose the clip again."
            selected && clips.isEmpty() -> "The selection was cancelled. Select takes on Android."
            clips.isEmpty() -> "There are no saved clips in this project."
            clips.size > 10000 -> "This project exceeds the 10,000 clip export limit."
            else -> null
        }
        if (refusal != null) {
            output.writeInt(-1)
            writeText(output, refusal)
            if (selected) post { sync(-1, refusal) }
            return null
        }
        checkNotNull(project)
        checkNotNull(clips)
        if (request == 8) {
            output.writeInt(clips.size)
            writeText(output, project.name)
            for (clip in clips) writeText(output, clip.name.take(180))
            return clips
        }
        if (selected) post { sync(0, "Sending ${clips.size} clips to PC") }
        ProjectTransfer.write(output, project.name, clips.asReversed().map { clip ->
            ExportClip(clip.name, clip.bytes) { activity.contentResolver.openInputStream(clip.uri) }
        }, progress = { percent ->
            if (selected) post { sync(percent, "Sending ${clips.size} clips to PC  ·  $percent%") }
        }) { stopped }
        return clips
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
