package com.elink.client

import org.webrtc.AudioTrack

internal data class MediaVolume(val level: Int, val maximum: Int, val muted: Boolean) {
    val silent get() = muted || level == 0
    val label get() = "$level/$maximum" + if (silent) "（已静音）" else ""
}

internal data class HostAudioStats(val state: String? = null, val frames: Long? = null, val packets: Long? = null)

internal data class InboundAudio(
    val id: String, val bytes: Long?, val packets: Long?, val energy: Double?, val duration: Double?
)

internal data class AudioReport(val message: String, val failure: String?, val details: String)

/** RTP counters describe transport, not whether a speaker is audible. */
internal class AudioState {
    var allowed = false
    var foreground = false
    var volume = 0
    var attached = false
    var stopped = false
    var output = false
    var trackError: String? = null
    var playoutError: String? = null
    var error: String? = null
    var host = HostAudioStats()
    private var previous: InboundAudio? = null
    private var unchanged = 0
    private var hasSignal: Boolean? = null
    val playing get() = allowed && foreground && volume > 0

    fun sample(value: InboundAudio?) {
        val last = previous
        previous = value.takeIf { playing && attached }
        hasSignal = null
        if (last == null || previous == null || value == null || value.id != last.id ||
            (value.bytes != null && last.bytes != null && value.bytes < last.bytes) ||
            (value.packets != null && last.packets != null && value.packets < last.packets) ||
            (value.energy != null && last.energy != null && value.energy < last.energy) ||
            (value.duration != null && last.duration != null && value.duration < last.duration)) {
            unchanged = 0
            return
        }
        // A missing field is not a zero counter. Either counter advancing rules out a stall.
        val sameBytes = value.bytes != null && value.bytes == last.bytes
        val samePackets = value.packets != null && value.packets == last.packets
        val advanced = (value.bytes != null && last.bytes != null && value.bytes > last.bytes) ||
            (value.packets != null && last.packets != null && value.packets > last.packets)
        unchanged = if (!advanced && (sameBytes || samePackets) && host.state != "waiting" && host.state != "silent") {
            unchanged + 1
        } else 0
        if (value.duration != null && last.duration != null && value.duration > last.duration &&
            value.energy != null && last.energy != null) {
            hasSignal = value.energy > last.energy
        }
    }

    val failure: String? get() = when {
        !allowed || stopped -> null
        error != null -> "${error}，继续显示画面"
        playoutError != null -> "${playoutError}，继续显示画面"
        trackError != null -> "${trackError}，继续显示画面"
        !playing -> null
        host.state == "failed" -> "电脑系统声音采集失败"
        host.state == "stalled" -> "电脑系统声音采集中断"
        attached && host.state != "waiting" && host.state != "silent" && unchanged >= 3 -> "音频收包停滞，继续显示画面"
        else -> null
    }
    val message: String get() = failure ?: when {
        !allowed -> "电脑未协商系统声音"
        stopped -> "电脑已停止共享声音"
        !foreground -> "声音暂停"
        volume == 0 -> "Elink 已静音"
        !attached -> "等待系统音轨"
        host.state == "waiting" -> "等待电脑采集声音"
        host.state == "silent" -> "电脑当前为静音信号"
        previous?.bytes == null && previous?.packets == null -> "音轨已连接，暂无收包统计"
        !output -> "等待本机音频输出"
        hasSignal == false -> "音轨已连接，近期未检测到声音信号"
        else -> "音轨已连接 · 音量 $volume%"
    }
    val details: String get() {
        if (!allowed || !attached) return ""
        val signal = when (hasSignal) { true -> "有信号"; false -> "无信号"; null -> "信号未知" }
        val source = when (host.state) {
            "active" -> "有信号"
            "silent" -> "静音"
            "waiting" -> "等待中"
            "failed" -> "失败"
            "stalled" -> "中断"
            else -> "未知"
        }
        return "电脑采集：$source · ${host.frames ?: "—"} 帧 · 发送 ${host.packets ?: "—"} 包\n" +
            "手机接收：${previous?.packets ?: "—"} 包 · ${previous?.bytes ?: "—"} 字节 · $signal\n" +
            "播放输出：${when { !playing -> "已暂停"; output -> "已启动"; else -> "未启动" }}"
    }
}

