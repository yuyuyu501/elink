package com.elink.client

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Fractions of the space left after insets, outer margin and the entire touch target. */
internal data class BallPosition(val x: Float = 1f, val y: Float = 1f) {
    private fun limit(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 1f
    fun bounded() = BallPosition(limit(x), limit(y))
    fun docked(maxX: Int, maxY: Int, last: BallPosition = BallPosition()): BallPosition {
        val p = bounded()
        if (maxX <= 0 || maxY <= 0) return p
        val distances = listOf(p.x * maxX, (1 - p.x) * maxX, p.y * maxY, (1 - p.y) * maxY)
        val previous = listOf(last.x == 0f, last.x == 1f, last.y == 0f, last.y == 1f)
        val edge = distances.indices.minWith(compareBy({ distances[it] }, { !previous[it] }))
        return when (edge) {
            0 -> p.copy(x = 0f)
            1 -> p.copy(x = 1f)
            2 -> p.copy(y = 0f)
            else -> p.copy(y = 1f)
        }
    }
    fun offset(maxX: Int, maxY: Int) = IntOffset(
        (limit(x) * maxX.coerceAtLeast(0)).roundToInt(),
        (limit(y) * maxY.coerceAtLeast(0)).roundToInt()
    )
    fun move(dx: Float, dy: Float, maxX: Int, maxY: Int) = BallPosition(
        if (maxX > 0) x + dx / maxX else x,
        if (maxY > 0) y + dy / maxY else y
    ).bounded()
}

internal fun useKeypad(width: Int, height: Int, video: VideoGeometry?, showing: Boolean): Boolean =
    showing && width > 0 && height > width && video != null &&
        video.width > 0 && video.height > 0 && video.aspect >= 1f

// Keep the odd pixel on the video side, independent of video aspect and selected tab.
internal fun dockHeightPx(
    available: Int, tabHeight: Int, page: ControlPage?, docked: Boolean, typing: Boolean, adjusting: Boolean
): Int = when {
    !docked || typing || adjusting -> 0
    page == null -> minOf(tabHeight, available / 2)
    else -> available / 2
}

internal enum class ControlPage(val title: String) {
    PICTURE("画面"), DISPLAY("显示"), INPUT("输入"), SOUND("声音");

