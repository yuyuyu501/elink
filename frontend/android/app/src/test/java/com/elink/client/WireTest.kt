package com.elink.client

import java.io.EOFException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WireTest {
    private val fixtures = Json.parseToJsonElement(
        requireNotNull(javaClass.getResourceAsStream("/v1.json")).bufferedReader().use { it.readText() }
    ).jsonObject
    private val session = fixtures.getValue("session").jsonObject
    private fun line(name: String) = (session.getValue(name).toString() + "\n").encodeToByteArray()

    @Test fun videoExtensionIsBooleanAndCannotBeAddedToOtherCommands() {
        fun read(m: JsonObject) = Wire.read((m.toString() + "\n").byteInputStream())
        for (key in listOf("video_request", "video_capabilities", "video_ready", "video_applied", "video_restore", "video_rollback")) {
            val m = sample(key)
            assertEquals(m, read(m))
            for (bad in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull)) {
                assertThrows(RuntimeException::class.java) { read(JsonObject(m + ("mobile_video_v1" to bad))) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            read(JsonObject(sample("video_change") + ("mobile_video_v1" to JsonPrimitive(true))))
        }
    }

    @Test fun onlyLegacyRequestsCarryPairingState() {
        for (key in listOf("request", "watch")) {
            assertFalse("pinned" in sample(key))
            assertEquals(JsonPrimitive(false), sample("legacy_$key")["pinned"])
        }
    }

    @Test fun discovery() {
        for (case in fixtures.getValue("discovery").jsonArray) {
            val data = case.jsonObject.getValue("message").toString().encodeToByteArray()
            fun read() = Wire.announcement(data, "127.0.0.1")
            when (case.jsonObject.getValue("result").jsonPrimitive.content) {
                "query" -> assertNull(read())
                "legacy" -> assertNotNull(read()!!.unavailable)
                "probe" -> assertNull(read()!!.unavailable)
                "invalid" -> assertThrows(RuntimeException::class.java) { read() }
                else -> fail("Unknown fixture")
            }
        }
        assertNull(Wire.announcement(Wire.query("bbbbbbbb"), "127.0.0.1"))
    }

    @Test fun busyIsOptionalButMustBeBooleanAndBlocksBothActions() {
        val ad = sample("announcement") - "busy"
        fun read(value: JsonElement? = null): Peer {
            val fields = if (value == null) ad else ad + ("busy" to value)
            return Wire.announcement(JsonObject(fields).toString().encodeToByteArray(), "192.0.2.1")!!
        }
        for (idle in listOf(read(), read(JsonPrimitive(false)))) {
            assertNull(idle.unavailable)
            assertNull(idle.remoteError)
        }
        val busy = read(JsonPrimitive(true))
        assertEquals("设备正在使用中", busy.unavailable)
        assertEquals(busy.unavailable, busy.remoteError)
        for (bad in listOf(JsonNull, JsonPrimitive(1), JsonPrimitive("false"))) {
            assertThrows(RuntimeException::class.java) { read(bad) }
        }
    }

    @Test fun mobileFramesRejectInvalidIdentifiersAndFieldTypes() {
        for (key in listOf("request", "ready")) {
            val message = sample(key)
            fun read(fields: Map<String, JsonElement>) = Wire.read((JsonObject(fields).toString() + "\n").byteInputStream())
            assertEquals(message, read(message))
            for ((field, value) in listOf(
                "proto" to JsonPrimitive("elink-session-v2"), "kind" to JsonPrimitive(" "),
                "target" to message.getValue("id"), "id" to JsonPrimitive("bad"),
                "session" to JsonNull, "mobile_session_v1" to JsonPrimitive(1),
                "revision" to JsonPrimitive(false), "revision" to JsonPrimitive("0"),
                "control" to JsonPrimitive("false")
            )) {
                assertThrows("$key: $field", RuntimeException::class.java) { read(message + (field to value)) }
            }
            if (key == "request") {
                assertThrows(RuntimeException::class.java) { read(message + ("revision" to JsonPrimitive(1))) }
            }
        }
    }

    @Test fun mobileDoesNotDependOnProbe() {
        fun read(m: Map<String, JsonElement>) = Wire.announcement(
            JsonObject(m).toString().encodeToByteArray(), "192.0.2.1"
        )!!
        val ad = sample("announcement")
        assertNull(read(ad - "probe_only").remoteError)
        assertNotNull(read(ad - "mobile_session_v1").remoteError)
        assertNull(read(ad - "mobile_session_v1").unavailable)
        assertThrows(IllegalArgumentException::class.java) { read(ad + ("mobile_session_v1" to JsonPrimitive("true"))) }
        for (key in listOf("denied", "closed", "active", "enabled", "bye")) {
            val message = sample(key)
            assertEquals(message, Wire.read((message.toString() + "\n").byteInputStream()))
        }
    }

    @Test fun framingAndIdentifiers() {
        val stream = (line("watch") + line("ack") + line("closed")).inputStream()
        assertEquals(session["watch"], Wire.read(stream))
        Wire.checkAck(Wire.read(stream), "probe_ack", "aaaaaaaa", "bbbbbbbb", "cccccccc")
        Wire.checkAck(Wire.read(stream), "bye_ack", "aaaaaaaa", "bbbbbbbb", "cccccccc")
        for (kind in listOf("probe", "bye")) {
            val bytes = Wire.message(kind, "bbbbbbbb", "aaaaaaaa", "cccccccc")
            assertEquals(session[kind], Wire.read(bytes.inputStream()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Wire.checkAck(Wire.read(line("stale").inputStream()), "probe_ack", "aaaaaaaa", "bbbbbbbb", "cccccccc")
        }
        assertThrows(IllegalArgumentException::class.java) { Wire.read(line("invalid").inputStream()) }
        val partial = line("ack").dropLast(1).toByteArray()
        assertThrows(EOFException::class.java) { Wire.read(partial.inputStream()) }
    }

    @Test fun byteLimits() {
        val limits = fixtures.getValue("limits").jsonObject
        val data = fixtures.getValue("discovery").jsonArray[1].jsonObject.getValue("message").toString().encodeToByteArray()
        val packet = data + ByteArray(limits.getValue("datagram").jsonPrimitive.int - data.size) { 32 }
        assertNotNull(Wire.announcement(packet, "127.0.0.1"))
        assertThrows(IllegalArgumentException::class.java) { Wire.announcement(packet + 32.toByte(), "127.0.0.1") }
        val body = session.getValue("ack").toString().encodeToByteArray()
        val full = body + ByteArray(limits.getValue("line").jsonPrimitive.int - body.size) { 32 }
        assertEquals(session["ack"], Wire.read((full + 10.toByte()).inputStream()))
        assertThrows(IllegalArgumentException::class.java) { Wire.read((full + 32.toByte()).inputStream()) }
    }
}
