package com.elink.client

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun videoTestDevice(): LocalVideo {
    val sizes = setOf(720 to 30, 540 to 24, 1080 to 60)
    return LocalVideo(listOf(
        DecoderProfile("chip", true, sizes, AvcLevel.L52, 22000),
        DecoderProfile("other", true, setOf(720 to 30), AvcLevel.L42, 50000),
        DecoderProfile("system", false, sizes, AvcLevel.LEGACY, 50000, "av1"),
        DecoderProfile("hevc", true, sizes, AvcLevel.LEGACY, 8000, "hevc")
    ), mapOf("h264" to setOf("auto", "hardware", "hardware:chip"),
        "av1" to setOf("auto", "software", "system"), "hevc" to setOf("hardware", "hardware:hevc")))
}

class MobileVideoTest {
    private val device = videoTestDevice()
    private val caps = sample("video_capabilities")
    private val options = MobileVideo.read(caps, device, AvcLevel.entries)

    @Test fun advertisedLevelsAndRatesMustBelongToOneUsableFactory() {
        val p = DisplaySettings(1080, 60, 30000).resolve()
        assertFalse(device.supports("h264", "auto", p, AvcLevel.L52))
        assertTrue(device.supports("h264", "hardware:chip", p.copy(rate = 20000), AvcLevel.L52))
        assertFalse(device.supports("h264", "hardware:other", Picture(), AvcLevel.L42))
        assertTrue(device.supports("av1", "system", p, null))
        assertFalse(device.supports("av1", "software", p, null))
        assertTrue(device.supports("av1", "software", Picture(), null))
        assertFalse(device.supports("av1", "system", p, AvcLevel.L52))
        assertFalse(device.supports("hevc", "auto", Picture(), null))
    }