internal interface PlaybackTrack {
    fun enabled(): Boolean
    fun setEnabled(value: Boolean): Boolean
    fun setVolume(gain: Double)
}

/** The PeerConnection owns the native track. Do not dispose it on mute or replacement. */
internal data class WebRtcPlaybackTrack(private val track: AudioTrack) : PlaybackTrack {
    override fun enabled() = track.enabled()
    override fun setEnabled(value: Boolean) = track.setEnabled(value)
    override fun setVolume(gain: Double) = track.setVolume(gain)
}

internal class AudioReceiver(
    private val diagnose: (String) -> Unit = {},
    private val startPlayout: () -> Unit = {},
    private val muteSpeaker: (Boolean) -> Unit = {},
    private val status: (AudioReport) -> Unit
) {
    private var track: PlaybackTrack? = null
    private val state = AudioState()
    private var appliedVolume: Int? = null
    private var playoutStarted = false
    private var muted = true
    var generation = 0
        private set

    private fun publish() = status(AudioReport(state.message, state.failure, state.details))

    fun attach(value: PlaybackTrack) {
        if (value == track) return
        if (track != null) detach()
        track = value
        state.attached = true
        state.stopped = false
        generation++
        applyVolume()
    }

    fun update(allowed: Boolean, level: Int, foreground: Boolean): Boolean {
        val wasPlaying = state.playing
        state.allowed = allowed
        state.volume = level.coerceIn(0, 100)
        state.foreground = foreground
        if (wasPlaying != state.playing) {
            generation++
            state.sample(null)
        }
        applyVolume()
        return state.playing
    }

    private fun applyVolume() {
        track?.let { current ->
            val target = state.playing
            var failure: String? = null
            if (appliedVolume != state.volume) {
                try {
                    current.setVolume(state.volume / 100.0)
                    appliedVolume = state.volume
                } catch (e: RuntimeException) {
                    failure = "音轨音量设置失败"
                    diagnose("gain: ${e.javaClass.simpleName}")
                }
            }
            // WebRTC M125 returns whether the state CHANGED, not whether it matches the request.
            // Even if gain failed, still pause the track when leaving the foreground.
            val switchFailure = if (target) "音轨启用失败" else "音轨暂停失败"
            try {
                if (current.enabled() != target) {
                    current.setEnabled(target)
                    val actual = current.enabled()
                    if (actual != target) {
                        failure = switchFailure
                        diagnose("switch: target=$target actual=$actual")
                    }
                }
            } catch (e: RuntimeException) {
                failure = switchFailure
                diagnose("switch: target=$target ${e.javaClass.simpleName}")
            }
            state.trackError = failure
        }
        syncPlayout()
        publish()
    }

    // In M125, stopping native playout de-initializes Android AudioTrack. Enabling playout
    // again need not re-initialize it. Keep the device alive and mute only this session's PCM.
    private fun syncPlayout() {
        val mute = !state.attached || !state.playing || state.trackError != null
        try {
            if (!mute && !playoutStarted) {
                startPlayout()
                playoutStarted = true
            }
            if (mute != muted) {
                muteSpeaker(mute)
                muted = mute
            }
            state.playoutError = null
        } catch (e: RuntimeException) {
            state.playoutError = if (mute) "声音输出暂停失败" else "声音输出启用失败"
            diagnose("playout: muted=$mute ${e.javaClass.simpleName}")
        }
    }

    fun output(started: Boolean) {
        state.output = started
        if (started) state.error = null
        publish()
    }
    fun fail(reason: String) { state.error = reason; publish() }
    fun sample(value: InboundAudio?, requested: Int) {
        if (generation != requested) return // An in-flight getStats may outlive a mute or track change.
        state.sample(value)
        publish()
    }
    fun capture(value: HostAudioStats) { state.host = value; publish() }
    fun detach() {
        runCatching { track?.let { if (it.enabled()) it.setEnabled(false) } }
        track = null
        appliedVolume = null
        generation++
        state.trackError = null
        state.attached = false
        state.stopped = true
        state.host = HostAudioStats()
        state.sample(null)
        syncPlayout()
        publish()
    }
}
