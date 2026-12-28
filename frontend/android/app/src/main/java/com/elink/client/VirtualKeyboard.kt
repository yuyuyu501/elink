package com.elink.client

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class VirtualKey(
    val label: String, val vk: Int, val shift: String = label, val weight: Float = 1f,
    val extended: Boolean = extendedKey(vk)
) {
    val code get() = vk to extended
    val displayName get() = when {
        vk in 65..90 -> label.uppercase()
        vk in 96..111 || (vk == 13 && extended) -> "Num $label"
        else -> label
    }
    val modifier get() = vk in 16..18 || vk == 91
}

private fun letters(row: String) = row.map { VirtualKey(it.lowercase(), it.code, it.toString()) }
private fun key(label: String, vk: Int, weight: Float = 1f) = VirtualKey(label, vk, weight = weight)
private val numbers = "1234567890".mapIndexed { i, ch -> VirtualKey(ch.toString(), ch.code, "!@#\$%^&*()"[i].toString()) }
private val modifiers = listOf(key("Ctrl", 17), key("Win", 91), key("Alt", 18), key("Shift", 16))
internal val arrowPad = listOf(
    listOf(null, key("↑", 38), null),
    listOf(key("←", 37), key("↓", 40), key("→", 39))
)
private val enter = key("↵", 13, 1.4f)
private val backspace = key("⌫", 8, 1.4f)

internal enum class KeyGroup(val title: String, val rows: List<List<VirtualKey>>) {
    MAIN("主键区", listOf(
        letters("QWERTYUIOP"),
        letters("ASDFGHJKL") + backspace,
        letters("ZXCVBNM") + enter,
        listOf(key("Esc", 27), key("Tab", 9), key("空格", 32, 4f))
    )),
    SYMBOLS("数字符号", listOf(
        numbers,
        listOf(VirtualKey("`", 192, "~"), VirtualKey("-", 189, "_"), VirtualKey("=", 187, "+"),
            VirtualKey("[", 219, "{"), VirtualKey("]", 221, "}"), VirtualKey("\\", 220, "|")),
        listOf(VirtualKey(";", 186, ":"), VirtualKey("'", 222, "\""), VirtualKey(",", 188, "<"),
            VirtualKey(".", 190, ">"), VirtualKey("/", 191, "?"))
    )),
    FUNCTION("功能编辑", listOf(
        (1..6).map { key("F$it", 111 + it) }, (7..12).map { key("F$it", 111 + it) },
        listOf(key("Del", 46), key("Home", 36), key("End", 35), key("PgUp", 33), key("PgDn", 34))
    )),
    SHORTCUTS("组合键", emptyList());

    fun directions(row: Int) = if (this == SYMBOLS) arrowPad.getOrNull(row - 1) else null
}

internal val visibleKeyboardKeys by lazy {
    KeyGroup.entries.flatMap { it.rows.flatten() } + arrowPad.flatten().filterNotNull() + modifiers
}

/** Each contact owns a chord, not a global pressed key. Never replay input after focus loss. */
internal class VirtualKeyState(private val input: InputChannel) {
    private val generation = input.keyGeneration
    private val held = linkedMapOf<Any, List<VirtualKey>>()
    private val activeKeys = mutableStateListOf<VirtualKey>()
    fun active(key: VirtualKey) = key in activeKeys

    fun down(owner: Any, keys: List<VirtualKey>) {
        if (input.liveEpoch == null || generation != input.keyGeneration || owner in held) return
        val ordered = keys.distinctBy { it.code }.sortedByDescending { it.modifier }
        held[owner] = ordered
        activeKeys.addAll(ordered)
        ordered.forEach { input.key(it.vk, true, it.extended, owner) }
    }

    fun release(owner: Any) {
        val chord = held.remove(owner) ?: return
        chord.forEach { activeKeys.remove(it) }
        if (generation == input.keyGeneration) {
            chord.asReversed().forEach { input.key(it.vk, false, it.extended, owner) }
        }
    }

    fun tap(keys: List<VirtualKey>) {
        val owner = Any()
        down(owner, keys); release(owner)
    }

    fun cancel() {
        held.keys.toList().asReversed().forEach(::release)
    }
}

private val dockPadding = 3.dp
private val dockGroupHeight = 32.dp
private val dockGap = 2.dp

