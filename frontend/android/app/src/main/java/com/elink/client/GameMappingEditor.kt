package com.elink.client

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Draft only: neither the controls nor the binding picker have access to an input channel. */
@Composable
internal fun GameMappingEditor(
    initial: List<GameControl>, area: GameArea, docked: Boolean, shortcuts: List<KeyboardShortcut>,
    cancel: () -> Unit, save: (List<GameControl>) -> Unit
) {
    var draft by remember { mutableStateOf(initial) }
    var selected by remember { mutableStateOf<GameControl?>(null) }
    var bottom by remember { mutableStateOf(false) }
    val face = remember { GameFace() }
    val overlap = area.overlaps(draft)
    val addition = remember(area, draft) { area.newKey(draft) }
    BackHandler { if (selected != null) selected = null else cancel() }
    Box(Modifier.fillMaxSize().background(Color(0x44000000))) {
        for (item in draft) key(item.id) {
            val rect = area.bounds(item)
            Canvas(Modifier.absoluteOffset { IntOffset(rect.left, rect.top) }
                .size((rect.width / area.density).dp)
                .semantics { contentDescription = "编辑${item.label}" }
                .pointerInput(area, item.id) {
                    detectDragGestures { change, delta ->
                        change.consume()
                        draft = draft.map { if (it.id == item.id) area.move(it, delta.x, delta.y) else it }
                    }
                }.clickable { selected = item }) {
                face.draw(drawContext.canvas.nativeCanvas, item, size.width, false, 0)
            }
        }
        val placement = if (docked) Modifier.fillMaxSize().padding(top = (area.height / area.density).dp)
            else Modifier.align(if (bottom) Alignment.BottomCenter else Alignment.TopCenter).padding(6.dp)
        Surface(placement, color = MaterialTheme.colorScheme.surface.copy(alpha = .96f),
            shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.widthIn(max = 490.dp).verticalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(cancel, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) { Text("取消") }
                    TextButton({ selected = addition }, Modifier.weight(1.4f), enabled = addition != null,
                        contentPadding = PaddingValues(0.dp)) { Text("添加按键") }
                    TextButton({ draft = defaultGameLayout() }, Modifier.weight(1.4f),
                        contentPadding = PaddingValues(0.dp)) { Text("恢复默认") }
                    Button({ save(draft) }, Modifier.weight(1f), enabled = !overlap && draft.isNotEmpty(),
                        contentPadding = PaddingValues(0.dp)) { Text("保存") }
                    if (!docked) IconButton({ bottom = !bottom }) {
                        Icon(if (bottom) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, "移动工具栏")
                    }
                }
                val hint = when {
                    overlap -> "按键区域重叠，请移开后再保存"
                    draft.isEmpty() -> "请至少添加一个按键"
                    else -> "拖动调整位置，点按修改绑定、大小和透明度"
                }
                Text(hint, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                    color = if (overlap) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (docked) for (item in draft) {
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().clickable { selected = item }.heightIn(min = 54.dp)
                        .padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        val label = if (item.pad) item.keys.joinToString("  ") { it.displayName } else item.label
                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text("${item.size} dp  ·  ${item.opacity}%", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("编辑", Modifier.padding(start = 18.dp), color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        selected?.let { item ->
            val existing = draft.any { it.id == item.id }
            // Stay in the activity window: a separate dialog would cause the remote session to lose focus.
            Box(Modifier.fillMaxSize().background(Color(0x99000000)).clickable { selected = null })
            Surface(Modifier.align(Alignment.Center).padding(10.dp).widthIn(max = 480.dp).fillMaxWidth(),
                shape = RoundedCornerShape(20.dp)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ selected = null }) { Text("取消") }
                        Text(if (item.pad) "设置方向盘" else "设置按键", Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                        if (existing) TextButton({
                            draft = draft.filterNot { it.id == item.id }; selected = null
                        }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                        TextButton({
                            draft = if (existing) draft.map { if (it.id == item.id) item else it } else draft + item
                            selected = null
                        }) { Text("完成") }
                    }
                    HorizontalDivider()
                    BindingEditor(item, shortcuts) { selected = it }
                }
            }
        }
    }
}

@Composable
private fun BindingEditor(item: GameControl, shortcuts: List<KeyboardShortcut>, change: (GameControl) -> Unit) {
    var direction by remember { mutableIntStateOf(0) }
    var group by remember { mutableIntStateOf(0) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp)) {
        if (item.pad) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("上", "右", "下", "左").forEachIndexed { index, label ->
                    FilterChip(direction == index, { direction = index },
                        { Text("$label ${item.keys[index].displayName}") }, Modifier.weight(1f))
                }
            }
        } else {
            val binding = if (item.keys.size > 1) "${item.label} · ${item.keys.joinToString(" + ") { it.displayName }}"
                else item.label
            Text("当前绑定：$binding", style = MaterialTheme.typography.titleSmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("大小 ${item.size} dp", Modifier.width(110.dp), style = MaterialTheme.typography.bodyMedium)
            Slider(item.size.toFloat(), { change(item.copy(size = it.roundToInt())) },
                valueRange = item.sizes.first.toFloat()..item.sizes.last.toFloat())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("不透明度 ${item.opacity}%", Modifier.width(110.dp), style = MaterialTheme.typography.bodyMedium)
            Slider(item.opacity.toFloat(), { change(item.copy(opacity = it.roundToInt())) }, valueRange = 20f..100f)
        }
        if (!item.pad) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("键盘", "组合键", "鼠标").forEachIndexed { index, label ->
                FilterChip(group == index, { group = index }, { Text(label) })
            }
        }
        when (group) {
            0 -> for (row in visibleKeyboardKeys.chunked(6)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (key in row) {
                        val current = if (item.pad) item.keys[direction] else item.keys.singleOrNull()
                        val chosen = key == current
                        val enabled = !item.pad || chosen || key !in item.keys
                        Box(Modifier.weight(1f).height(44.dp).padding(vertical = 2.dp)
                            .background(if (chosen) MaterialTheme.colorScheme.primaryContainer else
                                MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                            .clickable(enabled = enabled) {
                                val keys = if (item.pad) item.keys.toMutableList().apply { set(direction, key) } else listOf(key)
                                change(item.copy(keys = keys, mouse = 0, title = ""))
                            }, contentAlignment = Alignment.Center) {
                            Text(key.displayName, style = MaterialTheme.typography.labelMedium,
                                color = LocalContentColor.current.copy(alpha = if (enabled) 1f else .35f))
                        }
                    }
                    if (row.size < 6) Spacer(Modifier.weight((6 - row.size).toFloat()))
                }
            }
            1 -> for (shortcut in shortcuts) {
                TextButton({ change(item.copy(keys = shortcut.keys, title = shortcut.name, mouse = 0)) },
                    Modifier.fillMaxWidth()) { Text("${shortcut.name} · ${shortcut.description}") }
            }
            2 -> for (button in 1..2) {
                TextButton({ change(item.copy(keys = emptyList(), title = "", mouse = button)) },
                    Modifier.fillMaxWidth()) { Text(if (button == 1) "鼠标左键" else "鼠标右键") }
            }
        }
    }
}
