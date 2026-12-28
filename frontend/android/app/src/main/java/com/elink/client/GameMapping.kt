package com.elink.client

import kotlinx.serialization.json.*
import kotlin.math.*

// Directions are stored clockwise: up, right, down, left. A shortcut owns its own copy of the chord.
internal data class GameControl(
    val id: Int, val x: Float, val y: Float, val size: Int, val keys: List<VirtualKey>,
    val pad: Boolean = false, val mouse: Int = 0, val opacity: Int = 60, val title: String = ""
) {
    val sizes get() = if (pad) 96..184 else 48..108
    val label get() = when {
        pad -> "方向盘"
        mouse == 1 -> "左键"
        mouse == 2 -> "右键"
        keys.size == 1 -> keys.first().displayName
        else -> title
    }
    init {
        require(id in 0..31 && x in 0f..1f && y in 0f..1f && size in sizes && opacity in 20..100)
        require(keys.distinctBy { it.code }.size == keys.size && keys.all { it.code in keyboardKeys })
        when {
            pad -> require(keys.size == 4 && mouse == 0)
            mouse != 0 -> require(mouse in 1..2 && keys.isEmpty())
            keys.size != 1 -> KeyboardShortcut(title, keys)
        }
    }
}

internal fun defaultGameLayout(): List<GameControl> {
    fun keys(vararg codes: Int) = codes.map { keyboardKeys.getValue(it to extendedKey(it)) }
    return listOf(
        GameControl(0, .06f, .86f, 132, keys(87, 68, 83, 65), pad = true),
        GameControl(1, .92f, .65f, 72, keys(32)),
        GameControl(2, .70f, .90f, 58, keys(16)),
        GameControl(3, .82f, .30f, 54, keys(69))
    )
}

internal fun encodeGameLayout(layout: List<GameControl>) = buildJsonObject {
    put("version", 1)
    putJsonArray("items") {
        for (key in layout) addJsonObject {
            put("id", key.id); put("x", key.x); put("y", key.y); put("size", key.size)
            put("pad", key.pad); put("mouse", key.mouse); put("opacity", key.opacity); put("title", key.title)
            putJsonArray("keys") {
                key.keys.forEach { addJsonObject { put("vk", it.vk); put("extended", it.extended) } }
            }
        }
    }
}.toString()

internal fun decodeGameLayout(value: String?): List<GameControl> = runCatching {
    val root = Json.parseToJsonElement(value ?: return defaultGameLayout()).jsonObject
    require(root["version"] == JsonPrimitive(1))
    val items = root.getValue("items").jsonArray
    require(items.size in 1..32)
    fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.also { require(!it.isString) }
    val layout = items.map { item ->
        val obj = item.jsonObject
        val keys = obj.getValue("keys").jsonArray.map {
            val key = it.jsonObject
            keyboardKeys.getValue(key.number("vk").int to key.number("extended").boolean)
        }
        GameControl(obj.number("id").int, obj.number("x").float, obj.number("y").float,
            obj.number("size").int, keys, obj.number("pad").boolean, obj.number("mouse").int,
            obj.number("opacity").int, obj.getValue("title").jsonPrimitive.also { require(it.isString) }.content)
    }
    require(layout.distinctBy { it.id }.size == layout.size && layout.count { it.pad } <= 1)
    layout
}.getOrElse { defaultGameLayout() }

// Positions are fractions of the remaining room after subtracting the entire hit target.
internal data class GameArea(val width: Int, val height: Int, val density: Float) {
    private val scale = minOf(density, width / 360f, height / 280f)
    fun bounds(key: GameControl): Bounds {
        val size = (key.size * scale).roundToInt().coerceAtLeast(1)
        return Bounds(size, size, ((width - size) * key.x).roundToInt(), ((height - size) * key.y).roundToInt())
    }
    fun move(key: GameControl, dx: Float, dy: Float): GameControl {
        val size = bounds(key).width
        return key.copy(x = (key.x + dx / (width - size).coerceAtLeast(1)).coerceIn(0f, 1f),
            y = (key.y + dy / (height - size).coerceAtLeast(1)).coerceIn(0f, 1f))
    }
    fun overlaps(layout: List<GameControl>): Boolean {
        val boxes = layout.map(::bounds)
        return boxes.indices.any { i ->
            val a = boxes[i]
            (0 until i).any { j ->
                val b = boxes[j]
                a.left < b.left + b.width && b.left < a.left + a.width &&
                    a.top < b.top + b.height && b.top < a.top + a.height
            }
        }
    }
    fun newKey(layout: List<GameControl>): GameControl? {
        val id = (0..31).firstOrNull { n -> layout.none { it.id == n } } ?: return null
        val key = GameControl(id, .5f, .5f, 56, listOf(keyboardKeys.getValue(70 to false)))
        for (y in listOf(5, 3, 7, 1, 9)) for (x in listOf(5, 4, 6, 3, 7, 2, 8, 1, 9)) {
            val candidate = key.copy(x = x / 10f, y = y / 10f)
            if (!overlaps(layout + candidate)) return candidate
        }
        return null
    }
}

// Normalized to the pad radius; each bit represents one of the four clockwise bindings.
internal fun directionMask(x: Float, y: Float): Int {
    if (x * x + y * y < .25f * .25f) return 0
    val octant = (atan2(x, -y) * 4 / PI).roundToInt() and 7
    return (1 shl (octant / 2)) or (1 shl (((octant + 1) / 2) % 4))
}

/** One contact, not one button: other fingers may own the same physical key. */
internal class GamePress(private val input: InputChannel, private val key: GameControl) {
    private val epoch = input.liveEpoch
    private val generation = input.keyGeneration
    private val state = VirtualKeyState(input)
    private val owners = Array(if (key.pad) 4 else 1) { Any() }
    private var held = 0
    private var ended = false
    private val live get() = epoch != null && input.liveEpoch == epoch && input.keyGeneration == generation

    // False only when a mapped mouse button has no canvas position yet.
    fun down(x: Float, y: Float): Boolean {
        if (!live || ended) return true
        when {
            key.pad -> move(x, y)
            key.mouse != 0 -> {
                if (!input.hasPointerPosition) return false
                input.button(key.mouse, true, this)
            }
            else -> state.down(owners[0], key.keys)
        }
        return true
    }
    fun move(x: Float, y: Float): Int {
        if (!key.pad || !live || ended) return 0
        val next = directionMask(x, y)
        if (next != held) {
            for (i in owners.indices) if (held and (1 shl i) != 0 && next and (1 shl i) == 0) state.release(owners[i])
            for (i in owners.indices) if (held and (1 shl i) == 0 && next and (1 shl i) != 0) {
                state.down(owners[i], listOf(key.keys[i]))
            }
            held = next
        }
        return held
    }
    fun release() {
        if (ended) return
        ended = true
        if (!live) return
        if (key.mouse != 0) input.button(key.mouse, false, this) else state.cancel()
    }
}
