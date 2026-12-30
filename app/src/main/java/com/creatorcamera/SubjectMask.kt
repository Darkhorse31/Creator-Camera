package com.creatorcamera

import kotlin.math.max

/** Keeps the main connected person and follows its overlap across samples. */
internal class SubjectMask(private val width: Int, private val height: Int) {
    private val count = width * height
    private val labels = IntArray(count)
    private val queue = IntArray(count)
    private val previous = FloatArray(count)

    fun clear() = previous.fill(0f)

    fun update(confidence: FloatArray, pixels: java.nio.ByteBuffer): Boolean {
        labels.fill(0)
        var component = 0
        var best = 0
        var bestScore = 0
        for (index in 0 until count) {
            if (labels[index] != 0 || confidence[index] < .46f) continue
            component++
            var head = 0
            var tail = 1
            var core = 0
            var overlap = 0
            queue[0] = index
            labels[index] = component
            fun visit(next: Int) {
                if (labels[next] == 0 && confidence[next] >= .46f) {
                    labels[next] = component
                    queue[tail++] = next
                }
            }
            while (head < tail) {
                val point = queue[head++]
                if (confidence[point] >= .68f) core++
                if (previous[point] >= .5f) overlap++
                val x = point % width
                if (x > 0) visit(point - 1)
                if (x + 1 < width) visit(point + 1)
                if (point >= width) visit(point - width)
                if (point + width < count) visit(point + width)
            }
            if (core < max(4, count / 180)) continue
            val score = core + overlap * 4
            if (score > bestScore) {
                bestScore = score
                best = component
            }
        }
        if (best == 0) return false

        pixels.clear()
        for (i in 0 until count) {
            val x = i % width
            val edge = (x > 0 && labels[i - 1] == best) ||
                (x + 1 < width && labels[i + 1] == best) ||
                (i >= width && labels[i - width] == best) ||
                (i + width < count && labels[i + width] == best)
            val value = if (labels[i] == best || edge) confidence[i].coerceIn(0f, 1f) else 0f
            // Soft edges merge with the previous sample. Strong changes follow motion quickly.
            val old = previous[i]
            val filtered = when {
                old == 0f || value == 0f -> value
                kotlin.math.abs(value - old) > .38f -> value
                else -> old * .6f + value * .4f
            }
            previous[i] = filtered
            pixels.put((filtered * 255f).toInt().toByte())
        }
        pixels.flip()
        return true
    }
}
