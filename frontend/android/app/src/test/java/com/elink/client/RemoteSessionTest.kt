package com.elink.client

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal val mobileCases = Json.parseToJsonElement(
    requireNotNull(Wire::class.java.getResourceAsStream("/v1.json")).bufferedReader().use { it.readText() }
).jsonObject.getValue("mobile").jsonObject

internal fun sample(key: String) = mobileCases.getValue(key).jsonObject

class RemoteSessionTest {
    private val peer = Wire.announcement(sample("announcement").toString().encodeToByteArray(), "192.0.2.1")!!
    private fun session(control: Boolean = true) = Negotiation("bbbbbbbb", peer, control)
    private fun Negotiation.message(key: String) = JsonObject(sample(key) + ("session" to JsonPrimitive(id)))

    private fun extended(): Negotiation = session().apply {
        localVideo = videoTestDevice()
        maximum = AvcLevel.L52
        assertEquals(message("video_request"), Wire.read(request().inputStream()))
        capabilities(sample("video_capabilities"))
        val first = video!!.initial(DisplaySettings() to VideoPreference()).first()
        assertEquals(message("video_select"), Wire.read(selectVideo(first).inputStream()))
        accept(sample("video_ready")); firstFrame(); mode(true)
    }

    @Test fun liveUpdateOnlyCommitsMatchingPictureSelectionAndCapture() {
        val n = extended()
        val old = n.plan!!
        val next = n.video!!.resolve(VideoPreference(encoder = "libx264", capture = "dxgi"),
            DisplaySettings(540, 24, 2000), old.choice)!!
        val desired = next.quality.resolve()
        assertEquals(n.message("video_change"), Wire.read(n.pictureChange(1, desired, next).inputStream()))
        val reply = sample("video_applied")
        assertFalse(n.matchingReply(reply, 2))
        assertTrue(n.matchingReply(reply, 1))
        assertNull(n.applied(JsonObject(reply + ("selection" to old.choice.json())), desired, next))
        assertEquals(n.plan, old)
        assertEquals(desired, n.applied(reply, desired, next))
        assertEquals(next, n.plan)
        assertEquals("dxgi", n.captureActual)
    }

    @Test fun preflightKeepsOldMediaButRevocationSurvivesRollback() {
        val n = extended()
        val old = n.plan!!
        val next = n.video!!.resolve(VideoPreference("av1"), DisplaySettings(), null)!!
        assertThrows(IllegalStateException::class.java) { n.pictureChange(1, Picture(), next) }
        assertEquals(n.message("av1_select"), Wire.read(n.selectVideo(next).inputStream()))
        assertTrue(n.active && n.control)
        n.mode(false); n.stopMedia()
        assertFalse(n.ready || n.active || n.text || n.touch || n.control)
        assertEquals(n.message("video_stopped"), Wire.read(n.frame("stopped").inputStream()))
        assertThrows(IllegalArgumentException::class.java) { n.accept(sample("video_ready")) }
        assertThrows(IllegalArgumentException::class.java) { n.accept(JsonObject(sample("av1_ready") + ("mobile_avc_level" to JsonPrimitive(31)))) }
        n.accept(sample("av1_ready"))
        assertNull(n.negotiatedLevel)
        n.stopMedia()
        assertEquals(n.message("video_restore"), Wire.read(n.selectVideo(old, true).inputStream()))
        n.accept(sample("restored_ready")); n.firstFrame(); n.mode(true)
        assertFalse(n.control || n.touch || n.text)
        assertEquals(old, n.plan)
        assertThrows(IllegalArgumentException::class.java) { n.firstFrame() }
    }

    @Test fun hevcFixturesUsePlatformReceiverWithoutAvcLevel() {
        val n = extended()
        val plan = n.video!!.resolve(VideoPreference("hevc", decoder = "hardware"), DisplaySettings(), null)!!
        assertEquals(n.message("hevc_select"), Wire.read(n.selectVideo(plan).inputStream()))
        n.stopMedia(); n.accept(sample("hevc_ready"))
        assertNull(n.negotiatedLevel)
        assertFalse(n.control)
        assertFalse(n.active)
        n.firstFrame()
        assertTrue(n.active)
        assertFalse(n.control)
    }

    @Test fun unifiedSoftwarePreferenceSignalsAndConfirmsTheResolvedFactory() {
        val n = extended()
        val pref = VideoPreference("av1", decoder = "software")
        val plan = n.video!!.resolve(pref, DisplaySettings(), null)!!
        val request = Wire.read(n.selectVideo(plan).inputStream())
        assertEquals(JsonPrimitive("av1_mediacodec"), request.getValue("preference").jsonObject["decoder"])
        assertEquals(plan.choice.json(), request["selection"])
        n.stopMedia()
        assertThrows(IllegalArgumentException::class.java) { n.accept(sample("av1_ready")) }
        n.accept(JsonObject(sample("av1_ready") + ("selection" to plan.choice.json())))
        n.firstFrame()
        assertEquals(pref, n.plan!!.preference)
    }

