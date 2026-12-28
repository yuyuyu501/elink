package com.elink.client

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class VideoOutputTest {
    @Test fun paddedPlanesUseIndependentPositionsStridesAndVideoRange() {
        fun plane(vararg values: Int) = ByteBuffer.wrap(ByteArray(values.size) { values[it].toByte() }).apply { position(1) }
        val y = plane(0, 16, 235, 42, 81, 81, 42, 81, 81)
        val u = plane(0, 128, 42, 90)
        val v = plane(0, 128, 42, 42, 240)
        val output = IntArray(6)
        i420Pixels(2, 3, y, 3, u, 2, v, 3, output)
        assertEquals(0xff000000.toInt(), output[0])
        assertEquals(0xffffffff.toInt(), output[1])
        assertEquals(0xffff0000.toInt(), output[4])
        assertEquals(output[4], output[5])
        assertEquals(listOf(1, 1, 1), listOf(y.position(), u.position(), v.position()))
    }
}