    companion object {
        fun available(controlling: Boolean) = entries.filter { controlling || it != INPUT }
    }
}

internal enum class ControlLayer { VIDEO, PANEL, KEYS, ZOOM, EDIT_MAPPING }

internal class RemoteControlsState {
    var page by mutableStateOf(ControlPage.PICTURE)
        private set
    var layer by mutableStateOf(ControlLayer.VIDEO)
        private set
    var mappingPage by mutableStateOf(false)
        private set
    fun mapping(open: Boolean) { mappingPage = open }
    fun editMapping() { mappingPage = false; layer = ControlLayer.EDIT_MAPPING }
    var volumeBeforeMute = 100
    var shortcutDraft by mutableStateOf<ShortcutDraft?>(null)
    val naming get() = shortcutDraft?.naming == true
    val panelOpen get() = layer == ControlLayer.PANEL || layer == ControlLayer.KEYS
    fun canvasEnabled(controlling: Boolean) = controlling && layer == ControlLayer.VIDEO && shortcutDraft == null
    fun show(next: ControlPage) { mappingPage = false; page = next; layer = ControlLayer.PANEL }
    fun keys() { if (page == ControlPage.INPUT && panelOpen) layer = ControlLayer.KEYS }
    fun zoom() { layer = ControlLayer.ZOOM }
    fun close() { mappingPage = false; layer = ControlLayer.VIDEO }
    fun back(typing: Boolean, hideKeyboard: () -> Unit, disconnect: () -> Unit) {
        when {
            typing -> hideKeyboard()
            mappingPage -> mappingPage = false
            layer == ControlLayer.KEYS -> show(ControlPage.INPUT)
            layer != ControlLayer.VIDEO -> close()
            else -> disconnect()
        }
    }
}

@Composable
internal fun FloatingControl(prefs: AppSettings, onOpen: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
        val diameter = 52.dp
        val pixels = with(LocalDensity.current) { diameter.roundToPx() }
        val maxX = (constraints.maxWidth - pixels).coerceAtLeast(0)
        val maxY = (constraints.maxHeight - pixels).coerceAtLeast(0)
        if (maxX == 0 || maxY == 0) return@BoxWithConstraints
        // Project old, freely positioned preferences before the first draw. Resizing never saves them.
        var saved by remember(prefs) { mutableStateOf(prefs.ball.docked(maxX, maxY)) }
        val scope = rememberCoroutineScope()
        var drag by remember(maxX, maxY) { mutableStateOf<BallPosition?>(null) }
        var animation by remember(maxX, maxY) {
            mutableStateOf<Animatable<Offset, androidx.compose.animation.core.AnimationVector2D>?>(null)
        }
        fun current() = drag ?: animation?.value?.let { BallPosition(it.x, it.y) } ?: saved
        Surface(
            modifier = Modifier.absoluteOffset { current().offset(maxX, maxY) }.size(diameter)
                .pointerInput(maxX, maxY) {
                    detectDragGestures(
                        onDragStart = { drag = current(); animation = null },
                        onDragEnd = {
                            val from = current()
                            val to = from.docked(maxX, maxY, saved)
                            saved = to
                            prefs.ball = to
                            val motion = Animatable(Offset(from.x, from.y), Offset.VectorConverter)
                            animation = motion
                            drag = null
                            scope.launch {
                                motion.animateTo(Offset(to.x, to.y), tween(180))
                                if (animation === motion) animation = null
                            }
                        },
                        onDragCancel = { drag = null }
                    ) { change, delta ->
                        change.consume()
                        drag = current().move(delta.x, delta.y, maxX, maxY)
                    }
                },
            shape = CircleShape, color = Color(0xDD1D2D48), contentColor = Color.White, shadowElevation = 4.dp
        ) {
            Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = onOpen), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Settings, "远控设置")
            }
        }
    }
}

