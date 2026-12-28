import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import call, patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from scripts import package_android, release, smoke_android_release


class AndroidPackageTests(unittest.TestCase):
    INIT = b"  Class descriptor  : 'Lorg/jni_zero/JniInit;'\n"
    FACTORY = b"  Class descriptor  : 'Lorg/webrtc/PeerConnectionFactory;'\r\n"

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        outputs = self.root / "frontend/android/app/build/outputs"
        self.apk = outputs / "apk/release/app-release.apk"
        self.aab = outputs / "bundle/release/app-release.aab"
        self.artifacts = self.root / "out/artifacts/elink-android-universal"
        # Fixture bytes stand in for dexdump output: no Android SDK needed in unit tests.
        self.tool = self.enterContext(patch.object(subprocess, "run", side_effect=self.dump))

    @staticmethod
    def dump(args, **kwargs):
        return subprocess.CompletedProcess(args, 0, args[-1].read_bytes(), b"")

    def archive(self, path, entries):
        path.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path, "w") as z:
            for name, data in entries.items():
                z.writestr(name, data)

    def package(self):
        with (
            patch.object(package_android, "ROOT", self.root),
            patch.object(package_android, "check_version"),
            patch.object(package_android, "inspect_apk", return_value={}),
            patch.object(subprocess, "check_output", return_value="jar verified."),
            patch.dict(
                os.environ,
                ANDROID_HOME=str(self.root),
                ELINK_ANDROID_CERT_SHA256="a" * 64,
                GITHUB_SHA="abc",
                GITHUB_RUN_ID="42",
                GITHUB_RUN_ATTEMPT="1",
            ),
        ):
            package_android.main()

    def test_split_dex_and_separate_verification_results(self):
        self.archive(self.apk, {"classes.dex": self.FACTORY, "classes2.dex": self.INIT})
        self.archive(self.aab, {"base/dex/classes.dex": self.INIT + self.FACTORY})
        self.package()
        jni = json.loads((self.artifacts / "verification.json").read_text("utf-8"))["jni"]
        self.assertEqual(jni["apk"]["dex_count"], 2)
        self.assertEqual(jni["aab"]["dex_count"], 1)
        for result in jni.values():
            self.assertEqual(set(result["classes"]), package_android.JNI_CLASSES)

    def test_either_bad_package_blocks_copy(self):
        false_match = (
            b"string: 'Lorg/jni_zero/JniInit;'\nClass descriptor : 'Lorg/jni_zero/JniInit2;'\n"
        )
        for bad in (self.apk, self.aab):
            with self.subTest(bad=bad.name):
                for path, prefix in ((self.apk, ""), (self.aab, "base/dex/")):
                    self.archive(
                        path,
                        {
                            prefix + "classes.dex": self.FACTORY
                            + (false_match if bad == path else self.INIT),
                            "feature/dex/classes.dex": self.INIT,
                            "assets/classes.dex": self.INIT,
                        },
                    )
                with self.assertRaisesRegex(ValueError, bad.name + ".*JniInit"):
                    self.package()
                self.assertFalse(self.artifacts.exists())

    def test_reject_bad_archive_missing_primary_empty_dex_or_missing_factory(self):
        for entries, reason in (
            ({}, "missing classes.dex"),
            ({"classes2.dex": self.INIT}, "missing classes.dex"),
            ({"classes.dex": b""}, "no DEX class"),
            ({"classes.dex": self.INIT}, "PeerConnectionFactory"),
        ):
            with self.subTest(reason=reason):
                self.archive(self.apk, entries)
                with self.assertRaisesRegex(ValueError, reason):
                    package_android.inspect_jni(self.apk, self.root)
        self.apk.write_bytes(b"not a zip")
        with self.assertRaisesRegex(ValueError, "app-release.apk/archive"):
            package_android.inspect_jni(self.apk, self.root)

    def test_check_every_dex_and_fail_closed_if_tool_fails(self):
        self.archive(
            self.aab,
            {"base/dex/classes.dex": self.FACTORY + self.INIT, "base/dex/classes2.dex": b"corrupt"},
        )
        self.tool.side_effect = [
            subprocess.CompletedProcess([], 0, self.FACTORY + self.INIT, b""),
            subprocess.CompletedProcess([], 1, b"", b"bad checksum"),
        ]
        with self.assertRaisesRegex(ValueError, "aab/base/dex/classes2.dex.*bad checksum"):
            package_android.inspect_jni(self.aab, self.root)
        for error in (FileNotFoundError("dexdump"), subprocess.TimeoutExpired("dexdump", 90)):
            self.tool.side_effect = error
            with self.assertRaisesRegex(ValueError, "DEX inspection failed"):
                package_android.inspect_jni(self.aab, self.root)


