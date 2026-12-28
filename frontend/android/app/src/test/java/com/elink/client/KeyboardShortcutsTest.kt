package com.elink.client

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class KeyboardShortcutsTest {
    @Test fun localEditorCanSelectAcrossPagesButCannotAddHiddenKeys() {
        val controls = RemoteControlsState()
        val draft = ShortcutDraft(-1, null)
        controls.shortcutDraft = draft
        assertFalse(controls.canvasEnabled(true))
        draft.toggle(keyboardKeys.getValue(97 to false))
        assertTrue(draft.keys.isEmpty())
        draft.name = "  新组合 "
        draft.toggle(keyboardKeys.getValue(17 to false))
        assertFalse(draft.canSave)
        val up = keyboardKeys.getValue(38 to true)
        draft.toggle(up); draft.toggle(up)
        assertFalse(draft.canSave)
        draft.toggle(up); draft.naming = true
        assertTrue(controls.naming && draft.canSave)
        assertFalse(controls.canvasEnabled(true))
        val saved = draft.saved(emptyList())
        assertEquals("新组合", saved.single().name)
        assertEquals("Ctrl + ↑", saved.single().description)
        controls.shortcutDraft = null
        assertTrue(controls.canvasEnabled(true))
        assertFalse(controls.canvasEnabled(false))
        assertEquals(saved, decodeShortcuts(encodeShortcuts(saved)))
    }

    @Test fun legacyChordsCanBeRenamedOrDeletedWithoutChangingTheirKeyIdentities() {
        val original = decodeShortcuts("""{"version":1,"items":[{"name":"旧组合","keys":[
            {"vk":97,"extended":false},{"vk":13,"extended":true},{"vk":20,"extended":false}]}]}""")
        assertEquals("Num 1 + Num Enter + Caps", original.single().description)
        val edit = ShortcutDraft(0, original.single())
        edit.name = "重命名"
        val renamed = edit.saved(original) + commonShortcuts.first()
        val loaded = decodeShortcuts(encodeShortcuts(renamed))
        assertEquals(original.single().keys, loaded.first().keys)
        assertEquals("重命名", loaded.first().name)
        assertEquals(listOf(commonShortcuts.first()), decodeShortcuts(encodeShortcuts(loaded.drop(1))))
    }

    @Test fun presetsAndEditedKeysRoundTripWithOrderAndExtendedBit() {
        val twoEnters = KeyboardShortcut("两种回车", listOf(false, true).map { keyboardKeys.getValue(13 to it) })
        val items = commonShortcuts + twoEnters
        assertEquals(11, commonShortcuts.size)
        assertEquals("Ctrl + C", commonShortcuts.first().description)
        assertEquals("Ctrl + Shift + Esc", commonShortcuts.last().description)
        assertEquals(items, decodeShortcuts(encodeShortcuts(items)))
        assertEquals(listOf(twoEnters), decodeShortcuts(encodeShortcuts(listOf(twoEnters))))
        assertTrue(decodeShortcuts(encodeShortcuts(emptyList())).isEmpty())
    }

    @Test fun invalidOrDuplicateKeysDoNotDiscardOtherItems() {
        val item = commonShortcuts.first()
        val encoded = Json.parseToJsonElement(encodeShortcuts(listOf(item))).jsonObject
        val good = encoded.getValue("items").jsonArray.single().jsonObject
        val keys = good.getValue("keys").jsonArray
        val damaged = buildJsonArray {
            add(JsonNull); add(good); add(JsonObject(good + ("name" to JsonPrimitive(" "))))
            add(JsonObject(good + ("keys" to JsonArray(keys + keys))))
            add(JsonObject(good + ("keys" to JsonArray(keys.take(1)))))
            add(JsonObject(good + ("keys" to JsonArray(keys + Json.parseToJsonElement("""{"vk":999,"extended":false}""")))))
        }
        assertEquals(listOf(item), decodeShortcuts(JsonObject(encoded + ("items" to damaged)).toString()))
        assertTrue(decodeShortcuts("{").isEmpty())
        assertTrue(decodeShortcuts(null).isEmpty())
        assertTrue(decodeShortcuts(JsonObject(encoded + ("version" to JsonPrimitive(2))).toString()).isEmpty())
    }
}
