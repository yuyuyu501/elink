package com.elink.client

import kotlinx.serialization.json.*

internal val videoFormats = linkedMapOf("h264" to "H.264", "hevc" to "H.265", "av1" to "AV1")
internal val captureNames = linkedMapOf("auto" to "自动", "d3d11" to "D3D11", "dxcam" to "DXCam",
    "dxgi" to "DXGI", "wgc" to "WGC")
internal val displayNames = linkedMapOf("auto" to "自动", "gpu" to "GPU 纹理显示", "cpu" to "CPU 兼容显示")
internal val decoderNames = mapOf("auto" to "自动", "hardware" to "硬件解码", "software" to "软件解码")
internal fun decoderPreference(path: String) = if (path == "system") "software" else path
internal fun decoderLabel(path: String) = decoderNames[decoderPreference(path)] ?: "硬解 · ${path.substringAfter(':')}"
internal fun encoderLabel(name: String) = when {
    name == "auto" -> "自动"
    name.endsWith("_nvenc") -> "NVIDIA · $name"
    name.endsWith("_qsv") -> "Intel · $name"
    name.endsWith("_amf") -> "AMD · $name"
    else -> "软件 · $name"
}
internal fun encoderIds(codec: String) = listOf("${codec}_nvenc", "${codec}_qsv", "${codec}_amf",
    when (codec) { "h264" -> "libx264"; "hevc" -> "libx265"; else -> "libsvtav1" })

internal data class VideoPreference(
    val codec: String = "auto", val encoder: String = "auto", val decoder: String = "auto", val capture: String = "auto"
) {
    fun format(value: String) = copy(codec = value, encoder = "auto", decoder = "auto")
}

internal data class VideoChoice(val codec: String, val encoder: String, val path: String, val level: AvcLevel?) {
    val decoder get() = if (path == "auto" || path == "software") "${codec}_webrtc" else "${codec}_mediacodec"
    fun json() = buildJsonObject { put("codec", codec); put("encoder", encoder); put("decoder", decoder) }
    fun sameReceiver(other: VideoChoice) = codec == other.codec && level == other.level && path == other.path
}

internal data class VideoPlan(val choice: VideoChoice, val preference: VideoPreference, val quality: DisplaySettings) {
    // Platform AV1 decoders can release the codec without resuming playback on a size change.
    // Recreate that receiver so the new size is only committed after a visible frame.
    fun needsReceiver(previous: VideoPlan): Boolean = !choice.sameReceiver(previous.choice) ||
        (choice.codec == "av1" && choice.path != "software" &&
            quality.resolve().height != previous.quality.resolve().height)
}

/** Every entry comes from the decoder factory that will actually be installed. */
internal class LocalVideo(val profiles: List<DecoderProfile>, val paths: Map<String, Set<String>>) {
    fun decoderOptions(codec: String): List<String> {
        val pathsForCodec = paths[codec].orEmpty()
        return buildList {
            add("auto")
            if ("hardware" in pathsForCodec && matching(codec, "hardware").isNotEmpty()) add("hardware")
            addAll(pathsForCodec.filter { it.startsWith("hardware:") })
            if ("software" in pathsForCodec || "system" in pathsForCodec && matching(codec, "system").isNotEmpty()) {
                add("software")
            }
        }
    }

    private fun matching(codec: String, path: String) = profiles.filter {
        it.codec == codec && when (path) {
            "auto" -> {
                val available = paths[codec].orEmpty()
                (it.hardware && "hardware:${it.name}" in available) || (it.software && "system" in available)
            }
            "hardware" -> it.hardware && "hardware:${it.name}" in paths[codec].orEmpty()
            "system" -> it.software
            else -> it.hardware && path == "hardware:${it.name}"
        }
    }
    // Resolve before signalling: the platform and built-in software paths have
    // different limits, wire identifiers and receiver lifetimes.
    fun decoderPath(codec: String, preference: String, picture: Picture, level: AvcLevel?): String? {
        if (preference == "software" && supports(codec, "system", picture, level)) return "system"
        return preference.takeIf { supports(codec, it, picture, level) }
    }

