import json
import os
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from frontend.desktop import paths, settings, startup
from frontend.desktop.service import ViewerSettings, _host_config


class StartupTests(unittest.TestCase):
    def setUp(self):
        self.reg = MagicMock(KEY_QUERY_VALUE=1, KEY_SET_VALUE=2, REG_SZ=1)
        self.enterContext(patch.object(startup, "_winreg", return_value=self.reg))
        self.value = None

        def query(key, name):
            self.assertEqual(name, "Elink")
            if self.value is None:
                raise FileNotFoundError
            return self.value, self.reg.REG_SZ

        def write(key, name, reserved, kind, value):
            self.assertEqual((name, kind), ("Elink", self.reg.REG_SZ))
            self.value = value

        def delete(key, name):
            self.assertEqual(name, "Elink")
            self.value = None

        self.reg.QueryValueEx.side_effect = query
        self.reg.SetValueEx.side_effect = write
        self.reg.DeleteValue.side_effect = delete

    def test_enable_disable_and_repeated_disable_are_verified_separately(self):
        for enabled in (True, False, False):
            result = startup.set_enabled(enabled)
            self.assertTrue(result.success)
            self.assertIs(result.enabled, enabled)
            self.assertEqual(self.value, startup.startup_command() if enabled else None)
            self.assertIs(startup.is_enabled(), enabled)
        self.reg.SetValueEx.assert_called_once()
        self.reg.DeleteValue.assert_called_once()
        for op in (self.reg.OpenKey, self.reg.CreateKeyEx):
            for call in op.call_args_list:
                self.assertEqual(call.args[:2], (self.reg.HKEY_CURRENT_USER, startup.RUN_KEY))

    def test_disabling_with_no_run_key_does_not_create_it(self):
        self.reg.OpenKey.side_effect = FileNotFoundError
        result = startup.set_enabled(False)
        self.reg.CreateKeyEx.assert_not_called()
        self.assertTrue(result.success)
        self.assertIs(result.enabled, False)

    def test_other_installation_is_never_overwritten_or_removed(self):
        self.value = r'"D:\Other\Elink.exe" --ui'
        for enabled in (True, False):
            result = startup.set_enabled(enabled)
            self.assertFalse(result.success)
            self.assertIs(result.enabled, False)
            self.assertIn("其他", result.error)
        self.reg.SetValueEx.assert_not_called()
        self.reg.DeleteValue.assert_not_called()

    def test_denied_and_ignored_changes_return_the_actual_state(self):
        self.value = startup.startup_command().swapcase()
        self.reg.DeleteValue.side_effect = PermissionError
        denied = startup.set_enabled(False)
        self.assertFalse(denied.success)
        self.assertIs(denied.enabled, True)
        self.assertIn("权限", denied.error)
        self.reg.DeleteValue.side_effect = None
        ignored = startup.set_enabled(False)
        self.assertFalse(ignored.success)
        self.assertIs(ignored.enabled, True)
        self.assertNotIn("权限", ignored.error)
        self.value = None
        self.reg.SetValueEx.side_effect = OSError
        failed = startup.set_enabled(True)
        self.assertFalse(failed.success)
        self.assertIs(failed.enabled, False)

    def test_failed_read_never_means_disabled_or_permits_a_blind_write(self):
        self.reg.QueryValueEx.side_effect = PermissionError
        self.assertIsNone(startup.is_enabled())
        for enabled in (True, False):
            result = startup.set_enabled(enabled)
            self.assertFalse(result.success)
            self.assertIsNone(result.enabled)
        self.reg.SetValueEx.assert_not_called()
        self.reg.DeleteValue.assert_not_called()
        self.reg.QueryValueEx.side_effect = [(startup.startup_command(), 1), OSError()]
        result = startup.set_enabled(False)
        self.reg.DeleteValue.assert_called_once()
        self.assertFalse(result.success)
        self.assertIsNone(result.enabled)
        self.assertIn("读取", result.error)


class ShareAllowlistTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(settings, "data_dir", return_value=self.root))
        self.path = self.root / "config" / "share_allowlist.json"

    def test_preferences_and_clear_do_not_replace_the_persistent_device_id(self):
        self.enterContext(patch.dict(os.environ, ELINK_DATA_DIR=str(self.root)))
        self.assertTrue(settings.remember_share("b" * 32, "view"))
        device = paths.device_id_file(self.root)
        self.assertEqual(device, self.path.with_name("device_id.txt"))
        device.write_bytes(b"a" * 16)
        previous = self.path.read_bytes()
        self.assertTrue(settings.save(*settings.load(), settings.UiSettings(device_name="Test")))
        self.assertEqual(self.path.read_bytes(), previous)
        self.assertEqual(device.read_bytes(), b"a" * 16)
        self.assertTrue(settings.clear_share_allowlist())
        self.assertFalse(self.path.exists())
        self.assertEqual(device.read_bytes(), b"a" * 16)
        self.assertEqual(settings.load_ui().device_name, "Test")

    def test_persist_permissions_by_full_id_and_clear_only_this_file(self):
        self.assertEqual(settings.load_share_allowlist(), {})
        self.assertFalse(self.path.exists())
        self.assertTrue(settings.remember_share("a" * 32, "control"))
        self.assertTrue(settings.remember_share("a" * 16, "view"))
        expected = {"a" * 32: "control", "a" * 16: "view"}
        self.assertEqual(json.loads(self.path.read_text(encoding="utf-8")), expected)
        self.assertEqual(settings.load_share_allowlist(), expected)
        for name in ("permissions", "desktop.json"):
            self.path.with_name(name).write_bytes(b"untouched")
        with patch.object(settings, "data_dir", return_value=self.root / "another-user"):
            self.assertEqual(settings.load_share_allowlist(), {})
        self.assertTrue(settings.clear_share_allowlist())
        self.assertTrue(settings.clear_share_allowlist())
        self.assertFalse(self.path.exists())
        for name in ("permissions", "desktop.json"):
            self.assertEqual(self.path.with_name(name).read_bytes(), b"untouched")

    def test_corrupt_records_and_invalid_modes_never_grant_access(self):
        self.path.parent.mkdir()
        for data in (b"[1]", b"{", b"\xff", b'{"bad":"control","aaaaaaaa":true,"bbbbbbbb":[]}'):
            self.path.write_bytes(data)
            self.assertEqual(settings.load_share_allowlist(), {})
        for visitor, mode in (("*", "view"), ("a" * 65, "control"), ("aaaaaaaa", "all")):
            self.assertFalse(settings.remember_share(visitor, mode))
        self.assertTrue(settings.remember_share("bbbbbbbb", "view"))
        self.assertEqual(settings.load_share_allowlist(), {"bbbbbbbb": "view"})

    def test_io_failures_do_not_overwrite_or_clear_prior_entries(self):
        self.assertTrue(settings.remember_share("aaaaaaaa", "view"))
        with patch.object(Path, "read_text", side_effect=PermissionError):
            self.assertEqual(settings.load_share_allowlist(), {})
            self.assertFalse(settings.remember_share("bbbbbbbb", "control"))
        with patch.object(settings, "QSaveFile") as save:
            save.return_value.write.side_effect = len
            save.return_value.commit.return_value = False
            self.assertFalse(settings.remember_share("aaaaaaaa", "control"))
            save.return_value.commit.assert_called_once()
        with patch.object(Path, "unlink", side_effect=PermissionError):
            self.assertFalse(settings.clear_share_allowlist())
        self.assertEqual(settings.load_share_allowlist(), {"aaaaaaaa": "view"})


