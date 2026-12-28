package com.elink.client

import android.content.Context
import kotlinx.serialization.json.*

// Keep the stored values independent of the display order, including an explicit “follow system”.
internal val remoteOrientations = listOf(1, 2, 0)
internal fun remoteOrientation(value: Any?): Int =
    (value as? Int)?.takeIf { it in remoteOrientations } ?: remoteOrientations.first()

internal class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("display", Context.MODE_PRIVATE)
    var showPerformance: Boolean
        get() = prefs.all["showPerformance"] == true
        set(value) { prefs.edit().putBoolean("showPerformance", value).apply() }
    var showGameKeys: Boolean
        get() = prefs.all["showGameKeys"] == true
        set(value) { prefs.edit().putBoolean("showGameKeys", value).apply() }
    fun gameLayout(portrait: Boolean) = decodeGameLayout(prefs.all["gameLayout:$portrait"] as? String)
    fun saveGameLayout(portrait: Boolean, layout: List<GameControl>) {
        prefs.edit().putString("gameLayout:$portrait", encodeGameLayout(layout)).apply()
    }
    var shortcuts: List<KeyboardShortcut>
        get() = decodeShortcuts(prefs.all["keyboardShortcuts"] as? String)
        set(value) { prefs.edit().putString("keyboardShortcuts", encodeShortcuts(value)).apply() }
    var picture: DisplaySettings
        get() = DisplaySettings(
            prefs.getInt("height", 0).takeIf { it in DisplaySettings.heights } ?: 0,
            prefs.getInt("fps", 0).takeIf { it in DisplaySettings.rates } ?: 0,
            prefs.getInt("rate", 0).takeIf { it in DisplaySettings.bitrates } ?: 0
        )
        set(value) { prefs.edit().putInt("height",value.height).putInt("fps",value.fps).putInt("rate",value.rate).apply() }
    var displayMode: String
        get() = (prefs.all["videoDisplay"] as? String)?.takeIf { it in displayNames } ?: "auto"
        set(value) { if (value in displayNames) prefs.edit().putString("videoDisplay", value).apply() }

    fun savedVideo(peer: String): Pair<DisplaySettings, VideoPreference> {
        val data = prefs.all["video:$peer"] as? String
        return data?.let { readVideoPreference(it) } ?: (picture to VideoPreference())
    }

    fun rememberVideo(peer: String, quality: DisplaySettings, previous: VideoPlan?, next: VideoPlan?) {
        val saved = savedVideo(peer)
        val (q, pref) = if (previous != null && next != null) mergeVideoPreferences(saved, previous, next)
            else quality to saved.second
        prefs.edit().putString("video:$peer", buildJsonObject {
            put("height", q.height); put("fps", q.fps); put("rate", q.rate)
            put("codec", pref.codec); put("encoder", pref.encoder); put("decoder", pref.decoder); put("capture", pref.capture)
        }.toString()).apply()
    }

    var volume: Int
        get() = prefs.getInt("volume", 100).coerceIn(0, 100)
        set(value) { prefs.edit().putInt("volume", value).apply() }
    var mode: InputMode
        get() = InputMode.entries.firstOrNull { it.name == prefs.getString("input", null) } ?: InputMode.SCREEN_TOUCH
        set(value) { prefs.edit().putString("input", value.name).apply() }
    var ball: BallPosition
        get() = BallPosition(prefs.getFloat("ballX", 1f), prefs.getFloat("ballY", 1f)).bounded()
        set(value) {
            val point = value.bounded()
            prefs.edit().putFloat("ballX", point.x).putFloat("ballY", point.y).apply()
        }
    var orientation: Int
        get() = remoteOrientation(prefs.all["orientation"])
        set(value) { prefs.edit().putInt("orientation", value).apply() }
}

// Changing capture must not persist a temporary decoder or quality fallback, and vice versa.
internal fun mergeVideoPreferences(saved: Pair<DisplaySettings, VideoPreference>, before: VideoPlan,
                                   after: VideoPlan): Pair<DisplaySettings, VideoPreference> {
    val old = before.preference
    val new = after.preference
    val capture = if (new.capture != old.capture) new.capture else saved.second.capture
    val pref = if (new.copy(capture = old.capture) == old) saved.second else new
    val quality = if (before.quality == after.quality) saved.first else after.quality
    return quality to pref.copy(capture = capture)
}

internal fun readVideoPreference(raw: String): Pair<DisplaySettings, VideoPreference>? = runCatching {
    val data = Json.parseToJsonElement(raw).jsonObject
    fun value(key: String) = data.getValue(key).jsonPrimitive.content
    val q = DisplaySettings(value("height").toInt(), value("fps").toInt(), value("rate").toInt())
    val pref = VideoPreference(value("codec"), value("encoder"), decoderPreference(value("decoder")), value("capture"))
    require(pref.codec == "auto" || pref.codec in videoFormats)
    require(pref.encoder == "auto" || videoFormats.keys.any { pref.encoder in encoderIds(it) })
    require(pref.decoder in decoderNames || pref.decoder.startsWith("hardware:") && pref.decoder.length <= 256)
    require(pref.capture in captureNames)
    q to pref
}.getOrNull()