    fun supports(codec: String, path: String, picture: Picture, level: AvcLevel?): Boolean {
        val available = paths[codec] ?: return false
        if (path !in available || (codec == "h264") != (level != null)) return false
        if (path != "software" && matching(codec, path).any { it.supports(picture, level) }) return true
        // A native software factory does not expose Android VideoCapabilities. Never borrow
        // some unrelated MediaCodec's level or advertise high settings for this path.
        val fallback = path == "software" || path == "auto" && ("software" in available ||
            codec == "h264" && profiles.none { it.codec == codec })
        return fallback && (level == null || level == AvcLevel.LEGACY) && picture.width <= 1280 &&
            picture.height <= 720 && picture.fps <= 30 && picture.rate <= 4000
    }
}

internal class MobileVideo(
    val local: LocalVideo, val formats: List<String>, val encoders: Map<String, List<String>>,
    val captures: List<String>, val levels: List<AvcLevel>
) {
    fun choices(pref: VideoPreference, q: DisplaySettings, current: VideoChoice? = null): List<VideoChoice> {
        val picture = q.resolve()
        return buildList {
            for (codec in formats.sortedBy { it != current?.codec }) {
                if (pref.codec != "auto" && pref.codec != codec) continue
                val levelsForCodec = if (codec == "h264") levels.sortedDescending().sortedBy { it != current?.level }
                    else listOf(null)
                for (level in levelsForCodec) {
                    val path = local.decoderPath(codec, pref.decoder, picture, level) ?: continue
                    for (name in encoders[codec].orEmpty().sortedBy { it != current?.encoder }) {
                        if (pref.encoder == "auto" || pref.encoder == name) add(VideoChoice(codec, name, path, level))
                    }
                }
            }
        }
    }
    fun resolve(pref: VideoPreference, q: DisplaySettings, current: VideoChoice?): VideoPlan? {
        fun plan(value: DisplaySettings) = choices(pref, value, current).firstOrNull()?.let { VideoPlan(it, pref, value) }
        return plan(q) ?: plan(DisplaySettings()) ?: plan(DisplaySettings(360, 15, 1000))
    }

    fun initial(saved: Pair<DisplaySettings, VideoPreference>): List<VideoPlan> {
        val (q, savedPref) = saved
        val pref = if (savedPref.capture in captures) savedPref else savedPref.copy(capture = "auto")
        val compatible = VideoPreference(capture = pref.capture)
        // Never loop through all intermediate AVC levels for an encoder that failed preflight.
        return listOf(pref to q, compatible to q, compatible to DisplaySettings(),
            compatible to DisplaySettings(360, 15, 1000)).flatMap { (p, quality) ->
            choices(p, quality).distinctBy { it.encoder to (it.level == AvcLevel.LEGACY) }
                .map { VideoPlan(it, p, quality) }
        }.distinctBy { it.choice to it.quality.resolve() }
    }

    companion object {
        fun read(m: JsonObject, local: LocalVideo, levels: List<AvcLevel>): MobileVideo {
            fun list(key: String, allowed: Set<String>): List<String> {
                val values = m.getValue(key).jsonArray
                require(values.size in 1..allowed.size)
                return values.map { item -> requireNotNull(allowed.singleOrNull { item == JsonPrimitive(it) }) }
                    .also { require(it.distinct().size == it.size) }
            }
            val formats = list("mobile_formats", videoFormats.keys)
            val captures = if ("capture_backends" in m) list("capture_backends", captureNames.keys)
                .also { require("auto" in it) } else emptyList()
            val capabilities = m.getValue("capabilities").jsonObject
            require(capabilities.keys.all { it == "encoders" || it == "decoders" })
            val enc = capabilities.getValue("encoders").jsonObject
            require(enc.size <= 32)
            val encoders = formats.associateWith { codec -> encoderIds(codec).filter { name ->
                val entry = enc[name] as? JsonObject
                entry?.get("codec") == JsonPrimitive(codec) && entry["state"] == JsonPrimitive("available")
            } }
            return MobileVideo(local, videoFormats.keys.filter { it in formats }, encoders, captures, levels)
        }
    }
}

internal fun captureStatus(m: JsonObject, expected: String, initial: Boolean): Pair<String, String> {
    val policy = m.getValue("capture_backend").jsonPrimitive.content
    val actual = m.getValue("capture_actual").jsonPrimitive.content
    require(policy == expected || initial && policy == "auto" && m["capture_fallback"] == JsonPrimitive(true))
    require(actual == "gdi" || actual in captureNames && actual != "auto")
    require(policy == "auto" || policy == actual)
    return policy to actual
}
