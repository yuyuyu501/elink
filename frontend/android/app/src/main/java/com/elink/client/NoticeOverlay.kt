package com.elink.client

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

internal enum class NoticeSource { DISCOVERY, VERIFY, CONNECTION, UPDATE, TOUCH, QUALITY, AUDIO, MEDIA_VOLUME }

/** Closing a notice acknowledges the current occurrence, not every future error from this source. */
internal class NoticeQueue {
    private val active = mutableMapOf<NoticeSource, String>()
    private val pending = mutableStateListOf<Pair<NoticeSource, String>>()
    private var showMediaMute by mutableStateOf(false)
    val current get() = pending.firstOrNull { it.first != NoticeSource.MEDIA_VOLUME }
        ?: pending.firstOrNull()?.takeIf { showMediaMute }

    fun reportMediaVolume(volume: MediaVolume?, playing: Boolean) {
        // Focus loss hides the notice without resetting a dismissal for the same mute interval.
        showMediaMute = playing && volume?.silent == true
        if (volume?.silent == false) report(NoticeSource.MEDIA_VOLUME, null)
        else if (showMediaMute) report(NoticeSource.MEDIA_VOLUME, "手机媒体音量已静音，请按音量＋调高")
    }

    fun report(source: NoticeSource, message: String?) {
        val text = message?.takeIf { it.isNotBlank() }
        if (active[source] == text) return
        pending.removeAll { it.first == source }
        if (text == null) active.remove(source) else {
            active[source] = text
            pending.add(source to text)
        }
    }

    fun dismiss() { current?.let { pending.remove(it) } }
}

@Composable
internal fun BoxScope.NoticeOverlay(queue: NoticeQueue) {
    val notice = queue.current ?: return
    key(notice) {
        // Surface blocks touches only inside the card. The video and controls retain their bounds.
        Surface(Modifier.align(Alignment.TopCenter).zIndex(10f).safeDrawingPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 540.dp).fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
            shape = RoundedCornerShape(14.dp), shadowElevation = 6.dp,
            color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(notice.second, Modifier.weight(1f).heightIn(max = 120.dp)
                    .verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 12.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
                IconButton(queue::dismiss) { Icon(Icons.Default.Close, "关闭提示") }
            }
        }
    }
}
