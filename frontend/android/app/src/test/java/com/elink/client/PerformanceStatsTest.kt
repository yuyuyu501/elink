package com.elink.client

import org.junit.Assert.*
import org.junit.Test
import org.webrtc.RTCStats

class PerformanceStatsTest {
    private val base = VideoSample("a", 500, 20, 21, 10_000, 990, 10)
    private val next = VideoSample("a", 2500, 140, 151, 3_110_000, 1988, 12)
    private fun VideoSample.stats(prior: VideoSample? = base) = performance(prior, "H.265", "硬解", 232,
        mapOf("jitter" to .012, "jitterBufferEmittedCount" to 10L, "jitterBufferDelay" to .21))

    @Test fun realFramesPayloadAndPacketDeltasShareTheSameWindow() {
        val stats = next.stats()
        assertEquals(60, stats.fps)
        assertEquals(65, stats.decodedFps)
        assertEquals(12.4, stats.mbps!!, .0001)
        assertEquals(.2, stats.lossPercent!!, .0001)
        assertEquals(12, stats.jitterMs)
        assertEquals(21, stats.bufferMs)
        assertEquals("60 FPS   12.4 Mbps   RTT 28 ms\n1920×1080   H.265   丢包 0.2%",
            performanceText(stats, VideoGeometry(1080, 1920, 90), 28))
        assertTrue(stats.details.contains("累计丢包 12"))
        assertTrue(stats.details.contains("硬解"))
    }
    @Test fun staleFirstAndDifferentStreamsCannotShareCounters() {
        for (prior in listOf(null, base.copy(stream = "b"), base.copy(atMs = next.atMs),
            base.copy(atMs = next.atMs - STATS_MAX_AGE_MS - 1))) {
            val stats = next.stats(prior)
            assertNull(stats.fps); assertNull(stats.mbps); assertNull(stats.lossPercent)
        }
        assertTrue(performanceText(null, null, null).contains("RTT — ms"))
    }
    @Test fun missingCountersAndResetsDoNotMasqueradeAsZero() {
        val zero = base.copy(atMs = next.atMs).stats()
        assertEquals(0, zero.fps); assertEquals(0.0, zero.mbps!!, .0); assertNull(zero.lossPercent)
        val reset = next.copy(bytes = 1, received = 1, lost = 0, decoded = null).stats()
        assertNull(reset.mbps); assertNull(reset.lossPercent); assertNull(reset.decodedFps)
        assertEquals(60, reset.fps)
        val partial = RTCStats(0L, "inbound-rtp", "v", mapOf("packetsLost" to -2, "bytesReceived" to 9L))
        val sample = videoSample(partial, 123L, 7L)
        assertEquals(9L, sample.bytes); assertNull(sample.lost); assertNull(sample.received)
        assertNull(sample.performance(null, "AV1", "", 1, emptyMap()).bufferMs)
    }
}