class AndroidSmokeTests(unittest.TestCase):
    VIEW = [
        "discovery",
        "initialized",
        "request",
        "ready",
        "role:view",
        "h264",
        "offer",
        "answer",
        "active",
        "first-frame",
        "bye",
        "bye_ack",
        "idle",
    ]
    STATS = "EglRenderer: Duration: 4001 ms. Frames received: 100. Dropped: 1. Rendered: 99. Render fps: 24.7.\n"

    def test_render_intervals_require_this_attempts_first_frame_and_same_process(self):
        check = smoke_android_release.check_render
        self.assertEqual(check(self.STATS * 2, "1", "1"), [])
        log = self.STATS + "Reporting first rendered frame.\n" + self.STATS * 2
        self.assertEqual(check(log, "1", "1"), [99, 99])
        for error, pid in (
            ("", "2"),
            ("", ""),
            ("Fatal signal 4", "1"),
            ("ClassNotFoundException: org.jni_zero.JniInit", "1"),
            ("FATAL EXCEPTION", "1"),
        ):
            with self.assertRaises(ValueError):
                check(log + error, "1", pid)

    def test_no_debug_apk_or_physical_device_install(self):
        smoke = smoke_android_release
        with self.assertRaisesRegex(ValueError, "emulator"):
            smoke.Emulator(Path("sdk"), "physical")
        device = smoke.Emulator(Path("sdk"), "emulator-5554")
        badging = b"package: name='com.elink.client' versionCode='10' versionName='0.7.15'\napplication-debuggable\n"
        with (
            patch.object(subprocess, "check_output", return_value=badging),
            patch.object(device, "adb") as adb,
        ):
            with self.assertRaisesRegex(ValueError, "non-debuggable"):
                device.install(Path("debug.apk"), Path("tools"), {})
            adb.assert_not_called()

    def test_failed_reconnect_cannot_reuse_cold_start_events(self):
        device = smoke_android_release.Emulator(Path("sdk"), "emulator-5554")
        report = {"attempts": []}

        def attempt(role, reconnect, announcement, record):
            if reconnect:
                self.assertEqual(record["events"], [])
                raise ValueError("Missing first-frame")
            record["events"].append("first-frame")

        with patch.object(device, "attempt", side_effect=attempt), patch("builtins.print"):
            with self.assertRaisesRegex(ValueError, "first-frame"):
                device.exercise(b"", report)
        self.assertTrue(report["attempts"][0]["ok"])
        self.assertFalse(report["attempts"][1].get("ok", False))

    def test_both_roles_and_failed_reconnect(self):
        check = smoke_android_release.check_attempt
        check(self.VIEW, [99, 120], "view")
        control = ["role:control" if e == "role:view" else e for e in self.VIEW]
        check(
            control + ["control-enabled", "control-input", "focus-acquired"], [99, 120], "control"
        )
        for events, frames, role in (
            (self.VIEW[:9], [], "view"),
            (self.VIEW, [], "view"),
            (self.VIEW, [100], "view"),
            (self.VIEW, [100, 0, 100], "view"),
            (self.VIEW[:-1], [99, 100], "view"),
            (self.VIEW + ["control-input"], [100, 100], "view"),
            (self.VIEW + ["control-enabled"], [100, 100], "view"),
            (control, [100, 100], "view"),
            (control, [100, 100], "control"),
            (control + ["control-enabled", "control-input"], [100, 100], "control"),
            (self.VIEW + ["role:control"], [100, 100], "view"),
        ):
            with (
                self.subTest(events=events, frames=frames, role=role),
                self.assertRaises(ValueError),
            ):
                check(events, frames, role)


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / "dist/1.2.3"
        self.enterContext(
            patch.dict(os.environ, GITHUB_SHA="abc", GITHUB_RUN_ID="42", GITHUB_RUN_ATTEMPT="1")
        )
        self.enterContext(patch.object(release, "ROOT", self.root))
        test = dict(
            ok=True,
            frozen=True,
            exit_code=0,
            backend_import="ok",
            ui_pages=4,
            decoded_frames=12,
            ffmpeg="test",
            qt_platform="xcb",
            roles=["viewer", "controller"],
            system_ffmpeg_excluded=True,
        )
        for system, items in release.PLATFORMS.items():
            directory = self.root / f"elink-{release.platform_id(system)}"
            directory.mkdir()
            report = dict(
                platform=release.platform_id(system),
                version="1.2.3",
                commit="abc",
                run_id="42",
                run_attempt="1",
                self_test=test,
                deb_test=test,
                bundled_ffmpeg={"sha256": "abc"},
            )
            if system == "android":
                report.update(
                    application_id="com.elink.client",
                    signed=True,
                    version_code=3,
                    abis=["arm64-v8a"],
                    certificate_sha256="a" * 64,
                )
            lines = []
            for key, suffix in items.items():
                path = directory / f"Elink-1.2.3-{suffix}"
                path.write_bytes(key.encode())
                sha = release.digest(path)
                report[key] = dict(name=path.name, size=len(key), sha256=sha)
                lines.append(f"{sha}  {path.name}")
            (directory / "SHA256SUMS.txt").write_text("\n".join(lines), encoding="ascii")
            release.write_json(directory / "verification.json", report)

    def assemble(self):
        release.assemble("1.2.3", self.root, self.output)

    def test_block_missing_or_corrupt_asset(self):
        path = next(self.root.glob("*/*.deb"))
        path.write_bytes(b"bad")
        with self.assertRaises(ValueError):
            self.assemble()
        path.unlink()
        with self.assertRaises(FileNotFoundError):
            self.assemble()
        self.assertFalse(self.output.exists())

    def test_reject_mixed_runs_or_failed_self_test(self):
        path = self.root / "elink-linux-x64/verification.json"
        report = json.loads(path.read_text())
        for field in ["run_attempt", "commit", "run_id", "platform", "version"]:
            release.write_json(path, dict(report, **{field: "other"}))
            with self.assertRaises(ValueError):
                self.assemble()
        report["deb_test"]["ok"] = False
        release.write_json(path, report)
        with self.assertRaises(ValueError):
            self.assemble()
        self.assertFalse(self.output.exists())

    def release_entry(self):
        assets = [
            dict(
                name=p.name,
                size=p.stat().st_size,
                digest="sha256:" + release.digest(p),
                browser_download_url=f"{release.WEB}/releases/download/v1.2.3/{p.name}",
            )
            for p in self.output.iterdir()
            if p.name != "package-summary.json"
        ]
        self.assertEqual(len(assets), 8)
        return dict(
            tag_name="v1.2.3",
            published_at="now",
            draft=False,
            prerelease=False,
            assets=assets,
            html_url="release",
        )

    def test_archive_rechecks_existing_files_without_overwriting(self):
        self.assemble()
        entry = self.release_entry()
        run = dict(head_sha="abc", id=42, run_attempt=1, html_url="run")
        with (
            patch.object(release, "api", return_value=entry),
            patch.object(release, "download") as fetch,
        ):
            release.archive("1.2.3", run)
            release.archive("1.2.3", run)
            fetch.assert_not_called()
            latest = self.output.parent / "package-summary.json"
            before = latest.read_bytes()
            next(self.output.glob("*.zip")).write_bytes(b"bad")
            with self.assertRaises(ValueError):
                release.archive("1.2.3", run)
            self.assertEqual(latest.read_bytes(), before)

    def prepare_tag(self):
        self.build = dict(
            id=42,
            run_attempt=1,
            head_sha="abc",
            head_branch="main",
            event="push",
            status="completed",
            conclusion="success",
            html_url="build",
            path=".github/workflows/windows-release.yml",
            repository={"full_name": release.REPO},
            head_repository={"full_name": release.REPO},
        )
        self.tests = dict(self.build, id=43, path=".github/workflows/test.yml", html_url="tests")
        self.tag_run = dict(head_sha="abc", id=51, run_attempt=2, html_url="tag")
        self.artifacts = [
            dict(
                name=name,
                id=i,
                expired=False,
                size_in_bytes=123,
                workflow_run={"id": 42, "head_sha": "abc"},
            )
            for i, name in enumerate(
                ("elink-windows-x64", "elink-linux-x64", "elink-android-universal", "verified-1"), 1
            )
        ]
        self.main_output = self.root / "candidate"
        release.assemble("1.2.3", self.root, self.main_output)
        self.inputs = self.root / "out/artifacts"
        for folder in self.root.glob("elink-*"):
            shutil.copytree(folder, self.inputs / folder.name)
        self.proof = self.inputs / "verified-1/verified.json"
        self.proof.parent.mkdir()
        shutil.copyfile(self.main_output / "verification.json", self.proof)
        self.enterContext(
            patch.dict(
                os.environ,
                GITHUB_EVENT_NAME="push",
                GITHUB_REPOSITORY=release.REPO,
                GITHUB_REF="refs/tags/v1.2.3",
                GITHUB_REF_TYPE="tag",
                GITHUB_REF_NAME="v1.2.3",
                GITHUB_RUN_ID="51",
                GITHUB_RUN_ATTEMPT="2",
                GITHUB_OUTPUT=str(self.root / "outputs"),
                ELINK_ANDROID_CERT_SHA256="a" * 64,
                ELINK_BUILD_RUN_ID="42",
                ELINK_BUILD_RUN_ATTEMPT="1",
            )
        )
        self.enterContext(patch.object(release, "check_version"))
        self.api = self.enterContext(patch.object(release, "api", side_effect=self.github))

    def github(self, path):
        if path == "/releases/tags/v1.2.3":
            raise HTTPError(path, 404, "Not found", {}, None)
        if path == "/git/ref/tags/v1.2.3":
            return {"object": {"type": "commit", "sha": "abc"}}
        if path == "/actions/runs/42/artifacts?per_page=100":
            return {"artifacts": self.artifacts}
        if path.startswith("/actions/workflows/test.yml/runs?"):
            return {"workflow_runs": [self.tests]}
        if path.startswith("/actions/workflows/windows-release.yml/runs?"):
            return {"workflow_runs": [dict(self.build, id=51, head_branch="v1.2.3"), self.build]}
        self.fail(f"Unexpected API request: {path}")

    def action(self, action):
        with patch.object(sys, "argv", ["release", action, "--version", "1.2.3"]):
            release.main()

    def test_tag_reuses_six_packages_and_archives_both_run_identities(self):
        self.prepare_tag()
        self.action("resolve")
        self.assertEqual(
            (self.root / "outputs").read_text().splitlines(),
            ["run_id=42", "run_attempt=1", "artifact_ids=1,2,3,4"],
        )
        self.action("assemble")
        self.assertEqual(len(list(self.output.iterdir())), 8)
        self.assertNotIn(b"\r", (self.output / "SHA256SUMS.txt").read_bytes())
        for f in self.main_output.iterdir():
            if f.name != "verification.json":
                self.assertEqual((self.output / f.name).read_bytes(), f.read_bytes())
        self.api.reset_mock()
        self.api.side_effect = [self.release_entry(), self.build]
        release.archive("1.2.3", self.tag_run)
        self.assertEqual(
            self.api.call_args_list,
            [call("/releases/tags/v1.2.3"), call("/actions/runs/42/attempts/1")],
        )
        summary = json.loads((self.output / "package-summary.json").read_text())
        self.assertEqual((summary["run_id"], summary["run_attempt"]), ("51", "2"))
        self.assertEqual(summary["build"], release.run_source(self.build))
        self.assertEqual(summary["platforms"]["android"]["run_id"], "42")
        self.assertEqual(summary["workflow_url"], "tag")
        self.assertTrue(summary["build_workflow_url"].endswith("/42/attempts/1"))

    def test_tag_refuses_untrusted_or_unsuccessful_runs(self):
        self.prepare_tag()
        for run, changes in [
            (self.build, {"event": "workflow_dispatch"}),
            (self.build, {"path": ".github/workflows/test.yml"}),
            (self.build, {"head_repository": {"full_name": "other/elink"}}),
            (self.build, {"head_sha": "another"}),
            (self.build, {"head_branch": "other"}),
            (self.tests, {"status": "in_progress", "conclusion": None}),
            (self.tests, {"conclusion": "failure"}),
        ]:
            with (
                self.subTest(changes=changes),
                patch.dict(run, changes),
                self.assertRaises(ValueError),
            ):
                self.action("resolve")
        self.assertFalse((self.root / "outputs").exists())
        self.api.side_effect = None
        self.api.return_value = {
            "workflow_runs": [self.build, dict(self.build, id=47, conclusion="failure")]
        }
        with self.assertRaisesRegex(ValueError, "Failed workflow"):
            release.main_build("abc")

    def test_preflight_refuses_unusable_artifacts_before_tagging(self):
        self.prepare_tag()
        for change in (
            {"expired": True},
            {"name": "verified-2"},
            {"size_in_bytes": 0},
            {"workflow_run": {"id": 41, "head_sha": "abc"}},
        ):
            with (
                self.subTest(change=change),
                patch.dict(self.artifacts[-1], change),
                self.assertRaisesRegex(ValueError, "artifact"),
            ):
                self.action("resolve")
        self.artifacts.pop(0)

        def git(*args):
            return {"branch": "main", "remote": release.WEB, "rev-parse": "abc"}.get(args[0], "")

        with (
            patch.object(release, "git", side_effect=git) as command,
            self.assertRaisesRegex(ValueError, "windows-x64"),
        ):
            release.publish("1.2.3", None)
        self.assertNotIn(call("tag", "v1.2.3", "abc"), command.call_args_list)
        self.assertNotIn(call("push", "origin", "refs/tags/v1.2.3"), command.call_args_list)

    def test_tag_rechecks_pinned_attempt_signer_and_main_manifest(self):
        self.prepare_tag()
        for name, value, reason in [
            ("ELINK_BUILD_RUN_ID", "41", "changed"),
            ("ELINK_BUILD_RUN_ATTEMPT", "2", "changed"),
            ("ELINK_ANDROID_CERT_SHA256", "b" * 64, "signer"),
        ]:
            with (
                self.subTest(name=name),
                patch.dict(os.environ, {name: value}),
                self.assertRaisesRegex(ValueError, reason),
            ):
                self.action("assemble")
        proof = json.loads(self.proof.read_text())
        proof["platforms"]["windows"]["zip"]["sha256"] = "0" * 64
        release.write_json(self.proof, proof)
        with self.assertRaisesRegex(ValueError, "differ"):
            self.action("assemble")
        self.proof.unlink()
        with self.assertRaises(FileNotFoundError):
            self.action("assemble")
        self.assertFalse(self.output.exists())

    def test_moved_tag_or_existing_release_is_not_published(self):
        self.prepare_tag()
        self.api.side_effect = [{"object": {"type": "commit", "sha": "other"}}]
        with self.assertRaisesRegex(ValueError, "tag mismatch"):
            self.action("resolve")
        self.api.side_effect = [
            {"object": {"type": "commit", "sha": "abc"}},
            {"tag_name": "v1.2.3"},
        ]
        with self.assertRaisesRegex(ValueError, "already exists"):
            self.action("resolve")
        with (
            patch.dict(os.environ, GITHUB_EVENT_NAME="workflow_dispatch"),
            self.assertRaisesRegex(ValueError, "tag push"),
        ):
            self.action("resolve")
        self.assertFalse((self.root / "outputs").exists())

    def test_archive_rejects_mixed_build_and_tag_attempts(self):
        self.prepare_tag()
        self.action("assemble")
        entry = self.release_entry()
        for tag, build in [
            (dict(self.tag_run, run_attempt=1), self.build),
            (self.tag_run, dict(self.build, run_attempt=2)),
            (self.tag_run, dict(self.build, head_sha="other")),
            (self.tag_run, dict(self.build, conclusion="failure")),
        ]:
            self.api.side_effect = [entry, build]
            with self.assertRaises(ValueError):
                release.archive("1.2.3", tag)
        self.assertFalse((self.output / "package-summary.json").exists())

    @patch.dict(os.environ, GH_TOKEN="test-only")
    def test_private_asset_auth_stays_on_repository_api_during_resume(self):
        asset = dict(
            id=123,
            name="test",
            size=6,
            state="uploaded",
            digest="sha256:" + hashlib.sha256(b"abcdef").hexdigest(),
        )
        path = self.root / "test"
        path.write_bytes(b"abc")
        reply = io.BytesIO(b"def")
        reply.status = 206
        reply.headers = {"Content-Range": "bytes 3-5/6"}
        with patch.object(release.urllib.request, "urlopen", return_value=reply) as fetch:
            with self.assertRaisesRegex(ValueError, "Invalid release asset ID"):
                release.download(dict(asset, id=True), self.root)
            fetch.assert_not_called()
            release.download(asset, self.root)
        request = fetch.call_args.args[0]
        self.assertEqual(request.full_url, f"{release.API}/releases/assets/123")
        self.assertEqual(request.get_header("Accept"), "application/octet-stream")
        self.assertEqual(request.get_header("Range"), "bytes=3-")
        self.assertEqual(request.unredirected_hdrs["Authorization"], "Bearer test-only")
        self.assertNotIn("Authorization", request.headers)
        self.assertEqual(path.read_bytes(), b"abcdef")

    @patch.dict(os.environ, GH_TOKEN="")
    def test_partial_download_and_server_ignoring_range(self):
        asset = dict(
            name="test",
            size=6,
            state="uploaded",
            browser_download_url="https://github.com/test",
            digest="sha256:" + hashlib.sha256(b"abcdef").hexdigest(),
        )
        path = self.root / "test"
        for status in (206, 200):
            path.write_bytes(b"abc")
            reply = io.BytesIO(b"def" if status == 206 else b"abcdef")
            reply.status = status
            reply.headers = {"Content-Range": "bytes 3-5/6"}
            with patch.object(release.urllib.request, "urlopen", return_value=reply) as fetch:
                release.download(asset, self.root)
                self.assertEqual(fetch.call_args.args[0].get_header("Range"), "bytes=3-")
            self.assertEqual(path.read_bytes(), b"abcdef")

    def test_failed_workflow_stops_release(self):
        run = dict(
            head_sha="abc",
            head_branch="main",
            html_url="test",
            status="completed",
            conclusion="failure",
        )
        with patch.object(release, "api", return_value={"workflow_runs": [run]}):
            with self.assertRaisesRegex(ValueError, "Failed workflow"):
                release.workflow("abc", "main", wait=True)


if __name__ == "__main__":
    unittest.main()
