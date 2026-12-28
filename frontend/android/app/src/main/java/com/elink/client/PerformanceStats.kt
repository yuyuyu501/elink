package com.elink.client

import java.util.Locale
import kotlin.math.roundToInt
import org.webrtc.RTCStats

// Foreground video polling is every two seconds. Never average across a gap or a different stream.
internal const val STATS_MAX_AGE_MS = 4_000L

internal data class VideoSample(
    val stream: String, val atMs: Long, val rendered: Long, val decoded: Long?,
    val bytes: Long?, val received: Long?, val lost: Long?
)

internal data class PerformanceStats(
    val sample: VideoSample, val codec: String, val path: String, val firstMs: Long,
    val fps: Int?, val decodedFps: Int?, val mbps: Double?, val lossPercent: Double?,
    val jitterMs: Int?, val bufferMs: Int?
) {
    private fun decimal(value: Double?) = value?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"
    val rate get() = "${fps ?: "—"} FPS   ${decimal(mbps)} Mbps"
    val loss get() = "丢包 ${decimal(lossPercent)}%"
    val details get() = "$codec · $path · 首帧 $firstMs ms\n解码 ${decodedFps ?: "—"} / 渲染 $rate · $loss\n" +
        "抖动 ${jitterMs ?: "—"} ms · 缓冲均值 ${bufferMs ?: "—"} ms · 累计丢包 ${sample.lost ?: "—"}"
}

internal fun performanceText(stats: PerformanceStats?, video: VideoGeometry?, rttMs: Int?): String {
    val size = when {
        video == null -> "—"
        video.rotation % 180 == 0 -> "${video.width}×${video.height}"
        else -> "${video.height}×${video.width}"
    }
    return "${stats?.rate ?: "— FPS   — Mbps"}   RTT ${rttMs ?: "—"} ms\n" +
        "$size   ${stats?.codec ?: "—"}   ${stats?.loss ?: "丢包 —%"}"
}

internal fun videoSample(stats: RTCStats, now: Long, rendered: Long): VideoSample {
    fun counter(name: String) = (stats.members[name] as? Number)
        ?.takeIf { it.toDouble().isFinite() && it.toDouble() >= 0 }?.toLong()?.takeIf { it >= 0 }
    return VideoSample("${stats.id}:${stats.members["ssrc"]}:${stats.members["codecId"]}", now, rendered,
        counter("framesDecoded"), counter("bytesReceived"), counter("packetsReceived"), counter("packetsLost"))
}

internal fun VideoSample.performance(
    previous: VideoSample?, codec: String, path: String, firstMs: Long, video: Map<String, Any>
): PerformanceStats {
    val prior = previous?.takeIf { stream == it.stream && atMs - it.atMs in 1..STATS_MAX_AGE_MS }
    val elapsed = prior?.let { (atMs - it.atMs).toDouble() } ?: 0.0
    fun delta(new: Long?, old: Long?) = if (new != null && old != null && new >= old) new - old else null
    fun fps(new: Long?, old: Long?) = delta(new, old)?.let { (it * 1000.0 / elapsed).roundToInt() }
    val mbps = delta(bytes, prior?.bytes)?.let { it * 0.008 / elapsed }
    val arrived = delta(received, prior?.received)
    val missing = delta(lost, prior?.lost)
    val loss = if (arrived != null && missing != null && (arrived > 0 || missing > 0)) {
        missing * 100.0 / (arrived.toDouble() + missing)
    } else null
    fun metric(name: String) = (video[name] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
    val jitter = metric("jitter")?.let { (it * 1000).toInt() }
    val buffer = metric("jitterBufferEmittedCount")?.takeIf { it > 0 }?.let { count ->
        metric("jitterBufferDelay")?.let { (it * 1000 / count).toInt() }
    }
    return PerformanceStats(this, codec, path, firstMs, fps(rendered, prior?.rendered),
        fps(decoded, prior?.decoded), mbps, loss, jitter, buffer)
}
