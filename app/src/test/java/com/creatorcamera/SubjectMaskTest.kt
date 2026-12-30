package com.creatorcamera

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class SubjectMaskTest {
    @Test fun softEdgesDampenJitterWithoutLeavingATrail() {
        val tracker = SubjectMask(10, 10)
        val pixels = ByteBuffer.allocate(100)
        val samples = FloatArray(100)
        for (y in 2..6) for (x in 1..5) samples[y * 10 + x] = .95f
        samples[36] = .4f
        assertTrue(tracker.update(samples, pixels))
        assertEquals(102, pixels[36].toInt() and 255)
        samples[36] = .2f
        assertTrue(tracker.update(samples, pixels))
        assertEquals(81, pixels[36].toInt() and 255)
        samples[36] = 0f
        assertTrue(tracker.update(samples, pixels))
        assertEquals(0, pixels[36].toInt())
    }

    @Test fun aBackgroundPersonDoesNotTakeOverAnEstablishedSubject() {
        val tracker = SubjectMask(20, 10)
        val pixels = ByteBuffer.allocate(200)
        val first = FloatArray(200)
        for (y in 2..6) for (x in 1..5) first[y * 20 + x] = .95f
        assertTrue(tracker.update(first, pixels))
        val next = first.copyOf()
        for (y in 1..8) for (x in 10..18) next[y * 20 + x] = .95f
        assertTrue(tracker.update(next, pixels))
        assertTrue((pixels[3 * 20 + 3].toInt() and 255) > 200)
        assertEquals(0, pixels[3 * 20 + 12].toInt())
        assertFalse(tracker.update(FloatArray(200), pixels))
        tracker.clear()
        assertTrue(tracker.update(next, pixels))
        assertTrue((pixels[3 * 20 + 12].toInt() and 255) > 200)
    }

    @Test fun movingSubjectReleasesOldPixelsAndKeepsNewOnesSharp() {
        val tracker = SubjectMask(32, 16)
        val pixels = ByteBuffer.allocate(32 * 16)
        for (left in listOf(2, 5, 10, 6, 3)) {
            val confidence = FloatArray(32 * 16)
            for (y in 3..12) for (x in left until left + 9) {
                confidence[y * 32 + x] = .95f
            }
            assertTrue(tracker.update(confidence, pixels))
            for (x in 0 until 32) {
                val alpha = pixels[8 * 32 + x].toInt() and 255
                if (x in left until left + 9) assertTrue(alpha > 230)
                else assertEquals(0, alpha)
            }
        }
    }
}