class LegacyAccessSettingsTests(unittest.TestCase):
    def test_obsolete_access_switch_is_ignored_and_not_saved(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "desktop.json"
            self.enterContext(patch.object(settings, "settings_file", return_value=path))
            for value in (True, False, "true", 1):
                with self.subTest(value=value):
                    old = {"ui": {"free_control": value, "device_name": "工作电脑"}}
                    path.write_text(json.dumps(old), encoding="utf-8")
                    ui = settings.load_ui()
                    self.assertFalse(hasattr(ui, "free_control"))
                    self.assertTrue(settings.save(*settings.load(), ui))
                    saved = json.loads(path.read_text(encoding="utf-8"))["ui"]
                    self.assertNotIn("free_control", saved)
                    self.assertEqual(saved["device_name"], "工作电脑")


class DeviceNameSettingsTests(unittest.TestCase):
    def test_custom_name_round_trips_with_whitespace_trimmed(self):
        with (
            TemporaryDirectory() as folder,
            patch.object(
                settings, "settings_file", return_value=Path(folder) / "config" / "desktop.json"
            ),
        ):
            host, viewer = settings.load()
            self.assertTrue(
                settings.save(host, viewer, settings.UiSettings(device_name="  工作电脑  "))
            )
            self.assertEqual(settings.load_ui().device_name, "工作电脑")

    def test_old_and_invalid_values_use_default_name(self):
        for values in (
            {},
            {"device_name": None},
            {"device_name": 9},
            {"device_name": "  "},
            {"device_name": "x" * 81},
        ):
            with (
                self.subTest(values=values),
                patch.object(settings, "_read", return_value={"ui": values}),
            ):
                self.assertEqual(settings.load_ui().device_name, "")
        self.assertEqual(settings.normalize_device_name("x" * 80), "x" * 80)


class DevicePictureSettingsTests(unittest.TestCase):
    def test_mobile_format_switch_keeps_the_original_share_region_and_skips_avc_limits(self):
        region = (1920, 0, 1280, 720)
        host = settings.HostSettings(
            mobile_video_revision=3,
            mobile_session=True,
            mobile_capture_region=region,
            codec="av1",
            encoder="libsvtav1",
            transport="webrtc",
        )
        with patch(
            "frontend.desktop.service._display_region",
            side_effect=AssertionError("display index reused"),
        ):
            config, _ = _host_config(host)
        self.assertEqual(config.capture.region, region)
        self.assertTrue(config.encode.mobile_video)
        self.assertIsNone(config.encode.baseline_level)
        self.assertEqual(config.encode.mobile_avc_level, 0)

    def test_session_fields_are_not_restored_or_persisted(self):
        with (
            TemporaryDirectory() as folder,
            patch.object(
                settings, "settings_file", return_value=Path(folder) / "desktop.json"
            ) as path,
        ):
            transient = {
                "session_token": "temporary",
                "motion_port": 12345,
                "mobile_video_revision": 5,
            }
            path.return_value.write_text(json.dumps({"host": transient, "viewer": transient}))
            host, viewer = settings.load()
            self.assertEqual(host.mobile_video_revision, 0)
            host.mobile_video_revision = 7
            for item in (host, viewer):
                self.assertEqual((item.session_token, item.motion_port), ("", 0))
                item.session_token, item.motion_port = "current", 23456
            self.assertTrue(settings.save(host, viewer))
            saved = json.loads(path.return_value.read_text(encoding="utf-8"))
            for role in ("host", "viewer"):
                self.assertTrue(transient.keys().isdisjoint(saved[role]))
            self.assertEqual(viewer.session_token, "current")

    def test_invalid_codec_does_not_partially_save_picture(self):
        viewer = ViewerSettings()
        original = settings.saved_picture(viewer)
        settings.remember_device_preferences(viewer, "a", original, {"codec": "h264"})
        with self.assertRaises(ValueError):
            settings.remember_device_preferences(
                viewer, "a", {**original, "fps": 90}, {"codec": "bad"}
            )
        self.assertEqual(viewer.picture_preferences, {"a": original})
        self.assertEqual(viewer.codec_preferences, {"a": {"codec": "h264"}})

    def test_malformed_gamepad_backend_falls_back(self):
        with patch.object(settings, "_read", return_value={"host": {"gamepad_backend": []}}):
            self.assertEqual(settings.load()[0].gamepad_backend, "vigem")

    def test_service_imports_keep_the_same_settings_types(self):
        from frontend.desktop.service import HostSettings

        self.assertIs(settings.HostSettings, HostSettings)
        self.assertIs(settings.ViewerSettings, ViewerSettings)

    def test_codec_modes_round_trip_independently_and_legacy_defaults_to_auto(self):
        preferences = {
            "device-a": {"codec": "h264", "encoder_device": "cpu", "decoder_device": "gpu"},
            "device-b": {"codec": "hevc", "encoder": "libx265", "decoder": "hevc"},
        }
        with (
            TemporaryDirectory() as folder,
            patch.object(
                settings, "settings_file", return_value=Path(folder) / "config" / "desktop.json"
            ),
        ):
            host, viewer = settings.load()
            picture = {"width": 1280, "height": 720, "fps": 60, "bitrate_kbps": 8000}
            for peer, preference in preferences.items():
                settings.remember_device_preferences(viewer, peer, picture, preference)
            self.assertTrue(settings.save(host, viewer))
            _, saved = settings.load()
            self.assertEqual(saved.codec_preferences, preferences)
            self.assertEqual(saved.picture_preferences["device-b"], picture)

    def test_device_capture_isolation_and_legacy_hevc_preferences(self):
        with (
            TemporaryDirectory() as folder,
            patch.object(settings, "settings_file", return_value=Path(folder) / "desktop.json"),
        ):
            host, viewer = settings.load()
            host.capture_backend = "d3d11"
            viewer.capture_preferences = {"a": "wgc", "b": "dxgi", "c": "gdi", "": "auto", "d": []}
            viewer.decoder = "hevc_pyav"
            viewer.codec_preferences = {"a": {"codec": "hevc", "decoder": "hevc_pyav"}}
            self.assertTrue(settings.save(host, viewer))
            host, viewer = settings.load()
            self.assertEqual(host.capture_backend, "d3d11")
            self.assertEqual(viewer.capture_preferences, {"a": "wgc", "b": "dxgi"})
            self.assertEqual(viewer.decoder, "hevc")
            self.assertEqual(viewer.codec_preferences["a"]["decoder"], "hevc")

    def test_old_av1_decoder_preferences_are_normalized_per_device(self):
        with (
            TemporaryDirectory() as folder,
            patch.object(settings, "settings_file", return_value=Path(folder) / "desktop.json"),
        ):
            host, viewer = settings.load()
            viewer.decoder = "av1_pyav"
            viewer.codec_preferences = {
                "a": {"codec": "av1", "decoder": "av1_pyav"},
                "b": {"codec": "av1", "decoder": "av1_cuvid"},
            }
            self.assertTrue(settings.save(host, viewer))
            host, viewer = settings.load()
            self.assertEqual(viewer.decoder, "av1")
            self.assertEqual(viewer.codec_preferences["a"]["decoder"], "av1")
            self.assertEqual(viewer.codec_preferences["b"]["decoder"], "av1_cuvid")
            self.assertTrue(settings.save(host, viewer))
            self.assertNotIn("av1_pyav", settings.settings_file().read_text(encoding="utf-8"))

    def test_capture_backend_round_trips_and_reaches_host_config(self):
        with (
            TemporaryDirectory() as folder,
            patch.object(settings, "settings_file", return_value=Path(folder) / "desktop.json"),
            patch("frontend.desktop.service._display_region", return_value=None),
        ):
            host, viewer = settings.load()
            self.assertEqual(host.capture_backend, "auto")
            host.capture_backend = "dxgi"
            self.assertTrue(settings.save(host, viewer))
            saved = settings.load()[0]
            self.assertEqual(saved.capture_backend, "dxgi")
            self.assertEqual(_host_config(saved)[0].capture.backend, "dxgi")
            host.capture_backend = "wgc"
            self.assertTrue(settings.save(host, viewer))
            self.assertEqual(_host_config(settings.load()[0])[0].capture.backend, "wgc")

    def test_removed_capture_backends_migrate_to_auto(self):
        for value in ("gdi", "unknown", ["dxgi"], None):
            with (
                self.subTest(value=value),
                patch.object(
                    settings,
                    "_read",
                    return_value={
                        "host": {"capture_backend": value},
                    },
                ),
            ):
                self.assertEqual(settings.load()[0].capture_backend, "auto")

    def test_volume_migrates_legacy_mute(self):
        for raw, expected in (({"muted": True}, 0), ({"muted": True, "volume": 35}, 35), ({}, 100)):
            with patch.object(settings, "_read", return_value={"viewer": raw}):
                self.assertEqual(settings.load()[1].volume, expected)

    def test_devices_use_independent_picture_values(self):
        viewer = ViewerSettings()
        device_a = settings.for_device(viewer, "device-a")
        device_a.stream_width = 1280
        settings.remember_device_picture(viewer, "device-a", device_a)

        self.assertEqual(settings.for_device(viewer, "device-a").stream_width, 1280)
        self.assertEqual(settings.for_device(viewer, "device-b").stream_width, 1920)

    def test_invalid_device_picture_falls_back_to_defaults(self):
        with patch(
            "frontend.desktop.settings._read",
            return_value={
                "viewer": {
                    "picture_preferences": {
                        "device-a": {"width": 321, "height": 1080, "fps": 60, "bitrate_kbps": 4000}
                    }
                }
            },
        ):
            _host, viewer = settings.load()

        self.assertEqual(viewer.picture_preferences, {})
        self.assertEqual(settings.for_device(viewer, "device-a").stream_width, 1920)


if __name__ == "__main__":
    unittest.main()