    @Test fun extensionNeedsBothPeersAndDoesNotRemoveLegacyHighAvc() {
        val n = session()
        assertThrows(IllegalArgumentException::class.java) { n.capabilities(sample("video_capabilities")) }
        n.maximum = AvcLevel.L52
        n.localVideo = videoTestDevice()
        n.capabilities(sample("high_capabilities"))
        assertNull(n.video)
        assertEquals(n.message("high_select"), Wire.read(n.select().inputStream()))
        n.accept(sample("high_ready"))
        assertEquals(AvcLevel.L52, n.negotiatedLevel)
    }

    @Test fun hostAudioUsesOnlyKnownStatesAndOptionalNonNegativeCounters() {
        assertEquals(HostAudioStats(), hostAudioStats(null))
        assertEquals(HostAudioStats("waiting"), hostAudioStats(buildJsonObject { put("state", "waiting") }))
        for (state in listOf("active", "silent", "failed", "stalled")) {
            assertEquals(HostAudioStats(state, 0, 4294967296L), hostAudioStats(buildJsonObject {
                put("state", state); put("frames", 0); put("packets", 4294967296L)
            }))
        }
        assertEquals(HostAudioStats(), hostAudioStats(buildJsonObject {
            put("state", "unknown"); put("frames", -1); put("packets", "7")
        }))
        assertEquals(HostAudioStats("active", 300), hostAudioStats(buildJsonObject {
            put("state", "active"); put("frames", 300); put("packets", JsonNull)
        }))
    }

    @Test fun requestsAndRepliesMustReferToTheSelectedComputer() {
        for (control in listOf(false, true)) {
            val n = session(control)
            val request = Wire.read(n.request().inputStream())
            assertEquals(JsonPrimitive(peer.id), request["target"])
            val reply = n.message("capabilities")
            n.checkPeer(reply)
            for (field in listOf("id", "target")) {
                val wrong = JsonObject(reply + (field to JsonPrimitive("dddddddd")))
                assertThrows(IllegalArgumentException::class.java) { n.checkPeer(wrong) }
            }
            assertFalse(n.ready || n.active || n.control)
        }
    }

    @Test fun busySelfAndMalformedTargetsCannotStartRequests() {
        for (target in listOf(peer.copy(busy = true), peer.copy(id = "bbbbbbbb"), peer.copy(id = "bad"))) {
            val n = Negotiation("bbbbbbbb", target, true)
            assertThrows(IllegalStateException::class.java) { n.request() }
            assertFalse(n.ready || n.active || n.control)
        }
    }

    @Test fun retiredNetworkCannotSendWatchOrControlRequests() {
        for (control in listOf(false, true)) {
            val route = DiscoveryRoute(1, true)
            val n = Negotiation("bbbbbbbb", peer.copy(route = route), control)
            route.invalidate()
            assertThrows(RouteChanged::class.java) { n.request() }
            assertFalse(n.ready || n.active || n.control)
        }
    }

    @Test fun freshSessionMatchesSharedRequestAndSelection() {
        val n = session()
        assertNotEquals(n.id, session().id)
        assertEquals(n.message("request"), Wire.read(n.request().inputStream()))
        n.capabilities(sample("capabilities"))
        assertEquals(n.message("select"), Wire.read(n.select().inputStream()))
        n.checkPeer(n.message("ready"))
        assertThrows(IllegalArgumentException::class.java) { n.checkPeer(sample("wrong_session")) }
        assertThrows(IllegalArgumentException::class.java) { n.checkPeer(session().message("closed")) }
        assertThrows(IllegalArgumentException::class.java) { n.accept(sample("stale")) }
        assertThrows(IllegalArgumentException::class.java) { n.firstFrame() }
        assertFalse(n.control)
    }

    @Test fun whileWaitingOnlyTheHostMayGrantAccessAndCancellationNeedsNoSelection() {
        for (control in listOf(false, true)) {
            val n = session(control)
            val request = Wire.read(n.request().inputStream())
            assertFalse("remember" in request || "pinned" in request)
            assertThrows(IllegalArgumentException::class.java) { n.mode(true) }
            assertThrows(IllegalStateException::class.java) { n.select() }
            val bye = Wire.read(n.frame("bye").inputStream())
            assertEquals(JsonPrimitive("bye"), bye["kind"])
            assertEquals(request["session"], bye["session"])
            assertEquals(JsonPrimitive(0), bye["revision"])
            assertFalse(n.ready || n.active || n.control || n.text || n.touch)
        }
    }

