package com.elink.client

import android.app.Activity
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.max

@Composable
internal fun RemoteScreen(session: RemoteSession) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = LocalContext.current as Activity
    val controls = remember(session) { RemoteControlsState() }
    var keyboardRequested by remember(session) { mutableStateOf(false) }
    var canvas by remember { mutableStateOf<RemoteCanvas?>(null) }
    val prefs = session.prefs
    var showPerformance by remember(session) { mutableStateOf(prefs.showPerformance) }
    var gameEnabled by remember(session) { mutableStateOf(prefs.showGameKeys) }
    val editing = session.controlling && controls.layer == ControlLayer.EDIT_MAPPING
    var preferred by remember(session) { mutableStateOf(prefs.mode) }
    val fallback = preferred == InputMode.TABLET_TOUCH && !session.touchAvailable
    val inputMode = if (fallback) InputMode.SCREEN_TOUCH else preferred
    LaunchedEffect(session.controlling, preferred, session.touchAvailable) {
        session.showTouchStatus(preferred)
    }
    var orientation by remember(session) { mutableIntStateOf(prefs.orientation) }
    val adjusting = controls.layer == ControlLayer.ZOOM
    var fill by remember { mutableStateOf(false) }
    var viewport by remember(session.video, orientation) { mutableStateOf(Viewport()) }
    val bars = remember(activity) { WindowCompat.getInsetsController(activity.window, activity.window.decorView) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    // Keep the local editor mounted through the IME hide animation, including after Save.
    var localIme by remember { mutableStateOf(false) }
    LaunchedEffect(controls.naming, imeVisible) {
        if (controls.naming) localIme = true else if (!imeVisible) localIme = false
    }
    val typing = imeVisible && !controls.naming && !localIme
    DisposableEffect(session) {
        val window = activity.window
        val oldBehavior = bars.systemBarsBehavior
        val oldStatusIcons = bars.isAppearanceLightStatusBars
        bars.isAppearanceLightStatusBars = false
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val oldOrientation = activity.requestedOrientation
        val oldVolumeStream = activity.volumeControlStream
        activity.volumeControlStream = AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> session.foreground(false)
                Lifecycle.Event.ON_STOP -> session.foreground(false)
                Lifecycle.Event.ON_RESUME -> session.foreground(activity.hasWindowFocus())
                else -> Unit
            }
        }
        // The canvas is removed on focus loss; listen on the stable window for re-entry.
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            session.foreground(focused && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        lifecycle.addObserver(observer)
        session.start()
        onDispose {
            window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            lifecycle.removeObserver(observer)
            session.dispose()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity.requestedOrientation = oldOrientation
            activity.volumeControlStream = oldVolumeStream
            bars.systemBarsBehavior = oldBehavior
            bars.isAppearanceLightStatusBars = oldStatusIcons
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    LaunchedEffect(orientation) {
        activity.requestedOrientation = when (orientation) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    // Reapply after rotation, focus return or IME dismissal without fighting a transient swipe.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused, LocalConfiguration.current.orientation, imeVisible) {
        if (focused && !imeVisible) bars.hide(WindowInsetsCompat.Type.systemBars())
    }
    LaunchedEffect(session.controlling) {
        if (!session.controlling) {
            keyboardRequested = false
            controls.mapping(false)
            if (controls.layer == ControlLayer.EDIT_MAPPING) controls.close()
            if (controls.panelOpen && controls.page == ControlPage.INPUT) controls.show(ControlPage.PICTURE)
        }
    }
    // Window metrics do not shrink when the IME opens. The video rect below still respects insets.
    val config = LocalConfiguration.current
    val windowSize = remember(config.screenWidthDp, config.screenHeightDp, config.orientation) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else config.screenWidthDp to config.screenHeightDp
    }
    val portrait = windowSize.first < windowSize.second
    var layoutKeys by remember(session, portrait) { mutableStateOf(prefs.gameLayout(portrait)) }
    val docked = useKeypad(windowSize.first, windowSize.second, session.video.takeIf { session.hasVideoSize }, session.showing)
    val homePage = if (session.controlling) ControlPage.INPUT else null
    var dockPage by remember(session) { mutableStateOf(homePage) }
    // Keep Picture open across media restarts. Never keep an input page after losing control.
    LaunchedEffect(docked, homePage) {
        if (dockPage == null || dockPage == ControlPage.INPUT) dockPage = homePage
    }
    LaunchedEffect(docked, windowSize, session.video) {
        canvas?.cancelInput()
        if (docked && controls.panelOpen) controls.close()
        controls.mapping(false)
        canvas?.requestFocus()
    }
    BackHandler {
        if (docked && !adjusting && !typing && dockPage != homePage) {
            canvas?.cancelInput(); dockPage = homePage; canvas?.requestFocus()
        } else controls.back(typing, { canvas?.hideKeyboard() }, session::disconnect)
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xff0b101b)).safeDrawingPadding().imePadding()) {
        val density = LocalDensity.current
        val heightPx = constraints.maxHeight
        val dockPx = dockHeightPx(heightPx, with(density) { 48.dp.roundToPx() }, dockPage, docked, typing, adjusting)
        val area = GameArea(constraints.maxWidth, heightPx - dockPx, density.density)
        val videoHeight = with(density) { area.height.toDp() }
        val pageContent: @Composable (ControlPage, Dp?) -> Unit = { page, inputHeight ->
            when (page) {
                ControlPage.PICTURE -> PicturePage(session)
                ControlPage.DISPLAY -> {
                    SwitchRow("性能叠加", showPerformance) {
                        showPerformance = it
                        prefs.showPerformance = it
                    }
                    val fit = when {
                        fill -> "填充窗口"
                        viewport != Viewport() -> "自定义缩放"
                        else -> "适应窗口"
                    }
                    ChoiceRow("画面比例", fit, listOf("适应窗口", "填充窗口"), { it }) {
                        fill = it == "填充窗口"
                        viewport = Viewport()
                    }
                    TextButton({ fill = false; controls.zoom() }, Modifier.padding(horizontal = 6.dp)) {
                        Text("缩放平移")
                    }
                    OrientationRow(orientation) { orientation = it; prefs.orientation = it }
                }
                ControlPage.INPUT -> InputPage(session, controls, inputMode, inputHeight,
                    gameEnabled = gameEnabled,
                    onGameEnabled = {
                        canvas?.cancelInput()
                        gameEnabled = it
                        prefs.showGameKeys = it
                        if (it && !docked) controls.close()
                        canvas?.requestFocus()
                    },
                    onMapping = {
                        canvas?.cancelInput()
                        controls.mapping(true)
                        canvas?.requestFocus()
                    },
                    onEdit = { canvas?.cancelInput(); controls.editMapping() },
                    onMode = { preferred = it; prefs.mode = it },
                    onKeyboard = {
                        if (session.textAllowed) {
                            if (docked) canvas?.showKeyboard() else {
                                keyboardRequested = true
                                controls.close()
                            }
                        }
                    }
                )
                ControlPage.SOUND -> SoundPage(session, controls)
            }
        }
        session.renderer?.let { renderer ->
            key(renderer) {
                val aspect = session.video.aspect
                val ratio = area.width.toFloat() / area.height.coerceAtLeast(1)
                val scale = if (fill && ratio > 0) Viewport(max(ratio / aspect, aspect / ratio)) else viewport
                val rect = scale.bounds(area.width, area.height, aspect)
                Box(Modifier.fillMaxWidth().height(videoHeight).clipToBounds()) {
                    // The renderer and the canvas use the same bounds, including negative crop offsets.
                    Box(Modifier.layout { measurable, constraints ->
                        val child = measurable.measure(Constraints.fixed(rect.width, rect.height))
                        layout(constraints.maxWidth, constraints.maxHeight) { child.place(rect.left, rect.top) }
                    }) {
                        AndroidView(factory = { renderer }, modifier = Modifier.fillMaxSize(),
                            onRelease = { if (session.renderer !== it) it.close() })
                    }
                    if (controls.canvasEnabled(session.controlling)) {
                        AndroidView(
                            factory = { context ->
                                GameOverlay(context, session).also { overlay ->
                                    val view = overlay.canvas
                                    canvas = view
                                    view.post {
                                        if (view.isAttachedToWindow && canvas === view &&
                                            controls.canvasEnabled(session.controlling)) {
                                            view.requestFocus()
                                            if (keyboardRequested) {
                                                keyboardRequested = false
                                                view.showKeyboard()
                                            }
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { if (canvas === it.canvas) canvas = null },
                            update = { it.update(rect, inputMode, area,
                                if (gameEnabled && !typing) layoutKeys else emptyList()) }
                        )
                    }
                    if (session.showing && showPerformance && !editing) PerformanceOverlay(session)
                    if (adjusting) Box(Modifier.fillMaxSize().pointerInput(aspect) {
                        detectTransformGestures { center, pan, scale, _ ->
                            viewport = viewport.transform(size.width, size.height, aspect, center.x, center.y, pan.x, pan.y, scale)
                        }
                    })
                }
            }
        }
        if (!session.showing) {
            Column(Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(session.peer.name, color = Color.White, style = MaterialTheme.typography.titleLarge)
                Text(session.status, color = Color(0xffb4c7e9))
                CircularProgressIndicator()
                if (session.canRevoke) TextButton(session::watchOnly) { Text("退出控制", color = Color.White) }
                TextButton(session::disconnect) { Text("取消连接", color = Color.White) }
            }
        } else if (editing) {
            key(portrait) {
                GameMappingEditor(layoutKeys, area, docked, remember { prefs.shortcuts + commonShortcuts },
                    cancel = controls::close) { saved ->
                    prefs.saveGameLayout(portrait, saved)
                    layoutKeys = saved
                    controls.close()
                    if (!gameEnabled) {
                        if (!docked) controls.show(ControlPage.INPUT)
                        controls.mapping(true)
                    }
                }
            }
        } else if (adjusting) {
            Surface(Modifier.align(Alignment.BottomCenter).padding(12.dp),
                shape = RoundedCornerShape(20.dp), color = Color(0xE51D2D48), contentColor = Color.White) {
                Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("双指缩放，滑动平移", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium)
                    TextButton(controls::close) { Text("完成缩放", color = Color.White) }
                }
            }
        } else if (docked) {
            if (dockPx > 0) {
                val pages = if (session.controlling) listOf(ControlPage.INPUT, ControlPage.PICTURE,
                    ControlPage.DISPLAY, ControlPage.SOUND) else ControlPage.available(false)
                Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(with(density) { dockPx.toDp() })) {
                    Column {
                        key(windowSize, session.video) {
                            ControlPages(session, pages, dockPage, true, { next ->
                                canvas?.cancelInput()
                                controls.mapping(false)
                                dockPage = if (!session.controlling && next == dockPage) null else next
                                canvas?.requestFocus()
                            }, pageContent)
                        }
                    }
                }
            }
        } else if (controls.panelOpen) {
            key(windowSize, session.video) { RemotePanel(session, controls, pageContent) }
        } else {
            FloatingControl(prefs) {
                canvas?.cancelInput()
                keyboardRequested = false
                val page = controls.page.takeIf { it in ControlPage.available(session.controlling) }
                controls.show(page ?: ControlPage.PICTURE)
            }
        }
    }
}

@Composable
private fun PerformanceOverlay(session: RemoteSession) {
    // A plain text background, not a Surface: keep touches available to the canvas underneath.
    Text(performanceText(session.performance, session.video.takeIf { session.hasVideoSize }, session.rttMs),
        Modifier.padding(8.dp)
            .background(Color(0xB3111927), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 5.dp),
        color = Color.White, fontSize = 11.sp, lineHeight = 15.sp)
}

@Composable
private fun OrientationRow(value: Int, onChange: (Int) -> Unit) {
    ChoiceRow("屏幕方向", value, remoteOrientations, { when (it) {
        1 -> "锁定横屏"
        2 -> "锁定竖屏"
        else -> "跟随系统"
    } }, onSelect = onChange)
}