@Composable
internal fun RemotePanel(
    session: RemoteSession, state: RemoteControlsState, content: @Composable (ControlPage, Dp?) -> Unit
) {
    val pages = ControlPage.available(session.controlling)
    val page = state.page.takeIf { it in pages } ?: ControlPage.PICTURE
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = maxWidth > maxHeight
        Box(Modifier.fillMaxSize().background(Color(0x66000000)).clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            onClickLabel = "收起设置", onClick = state::close
        ))
        val placement = if (side) {
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(minOf(396.dp, maxWidth * 0.75f))
        } else {
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(minOf(488.dp, maxHeight * 0.5f))
        }
        Surface(modifier = placement, shape = if (side) RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp)
            else RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(session.peer.name, style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(session.status, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    IconButton(state::close) { Icon(Icons.Default.Close, "关闭设置") }
                }
                ControlPages(session, pages, page, false, state::show) { selected, height ->
                    key(state.layer) { content(selected, height) }
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.ControlPages(
    session: RemoteSession, pages: List<ControlPage>, page: ControlPage?, docked: Boolean,
    select: (ControlPage) -> Unit, content: @Composable (ControlPage, Dp?) -> Unit
) {
    TabRow(selectedTabIndex = pages.indexOf(page).coerceAtLeast(0), containerColor = Color.Transparent,
        indicator = { positions ->
            // Focus changes can add/remove Input one frame before TabRow measures the new tabs.
            if (page != null && positions.size == pages.size) {
                val tab = positions.getOrNull(pages.indexOf(page)) ?: return@TabRow
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                    Box(Modifier.offset(x = tab.left).width(tab.width).height(3.dp)
                        .background(MaterialTheme.colorScheme.primary))
                }
            }
        }) {
        for (item in pages) Tab(selected = item == page, onClick = { select(item) },
            text = { Text(if (docked && item == ControlPage.INPUT) "键鼠" else item.title, maxLines = 1) })
    }
    if (page != null) {
        key(page) {
            // Measure between the two fixed bars before verticalScroll makes the height unbounded.
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val inputHeight = maxHeight.takeIf { docked && page == ControlPage.INPUT }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(vertical = if (inputHeight == null) 4.dp else 0.dp)) { content(page, inputHeight) }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically) {
            if (docked) Text(session.peer.name, Modifier.weight(1f), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            if (session.controlling) TextButton(session::watchOnly) { Text("退出控制") }
            TextButton(session::disconnect) { Text("断开连接", color = MaterialTheme.colorScheme.error) }
        }
    }
}

internal fun bitrateKbps(mbps: Float, maxKbps: Int): Int =
    mbps.roundToInt().coerceIn(0, maxKbps / 1000) * 1000

internal fun bitrateFraction(kbps: Int, maxKbps: Int): Float =
    if (maxKbps > 0) kbps.coerceIn(0, maxKbps).toFloat() / maxKbps else 0f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BitrateSlider(rate: Int, rates: List<Int>, enabled: Boolean, onCommit: (Int) -> Unit) {
    val maxRate = rates.last()
    var preview by remember(rate, maxRate) { mutableIntStateOf(rate) }
    // Keep the requested position pending, then show the confirmed rate even on rejection or timeout.
    LaunchedEffect(enabled) { if (enabled) preview = rate }
    val colors = MaterialTheme.colorScheme
    val active = if (enabled) colors.primary else colors.outline
    val inactive = if (enabled) colors.primary.copy(alpha = .18f) else colors.onSurface.copy(alpha = .12f)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(if (preview == 0) "码率 · 自动" else "码率 · ${preview / 1000} Mbps")
        Slider(
            value = preview / 1000f, onValueChange = { value ->
                val requested = bitrateKbps(value, maxRate)
                preview = rates.minBy { kotlin.math.abs(it - requested) }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled,
            valueRange = 0f..(maxRate / 1000f), steps = maxRate / 1000 - 1,
            onValueChangeFinished = { if (enabled && preview != rate) onCommit(preview) },
            interactionSource = remember { MutableInteractionSource() },
            thumb = { Box(Modifier.size(18.dp).background(active, CircleShape)) },
            track = {
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    val start = if (layoutDirection == LayoutDirection.Rtl) size.width else 0f
                    val end = size.width - start
                    val x = start + (end - start) * bitrateFraction(preview, maxRate)
                    val origin = Offset(start, center.y)
                    drawLine(inactive, origin, Offset(end, center.y), size.height, StrokeCap.Round)
                    drawLine(active, origin, Offset(x, center.y), size.height, StrokeCap.Round)
                }
            }
        )
    }
}

