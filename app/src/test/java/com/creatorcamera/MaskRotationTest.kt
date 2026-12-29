package com.creatorcamera

import org.junit.Assert.assertEquals
import org.junit.Test

class MaskRotationTest {
    @Test fun mapsEveryPixelOfANonSquareFrameThroughAllFourOrientations() {
        val expected = mapOf(
            0 to "ABCDEF",
            90 to "DAEBFC",
            180 to "FEDCBA",
            270 to "CFBEAD",
        )
        expected.forEach { (rotation, output) ->
            val actual = CharArray(6)
            for (y in 0..1) {
                for (x in 0..2) {
                    actual[rotatedIndex(x, y, 3, 2, rotation)] = 'A' + (y * 3 + x)
                }
            }
            assertEquals("Rotation $rotation", output, actual.concatToString())
        }
    }
}