internal fun Density.dockedKeyHeight(available: Dp, rows: Int): Dp {
    // Budget in pixels: each row, separator and padding is rounded independently by Compose.
    val keys = available.roundToPx() - 2 * dockPadding.roundToPx() - dockGroupHeight.roundToPx()
    val height = keys / rows.coerceAtLeast(1) - dockGap.roundToPx()
    return height.coerceIn(34.dp.toPx().toInt(), 44.dp.roundToPx()).toDp()
}

private val keyShape = RoundedCornerShape(7.dp)

@Composable
private fun KeyCap(label: String, active: Boolean, modifier: Modifier, action: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.background(if (active) colors.primary else colors.surface, keyShape)
        .then(if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier),
        contentAlignment = Alignment.Center) {
        Text(label, maxLines = 1, softWrap = false, fontSize = if (label.length > 2) 12.sp else 16.sp,
            color = if (active) colors.onPrimary else colors.onSurface)
    }
}

private fun Modifier.keyGesture(state: VirtualKeyState, keys: List<VirtualKey>): Modifier = semantics {
    role = Role.Button
    onClick { state.tap(keys); true }
}.pointerInput(state, keys) {
    if (keys.size == 1) {
        // Every key, including modifiers, is held only by the fingers currently pressing it.
        val owners = mutableSetOf<PointerId>()
        try {
            awaitPointerEventScope {
                while (true) {
                    for (change in awaitPointerEvent().changes) {
                        val point = change.position
                        val inside = point.x >= 0 && point.y >= 0 && point.x < size.width && point.y < size.height
                        if (change.changedToDown() && inside) {
                            owners.add(change.id)
                            state.down(change.id, keys)
                        }
                        if (change.id in owners) {
                            if (!change.pressed || !inside || change.isConsumed) {
                                owners.remove(change.id)
                                state.release(change.id)
                            }
                            change.consume()
                        }
                    }
                }
            }
        } finally {
            owners.forEach(state::release)
        }
    } else {
        awaitEachGesture {
            val owner = awaitFirstDown().also { it.consume() }.id
            // Only shortcut cards wait for tap/hold, so scrolling the list cannot execute a chord.
            val tap = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation()?.also { it.consume() } != null
            }
            if (tap != false) {
                state.down(owner, keys)
                try {
                    if (tap == null) waitForUpOrCancellation()?.consume()
                } finally {
                    state.release(owner)
                }
            }
        }
    }
}