@Composable
private fun VideoOptions(session: RemoteSession, choices: MobileVideo, plan: VideoPlan, enabled: Boolean) {
    val pref = plan.preference
    val codec = plan.choice.codec
    var proposal by remember(plan) { mutableStateOf<Pair<String, VideoPlan>?>(null) }
    @Composable fun row(title: String, selected: String, items: List<String>, label: (String) -> String,
                        keepFormat: Boolean = false, select: (String) -> VideoPreference) {
        val plans = remember(choices, plan, items) { items.associateWith {
            val request = select(it)
            val constrained = if (keepFormat) request.copy(codec = codec) else request
            choices.resolve(constrained, plan.quality, plan.choice)?.copy(preference = request)
        } }
        ChoiceRow(title, selected, items, label, enabled && proposal == null, disabledReason = { item ->
            when {
                plans[item] != null -> null
                item in videoFormats && choices.encoders[item].isNullOrEmpty() -> "电脑没有公布可用编码器"
                item in videoFormats && item !in nativeReceiveFormats -> "本机 WebRTC 组件未验证此格式的接收能力"
                item in videoFormats -> "手机没有可用的接收组合"
                else -> "当前格式或解码路径不支持"
            }
        }) { item ->
            val next = plans[item] ?: return@ChoiceRow
            if (next.quality != plan.quality) proposal = title to next else session.configure(next)
        }
        proposal?.takeIf { it.first == title }?.second?.let { next ->
            Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(12.dp)) {
                    Text("当前档位不兼容，改用 ${videoFormats[next.choice.codec]} · ${next.quality.resolve().summary}？",
                        style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.align(Alignment.End)) {
                        TextButton({ proposal = null }) { Text("取消") }
                        TextButton({ proposal = null; session.configure(next) }, enabled = enabled) { Text("一起应用") }
                    }
                }
            }
        }
    }
    if (choices.captures.isNotEmpty()) {
        row("采集 API（电脑）", pref.capture, choices.captures, { captureNames.getValue(it) }) { pref.copy(capture = it) }
    } else PictureHint("采集 API · 电脑未开放切换，沿用本机设置")
    row("视频格式", pref.codec, listOf("auto", "av1", "h264", "hevc"), { videoFormats[it] ?: "自动" }, select = pref::format)
    row("编码器（电脑）", pref.encoder, listOf("auto") + choices.encoders[codec].orEmpty(), ::encoderLabel) {
        pref.copy(encoder = it)
    }
    row("解码器（手机）", pref.decoder, choices.local.decoderOptions(codec), ::decoderLabel, keepFormat = true) {
        pref.copy(decoder = it)
    }
    PictureHint("切换格式或解码器将重新协商画面，期间暂停输入。")
}

