package com.elink.client

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/** The profile and packetization mode must belong to the same active H.264 payload. */
internal fun avcPayload(sdp: String, level: AvcLevel): String? {
    val lines = sdp.lineSequence().map { it.trim().lowercase() }.dropWhile { !it.startsWith("m=video ") }
        .toList()
    val header = lines.firstOrNull()?.split(' ') ?: return null
    if (header.getOrNull(1)?.toIntOrNull() !in 1..65535) return null
    val section = lines.drop(1).takeWhile { !it.startsWith("m=") }
    if ("a=inactive" in section || lines.drop(1).any { it.startsWith("m=video ") }) return null
    return header.drop(3).firstOrNull { pt ->
        if ("a=rtpmap:$pt h264/90000" !in section) return@firstOrNull false
        val fmt = section.singleOrNull { it.startsWith("a=fmtp:$pt ") } ?: return@firstOrNull false
        val options = fmt.substringAfter(' ').split(';').map { it.trim() }
        options.singleOrNull { it.startsWith("packetization-mode=") } == "packetization-mode=1" &&
            options.singleOrNull { it.startsWith("profile-level-id=") } == "profile-level-id=${level.profileId}"
    }
}

// M125 advertised H265 through Java but crashed on the first RTP packets. The four
// M137 binaries include VideoRtpDepacketizerH265. Recheck before admitting a new AAR.
internal fun nativeFormatsFor(version: String, abi: String?): Set<String> =
    if (version == "137.7151.05" && abi in setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        setOf("h264", "hevc", "av1") else setOf("h264", "av1")

internal val nativeReceiveFormats by lazy {
    val abis = if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
    nativeFormatsFor(BuildConfig.WEBRTC_VERSION, abis.firstOrNull())
}

private fun VideoCodecInfo.mobileFormat(): String? = when (name.uppercase()) {
    "H264" -> "h264".takeIf { params["packetization-mode"] == "1" &&
        params["profile-level-id"].equals(AvcLevel.LEGACY.profileId, true) }
    "H265" -> "hevc".takeIf { (params["profile-id"] ?: "1") == "1" && (params["tier-flag"] ?: "0") == "0" }
    "AV1" -> "av1".takeIf { (params["profile"] ?: "0") == "0" && (params["tier"] ?: "0") == "0" }
    else -> null
}

internal fun videoPayload(sdp: String, choice: VideoChoice, offer: Boolean): String? {
    val lines = sdp.lineSequence().map { it.trim().lowercase() }.dropWhile { !it.startsWith("m=video ") }.toList()
    val header = lines.firstOrNull()?.split(' ') ?: return null
    if (header.size < 4 || header[1].toIntOrNull() !in 1..65535) return null
    if (lines.drop(1).any { it.startsWith("m=video ") }) return null
    val section = lines.drop(1).takeWhile { !it.startsWith("m=") }
    val direction = section.singleOrNull { it in setOf("a=inactive", "a=sendonly", "a=recvonly", "a=sendrecv") }
    if (direction != "a=sendrecv" && direction != (if (offer) "a=sendonly" else "a=recvonly")) return null
    if (choice.codec == "h264") return choice.level?.let { avcPayload(sdp, it) }
    if (header.size != 4 || header[3].toIntOrNull() !in 0..127) return null
    val pt = header[3]
    val name = when (choice.codec) { "hevc" -> "h265"; "av1" -> "av1"; else -> return null }
    if (section.singleOrNull { it.startsWith("a=rtpmap:$pt ") } != "a=rtpmap:$pt $name/90000") return null
    val fmt = section.filter { it.startsWith("a=fmtp:$pt ") }
    if (fmt.size > 1) return null
    val options = mutableMapOf<String, String>()
    for (pair in fmt.firstOrNull()?.substringAfter(' ')?.split(';').orEmpty()) {
        if ('=' !in pair || options.put(pair.substringBefore('=').trim(), pair.substringAfter('=').trim()) != null) return null
    }
    val hevc = name == "h265"
    val expected = if (hevc) mapOf("profile-id" to "1", "tier-flag" to "0", "sprop-max-don-diff" to "0")
        else mapOf("profile" to "0", "tier" to "0")
    val level = options[if (hevc) "level-id" else "level-idx"]
    if (level != null && (if (hevc) level.toIntOrNull() !in setOf(30, 60, 63, 90, 93, 120, 123, 150, 153, 156, 180, 183, 186)
        else level.toIntOrNull() !in 0..23)) return null
    return pt.takeIf { expected.all { (k, v) -> (options[k] ?: v) == v } }
}

private fun decoderFactory(path: String, shared: EglBase.Context?): VideoDecoderFactory = when (path) {
    "auto" -> DefaultVideoDecoderFactory(shared)
    "software" -> SoftwareVideoDecoderFactory()
    "system" -> PlatformSoftwareVideoDecoderFactory(shared)
    "hardware" -> HardwareVideoDecoderFactory(shared)
    else -> {
        require(path.startsWith("hardware:"))
        HardwareVideoDecoderFactory(shared) { it.name == path.substringAfter(':') }
    }
}

// Only raise the existing constrained-baseline entry for a checked AVC level.
private class MobileDecoderFactory(private val delegate: VideoDecoderFactory, private val choice: VideoChoice) :
    VideoDecoderFactory by delegate {
    override fun getSupportedCodecs(): Array<VideoCodecInfo> = delegate.supportedCodecs.filter {
        it.mobileFormat() == choice.codec
    }.map { info ->
        if (choice.level == null) info else VideoCodecInfo(info.name,
            info.params + ("profile-level-id" to choice.level.profileId), info.scalabilityModes)
    }.toTypedArray()
}

internal fun inboundAudio(stats: RTCStats): InboundAudio {
    fun count(name: String) = (stats.members[name] as? Number)?.toLong()?.takeIf { it >= 0 }
    fun total(name: String) = (stats.members[name] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
    return InboundAudio(stats.id, count("bytesReceived"), count("packetsReceived"),
        total("totalAudioEnergy"), total("totalSamplesDuration"))
}

/** All Android and native ownership changes run on the main thread, never in a WebRTC callback. */
internal class RtcReceiver(
    private val context: Context,
    private val answer: (String) -> Unit,
    private val rendered: () -> Unit,
    private val dimensions: (Int, Int, Int) -> Unit,
    private val opened: () -> Unit,
    private val feedback: (ByteArray) -> Unit,
    private val profiles: List<DecoderProfile>,
    private val choice: VideoChoice,
    private val display: String,
    private val displayChanged: (String, String) -> Unit,
    private val stats: (String) -> Unit,
    sound: (AudioReport) -> Unit,
    private val failure: (String) -> Unit
) : PeerConnection.Observer {
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var answered = false
    private var offeredPayload: String? = null
    private var localSet = false
    private var gathered = false
    private var track: VideoTrack? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private val audio = AudioReceiver(
        diagnose = { Log.w("ElinkAudio", it) },
        startPlayout = { checkNotNull(pc).setAudioPlayout(true) },
        muteSpeaker = { checkNotNull(audioDevice).setSpeakerMute(it) },
        status = sound
    )
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private var audioAllowed = false
    private var started = 0L
    private var firstMs = -1L
    private var previousAt = 0L
    private var previousDecoded = 0L
    private var renderedCount = 0L
    private var collecting = false
    private fun presentation() {
        renderedCount++
        if (firstMs < 0 && started > 0) {
            firstMs = SystemClock.elapsedRealtime() - started
            rendered()
        }
    }
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private val channels = mutableMapOf<String, DataChannel>()
    var view: VideoOutput? = null
        private set

    private fun post(action: () -> Unit) {
        main.post {
            if (!closed) try { action() } catch (_: RuntimeException) { failure("媒体处理失败") }
        }
    }

    fun prepare() {
        val app = context.applicationContext
        initialize(app)
        val shared = try {
            EglBase.create().also { egl = it }.eglBaseContext
        } catch (e: RuntimeException) {
            if (display == "gpu") throw e
            null // Byte-buffer decoding and the CPU sink do not require an EGL context.
        }
        check(choice.codec in nativeReceiveFormats)
        val decoders = MobileDecoderFactory(decoderFactory(choice.path, shared), choice)
        check(decoders.supportedCodecs.isNotEmpty()) { "本机没有可用的所选解码器" }
        // This is a one-way desktop media stream, not an Android voice call. Use media volume
        // and the system media route. Hold the ADM until close so we can mute our own output.
        val device = JavaAudioDeviceModule.builder(app)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(message: String) = post { audio.fail("声音输出初始化失败") }
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode,
                                                         message: String) = post { audio.fail("声音输出启动失败") }
                override fun onWebRtcAudioTrackError(message: String) = post { audio.fail("声音输出中断") }
            })
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() = post { audio.output(true) }
                override fun onWebRtcAudioTrackStop() = post { audio.output(false) }
            }).createAudioDeviceModule()
        audioDevice = device
        device.setSpeakerMute(true)
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(device)
            .setOptions(PeerConnectionFactory.Options().apply { disableNetworkMonitor = true })
            .setVideoDecoderFactory(decoders).createPeerConnectionFactory()
        view = VideoOutput(context, shared, ::presentation, dimensions, displayChanged, failure)
    }

    fun offer(sdp: String) {
        check(pc == null && sdp.length in 1..100000)
        offeredPayload = videoPayload(sdp, choice, true) ?: error("电脑未提供约定的视频规格")
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            audioJitterBufferFastAccelerate = true
        }
        val connection = checkNotNull(factory?.createPeerConnection(config, this))
        pc = connection
        connection.setAudioPlayout(false)
        started = SystemClock.elapsedRealtime()
        previousAt = started
        connection.setRemoteDescription(object : DescriptionObserver() {
            override fun onSetSuccess() = post {
                connection.createAnswer(object : DescriptionObserver() {
                    override fun onCreateSuccess(description: SessionDescription) = post {
                        connection.setLocalDescription(object : DescriptionObserver() {
                            override fun onSetSuccess() = post { localSet = true; sendAnswer() }
                        }, description)
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun sendAnswer() {
        if (!localSet || !gathered || answered) return
        val sdp = checkNotNull(pc?.localDescription).description
        if (sdp.length > 100000 || videoPayload(sdp, choice, false) != offeredPayload) {
            failure("本机未确认约定的视频规格")
            return
        }
        answered = true
        answer(sdp)
    }

    private open inner class DescriptionObserver : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(reason: String) = post { failure("生成 WebRTC 应答失败") }
        override fun onSetFailure(reason: String) = post { failure("应用 WebRTC 会话描述失败") }
    }

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) post { gathered = true; sendAnswer() }
    }
    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.CLOSED) {
            post { failure("WebRTC 连接已断开") }
        }
    }
    override fun onTrack(transceiver: RtpTransceiver) {
        when (val remoteTrack = transceiver.receiver.track()) {
            is VideoTrack -> post {
                check(track == null)
                track = remoteTrack
                checkNotNull(view).attach(remoteTrack, display)
            }
            is AudioTrack -> post {
                if (audioAllowed) audio.attach(WebRtcPlaybackTrack(remoteTrack))
                else runCatching { remoteTrack.setEnabled(false) }
            }
        }
    }
    fun setPlayback(allowed: Boolean, level: Int, foreground: Boolean) {
        audioAllowed = allowed
        audio.update(allowed, level, foreground)
    }
    fun mediaVolume(): MediaVolume? {
        val manager = audioManager ?: return null
        return try {
            val stream = AudioManager.STREAM_MUSIC
            val max = manager.getStreamMaxVolume(stream)
            val level = manager.getStreamVolume(stream)
            if (max > 0 && level in 0..max) MediaVolume(level, max, manager.isStreamMute(stream)) else null
        } catch (_: RuntimeException) { null }
    }
    fun captureState(value: HostAudioStats) = audio.capture(value)
    fun poll() {
        val current = pc ?: return
        if (closed || collecting) return
        collecting = true
        val generation = audio.generation
        current.getStats(RTCStatsCollectorCallback { report -> post {
            collecting = false
            val now = SystemClock.elapsedRealtime()
            val elapsed = (now - previousAt).coerceAtLeast(1)
            fun inbound(kind: String) = report.statsMap.values.firstOrNull {
                it.type == "inbound-rtp" && (it.members["kind"] == kind || it.members["mediaType"] == kind)
            }
            if (audioAllowed) audio.sample(inbound("audio")?.let(::inboundAudio), generation)
            val video = inbound("video")?.members ?: return@post
            fun number(key: String) = (video[key] as? Number)?.toDouble() ?: 0.0
            val decoded = number("framesDecoded").toLong()
            val name = video["decoderImplementation"]?.toString().orEmpty()
            val mime = report.statsMap[video["codecId"]]?.members?.get("mimeType")?.toString()?.lowercase()
            val received = when (mime) {
                "video/h264" -> "H.264"; "video/h265" -> "H.265"; "video/av1" -> "AV1"; else -> "格式未确认"
            }
            val match = profiles.firstOrNull { it.codec == choice.codec && it.name.equals(name, true) }
            val path = when {
                name.contains("goldfish", true) || name.contains("ranchu", true) -> "模拟器 $name"
                match?.hardware == true -> "硬解 $name"
                match?.software == true -> "系统软解 $name"
                decoded > 0 && (choice.path == "software" ||
                    (choice.path == "auto" && choice.codec == "av1" && name.equals("dav1d", true))) -> "WebRTC 软解 $name"
                else -> "解码路径未确认 $name"
            }
            val buffer = 1000 * number("jitterBufferDelay") / number("jitterBufferEmittedCount").coerceAtLeast(1.0)
            stats("$received · $path · 首帧 $firstMs ms\n解码 ${(decoded-previousDecoded)*1000/elapsed} / 渲染 ${renderedCount*1000/elapsed} fps · " +
                "抖动 ${(number("jitter")*1000).toInt()} ms · 缓冲均值 ${buffer.toInt()} ms · 丢包 ${number("packetsLost").toLong()}")
            previousAt = now
            previousDecoded = decoded
            renderedCount = 0
        } })
    }
    override fun onRemoveTrack(receiver: RtpReceiver) {
        if (receiver.track() is AudioTrack) post { audio.detach() }
        if (receiver.track() is VideoTrack) post { failure("电脑已停止共享画面") }
    }
    override fun onDataChannel(channel: DataChannel) {
        val label = channel.label()
        main.post {
            if (closed || label !in setOf("control", "motion") || channels.containsKey(label)) {
                channel.dispose()
                if (!closed) failure("数据通道无效")
                return@post
            }
            channels[label] = channel
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previous: Long) = Unit
                override fun onStateChange() = post { checkChannels() }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (!buffer.binary || buffer.data.remaining() !in 8..4194312) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    post { feedback(bytes) }
                }
            })
            checkChannels()
        }
    }
    private fun checkChannels() {
        if (channels.values.any { it.state() in listOf(DataChannel.State.CLOSED, DataChannel.State.CLOSING) }) {
            failure("数据通道已断开")
        } else if (channels.size == 2 && channels.values.all { it.state() == DataChannel.State.OPEN }) opened()
    }
    fun send(label: String, bytes: ByteBuffer): Boolean {
        val channel = channels[label] ?: return false
        if (closed || channel.state() != DataChannel.State.OPEN) return false
        if (channel.bufferedAmount() > (if (label == "motion") 16384 else 262144)) return false
        return channel.send(DataChannel.Buffer(bytes, true))
    }
    fun close() {
        if (closed) return
        closed = true
        view?.close()
        track = null
        audio.detach()
        channels.values.forEach { it.unregisterObserver(); it.dispose() }
        channels.clear()
        pc?.dispose()
        factory?.dispose()
        audioDevice?.release()
        audioDevice = null
        egl?.release()
        view = null
    }
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onRenegotiationNeeded() = Unit

    companion object {
        private var initialized = false
        @Synchronized private fun initialize(app: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
        fun probe(context: Context, profiles: List<DecoderProfile>): LocalVideo {
            initialize(context.applicationContext)
            val paths = videoFormats.keys.associateWith { linkedSetOf<String>() }
            // Probe both software factories; they are one user preference, not identical receivers.
            val candidates = listOf("auto", "hardware", "system", "software") +
                profiles.filter { it.hardware }.map { "hardware:${it.name}" }.distinct()
            for (path in candidates) {
                // EGL is only needed when creating the actual decoder, not for codec enumeration.
                val formats = runCatching { decoderFactory(path, null).supportedCodecs.mapNotNull { it.mobileFormat() } }
                    .getOrDefault(emptyList())
                for (format in formats) if (format in nativeReceiveFormats) paths.getValue(format).add(path)
            }
            return LocalVideo(profiles, paths)
        }
    }
}
