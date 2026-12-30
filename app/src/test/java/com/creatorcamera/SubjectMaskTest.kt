package com.creatorcamera

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class SubjectMaskTest {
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
}
