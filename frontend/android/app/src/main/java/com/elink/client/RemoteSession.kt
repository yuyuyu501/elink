package com.elink.client

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.*
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

internal fun hostAudioStats(audio: JsonObject?): HostAudioStats {
    fun count(name: String) = (audio?.get(name) as? JsonPrimitive)?.takeUnless { it.isString }
        ?.longOrNull?.takeIf { it >= 0 }
    val state = (audio?.get("state") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it in setOf("waiting", "active", "silent", "failed", "stalled") }
    return HostAudioStats(state, count("frames"), count("packets"))
}

internal fun hostVideoSequence(video: JsonObject, revision: Int, confirmed: Long, requested: Long): Long? {
    if (video["revision"] != JsonPrimitive(revision)) return null
    return (video["applied_seq"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        ?.takeIf { it in confirmed..requested }
}

internal fun hostRtt(args: JsonObject): Int? = (args["rtt_ms"] as? JsonPrimitive)?.takeUnless { it.isString }
    ?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 && it <= Int.MAX_VALUE }?.toInt()

internal fun shareFailure(reason: String): String = when {
    "使用中" in reason -> "设备正在使用中"
    "确认超时" in reason -> "电脑共享确认超时"
    "未允许" in reason -> "电脑未允许共享桌面"
    "超时" in reason -> "电脑会话超时"
    else -> "电脑拒绝或未能启动共享"
}

internal class Negotiation(val local: String, val peer: Peer, val requested: Boolean) {
    val id = Wire.newId()
    val requestError: String? get() = when {
        !Wire.validId(local) || !Wire.validId(peer.id) || peer.id == local -> "目标设备不匹配"
        else -> peer.remoteError
    }
    var revision = 0
        private set
    private var candidates = emptyList<String>()
    private var candidateIndex = 0
    var permitted = requested
        private set
    var text = false
        private set
    var control = false
        private set
    var ready = false
        private set
    var active = false
        private set
    var initial = Picture()
    var maximum = AvcLevel.LEGACY
    var level = AvcLevel.LEGACY
        private set
    var actual = Picture()
        private set
    var touch = false
        private set
    var audio = false
        private set
    var adjustable = false
        private set
    var localVideo: LocalVideo? = null
    var video: MobileVideo? = null
        private set
    var plan: VideoPlan? = null
        private set
    var captureActual = ""
        private set
    val negotiatedLevel get() = if (video == null) level else plan?.choice?.level

    fun pictureChange(seq: Long, picture: Picture, next: VideoPlan? = null): ByteArray {
        check(active && adjustable && seq in 1L..(1L shl 53) && negotiatedLevel?.allows(picture) != false)
        return frame("mobile_picture") {
            put("seq", seq); put("picture", picture.json())
            if (next != null) {
                val current = checkNotNull(plan)
                check(!next.needsReceiver(current) && next.choice in checkNotNull(video).choices(next.preference, next.quality))
                if (next.choice.encoder != current.choice.encoder) put("selection", next.choice.json())
                if (next.preference.capture != current.preference.capture) {
                    check(next.preference.capture in checkNotNull(video).captures)
                    put("capture_backend", next.preference.capture)
                }
            }
        }
    }

    fun frame(kind: String, fields: JsonObjectBuilder.() -> Unit = {}): ByteArray {
        val data = buildJsonObject {
            put("proto", "elink-session-v1"); put("kind", kind)
            put("id", local); put("target", peer.id); put("session", id); put("revision", revision)
            fields()
        }.toString().encodeToByteArray()
        require(data.size <= Wire.LINE)
        return data + 10.toByte()
    }
    fun request(): ByteArray {
        peer.route?.checkActive()
        check(requestError == null)
        require(AvcLevel.LEGACY.allows(initial))
        return frame("request") {
            if (localVideo != null) put("mobile_video_v1", true)
            if (maximum != AvcLevel.LEGACY) put("mobile_avc_max", maximum.code)
            put("mobile_session_v1", true); put("mobile_audio_v1", true)
            put("control", requested); put("picture", initial.json())
            put("mobile_picture_v1", true); put("mobile_touch_v1", requested)
            put("transport", "webrtc"); put("codec_selection", true)
        }
    }
    fun checkPeer(m: JsonObject) {
        require(m["id"] == JsonPrimitive(peer.id) && m["target"] == JsonPrimitive(local) &&
            m["session"] == JsonPrimitive(id))
    }
    fun capabilities(m: JsonObject) {
        require(revision == 0 && candidates.isEmpty() && video == null)
        var levels = listOf(AvcLevel.LEGACY)
        m["mobile_avc_levels"]?.let { field ->
            val list = field.jsonArray
            require(list.size in 1..AvcLevel.entries.size)
            val allowed = list.map { item ->
                requireNotNull(AvcLevel.entries.singleOrNull { item == JsonPrimitive(it.code) })
            }
            require(allowed.distinct().size == allowed.size && AvcLevel.LEGACY in allowed)
            levels = allowed.filter { it <= maximum }
            level = levels.max()
        }
        if ("mobile_video_v1" in m) require(m["mobile_video_v1"] in listOf(JsonPrimitive(true), JsonPrimitive(false)))
        if (m["mobile_video_v1"] == JsonPrimitive(true)) {
            video = MobileVideo.read(m, requireNotNull(localVideo), levels)
            return
        }
        require("mobile_formats" !in m)
        localVideo?.let { local ->
            level = levels.filter { local.supports("h264", "auto", initial, it) }.maxOrNull()
                ?: error("本机不能接收旧版电脑的 H.264 画面")
        }
        val encoders = m.getValue("capabilities").jsonObject.getValue("encoders").jsonObject
        candidates = listOf("h264_nvenc", "h264_qsv", "h264_amf", "libx264").filter {
            val spec = encoders[it] as? JsonObject
            spec?.get("codec") == JsonPrimitive("h264") && spec["state"] == JsonPrimitive("available")
        }
        check(candidates.isNotEmpty()) { "电脑没有可用的 H.264 编码器" }
    }
    private fun selection() = plan?.choice?.json() ?: buildJsonObject {
        put("encoder", candidates[candidateIndex - 1]); put("codec", "h264"); put("decoder", "h264_mediacodec")
    }
    fun select(): ByteArray {
        // Retry each advertised encoder once at 3.1 only if no extended candidate passed preflight.
        if (!active && level != AvcLevel.LEGACY && candidateIndex == candidates.size) {
            level = AvcLevel.LEGACY
            candidateIndex = 0
        }
        check(!active && candidateIndex < candidates.size) { "没有可启动的 H.264 编解码组合" }
        revision++
        candidateIndex++
        ready = false
        return frame("select") {
            if (level != AvcLevel.LEGACY) put("mobile_avc_level", level.code)
            put("transport", "webrtc"); put("picture", initial.json()); put("selection", selection())
            putJsonObject("preference") { put("codec", "h264"); put("encoder", "auto"); put("decoder", "h264_mediacodec") }
            putJsonObject("capabilities") {
                putJsonObject("decoders") {
                    putJsonObject("h264_mediacodec") { put("codec", "h264"); put("state", "available") }
                }
            }
        }
    }
    fun selectVideo(next: VideoPlan, restore: Boolean = false): ByteArray {
        val options = checkNotNull(video)
        require(next.choice in options.choices(next.preference, next.quality))
        require(if (options.captures.isEmpty()) next.preference.capture == "auto" else next.preference.capture in options.captures)
        revision++
        plan = next
        initial = next.quality.resolve()
        if (restore) return frame("restore")
        return frame("select") {
            next.choice.level?.takeUnless { it == AvcLevel.LEGACY }?.let { put("mobile_avc_level", it.code) }
            if (options.captures.isNotEmpty()) put("capture_backend", next.preference.capture)
            put("transport", "webrtc"); put("picture", initial.json()); put("selection", selection())
            putJsonObject("preference") {
                put("codec", next.preference.codec); put("encoder", next.preference.encoder)
                put("decoder", if (next.preference.decoder == "auto") "auto" else next.choice.decoder)
            }
            putJsonObject("capabilities") {
                putJsonObject("decoders") {
                    putJsonObject(next.choice.decoder) { put("codec", next.choice.codec); put("state", "available") }
                }
            }
        }
    }
    fun retain(current: VideoPlan) {
        check(active)
        plan = current
        initial = current.quality.resolve()
    }
    fun stopMedia() {
        ready = false; active = false; control = false; text = false; touch = false
        audio = false; adjustable = false
    }
    private fun verifyVideo(m: JsonObject, next: VideoPlan, p: Picture, starting: Boolean): Pair<String, String>? {
        val choice = next.choice
        require(m["selection"] == choice.json())
        val options = checkNotNull(video)
        require(options.local.supports(choice.codec, choice.path, p, choice.level))
        return if (options.captures.isNotEmpty()) captureStatus(m, next.preference.capture, starting) else null
    }
    fun accept(m: JsonObject) {
        require(!ready && revision > 0 && m["revision"] == JsonPrimitive(revision))
        require(m["mobile_session_v1"] == JsonPrimitive(true) && m["transport"] == JsonPrimitive("webrtc"))
        require(m["selection"] == selection())
        require((m["mobile_video_v1"] ?: JsonPrimitive(false)) == JsonPrimitive(video != null))
        if (video != null) require(m["mobile_picture_v1"] == JsonPrimitive(true))
        val avc = negotiatedLevel
        if (avc == null) require("mobile_avc_level" !in m)
        else require((m["mobile_avc_level"] ?: JsonPrimitive(31)) == JsonPrimitive(avc.code))
        actual = Picture.read(m.getValue("picture").jsonObject, avc)
        plan?.let { requested ->
            verifyVideo(m, requested, actual, true)?.let { (policy, used) ->
                captureActual = used
                plan = requested.copy(preference = requested.preference.copy(capture = policy))
            }
        }
        require(actual.width <= initial.width && actual.height <= initial.height && actual.fps <= initial.fps && actual.rate <= initial.rate)
        audio = m["mobile_audio_v1"] == JsonPrimitive(true)
        adjustable = m["mobile_picture_v1"] == JsonPrimitive(true)
        touch = permitted && m["control"] == JsonPrimitive(true) && m["mobile_touch_v1"] == JsonPrimitive(true)
        permitted = permitted && m["control"] == JsonPrimitive(true)
        text = permitted && m["text_input"] == JsonPrimitive(true)
        ready = true
    }
    fun matchingReply(m: JsonObject, seq: Long) = active && adjustable &&
        m["revision"] == JsonPrimitive(revision) && m["seq"] == JsonPrimitive(seq)

    fun applied(m: JsonObject, target: Picture, next: VideoPlan? = null): Picture? = runCatching {
        require(m["message"] == JsonPrimitive(""))
        val p = Picture.read(m.getValue("picture").jsonObject, negotiatedLevel)
        require(p.width <= target.width && p.height <= target.height && p.fps == target.fps && p.rate == target.rate)
        if (video != null) {
            val desired = checkNotNull(next)
            verifyVideo(m, desired, p, false)?.let { captureActual = it.second }
            plan = desired
        }
        actual = p
        p
    }.getOrNull()

    fun firstFrame() {
        require(ready && !active)
        active = true
    }
    fun mode(enabled: Boolean) {
        if (enabled) require(active) else permitted = false
        control = active && permitted && enabled
        if (!permitted) { text = false; touch = false }
    }
}

internal class RemoteSession(
    private val context: Context, local: String, val peer: Peer, control: Boolean,
    private val notices: NoticeQueue,
    private val ended: (String) -> Unit
) {
    private val socket = Socket()
    private val wire = Negotiation(local, peer, control)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val outgoing = Channel<ByteArray>(32)
    private var rtc: RtcReceiver? = null
    private var timeout: Job? = null
    private var closed = false
    private var stopping = false
    private var offered = false
    private var channels = false
    private var foreground = false
    private var connected = false
    var status by mutableStateOf("正在连接电脑…")
        private set
    var renderer by mutableStateOf<VideoOutput?>(null)
        private set
    var video by mutableStateOf(VideoGeometry(1280, 720, 0))
        private set
    var hasVideoSize by mutableStateOf(false)
        private set
    var showing by mutableStateOf(false)
        private set
    var controlling by mutableStateOf(false)
        private set
    val prefs = AppSettings(context)
    var volume by mutableIntStateOf(prefs.volume)
        private set
    var sound by mutableStateOf("等待声音协商")
        private set
    var audioDetails by mutableStateOf("")
        private set
    var mediaVolume by mutableStateOf<MediaVolume?>(null)
        private set
    var runtimeInfo by mutableStateOf("")
        private set
    var performance by mutableStateOf<PerformanceStats?>(null)
        private set
    var rttMs by mutableStateOf<Int?>(null)
        private set
    private var hostSampleAt = 0L
    private fun clearHostStats() {
        runtimeInfo = ""
        rttMs = null
    }
    private fun clearPerformance() {
        performance = null
        clearHostStats()
        rtc?.resetVideoSamples()
    }
    var touchAvailable by mutableStateOf(false)
        private set
    private var touchInterrupted = false
    fun showTouchStatus(preferred: InputMode) {
        // A temporary loss of focus is not a recovery of the touch device.
        if (!controlling) return
        val warning = when {
            preferred != InputMode.TABLET_TOUCH || touchAvailable -> null
            touchInterrupted -> "平板触控中断，已切回屏幕触控"
            else -> "电脑未提供平板触控，当前使用屏幕触控"
        }
        notices.report(NoticeSource.TOUCH, warning)
    }
    val canAdjust get() = wire.adjustable
    val canPlay get() = wire.audio
    var quality by mutableStateOf(DisplaySettings())
        private set
    var actual by mutableStateOf(Picture())
        private set
    var qualityStatus by mutableStateOf("")
        private set
    var applying by mutableStateOf(false)
        private set
    private var pendingQuality = DisplaySettings()
    private var changeSeq = 0L
    private var changeTimeout: Job? = null
    var options by mutableStateOf<MobileVideo?>(null)
        private set
    var confirmed by mutableStateOf<VideoPlan?>(null)
        private set
    var captureActual by mutableStateOf("")
        private set
    var displayMode by mutableStateOf(prefs.displayMode)
        private set
    var displayActual by mutableStateOf("")
        private set
    var switchingDisplay by mutableStateOf(false)
        private set
    private var pending: VideoPlan? = null
    private var prior: VideoPlan? = null
    private var restoring = false
    private var awaitingFailure = false
    private var confirmedSeq = 0L
    private var candidates = ArrayDeque<VideoPlan>()
    private var profiles = emptyList<DecoderProfile>()
    private var savingQuality = false
    val canRevoke get() = wire.permitted && (controlling || applying && prior != null)
    val qualityLimit get() = when (val level = if (confirmed == null) wire.level else confirmed?.choice?.level) {
        null -> "${videoFormats[confirmed?.choice?.codec]} · 按手机解码能力筛选档位"
        AvcLevel.LEGACY -> "兼容模式 · 最高 720p / 30 fps / 4 Mbps"
        else -> "H.264 ${level.code / 10}.${level.code % 10} · 仅显示当前编解码组合支持的档位"
    }
    fun supports(value: DisplaySettings): Boolean {
        val plan = confirmed ?: return canDecode(value.resolve(), wire.level, profiles)
        return options?.choices(plan.preference, value, plan.choice)?.isNotEmpty() == true
    }
    fun configure(value: DisplaySettings) {
        if (!supports(value)) return
        val current = confirmed
        val next = current?.let { options?.resolve(it.preference, value, it.choice) }
        if (current != null && next?.quality != value) return
        configure(value, next, true)
    }
    fun configure(plan: VideoPlan) = configure(plan.quality, plan, true)
    private fun configure(value: DisplaySettings, next: VideoPlan?, save: Boolean) {
        if (!canAdjust || !showing || applying || switchingDisplay || stopping || closed) return
        notices.report(NoticeSource.QUALITY, null)
        pendingQuality = value
        pending = next
        savingQuality = save
        applying = true
        val current = confirmed
        if (next != null && current != null && next.needsReceiver(current)) {
            prior = current
            candidates = ArrayDeque(checkNotNull(options).choices(next.preference, value, current.choice)
                .filter { it.codec == next.choice.codec && it.level == next.choice.level && it != next.choice }
                .map { next.copy(choice = it) })
            qualityStatus = "正在重新协商画面…"
            select(next)
            return
        }
        qualityStatus = "正在应用…"
        val seq = ++changeSeq
        send(wire.pictureChange(seq, value.resolve(), next))
        changeTimeout = scope.launch {
            delay(18000) // Allow the host's 15 s apply/rollback deadline to run first.
            if (applying && seq == changeSeq) {
                applying = false
                qualityStatus = "待核对 · 以下为上次确认值"
                notices.report(NoticeSource.QUALITY, "调整超时，请核对电脑实际画面")
            }
        }
    }
    fun switchDisplay(mode: String) {
        val output = renderer ?: return
        if (switchingDisplay || applying || !showing || stopping || mode !in displayNames) return
        switchingDisplay = true
        notices.report(NoticeSource.QUALITY, null)
        output.switch(mode)
    }
    private fun displayChanged(mode: String, used: String) {
        if (used.isEmpty()) notices.report(NoticeSource.QUALITY, "切换显示失败，已保留原画面")
        else {
            displayActual = used
            if (switchingDisplay) {
                displayMode = mode
                prefs.displayMode = mode
            }
        }
        switchingDisplay = false
    }
    fun changeVolume(level: Int) {
        volume = level.coerceIn(0,100)
        prefs.volume = volume
        updatePlayback()
    }
    private fun updatePlayback() {
        val visible = foreground && showing && !stopping
        rtc?.setPlayback(canPlay, volume, visible)
        notices.reportMediaVolume(mediaVolume, visible && canPlay && volume > 0)
    }
    fun refreshMediaVolume() {
        if (!canPlay || !foreground || !showing || stopping || closed) return
        mediaVolume = rtc?.mediaVolume()
        notices.reportMediaVolume(mediaVolume, volume > 0)
    }
    val textAllowed get() = wire.text && controlling
    val input = InputChannel { label, bytes ->
        if (peer.route?.active == false) return@InputChannel false
        val receiver = rtc
        val ok = try {
            receiver?.send(label, bytes) == true
        } catch (_: IllegalStateException) {
            false
        }
        if (!ok && label == "control" && !stopping) {
            android.os.Handler(context.mainLooper).post {
                if (receiver === rtc && !stopping) finish("控制通道不可用，已释放输入")
            }
        }
        ok
    }

    fun start() {
        wire.requestError?.let { return finish(it) }
        input.onTouchFailure = {
            touchInterrupted = true
            touchAvailable = false
        }
        deadline(15000, "连接超时")
        scope.launch {
            try {
                profiles = withContext(Dispatchers.Default) { runCatching { DecoderProfile.probe() }.getOrDefault(emptyList()) }
                wire.localVideo = withContext(Dispatchers.Default) { RtcReceiver.probe(context, profiles) }
                val avc = profiles.filter { it.codec == "h264" }
                if (!supports(DisplaySettings())) {
                    quality = avc.flatMap { it.supported }.map { DisplaySettings(it.first, it.second) }
                        .filter(::supports).maxByOrNull { it.height * it.fps } ?: DisplaySettings()
                    wire.initial = quality.resolve()
                }
                wire.maximum = avc.filter { it.supported.isNotEmpty() }.maxOfOrNull { it.level } ?: AvcLevel.LEGACY
                withContext(Dispatchers.IO) {
                    check(Build.VERSION.SDK_INT >= 31) { "远控需要 Android 12 或更高版本" }
                    peer.route?.checkActive()
                    peer.route?.bind(socket)
                    socket.connect(InetSocketAddress(peer.address, peer.port), 5000)
                    socket.tcpNoDelay = true
                    socket.soTimeout = 30000
                }
                val request = wire.request()
                connected = true
                val output = socket.outputStream
                val source = socket.inputStream.buffered()
                scope.launch(Dispatchers.IO) {
                    try {
                        for (bytes in outgoing) {
                            peer.route?.checkActive()
                            output.write(bytes)
                            output.flush()
                        }
                    } catch (e: RouteChanged) {
                        withContext(Dispatchers.Main) { finish(e.message) }
                    } catch (_: Exception) {
                        withContext(Dispatchers.Main) { finish("信令发送失败") }
                    }
                }
                status = "等待对方响应…"
                deadline(30000, "连接超时，请检查电脑和网络")
                send(request)
                while (isActive) {
                    val msg = withContext(Dispatchers.IO) { Wire.read(source) }
                    peer.route?.checkActive()
                    handle(msg)
                }
            } catch (_: CancellationException) {
                // Closed by the screen or the peer.
            } catch (e: RouteChanged) {
                finish(e.message)
            } catch (_: LinkageError) {
                finish("本机无法加载 WebRTC 解码组件")
            } catch (_: SocketTimeoutException) {
                finish("连接超时，请检查电脑和网络")
            } catch (_: SecurityException) {
                finish("未获网络访问权限")
            } catch (_: java.io.IOException) {
                finish(if (stopping) "已断开连接" else "连接失败或电脑已断开")
            } catch (e: IllegalStateException) {
                finish(e.message?.takeIf { it.contains("H.264") } ?: "连接协商失败")
            } catch (_: Exception) {
                finish("连接协商失败，请检查双方版本与解码能力")
            }
        }
        scope.launch {
            var tick = 0
            while (isActive) {
                delay(50)
                if (peer.route?.active == false) {
                    finish(RouteChanged().message)
                    return@launch
                }
                input.flushMotion()
                if (++tick % 10 == 0) {
                    input.heartbeat()
                    val cutoff = SystemClock.elapsedRealtime() - STATS_MAX_AGE_MS
                    if (hostSampleAt < cutoff && runtimeInfo.isNotEmpty()) clearHostStats()
                    if (performance?.let { it.sample.atMs < cutoff } == true) performance = null
                }
                if (tick % 40 == 0 && showing && foreground) {
                    refreshMediaVolume()
                    rtc?.poll()
                }
            }
        }
    }

    private fun deadline(ms: Long, reason: String) {
        timeout?.cancel()
        timeout = scope.launch { delay(ms); finish(reason) }
    }
    private fun send(bytes: ByteArray) {
        if (!closed && outgoing.trySend(bytes).isFailure) finish("信令队列已满")
    }
    private fun select(plan: VideoPlan, restore: Boolean = false) {
        if (!showing) status = if (restore) "正在恢复此前画面…" else "正在协商 ${videoFormats[plan.choice.codec]} 画面…"
        confirmedSeq = 0L
        awaitingFailure = false
        restoring = restore
        if (!restore && prior != null) pending = plan
        send(wire.selectVideo(plan, restore))
        deadline(30000, "画面协商超时")
    }
    private fun nextCandidate() {
        if (options == null) {
            if (wire.revision > 0) closeMedia()
            status = "正在协商 H.264 画面…"
            send(wire.select())
            deadline(30000, "未收到可显示的桌面首帧")
            return
        }
        if (restoring) return finish("恢复此前画面失败")
        val previous = prior
        if (showing) {
            val current = checkNotNull(previous)
            wire.retain(current)
            if (candidates.isNotEmpty()) return select(candidates.removeFirst())
            timeout?.cancel()
            prior = null; pending = null; applying = false; qualityStatus = ""
            notices.report(NoticeSource.QUALITY, "所选组合预检失败，仍使用原画面")
        } else {
            closeMedia()
            if (previous != null) select(previous, restore = true)
            else if (candidates.isNotEmpty()) select(candidates.removeFirst())
            else finish("双方没有可正常显示的视频组合")
        }
    }
    private fun closeMedia() {
        controlling = false
        input.stop()
        showing = false; offered = false; channels = false; touchAvailable = false
        wire.stopMedia()
        rtc?.close(); rtc = null; renderer = null
        hasVideoSize = false; displayActual = ""; switchingDisplay = false
        clearPerformance(); audioDetails = ""
    }
    private fun mediaFailure(reason: String) {
        if (stopping || closed || awaitingFailure) return
        if (wire.video == null || showing || !wire.ready || restoring) {
            finish(if (restoring) "恢复此前画面失败" else reason)
            return
        }
        awaitingFailure = true
        send(wire.frame("media_failed") { put("message", "所选视频无法呈现") })
        deadline(15000, "电脑未能结束失败的媒体会话")
    }
    private fun firstFrame(revision: Int) {
        if (closed || stopping || awaitingFailure || !offered || showing || !wire.ready || revision != wire.revision) return
        wire.firstFrame()
        showing = true
        deadline(10000, "数据通道未能建立")
        send(wire.frame("active"))
        updateFocus()
        val plan = wire.plan
        val saved = prefs.savedVideo(peer.id)
        if (plan == null) {
            if (canAdjust && saved.first != quality) {
                if (supports(saved.first)) configure(saved.first, null, false)
                else qualityStatus = "当前设备组合不支持已保存的画质，本次使用兼容档"
            }
            return
        }
        quality = plan.quality; confirmed = plan; captureActual = wire.captureActual
        qualityStatus = when {
            restoring -> {
                notices.report(NoticeSource.QUALITY, "切换失败，已恢复此前画面")
                "已恢复"
            }
            prior != null && plan == pending -> {
                prefs.rememberVideo(peer.id, quality, prior, plan)
                "已应用"
            }
            prior != null || saved != (quality to plan.preference) -> "偏好暂不可用，本次使用兼容组合"
            else -> "已应用"
        }
        prior = null; pending = null; applying = false; restoring = false
        if (channels) timeout?.cancel()
        candidates.clear()
    }
    private fun prepareReceiver() {
        try {
            val revision = wire.revision
            val choice = wire.plan?.choice ?: VideoChoice("h264", "", "auto", wire.level)
            rtc = RtcReceiver(context, profiles = profiles, choice = choice, display = displayMode,
                displayChanged = ::displayChanged, stats = {
                    if (showing && foreground && revision == wire.revision) performance = it
                }, sound = { report ->
                if (!closed) {
                    sound = report.message
                    audioDetails = report.details
                    notices.report(NoticeSource.AUDIO, report.failure)
                }
            }, answer = { sdp ->
                send(wire.frame("rtc") { putJsonObject("description") { put("type", "answer"); put("sdp", sdp) } })
            }, rendered = { firstFrame(revision) }, dimensions = { w, h, rotation ->
                if (w > 0 && h > 0 && rotation in setOf(0, 90, 180, 270)) {
                    video = VideoGeometry(w, h, rotation)
                    hasVideoSize = true
                }
            }, opened = { channels = true; updateFocus() }, feedback = ::feedback,
                failure = ::mediaFailure)
            rtc!!.prepare()
            renderer = rtc!!.view
            timeout?.cancel()
            timeout = scope.launch { delay(18000); mediaFailure("未收到可显示的桌面首帧") }
        } catch (_: LinkageError) {
            mediaFailure("本机无法加载 WebRTC 解码组件")
        } catch (_: Exception) {
            mediaFailure("初始化 WebRTC 失败")
        }
    }
    private fun feedback(bytes: ByteArray) {
        val frame = ControlFrame.decode(bytes)
        if (frame["name"] != JsonPrimitive("host_stats")) {
            input.feedback(frame)
            return
        }
        val args = frame["args"] as? JsonObject ?: return
        rtc?.captureState(hostAudioStats(args["audio"] as? JsonObject))
        val video = args["video"] as? JsonObject ?: return
        val actualInfo = if (options != null) {
            if (!showing) return
            val seq = hostVideoSequence(video, wire.revision, confirmedSeq, changeSeq) ?: return
            if (!applying && pending != null && seq == changeSeq && seq > confirmedSeq) {
                qualityStatus = "电脑已处理请求，以下为上次确认值，请核对运行信息"
                confirmedSeq = seq
                pending = null
            }
            val codec = videoFormats[(video["codec"] as? JsonPrimitive)?.content] ?: "格式未确认"
            val encoder = (args["encoder"] as? JsonPrimitive)?.content?.takeIf { name ->
                options?.encoders?.values?.any { name in it } == true
            } ?: "编码器未确认"
            val backend = (video["capture_actual"] as? JsonPrimitive)?.content
            val capture = captureNames[backend] ?: if (backend == "gdi") "GDI" else "未确认"
            "电脑运行 · $codec · $encoder · 采集 $capture\n"
        } else ""
        fun value(key: String) = (video[key] as? JsonPrimitive)?.doubleOrNull?.toInt()?.toString() ?: "—"
        if (!foreground || !showing) return
        hostSampleAt = SystemClock.elapsedRealtime()
        rttMs = hostRtt(args)
        val adapted = if (video["adapted"] == JsonPrimitive(true)) "（临时降档）" else ""
        runtimeInfo = "${actualInfo}运行目标$adapted ${value("effective_fps")} fps · ${value("effective_kbps")} kbps · RTT ${rttMs ?: "—"} ms"
    }
    private fun handle(m: JsonObject) {
        val kind = m.getValue("kind").jsonPrimitive.content
        // A busy host rejects before any session exists, so its error frame
        // carries no session identifiers to check against.
        if (kind != "error") wire.checkPeer(m)
        if (kind == "error") {
            val reason = m["message"]?.jsonPrimitive?.content.orEmpty()
            finish(if (stopping) "已断开连接" else shareFailure(reason))
            return
        }
        if (awaitingFailure && (kind == "rtc" || kind == "ready" ||
            kind == "mode" && m["control"] != JsonPrimitive(false))) return
        if (stopping && kind != "bye" && kind != "bye_ack") return
        if (kind in setOf("ready", "candidate_failed", "rtc", "mode", "stop_media", "rollback") &&
            m["revision"] != JsonPrimitive(wire.revision)) return
        when (kind) {
            "ping" -> send(wire.frame("pong") { put("token", m.getValue("token")) })
            "pong" -> Unit
            "capabilities" -> {
                require(m["revision"] == JsonPrimitive(0))
                wire.capabilities(m)
                options = wire.video
                options?.let { candidates = ArrayDeque(it.initial(prefs.savedVideo(peer.id))) }
                nextCandidate()
            }
            "candidate_failed" -> {
                require(wire.revision > 0)
                if (showing && prior == null) return // A completed round cannot be failed retroactively.
                nextCandidate()
            }
            "stop_media" -> {
                require(options != null)
                if (prior == null || !showing || !applying) return
                closeMedia()
                status = "正在切换画面…"
                send(wire.frame("stopped"))
                deadline(30000, "等待电脑切换画面超时")
            }
            "rollback" -> require(restoring && !wire.ready && prior != null)
            "ready" -> {
                if (showing || wire.ready || awaitingFailure) return
                try { wire.accept(m) } catch (_: RuntimeException) {
                    if (options == null || restoring) return finish("电脑未确认约定的视频组合")
                    awaitingFailure = true
                    send(wire.frame("media_failed") { put("message", "实际视频参数不匹配") })
                    deadline(15000, "画面协商超时")
                    return
                }
                prepareReceiver()
                touchAvailable = wire.touch
                actual = wire.actual
                sound = if (canPlay) "等待系统声音" else "电脑未协商系统声音"
                updatePlayback()
                status = "等待桌面首帧…"
            }
            "rtc" -> {
                if (offered) return
                require(wire.ready)
                val desc = m.getValue("description").jsonObject
                require(desc["type"] == JsonPrimitive("offer") && desc.getValue("sdp").jsonPrimitive.isString)
                offered = true
                try { rtc!!.offer(desc.getValue("sdp").jsonPrimitive.content) }
                catch (_: RuntimeException) { mediaFailure("视频规格不匹配") }
            }
            "mobile_applied" -> {
                if (!applying || prior != null || !wire.matchingReply(m, changeSeq)) return
                changeTimeout?.cancel()
                applying = false
                val result = wire.applied(m, pendingQuality.resolve(), pending)
                if (result != null) {
                    actual = result
                    quality = pendingQuality
                    if (savingQuality) prefs.rememberVideo(peer.id, quality, confirmed, wire.plan)
                    confirmed = wire.plan
                    confirmedSeq = changeSeq
                    captureActual = wire.captureActual
                    clearHostStats()
                    qualityStatus = "已应用"
                } else {
                    qualityStatus = ""
                    val reason = if (m["message"] == JsonPrimitive("")) "调整结果与请求不符，请核对运行信息"
                        else "调整失败，保留上次画质"
                    notices.report(NoticeSource.QUALITY, reason)
                }
                pending = null
            }
            "remembered" -> Unit // Legacy acknowledgements do not change device permissions.
            "mode" -> {
                val control = m["control"]
                require(control == JsonPrimitive(false) || control == JsonPrimitive(true))
                wire.mode(control == JsonPrimitive(true)); updateFocus()
            }
            "bye" -> {
                stopping = true
                updatePlayback()
                controlling = false
                input.stop()
                send(wire.frame("bye_ack"))
                deadline(300, "电脑已结束共享")
            }
            "bye_ack" -> { require(stopping); finish("已断开连接") }
            else -> error("消息与会话阶段不匹配")
        }
    }
    fun foreground(value: Boolean) {
        if (foreground != value) clearPerformance()
        foreground = value
        updateFocus()
    }
    private fun updateFocus() {
        if (closed || stopping) return
        refreshMediaVolume()
        updatePlayback()
        controlling = foreground && showing && wire.control && channels
        if (!wire.control) notices.report(NoticeSource.TOUCH, null)
        if (controlling) input.start(wire.text) else input.stop()
        if (showing && !channels) status = "正在建立数据通道…"
        if (showing && channels) {
            if (prior == null) timeout?.cancel()
            status = if (controlling) "远程控制" else "仅观看"
        }
    }
    fun watchOnly() {
        if (!canRevoke) return
        wire.mode(false); updateFocus()
        send(wire.frame("mode") { put("control", false) })
    }
    fun disconnect() {
        if (closed || stopping) return
        stopping = true
        if (!connected) return finish("已取消连接")
        updatePlayback()
        controlling = false
        input.stop()
        send(wire.frame("bye"))
        deadline(1200, "已断开连接")
    }
    fun dispose() = finish("")
    private fun finish(reason: String) {
        if (closed) return
        val failure = !stopping && reason.isNotEmpty()
        closed = true
        stopping = true
        connected = false
        controlling = false
        showing = false
        input.stop()
        scope.cancel()
        outgoing.close()
        runCatching { socket.close() }
        rtc?.close()
        renderer = null
        notices.report(NoticeSource.TOUCH, null)
        notices.report(NoticeSource.QUALITY, null)
        notices.report(NoticeSource.AUDIO, null)
        notices.report(NoticeSource.MEDIA_VOLUME, null)
        if (failure) notices.report(NoticeSource.CONNECTION, reason)
        if (reason.isNotEmpty()) ended(if (failure) "" else reason)
    }
}
