package com.elink.client

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import kotlin.math.*
import kotlinx.serialization.json.*

/** Constrained Baseline limits; keep in sync with MOBILE_AVC_LIMITS and the shared fixtures. */
internal enum class AvcLevel(val code: Int, val blocks: Int, val perSecond: Int, val kbps: Int, val codecLevel: Int) {
    LEGACY(31, 3600, 108000, 4000, CodecProfileLevel.AVCLevel31),
    L32(32, 5120, 216000, 20000, CodecProfileLevel.AVCLevel32),
    L40(40, 8192, 245760, 20000, CodecProfileLevel.AVCLevel4),
    L41(41, 8192, 245760, 50000, CodecProfileLevel.AVCLevel41),
    L42(42, 8704, 522240, 50000, CodecProfileLevel.AVCLevel42),
    L50(50, 22080, 589824, 50000, CodecProfileLevel.AVCLevel5),
    L51(51, 36864, 983040, 50000, CodecProfileLevel.AVCLevel51),
    L52(52, 36864, 2073600, 50000, CodecProfileLevel.AVCLevel52);

    val profileId get() = "42e0" + code.toString(16)
    fun allows(p: Picture): Boolean {
        if (this == LEGACY && (p.width > 1280 || p.height > 720 || p.fps > 30)) return false
        val size = ((p.width + 15) / 16) * ((p.height + 15) / 16)
        return size <= blocks && size * p.fps <= perSecond && p.rate <= kbps
    }
}

internal data class Picture(val width: Int = 1280, val height: Int = 720, val fps: Int = 30, val rate: Int = 4000) {
    init {
        require(width in 320..3840 && height in 240..2160 && width % 2 == 0 && height % 2 == 0)
        require(fps in 5..120 && rate in 300..50000)
    }
    fun json() = buildJsonObject {
        put("width", width); put("height", height); put("fps", fps); put("bitrate_kbps", rate)
    }
    val summary get() = "${width}×$height · $fps fps · $rate kbps"
    companion object {
        fun read(data: JsonObject, level: AvcLevel? = AvcLevel.LEGACY): Picture {
            fun number(key: String) = data.getValue(key).jsonPrimitive.also { require(!it.isString) }
            val fps = number("fps").double
            require(fps in 5.0..120.0 && fps == fps.toInt().toDouble())
            val p = Picture(number("width").int, number("height").int, fps.toInt(), number("bitrate_kbps").int)
            require(level == null || level.allows(p))
            return p
        }
    }
}

internal data class DisplaySettings(val height: Int = 0, val fps: Int = 0, val rate: Int = 0) {
    init { require(height in heights && fps in rates && rate in bitrates) }
    fun resolve(): Picture {
        val h = height.takeIf { it > 0 } ?: 720
        return Picture(h * 16 / 9, h, fps.takeIf { it > 0 } ?: 30, rate.takeIf { it > 0 } ?: 4000)
    }
    companion object {
        val heights = listOf(0, 360, 540, 720, 1080, 1440, 2160)
        val rates = listOf(0, 15, 24, 30, 60, 90, 120)
        val bitrates = (0..50).map { it * 1000 }
    }
}