@Composable
internal fun VirtualKeys(input: InputChannel, prefs: AppSettings, controls: RemoteControlsState, availableHeight: Dp? = null) {
    val state = remember(input, input.keyGeneration) { VirtualKeyState(input) }
    var group by remember { mutableStateOf(KeyGroup.MAIN) }
    var shortcuts by remember(prefs) { mutableStateOf(prefs.shortcuts) }
    val draft = controls.shortcutDraft
    fun switch(next: KeyGroup) { state.cancel(); group = next }
    fun edit(index: Int) {
        controls.shortcutDraft = ShortcutDraft(index, shortcuts.getOrNull(index))
        switch(KeyGroup.MAIN)
    }
    fun finish() {
        controls.shortcutDraft = null
        switch(KeyGroup.SHORTCUTS)
    }
    fun save(items: List<KeyboardShortcut>) {
        prefs.shortcuts = items
        shortcuts = items
    }
    fun saveDraft() {
        if (draft == null || !draft.naming || !draft.canSave || controls.shortcutDraft !== draft) return
        save(draft.saved(shortcuts))
        finish()
    }
    DisposableEffect(state) { onDispose { state.cancel() } }
    DisposableEffect(controls) { onDispose { controls.shortcutDraft = null } }
    BackHandler(draft != null || group != KeyGroup.MAIN) {
        when {
            draft?.naming == true -> draft.naming = false
            draft != null -> finish()
            else -> switch(KeyGroup.MAIN)
        }
    }
    val colors = MaterialTheme.colorScheme
    val rows = group.rows
    val keyHeight = if (availableHeight == null) 41.dp else with(LocalDensity.current) {
        dockedKeyHeight(availableHeight, rows.size + if (draft != null) 2 else 1)
    }
    val spacing = Arrangement.spacedBy(3.dp)
    Column(Modifier.fillMaxWidth().background(colors.surfaceVariant.copy(alpha = .55f))
        .padding(horizontal = 4.dp, vertical = dockPadding), verticalArrangement = Arrangement.spacedBy(dockGap)) {
        if (draft?.naming == true) {
            val focus = remember { FocusRequester() }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(draft.description, Modifier.weight(1f).padding(6.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton({ draft.naming = false }) { Text("返回修改") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(draft.name, { draft.name = it.take(32) }, singleLine = true, label = { Text("组合键名称") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { saveDraft() }),
                    modifier = Modifier.weight(1f).focusRequester(focus))
                Button(::saveDraft, enabled = draft.canSave) { Text("保存") }
            }
            LaunchedEffect(focus) { focus.requestFocus() }
            return@Column
        }
        Row(horizontalArrangement = spacing) {
            for (item in KeyGroup.entries) {
                val selected = group == item
                Box(Modifier.weight(1f).height(dockGroupHeight)
                    .background(if (selected) colors.primaryContainer else colors.surface, keyShape)
                    .clickable(role = Role.Tab) {
                        if (draft != null && item == KeyGroup.SHORTCUTS) finish() else switch(item)
                    }, contentAlignment = Alignment.Center) {
                    Text(if (item == KeyGroup.SHORTCUTS && draft != null) "取消" else item.title,
                        color = if (selected) colors.primary else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
        if (group == KeyGroup.SHORTCUTS) {
            ShortcutPage(state, shortcuts, ::edit) { index -> save(shortcuts.filterIndexed { i, _ -> i != index }) }
            return@Column
        }
        if (draft != null) Row(Modifier.height(keyHeight), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = spacing) {
            Text(draft.description.ifEmpty { "选择至少两个键" },
                Modifier.weight(1.5f).padding(start = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium)
            if (draft.keys.size >= 2) KeyCap("下一步", true, Modifier.weight(.7f).fillMaxHeight()) { draft.naming = true }
        }
        val shifted = draft?.keys?.any { it.vk == 16 } ?: state.active(modifiers.last())
        @Composable fun RowScope.keyButton(button: VirtualKey) {
            val active = draft?.keys?.contains(button) ?: state.active(button)
            val label = if (shifted) button.shift else button.label
            val cap = Modifier.weight(button.weight).height(keyHeight)
            if (draft != null) KeyCap(label, active, cap) { draft.toggle(button) }
            else KeyCap(label, active, cap.keyGesture(state, listOf(button)))
        }
        for ((index, row) in rows.withIndex()) Row(horizontalArrangement = spacing) {
            val pad = group.directions(index)
            if (pad == null) {
                for (button in row) keyButton(button)
            } else {
                // Align both direction rows independently of the number of punctuation keys.
                Row(Modifier.weight(6f), horizontalArrangement = spacing) { for (button in row) keyButton(button) }
                Row(Modifier.weight(3f), horizontalArrangement = spacing) {
                    for (button in pad) {
                        if (button == null) Spacer(Modifier.weight(1f)) else keyButton(button)
                    }
                }
            }
        }
        Row(horizontalArrangement = spacing) {
            for (modifier in modifiers) keyButton(modifier)
        }
    }
}

@Composable
private fun ShortcutPage(
    state: VirtualKeyState, shortcuts: List<KeyboardShortcut>, edit: (Int) -> Unit, remove: (Int) -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("我的组合", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.labelLarge)
        TextButton({ edit(-1) }) { Text("＋ 新增组合") }
    }
    @Composable fun RowScope.card(item: KeyboardShortcut) {
        Column(Modifier.weight(1f).height(54.dp).background(MaterialTheme.colorScheme.surface, keyShape)
            .keyGesture(state, item.keys).padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.Center) {
            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            Text(item.description, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        }
    }
    shortcuts.forEachIndexed { index, item ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            card(item)
            TextButton({ edit(index) }) { Text("编辑") }
            TextButton({ remove(index) }) { Text("删除", color = MaterialTheme.colorScheme.error) }
        }
    }
    Text("常用组合", Modifier.padding(8.dp), style = MaterialTheme.typography.labelLarge)
    for (pair in commonShortcuts.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (item in pair) card(item)
        if (pair.size == 1) Spacer(Modifier.weight(1f))
    }
}