    @Test fun refusalTimeoutAndBusyHaveDistinctMessages() {
        assertEquals("电脑未允许共享桌面", shareFailure("被控端未允许共享桌面"))
        assertEquals("电脑共享确认超时", shareFailure("被控端 Elink 确认超时"))
        assertEquals("设备正在使用中", shareFailure("设备正在使用中"))
        assertEquals("电脑会话超时", shareFailure("桌面会话启动超时"))
    }

    @Test fun initialAndRepeatSessionsNegotiateOnceWithoutAnApprovalMessage() {
        repeat(2) {
            val n = session()
            val request = Wire.read(n.request().inputStream())
            assertFalse("pinned" in request)
            n.capabilities(sample("capabilities"))
            assertEquals(n.message("select"), Wire.read(n.select().inputStream()))
            assertThrows(IllegalArgumentException::class.java) { n.capabilities(sample("capabilities")) }
            assertEquals(1, n.revision)
            assertFalse(n.active || n.control)
        }
    }

    @Test fun actualFrameThenHostModeRequiredForInput() {
        val n = session()
        n.capabilities(sample("capabilities"))
        n.select()
        n.accept(sample("ready"))
        assertThrows(IllegalArgumentException::class.java) { n.mode(true) }
        assertFalse(n.control)
        n.firstFrame()
        assertEquals(n.message("active"), Wire.read(n.frame("active").inputStream()))
        assertFalse(n.control)
        n.mode(true)
        assertTrue(n.control && n.text)
        n.mode(false)
        n.mode(true)
        assertFalse(n.control || n.text)
        assertThrows(IllegalArgumentException::class.java) { n.firstFrame() }
        assertThrows(IllegalStateException::class.java) { n.select() }
    }

    @Test fun watchingDowngradeAndMissingGrantsNeverEnableInput() {
        for (case in listOf("watch", "downgrade", "missing", "invalid")) {
            val n = session(case != "watch")
            if (case == "watch") assertEquals(n.message("watch"), Wire.read(n.request().inputStream()))
            if (case == "downgrade") n.mode(sample(case).getValue("control").jsonPrimitive.boolean)
            n.capabilities(sample("capabilities"))
            n.select()
            val ready = sample("ready")
            n.accept(when (case) {
                "missing" -> JsonObject(ready - "control")
                "invalid" -> JsonObject(ready + ("control" to JsonPrimitive("true")))
                else -> ready
            })
            n.firstFrame()
            n.mode(true)
            assertFalse(n.control || n.text || n.touch)
        }
    }

    @Test fun retriesUseFreshRevisionAndOnlyAdvertisedEncoders() {
        val n = session()
        n.capabilities(sample("capabilities"))
        n.select()
        val retry = Wire.read(n.select().inputStream())
        assertEquals(JsonPrimitive(2), retry["revision"])
        assertEquals(JsonPrimitive("libx264"), retry.getValue("selection").jsonObject["encoder"])
        assertThrows(IllegalArgumentException::class.java) { n.accept(sample("ready")) }
        assertThrows(IllegalStateException::class.java) { n.select() }
        assertFalse(n.active)
    }

    @Test fun invalidPictureOrDecoderAndUnsupportedPeerFailClosed() {
        val n = session()
        n.capabilities(sample("capabilities"))
        n.select()
        val ready = sample("ready")
        val picture = ready.getValue("picture").jsonObject
        for ((key, bad) in mapOf("width" to 721, "fps" to 0, "bitrate_kbps" to 50001)) {
            val invalid = JsonObject(picture + (key to JsonPrimitive(bad)))
            assertThrows(IllegalArgumentException::class.java) { n.accept(JsonObject(ready + ("picture" to invalid))) }
        }
        assertThrows(IllegalArgumentException::class.java) { n.accept(JsonObject(ready - "selection")) }
        assertThrows(IllegalStateException::class.java) { Negotiation("bbbbbbbb", peer.copy(mobile = false), true).request() }
        assertFalse(n.ready)
    }