internal data class DecoderProfile(
    val name: String, val hardware: Boolean, val supported: Set<Pair<Int, Int>>,
    val level: AvcLevel, val maxKbps: Int, val codec: String = "h264",
    val minKbps: Int = 0, val software: Boolean = !hardware,
    private val sizeCheck: ((Picture) -> Boolean)? = null
) {
    fun supports(p: Picture, negotiated: AvcLevel?): Boolean =
        (if (codec == "h264") negotiated != null && level >= negotiated && negotiated.allows(p)
         else negotiated == null) && p.rate in minKbps..maxKbps &&
            (if (p.height in DisplaySettings.heights && p.fps in DisplaySettings.rates && p.width == p.height * 16 / 9)
                (p.height to p.fps) in supported else sizeCheck?.invoke(p) == true)

    companion object {
        fun probe(): List<DecoderProfile> {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
            return listOf("h264" to "video/avc", "hevc" to "video/hevc", "av1" to "video/av01").flatMap { (id, mime) ->
                infos.filter { mime in it.supportedTypes }.mapNotNull { codec ->
                    runCatching {
                        val caps = codec.getCapabilitiesForType(mime)
                        val video = checkNotNull(caps.videoCapabilities)
                        val maximum = caps.profileLevels.filter {
                            when (id) {
                                "hevc" -> it.profile == CodecProfileLevel.HEVCProfileMain
                                "av1" -> it.profile == CodecProfileLevel.AV1ProfileMain8
                                else -> it.profile == CodecProfileLevel.AVCProfileBaseline ||
                                    it.profile == CodecProfileLevel.AVCProfileConstrainedBaseline
                            }
                        }.maxOfOrNull { it.level } ?: return@mapNotNull null
                        val level = if (id == "h264") AvcLevel.entries.last { maximum >= it.codecLevel }
                            else AvcLevel.LEGACY // unused for other codecs
                        fun valid(p: Picture) = runCatching {
                            p.width % video.widthAlignment == 0 && p.height % video.heightAlignment == 0 &&
                                video.areSizeAndRateSupported(p.width, p.height, p.fps.toDouble())
                        }.getOrDefault(false)
                        val combinations = buildSet {
                            for (h in DisplaySettings.heights.drop(1)) for (fps in DisplaySettings.rates.drop(1)) {
                                val p = DisplaySettings(h, fps).resolve()
                                if ((id != "h264" || level.allows(p)) && valid(p)) add(h to fps)
                            }
                        }
                        DecoderProfile(codec.name, Build.VERSION.SDK_INT >= 29 && codec.isHardwareAccelerated,
                            combinations, level, video.bitrateRange.upper / 1000, id,
                            (video.bitrateRange.lower + 999) / 1000, Build.VERSION.SDK_INT >= 29 && codec.isSoftwareOnly, ::valid)
                    }.getOrNull()
                }
            }
        }
    }
}

internal fun canDecode(p: Picture, level: AvcLevel, profiles: List<DecoderProfile>): Boolean =
    profiles.filter { it.codec == "h264" }.let { avc ->
        if (avc.isEmpty()) level == AvcLevel.LEGACY && level.allows(p) else avc.any { it.supports(p, level) }
    }

/** Renderer and input share one child layout, including the inverse mapping for cropped video. */
internal data class Viewport(val zoom: Float = 1f, val panX: Float = 0f, val panY: Float = 0f) {
    fun bounds(w: Int, h: Int, aspect: Float): Bounds {
        val width = (min(w.toFloat(), h * aspect) * zoom).roundToInt().coerceAtLeast(1)
        val height = (width / aspect).roundToInt().coerceAtLeast(1)
        fun origin(frame: Int, view: Int, pan: Float) = if (frame <= view) (view-frame)/2
            else ((view-frame)/2f + pan).roundToInt().coerceIn(view-frame, 0)
        return Bounds(width, height, origin(width, w, panX), origin(height, h, panY))
    }
    fun transform(w: Int, h: Int, aspect: Float, x: Float, y: Float, dx: Float, dy: Float, scale: Float): Viewport {
        val z = (zoom * scale).coerceIn(1f, 4f)
        val before = bounds(w,h,aspect)
        val after = Viewport(z).bounds(w,h,aspect)
        fun axis(center: Float, delta: Float, origin: Int, old: Int, size: Int, view: Int): Float {
            val range = max(0f, (size-view)/2f)
            return (center + delta - (center-origin)*size/old + range).coerceIn(-range,range)
        }
        return Viewport(z, axis(x,dx,before.left,before.width,after.width,w), axis(y,dy,before.top,before.height,after.height,h))
    }
}
internal data class Bounds(val width: Int, val height: Int, val left: Int, val top: Int)
