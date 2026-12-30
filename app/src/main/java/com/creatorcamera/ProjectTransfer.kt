package com.creatorcamera

import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

internal data class ExportClip(val name: String, val bytes: Long, val open: () -> InputStream?)

internal object ProjectTransfer {
    fun writeText(output: DataOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    @JvmOverloads
    fun write(output: DataOutputStream, name: String, clips: List<ExportClip>,
              progress: (Int) -> Unit = {}, cancelled: () -> Boolean) {
        require(clips.size in 1..10000)
        output.writeInt(clips.size)
        writeText(output, name)
        val buffer = ByteArray(128 * 1024)
        val total = clips.sumOf { it.bytes }
        var sent = 0L
        var previous = -1
        for (clip in clips) {
            require(clip.bytes > 0)
            val source = clip.open() ?: throw IOException("Clip moved or deleted")
            source.use {
                writeText(output, clip.name.take(180))
                output.writeLong(clip.bytes)
                var remaining = clip.bytes
                while (remaining > 0 && !cancelled()) {
                    val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count <= 0) throw EOFException("Clip ended before its reported size")
                    output.write(buffer, 0, count)
                    remaining -= count
                    sent += count
                    val percent = (100.0 * sent / total).toInt().coerceIn(0, 99)
                    if (percent != previous) {
                        previous = percent
                        progress(percent)
                    }
                }
                if (remaining != 0L) throw IOException("Export stopped")
            }
        }
    }
}