    @Test fun hevcRequiresCheckedNativeReceiverAndAnActualLocalPath() {
        val version = BuildConfig.WEBRTC_VERSION
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")) {
            assertTrue("hevc" in nativeFormatsFor(version, abi))
            assertEquals(setOf("h264", "av1"), nativeFormatsFor("125.6422.07", abi))
        }
        assertFalse("hevc" in nativeFormatsFor(version, null))
        assertFalse("hevc" in nativeFormatsFor(version, "unknown"))
        val pref = VideoPreference("hevc", decoder = "hardware")
        assertNotNull(options.resolve(pref, DisplaySettings(), null))
        val blocked = LocalVideo(device.profiles, device.paths - "hevc")
        val noDecoder = LocalVideo(device.profiles.filterNot { it.codec == "hevc" }, device.paths)
        for (local in listOf(blocked, noDecoder)) {
            val video = MobileVideo.read(caps, local, AvcLevel.entries)
            assertNull(video.resolve(pref, DisplaySettings(), null))
            assertTrue(video.initial(DisplaySettings() to pref).none { it.choice.codec == "hevc" })
        }
    }

    @Test fun formatResetsImplementationsAndOffersJointDownshiftOnlyWhenNeeded() {
        val pref = VideoPreference("h264", "libx264", "hardware:chip", "dxgi").format("av1")
        assertEquals(VideoPreference("av1", capture = "dxgi"), pref)
        val q = DisplaySettings(1080, 60, 20000)
        val software = pref.copy(decoder = "software")
        val builtInOnly = LocalVideo(device.profiles, mapOf("av1" to setOf("software")))
        val next = MobileVideo.read(caps, builtInOnly, AvcLevel.entries).resolve(software, q, null)!!
        assertEquals(DisplaySettings(), next.quality)
        assertEquals("av1_webrtc", next.choice.decoder)
        assertEquals("av1_nvenc", next.choice.encoder)
        assertNull(next.choice.level)
        assertNull(options.resolve(pref.copy(encoder = "libx264"), q, null))
        val platform = options.resolve(software, q, null)!!
        assertEquals(q, platform.quality)
        assertEquals("system", platform.choice.path)
        assertEquals("av1_mediacodec", platform.choice.decoder)
        assertEquals(software, platform.preference)
        assertTrue(platform.needsReceiver(next))
        assertTrue(platform.copy(quality = DisplaySettings()).needsReceiver(platform))
        assertFalse(platform.copy(quality = q.copy(rate = 4000)).needsReceiver(platform))
        assertFalse(next.copy(quality = DisplaySettings(540, 24, 2000)).needsReceiver(next))
    }

    @Test fun softwareUsesOnlyOneSuitableFactoryAndNeverSubstitutesHardware() {
        val profile = DecoderProfile("sw", false, setOf(540 to 24), AvcLevel.LEGACY, 4000, "av1")
        val chip = DecoderProfile("chip", true, setOf(1080 to 60), AvcLevel.LEGACY, 50000, "av1")
        val paths = setOf("auto", "system", "software", "hardware", "hardware:chip")
        val local = LocalVideo(listOf(profile, chip), mapOf("av1" to paths))
        val video = MobileVideo.read(caps, local, AvcLevel.entries)
        val pref = VideoPreference("av1", decoder = "software")
        val low = video.resolve(pref, DisplaySettings(540, 24, 2000), null)!!
        val normal = video.resolve(pref, DisplaySettings(), low.choice)!!
        assertEquals("system", low.choice.path)
        assertEquals("software", normal.choice.path)
        assertTrue(normal.needsReceiver(low))
        assertTrue(video.choices(pref, DisplaySettings(1080, 60, 20000)).isEmpty())
        assertEquals("auto", video.resolve(VideoPreference("av1"), DisplaySettings(1080, 60, 20000), null)!!.choice.path)
    }

    @Test fun autoRetainsCurrentChoiceAndNeverRetriesAnIdenticalFailedPair() {
        val q = DisplaySettings()
        val initial = options.initial(q to VideoPreference())
        assertEquals("h264", initial.first().choice.codec)
        assertEquals(AvcLevel.L52, initial.first().choice.level)
        assertEquals(initial.size, initial.distinctBy { it.choice to it.quality.resolve() }.size)
        val preferred = options.resolve(VideoPreference("av1"), q, null)!!
        assertEquals(preferred.choice, options.choices(VideoPreference(), q, preferred.choice).first())
        val bad = options.initial(q to VideoPreference("h264", "h264_amf", "hardware:gone", "d3d11"))
        assertEquals(VideoPreference(), bad.first().preference)
    }

    @Test fun rejectDuplicateOrUnknownPoliciesMissingAutoAndFakeCapabilities() {
        fun invalid(key: String, vararg items: String) {
            val bad = JsonObject(caps + (key to JsonArray(items.map { JsonPrimitive(it) })))
            assertThrows(IllegalArgumentException::class.java) { MobileVideo.read(bad, device, AvcLevel.entries) }
        }
        invalid("mobile_formats", "h264", "h264")
        invalid("mobile_formats", "vp9")
        invalid("mobile_formats")
        invalid("capture_backends", "dxgi")
        invalid("capture_backends", "auto", "gdi")
        invalid("capture_backends", "auto", "auto")
        val bad = Json.parseToJsonElement(caps.toString().replace("available", "unavailable")).jsonObject
        assertTrue(MobileVideo.read(bad, device, AvcLevel.entries).initial(DisplaySettings() to VideoPreference()).isEmpty())
        val missing = MobileVideo.read(JsonObject(caps - "capture_backends"), device, AvcLevel.entries)
        assertTrue(missing.captures.isEmpty())
        assertEquals("auto", missing.initial(DisplaySettings() to VideoPreference(capture = "dxgi")).first().preference.capture)
    }

    @Test fun unrelatedUserChangesDoNotCommitFallbacks() {
        val stored = DisplaySettings(1080, 60, 20000) to VideoPreference("av1", "av1_nvenc", "software", "wgc")
        val current = options.resolve(VideoPreference(), DisplaySettings(), null)!!
        val capture = current.copy(preference = current.preference.copy(capture = "dxgi"))
        assertEquals(stored.first to stored.second.copy(capture = "dxgi"), mergeVideoPreferences(stored, current, capture))
        val quality = DisplaySettings(540, 24, 2000)
        assertEquals(quality to stored.second, mergeVideoPreferences(stored, current, current.copy(quality = quality)))
        val codec = current.copy(preference = current.preference.format("h264"))
        assertEquals(stored.first to VideoPreference("h264", capture = "wgc"), mergeVideoPreferences(stored, current, codec))
    }

    @Test fun captureFallbackIsOnlyAcceptedAtStartupAndCannotConfirmManualPolicy() {
        val reply = JsonObject(sample("video_ready") + ("capture_fallback" to JsonPrimitive(true)))
        assertEquals("auto" to "wgc", captureStatus(reply, "dxgi", true))
        assertThrows(IllegalArgumentException::class.java) { captureStatus(reply, "dxgi", false) }
        val wrong = JsonObject(reply + ("capture_backend" to JsonPrimitive("dxgi")))
        assertThrows(IllegalArgumentException::class.java) { captureStatus(wrong, "dxgi", true) }
    }

    @Test fun nonAvcSdpChecksDirectionClockProfileAndLevel() {
        for ((codec, name) in listOf("av1" to "AV1", "hevc" to "H265")) {
            val choice = VideoChoice(codec, "", "auto", null)
            val fmt = if (codec == "av1") "profile=0;level-idx=5" else "profile-id=1;level-id=93"
            val offer = "m=video 9 UDP/TLS/RTP/SAVPF 104\r\na=sendonly\r\na=rtpmap:104 $name/90000\r\na=fmtp:104 $fmt\r\n"
            assertEquals("104", videoPayload(offer, choice, true))
            assertEquals("104", videoPayload(offer.replace("sendonly", "recvonly"), choice, false))
            for (bad in listOf(offer + offer, offer.replace("sendonly", "recvonly"), offer.replace("90000", "8000"),
                offer.replace("video 9", "video 0"), offer.replace("rtpmap:104", "rtpmap:105"),
                offer.replace(fmt, fmt.substringBefore('=') + "=2"), offer.replaceAfterLast('=', "999"))) {
                assertNull(videoPayload(bad, choice, true))
            }
        }
    }
}
