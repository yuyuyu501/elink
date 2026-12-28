package com.elink.client

import org.junit.Assert.*
import org.junit.Test

class NoticeOverlayTest {
    @Test fun systemMuteIsIndependentOfAppMuteAndRealAudioErrors() {
        val notices = NoticeQueue()
        val zero = MediaVolume(0, 150, false)
        val muted = MediaVolume(7, 15, true)
        val audible = MediaVolume(7, 15, false)
        assertTrue(zero.silent && muted.silent)
        assertEquals("7/15", audible.label)
        notices.reportMediaVolume(null, true)
        notices.reportMediaVolume(zero, false)
        assertNull(notices.current)
        notices.reportMediaVolume(zero, true)
        assertEquals(NoticeSource.MEDIA_VOLUME, notices.current?.first)
        notices.report(NoticeSource.AUDIO, "声音输出中断")
        assertEquals(NoticeSource.AUDIO, notices.current?.first)
        notices.reportMediaVolume(audible, true)
        assertEquals(NoticeSource.AUDIO, notices.current?.first)
        notices.reportMediaVolume(muted, true)
        notices.dismiss()
        assertEquals(NoticeSource.MEDIA_VOLUME, notices.current?.first)
        notices.dismiss()
        notices.reportMediaVolume(muted, false)
        notices.reportMediaVolume(null, true)
        repeat(3) { notices.reportMediaVolume(muted, true) }
        assertNull(notices.current)
        notices.reportMediaVolume(audible, true)
        notices.reportMediaVolume(zero, true)
        assertEquals(NoticeSource.MEDIA_VOLUME, notices.current?.first)
        notices.report(NoticeSource.MEDIA_VOLUME, null)
        assertNull(notices.current)
    }

    @Test fun duplicateEventsStayDismissedUntilRecovery() {
        val notices = NoticeQueue()
        repeat(3) { notices.report(NoticeSource.AUDIO, "播放失败") }
        notices.report(NoticeSource.UPDATE, "检查失败")
        assertEquals(NoticeSource.AUDIO, notices.current?.first)
        notices.dismiss()
        notices.report(NoticeSource.AUDIO, "播放失败")
        assertEquals(NoticeSource.UPDATE, notices.current?.first)
        notices.report(NoticeSource.UPDATE, null)
        assertNull(notices.current)
        notices.report(NoticeSource.AUDIO, null)
        notices.report(NoticeSource.AUDIO, "播放失败")
        assertEquals(NoticeSource.AUDIO, notices.current?.first)
    }

    @Test fun sessionErrorsCanBeClearedWithoutLosingTheExitReason() {
        val notices = NoticeQueue()
        notices.report(NoticeSource.TOUCH, "触控中断")
        notices.report(NoticeSource.CONNECTION, "电脑已离线")
        notices.report(NoticeSource.TOUCH, null)
        assertEquals("电脑已离线", notices.current?.second)
        notices.dismiss(); notices.dismiss()
        assertNull(notices.current)
    }
}
