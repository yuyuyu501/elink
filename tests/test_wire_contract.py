import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from frontend.desktop import wire

ROOT = Path(__file__).resolve().parents[1]
CASES = json.loads((ROOT / "protocol/fixtures/v1.json").read_text(encoding="utf-8"))


class WireTests(unittest.TestCase):
    def test_unknown_field_does_not_override_standard_fields(self):
        message = dict(CASES["discovery"][0]["message"], pair_tls=True)
        self.assertTrue(wire.valid_discovery(message))
        self.assertFalse(wire.valid_discovery(dict(message, busy="false")))

    def test_busy_is_optional_but_must_be_boolean(self):
        ad = CASES["mobile"]["announcement"].copy()
        ad.pop("busy")
        self.assertTrue(wire.valid_discovery(ad))
        for value in (True, False):
            msg = wire.decode_discovery(wire.discovery_bytes(dict(ad, busy=value)))
            self.assertIs(msg["busy"], value)
        for value in (None, 1, "false"):
            self.assertFalse(wire.valid_discovery(dict(ad, busy=value)))

    def test_mobile_frame_identifiers_and_field_types(self):
        for key in ("request", "ready"):
            message = CASES["mobile"][key]
            invalid = [
                ("proto", "elink-session-v2"),
                ("kind", " "),
                ("target", message["id"]),
                ("id", "bad"),
                ("session", None),
                ("mobile_session_v1", 1),
                ("revision", False),
                ("revision", "0"),
                ("control", "false"),
            ]
            if key == "request":
                invalid.append(("revision", 1))
            for field, value in invalid:
                with self.subTest(key=key, field=field, value=value), self.assertRaises(ValueError):
                    data = json.dumps({**message, field: value}).encode() + b"\n"
                    list(wire.session_messages(bytearray(), data))

    def test_discovery(self):
        for case in CASES["discovery"]:
            payload = wire.discovery_bytes(case["message"])
            with self.subTest(case=case):
                if case["result"] == "invalid":
                    with self.assertRaises(ValueError):
                        wire.decode_discovery(payload)
                    continue
                msg = wire.decode_discovery(payload)
                self.assertEqual(msg, case["message"])
                self.assertEqual(msg.get("probe_only", False), case["result"] == "probe")

    def test_mobile_messages(self):
        cases = CASES["mobile"]
        for key in ("request", "watch"):
            self.assertNotIn("pinned", cases[key])
            self.assertIs(cases["legacy_" + key]["pinned"], False)
        self.assertTrue(wire.valid_discovery(cases["announcement"]))
        self.assertFalse(wire.valid_discovery(dict(cases["announcement"], mobile_session_v1=1)))
        for message in cases.values():
            if isinstance(message, dict) and message.get("proto") == wire.SESSION_PROTOCOL:
                self.assertEqual(
                    list(wire.session_messages(bytearray(), wire.encode_session(**message))),
                    [message],
                )
        self.assertNotEqual(cases["wrong_session"]["session"], cases["request"]["session"])
        self.assertLess(cases["stale"]["revision"], cases["select"]["revision"])

    def test_mobile_video_envelope_is_optional_typed_and_codec_specific(self):
        from frontend.desktop.connection import mobile_picture_settings

        for key in (
            "video_request",
            "video_capabilities",
            "video_ready",
            "av1_ready",
            "hevc_ready",
            "video_change",
        ):
            for bad in (1, None, "true"):
                with self.assertRaises(ValueError):
                    list(
                        wire.session_messages(
                            bytearray(),
                            wire.encode_session(**dict(CASES["mobile"][key], mobile_video_v1=bad)),
                        )
                    )
        for codec in ("hevc", "av1"):
            high = CASES["mobile"]["over_limit"]["picture"]
            self.assertEqual(mobile_picture_settings(high, 0, codec=codec), high)
            for level in (False, 31, 52):
                with self.assertRaises(ValueError):
                    mobile_picture_settings(high, level, codec=codec)
            for bad in (
                dict(width=3842),
                dict(height=2162),
                dict(fps=30.0),
                dict(bitrate_kbps=50001),
            ):
                with self.assertRaises(ValueError):
                    mobile_picture_settings(dict(high, **bad), 0, codec=codec)

    def test_mobile_envelope_uses_shared_units_and_combined_limits(self):
        from frontend.desktop.connection import mobile_picture_settings

        cases = CASES["mobile"]
        high = cases["high_change"]["picture"]
        self.assertEqual(mobile_picture_settings(high, 52), cases["high_applied"]["picture"])
        for level, picture in (
            (31, high),
            (51, high),
            (52, cases["over_limit"]["picture"]),
            (52, dict(high, bitrate_kbps=50001)),
            (52, dict(high, fps=True)),
            (52, dict(high, width=3839)),
            (52, dict(high, height="2160")),
            (40, dict(cases["picture_change"]["picture"], bitrate_kbps=21000)),
            (53, high),
            (True, high),
        ):
            with self.subTest(level=level, picture=picture), self.assertRaises(ValueError):
                mobile_picture_settings(picture, level)
        self.assertEqual(mobile_picture_settings(cases["picture_change"]["picture"])["fps"], 24)
        self.assertEqual(
            mobile_picture_settings(dict(high, width=1920, height=1080, fps=120), 51)["fps"], 120
        )

    def test_stream(self):
        msgs = CASES["session"]
        valid = [m for key, m in msgs.items() if key != "invalid"]
        data = b"".join(json.dumps(m, ensure_ascii=False).encode() + b"\n" for m in valid)
        split = data.index("中".encode()) + 1
        buf = bytearray()
        received = list(wire.session_messages(buf, data[:split]))
        received.extend(wire.session_messages(buf, data[split:]))
        self.assertEqual(received, valid)
        self.assertFalse(buf)
        self.assertNotEqual(msgs["stale"]["session"], msgs["probe"]["session"])
        for raw in (json.dumps(msgs["invalid"]).encode(), b"{}", b"\xff"):
            with self.assertRaises(ValueError):
                list(wire.session_messages(bytearray(), raw + b"\n"))

    def test_limits_are_bytes_per_message(self):
        limits = CASES["limits"]
        raw = wire.discovery_bytes(CASES["discovery"][0]["message"]).ljust(limits["datagram"])
        wire.decode_discovery(raw)
        with self.assertRaises(ValueError):
            wire.decode_discovery(raw + b" ")
        line = (
            json.dumps(CASES["session"]["ack"], ensure_ascii=False).encode().ljust(limits["line"])
        )
        self.assertEqual(len(list(wire.session_messages(bytearray(), (line + b"\n") * 2))), 2)
        for end in (b" ", b" \n"):
            with self.assertRaises(ValueError):
                list(wire.session_messages(bytearray(), line + end))


if __name__ == "__main__":
    unittest.main()