    @Test fun highLevelRequiresBothSidesAndAnExactReadyEcho() {
        val n = session().apply { maximum = AvcLevel.L52 }
        assertEquals(n.message("high_request"), Wire.read(n.request().inputStream()))
        n.capabilities(sample("high_capabilities"))
        assertEquals(n.message("high_select"), Wire.read(n.select().inputStream()))
        assertThrows(IllegalArgumentException::class.java) { n.accept(sample("ready")) }
        n.accept(sample("high_ready")); n.firstFrame()
        assertTrue(n.audio && n.adjustable)
        val target = DisplaySettings(2160, 60, 50000).resolve()
        assertEquals(n.message("high_change"), Wire.read(n.pictureChange(1, target).inputStream()))
        val receipt = sample("high_applied")
        assertTrue(n.matchingReply(receipt, 1))
        assertFalse(n.matchingReply(receipt, 2))
        assertFalse(n.matchingReply(JsonObject(receipt + ("revision" to JsonPrimitive(0))), 1))
        assertEquals(target, n.applied(receipt, target))
        assertNull(n.applied(receipt, Picture()))
        assertNull(n.applied(JsonObject(receipt + ("message" to JsonPrimitive("failed"))), target))
        assertThrows(IllegalArgumentException::class.java) {
            Picture.read(sample("over_limit").getValue("picture").jsonObject, n.level)
        }
    }

    @Test fun legacyHostAndExhaustedEncodersFallBackToLegacy() {
        val n = session().apply { maximum = AvcLevel.L52 }
        n.capabilities(sample("capabilities"))
        assertEquals(n.message("select"), Wire.read(n.select().inputStream()))
        n.accept(sample("extended_ready")); n.firstFrame()
        assertThrows(IllegalStateException::class.java) { n.pictureChange(1, Picture(fps = 60)) }
        val retry = session().apply { maximum = AvcLevel.L42 }
        retry.capabilities(sample("high_capabilities"))
        assertEquals(AvcLevel.L42, retry.level)
        retry.select(); retry.select()
        val fallback = Wire.read(retry.select().inputStream())
        assertEquals(JsonPrimitive(3), fallback["revision"])
        assertFalse("mobile_avc_level" in fallback)
        retry.select()
        assertThrows(IllegalStateException::class.java) { retry.select() }
        for (levels in listOf("[]", "[31,31]", "[31,99]", "[31,\"52\"]", "[52]")) {
            val bad = JsonObject(sample("capabilities") + ("mobile_avc_levels" to Json.parseToJsonElement(levels)))
            assertThrows(IllegalArgumentException::class.java) { session().capabilities(bad) }
        }
    }

    @Test fun videoPayloadMustIncludeBothTheNegotiatedProfileAndPacketization() {
        val sdp = "m=video 9 UDP/TLS/RTP/SAVPF 100 101\r\n" +
            "a=rtpmap:100 H264/90000\r\na=fmtp:100 packetization-mode=1;profile-level-id=42e034\r\n" +
            "a=rtpmap:101 VP8/90000\r\na=fmtp:101 packetization-mode=1;profile-level-id=42e01f\r\n"
        assertEquals("100", avcPayload(sdp, AvcLevel.L52))
        assertNull(avcPayload(sdp, AvcLevel.LEGACY))
        assertNull(avcPayload(sdp.replace("video 9", "video 0"), AvcLevel.L52))
        assertNull(avcPayload(sdp.replace("mode=1", "mode=0"), AvcLevel.L52))
        assertNull(avcPayload(sdp + "a=inactive\r\n", AvcLevel.L52))
    }

    @Test fun touchRequiresExplicitCapabilityAndIsLostOnRevocation() {
        for (flag in listOf(null, JsonPrimitive(false), JsonPrimitive("true"), JsonPrimitive(true))) {
            val n = session()
            n.capabilities(sample("capabilities")); n.select()
            val fields = (sample("ready") - "mobile_touch_v1").toMutableMap()
            if (flag != null) fields["mobile_touch_v1"] = flag
            n.accept(JsonObject(fields)); n.firstFrame(); n.mode(true)
            assertEquals(flag == JsonPrimitive(true), n.touch)
            n.mode(false); n.mode(true)
            assertFalse(n.touch || n.control)
        }
    }

    @Test fun onlyCurrentVideoFeedbackCanSupplyTheOptionalRtt() {
        val video = buildJsonObject { put("revision", 2); put("applied_seq", 7) }
        assertEquals(7L, hostVideoSequence(video, 2, 6, 7))
        assertNull(hostVideoSequence(video, 3, 6, 7))
        assertNull(hostVideoSequence(video, 2, 8, 9))
        assertNull(hostVideoSequence(video, 2, 5, 6))
        assertNull(hostRtt(video))
        assertNull(hostRtt(buildJsonObject { put("rtt_ms", "10") }))
        assertNull(hostRtt(buildJsonObject { put("rtt_ms", -1) }))
        assertEquals(15, hostRtt(buildJsonObject { put("rtt_ms", 15.3) }))
    }
}
