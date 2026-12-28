package com.elink.client

import androidx.compose.runtime.*
import kotlinx.serialization.json.*

// Version 1 saved these keys by (VK, extended). They are not part of the selectable layout.
internal val keyboardKeys by lazy {
    val legacy = (96..105).map { VirtualKey((it - 96).toString(), it) } + listOf(
        VirtualKey("Num Lock", 144), VirtualKey("/", 111), VirtualKey("*", 106), VirtualKey("−", 109),
        VirtualKey("+", 107), VirtualKey(".", 110), VirtualKey("Enter", 13, extended = true),
        VirtualKey("Caps", 20), VirtualKey("Ins", 45), VirtualKey("PrtSc", 44), VirtualKey("菜单", 93),
        VirtualKey("ScrLk", 145), VirtualKey("Pause", 19)
    )
    (visibleKeyboardKeys + legacy).associateBy { it.code }
}

/** Local editor only: no reference to an InputChannel, even while changing keyboard pages. */
internal class ShortcutDraft(private val index: Int, original: KeyboardShortcut?) {
    var name by mutableStateOf(original?.name.orEmpty())
    var naming by mutableStateOf(false)
    val keys = original?.keys.orEmpty().toMutableStateList()
    val description get() = keys.joinToString(" + ") { it.displayName }
    val canSave get() = name.isNotBlank() && keys.size >= 2

    fun toggle(key: VirtualKey) {
        if (key in visibleKeyboardKeys && !keys.remove(key)) keys.add(key)
    }

    fun saved(items: List<KeyboardShortcut>): List<KeyboardShortcut> {
        val item = KeyboardShortcut(name.trim(), keys.toList())
        return items.toMutableList().apply { if (index < 0) add(item) else set(index, item) }
    }
}

internal data class KeyboardShortcut(val name: String, val keys: List<VirtualKey>) {
    init {
        require(name.isNotBlank() && name.length <= 32 && name == name.trim())
        require(keys.size >= 2 && keys.distinctBy { it.code }.size == keys.size)
        require(keys.all { it.code in keyboardKeys })
    }
    val description get() = keys.joinToString(" + ") { it.displayName }
}

internal val commonShortcuts by lazy {
    fun chord(name: String, vararg codes: Int) = KeyboardShortcut(name,
        codes.map { keyboardKeys.getValue(it to extendedKey(it)) })
    listOf(
        chord("复制", 17, 67), chord("粘贴", 17, 86), chord("剪切", 17, 88),
        chord("全选", 17, 65), chord("撤销", 17, 90), chord("重做", 17, 89),
        chord("保存", 17, 83), chord("查找", 17, 70), chord("切换窗口", 18, 9),
        chord("显示桌面", 91, 68), chord("任务管理器", 17, 16, 27)
    )
}

internal fun encodeShortcuts(items: List<KeyboardShortcut>) = buildJsonObject {
    put("version", 1)
    putJsonArray("items") {
        for (item in items) addJsonObject {
            put("name", item.name)
            putJsonArray("keys") {
                for (key in item.keys) addJsonObject { put("vk", key.vk); put("extended", key.extended) }
            }
        }
    }
}.toString()

internal fun decodeShortcuts(value: String?): List<KeyboardShortcut> {
    val root = runCatching { Json.parseToJsonElement(value ?: return emptyList()).jsonObject }.getOrNull()
    if (root?.get("version") != JsonPrimitive(1)) return emptyList()
    val items = root["items"] as? JsonArray ?: return emptyList()
    return items.mapNotNull { entry ->
        runCatching {
            val item = entry.jsonObject
            val name = item.getValue("name").jsonPrimitive.also { require(it.isString) }.content
            val keys = item.getValue("keys").jsonArray.map {
                val key = it.jsonObject
                val vk = key.getValue("vk").jsonPrimitive.also { n -> require(!n.isString) }.int
                val ext = key.getValue("extended").jsonPrimitive.also { b -> require(!b.isString) }.boolean
                keyboardKeys.getValue(vk to ext)
            }
            KeyboardShortcut(name, keys)
        }.getOrNull()
    }
}