@Composable
private fun PictureHint(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun PicturePage(session: RemoteSession) {
    val plan = session.confirmed
    val choices = session.options
    val enabled = session.showing && !session.applying && !session.switchingDisplay
    @Composable fun section(title: String) {
        Box(Modifier.padding(start = 14.dp, top = 14.dp)) { GroupTitle(title) }
    }
    section("基础画质")
    if (session.canAdjust) {
        val q = session.quality
        @Composable fun choice(title: String, values: List<Int>, selected: Int, suffix: String,
                               change: (Int) -> DisplaySettings) {
            val options = remember(session, plan, q) { values.filter { session.supports(change(it)) } }
            ChoiceRow(title, selected, options, { if (it == 0) "自动" else "$it$suffix" },
                enabled = enabled && options.isNotEmpty()) { session.configure(change(it)) }
        }
        choice("分辨率", DisplaySettings.heights, q.height, "p") { q.copy(height = it) }
        choice("帧率", DisplaySettings.rates, q.fps, " fps") { q.copy(fps = it) }
        val rates = remember(session, plan, q) { DisplaySettings.bitrates.filter { session.supports(q.copy(rate = it)) } }
        if ((rates.lastOrNull() ?: 0) > 0) BitrateSlider(q.rate, rates, enabled) { session.configure(q.copy(rate = it)) }
        PictureHint(session.qualityLimit)
    } else PictureHint("电脑未开放实时画质调整")
    section("采集与编解码")
    if (choices != null && plan != null) VideoOptions(session, choices, plan, enabled && session.canAdjust)
    else PictureHint(if (session.showing) "电脑未开放移动视频扩展 · 沿用 H.264 和自动解码" else "正在探测双方能力…")
    section("本机显示")
    ChoiceRow("显示方式（手机）", session.displayMode, displayNames.keys.toList(),
        { displayNames.getValue(it) }, enabled, onSelect = session::switchDisplay)
    if (session.switchingDisplay) PictureHint("正在等待新显示方式的首帧…")
    section("当前生效信息")
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (session.qualityStatus.isNotBlank()) Text(session.qualityStatus, color = MaterialTheme.colorScheme.primary)
        Text("电脑确认 · ${session.actual.summary}", style = MaterialTheme.typography.titleSmall)
        if (plan != null) {
            Text("${videoFormats[plan.choice.codec]} · ${plan.choice.encoder} · ${decoderLabel(plan.choice.path)}",
                style = MaterialTheme.typography.bodySmall)
            if (session.captureActual.isNotEmpty()) Text("采集 · ${captureNames[plan.preference.capture]} → " +
                (captureNames[session.captureActual] ?: "GDI"), style = MaterialTheme.typography.bodySmall)
        }
        if (session.hasVideoSize) Text("接收画面 · ${session.video.width}×${session.video.height} · " +
            (displayNames[session.displayActual] ?: "显示未确认"), style = MaterialTheme.typography.bodySmall)
        for (info in listOf(session.runtimeInfo, session.performance?.details ?: "等待视频统计")) {
            if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SoundPage(session: RemoteSession, state: RemoteControlsState) {
    LaunchedEffect(session) { session.refreshMediaVolume() }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(session.sound, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (session.canPlay) Text("手机媒体音量 · ${session.mediaVolume?.label ?: "未知"}",
            style = MaterialTheme.typography.bodyMedium)
    }
    if (!session.canPlay) return
    SwitchRow("Elink 静音", session.volume == 0) { mute ->
        if (mute) state.volumeBeforeMute = session.volume
        session.changeVolume(if (mute) 0 else state.volumeBeforeMute)
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text("Elink 音量 · ${session.volume}%")
        Slider(session.volume.toFloat(), { value ->
            if (value.roundToInt() == 0 && session.volume > 0) state.volumeBeforeMute = session.volume
            session.changeVolume(value.roundToInt())
        }, valueRange = 0f..100f)
        if (session.audioDetails.isNotEmpty()) Text(session.audioDetails, Modifier.padding(vertical = 3.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun InputPage(
    session: RemoteSession, state: RemoteControlsState, actual: InputMode,
    inputHeight: Dp?, onMode: (InputMode) -> Unit, onKeyboard: () -> Unit,
    gameEnabled: Boolean, onGameEnabled: (Boolean) -> Unit, onMapping: () -> Unit, onEdit: () -> Unit
) {
    if (!session.controlling) return
    if (state.mappingPage) {
        TextButton({ state.mapping(false) }, Modifier.padding(start = 6.dp)) { Text(if (inputHeight == null) "返回输入" else "返回键鼠") }
        SwitchRow("显示游戏按键", gameEnabled, onGameEnabled)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            OutlinedButton(onEdit, Modifier.fillMaxWidth()) { Text("编辑布局") }
            Text("方向盘默认映射 WASD，动作键可绑定键盘、组合键或鼠标。横竖屏分别保存。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    if (inputHeight != null && state.shortcutDraft == null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            for (mode in InputMode.entries) {
                TextButton({ onMode(mode) }, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                    Text(mode.label, style = MaterialTheme.typography.labelMedium,
                        color = if (mode == actual) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onMapping, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                Text("按键映射", style = MaterialTheme.typography.labelMedium)
            }
            TextButton(onKeyboard, enabled = session.textAllowed, contentPadding = PaddingValues(0.dp)) {
                Text("输入法", style = MaterialTheme.typography.labelMedium)
            }
        }
    } else if (inputHeight == null && state.layer == ControlLayer.KEYS) {
        VirtualKeys(session.input, session.prefs, state)
        return
    }
    if (inputHeight == null) {
        OutlinedButton(onMapping, Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text("按键映射") }
        ChoiceRow("输入模式", actual, InputMode.entries, { it.label }, onSelect = onMode)
    }
    if (inputHeight != null) {
        VirtualKeys(session.input, session.prefs, state, if (state.shortcutDraft == null) inputHeight - 48.dp else inputHeight)
        return
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onKeyboard, Modifier.fillMaxWidth(), enabled = session.textAllowed,
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.primary)) {
            Text(if (session.textAllowed) "打开软键盘" else "对端不支持文本输入")
        }
        OutlinedButton(state::keys, Modifier.fillMaxWidth()) { Text("虚拟按键") }
    }
}
