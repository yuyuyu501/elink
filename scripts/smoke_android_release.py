"""Exercise an installed-from-file Release APK on an explicit disposable Windows AVD.

python -m scripts.smoke_android_release --apk <app-release.apk> --serial emulator-5576
Use a dedicated, unlocked emulator. Never uninstall an existing app or clear its data.
"""

import argparse
import json
import os
import re
import socket
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

from scripts.package_android import inspect_jni
from scripts.release import ROOT, digest, require, write_json

APP = "com.elink.client"
NAME = "Elink-Synthetic"
ROLES = {"control": "远程控制", "view": "仅观看"}


def check_render(log: str, pid: str, current_pid: str) -> list[int]:
    """Only count complete renderer intervals after this attempt's first frame."""
    require(
        "org.jni_zero.JniInit" not in log
        and "Failed to find class org/jni_zero/JniInit" not in log,
        "WebRTC initialization: missing JniInit",
    )
    require("Fatal signal" not in log and "FATAL EXCEPTION" not in log, "Android process crashed")
    require(bool(pid) and current_pid == pid, "Android process exited or restarted")
    _, first, after = log.partition("Reporting first rendered frame.")
    if not first:
        return []
    return [int(n) for n in re.findall(r"EglRenderer: .*?Rendered: (\d+)\.", after)]


def check_attempt(events: list[str], frames: list[int], role: str) -> None:
    for stage in (
        "discovery",
        "initialized",
        "request",
        "ready",
        "offer",
        "answer",
        "active",
        "first-frame",
    ):
        require(stage in events, f"Missing stage: {stage}")
    require("h264" in events, "Expected H.264")
    require(
        [event for event in events if event.startswith("role:")] == [f"role:{role}"]
        and "wrong-role" not in events,
        "Incorrect session role",
    )
    if role == "view":
        require(
            "control-input" not in events and "control-enabled" not in events,
            "Viewer sent input or received control",
        )
    else:
        require(
            "control-enabled" in events and "focus-acquired" in events,
            "Controller did not acquire input focus",
        )
    require(len(frames) >= 2 and min(frames[-2:]) > 0, "No sustained rendering after first frame")
    require("bye" in events and "bye_ack" in events and "idle" in events, "Incomplete disconnect")


class SyntheticCapture:
    """Moving BGRA pattern, never read a desktop surface."""

    cursor_mode = cursor_applied_mode = "smart"
    cursor_visible = True
    backend = "wgc"
    gpu_enabled = False

    def __init__(self, config):
        self.config = config.capture
        self.index = 0

    def open(self):
        pass

    def read(self):
        from backend.media.frame import Frame

        w, h = self.config.width, self.config.height
        self.index += 1
        split = self.index % 30 * w // 30
        row = bytes((64, 133, 51, 255)) * split + bytes((186, 88, 49, 255)) * (w - split)
        return Frame(data=row * h, width=w, height=h)

    def close(self):
        pass


class SilentCapture:
    def open(self):
        self.pts = 0

    def read(self):
        from types import SimpleNamespace

        time.sleep(0.02)
        self.pts += 960
        return SimpleNamespace(data=bytes(3840), samples=960, sample_rate=48000, pts=self.pts)

    def close(self):
        pass


class Emulator:
    def __init__(self, sdk: Path, serial: str):
        require(re.fullmatch(r"emulator-\d+", serial), "Specify an Android emulator, not a phone")
        self.command = [sdk / "platform-tools/adb.exe", "-s", serial]
        self.events: list[str] = []
        self.pid = ""
        self.discovery_inode = None

    def adb(self, *args: str) -> str:
        result = subprocess.run([*self.command, *args], capture_output=True, timeout=45)
        text = result.stdout.decode(errors="replace").strip()
        if args == ("shell", "pidof", APP) and result.returncode == 1:
            return ""  # Let check_render report the native crash before reporting process loss.
        require(not result.returncode and not text.startswith("KO:"), f"ADB failed: {args[0:2]}")
        return text

    def install(self, apk: Path, tools: Path, report: dict) -> None:
        badging = subprocess.check_output([tools / "aapt.exe", "dump", "badging", apk]).decode(
            errors="replace"
        )
        package = re.search(
            r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M
        )
        require(
            package and package[1] == APP and "application-debuggable" not in badging,
            "Expected non-debuggable Elink APK",
        )
        cert = subprocess.check_output(
            [tools / "apksigner.bat", "verify", "--print-certs", apk]
        ).decode(errors="replace")
        report.update(
            version=package[3],
            version_code=int(package[2]),
            sha256=digest(apk),
            signing="debug-signed release (local only)"
            if "Android Debug" in cert
            else "non-debug (identity not verified)",
            android=self.adb("shell", "getprop", "ro.build.version.release"),
            abi=self.adb("shell", "getprop", "ro.product.cpu.abi"),
        )
        report["jni"] = inspect_jni(apk, tools)
        require(
            "Success" in self.adb("install", "-r", str(apk)), "Install failed; use a clean test AVD"
        )
        installed = self.adb("shell", "pm", "path", APP).removeprefix("package:")
        require(
            installed.endswith("/base.apk") and "\n" not in installed,
            "Expected a single installed APK",
        )
        require(
            self.adb("shell", "sha256sum", installed).split()[0] == report["sha256"],
            "Installed APK mismatch",
        )

    def tap(self, label: str) -> None:
        for _ in range(3):
            xml = self.adb("exec-out", "uiautomator", "dump", "/dev/tty")
            if "</hierarchy>" not in xml:
                continue
            for node in ET.fromstring(xml.split("</hierarchy>")[0] + "</hierarchy>").iter("node"):
                if label not in (node.get("text"), node.get("content-desc")):
                    continue
                x, y, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
                self.adb("shell", "input", "tap", str((x + right) // 2), str((y + bottom) // 2))
                return
        raise ValueError(f"UI not found: {label}")

    def discover(self, announcement: bytes) -> None:
        # A release build does not have the debug emulator's unicast discovery path.
        uid = self.adb("shell", "pm", "list", "packages", "-U", APP)
        match = re.search(rf"^package:{re.escape(APP)} uid:(\d+)$", uid, re.M)
        require(match, "Missing test package UID")
        for _ in range(20):
            rows = self.adb("shell", "cat", "/proc/net/udp6").splitlines()[1:]
            # Refresh cancels the old receive loop asynchronously. Wait for its replacement.
            sockets = [
                fields for row in rows if len(fields := row.split()) >= 10 and fields[7] == match[1]
            ]
            if len(sockets) == 1 and sockets[0][9] != self.discovery_inode:
                break
            time.sleep(0.1)
        else:
            raise ValueError("Expected a fresh Elink discovery socket")
        self.discovery_inode = sockets[0][9]
        guest_port = int(sockets[0][1].split(":")[1], 16)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        self.adb("emu", "redir", "add", f"udp:{port}:{guest_port}")
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                for _ in range(4):
                    sock.sendto(announcement, ("127.0.0.1", port))
                    time.sleep(0.15)
            self.tap(NAME)
            self.events.append("discovery")
        finally:
            self.adb("emu", "redir", "del", f"udp:{port}")

    def attempt(self, role: str, reconnect: bool, announcement: bytes, record: dict) -> None:
        self.events = record["events"]
        if not reconnect:
            self.adb("shell", "am", "force-stop", APP)
            self.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
            self.pid = self.adb("shell", "pidof", APP)
            require(self.pid.isdecimal(), "Cannot identify Android process")
        else:
            self.tap("刷新设备")
        self.discover(announcement)
        since = self.adb("shell", "date", "+%s.%3N")
        self.tap(ROLES[role])
        deadline = time.monotonic() + 40
        while True:
            log = self.adb("logcat", "-d", "-T", since, f"--pid={self.pid}")
            frames = check_render(log, self.pid, self.adb("shell", "pidof", APP))
            if "initialized" not in self.events and (
                "PeerConnectionFactory was initialized" in log
                or "PeerConnectionFactory: onSignalingThreadReady" in log
            ):
                self.events.append("initialized")
            if "Reporting first rendered frame." in log and "first-frame" not in self.events:
                self.events.append("first-frame")
            record["rendered"] = frames
            if len(frames) >= 2 and min(frames[-2:]) > 0:
                break
            if time.monotonic() >= deadline:
                stage = next(
                    (
                        s
                        for s in (
                            "initialized",
                            "request",
                            "ready",
                            "offer",
                            "answer",
                            "first-frame",
                        )
                        if s not in self.events
                    ),
                    "sustained rendering",
                )
                raise ValueError(f"Timeout waiting for {stage}")
            time.sleep(0.6)
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        deadline = time.monotonic() + 8
        while "idle" not in self.events and time.monotonic() < deadline:
            time.sleep(0.1)
        require(self.pid == self.adb("shell", "pidof", APP), "Process lost during disconnect")
        check_attempt(self.events, frames, role)

    def exercise(self, announcement: bytes, report: dict) -> None:
        for role in ROLES:
            for reconnect in (False, True):
                record = {"role": role, "reconnect": reconnect, "events": []}
                report["attempts"].append(record)
                print(f"{role}: {'reconnect' if reconnect else 'cold start'}", flush=True)
                self.attempt(role, reconnect, announcement, record)
                record["ok"] = True
                print(record, flush=True)


def run_host(device: Emulator, report: dict) -> None:
    from PySide6.QtNetwork import QHostAddress
    from PySide6.QtWidgets import QApplication

    from backend.control_channel.protocol import InputEvent
    from frontend.desktop.connection import DesktopConnection
    from frontend.desktop.service import HostSettings, SessionService
    from frontend.desktop.wire import discovery_bytes

    app = QApplication([])
    service = SessionService()
    settings = HostSettings(allow_inject=True, clipboard_enabled=False, gamepad_enabled=False)
    case = json.loads((ROOT / "protocol/fixtures/v1.json").read_text(encoding="utf8"))["mobile"][
        "announcement"
    ]
    host = DesktopConnection(service, case["id"], settings)
    require(
        host.server.listen(QHostAddress.SpecialAddress.LocalHost, 0), "Cannot start loopback host"
    )
    announcement = discovery_bytes(dict(case, name=NAME, session_port=host.server.serverPort()))

    def approve(request):
        role = "control" if request.control else "view"
        expected = report["attempts"][-1]["role"] if report["attempts"] else None
        if not request.socket.peerAddress().isLoopback() or role != expected:
            device.events.append("wrong-role")
            role = "deny"
        host.answer_share(request, role)

    def input_received(message, settings):
        focus = getattr(message, "name", None) == "input_focus"
        if (isinstance(message, InputEvent) or focus) and "control-input" not in device.events:
            device.events.append("control-input")
        if focus and message.args.get("active") is True and "focus-acquired" not in device.events:
            device.events.append("focus-acquired")

    receive, send = host._message, host._send

    def incoming(message):
        kind = message["kind"]
        if kind in ("request", "bye", "rtc"):
            device.events.append("answer" if kind == "rtc" else kind)
        receive(message)
        if kind == "active" and host.phase == "active":
            device.events.append("active")

    def outgoing(kind, **values):
        if kind == "ready":
            device.events.extend(
                [
                    "ready",
                    "role:control" if values["control"] else "role:view",
                    values["selection"]["codec"],
                ]
            )
        elif kind in ("rtc", "bye_ack"):
            device.events.append("offer" if kind == "rtc" else kind)
        elif kind == "mode":
            device.events.append("control-enabled" if values.get("control") else "wrong-role")
        send(kind, **values)

    host._message, host._send = incoming, outgoing
    host.approval_requested.connect(approve)
    host.finished.connect(lambda: device.events.append("idle"))
    service._on_remote_input = input_received
    service._inject_remote_input = lambda event: True
    service._ensure_remote_injector = lambda: False
    service.codec_capabilities = {
        "encoders": {"libx264": {"codec": "h264", "state": "available"}},
        "decoders": {},
    }
    service.refresh_codecs = lambda *args, **kwargs: None
    service.capture_backends_for = lambda index: ("auto", "wgc")
    with ExitStack() as stack:
        stack.enter_context(
            patch("frontend.desktop.service._display_region", return_value=(0, 0, 1920, 1080))
        )
        stack.enter_context(patch("backend.bootstrap.build_capture", SyntheticCapture))
        stack.enter_context(
            patch("backend.media.audio.capture.windows.wasapi_capture.WasapiCapture", SilentCapture)
        )
        stack.enter_context(
            patch("frontend.desktop.settings.load_share_allowlist", return_value={})
        )
        # Keep Qt's network/event loop on the main thread while ADB blocks in the worker.
        worker = stack.enter_context(ThreadPoolExecutor(max_workers=1))
        task = worker.submit(device.exercise, announcement, report)
        try:
            while not task.done():
                app.processEvents()
                time.sleep(0.005)
            task.result()
        finally:
            host.server.close()
            if host.busy:
                host.disconnect()
            deadline = time.monotonic() + 5
            while (host.busy or service.running) and time.monotonic() < deadline:
                app.processEvents()
                time.sleep(0.01)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--serial", required=True)
    args = parser.parse_args()
    require(os.name == "nt", "The synthetic Windows host requires Windows")
    sdk = Path(os.environ["ANDROID_HOME"])
    device = Emulator(sdk, args.serial)
    now = datetime.now()
    folder = ROOT / "out/diagnostics" / now.strftime("%Y%m%d")
    folder.mkdir(parents=True, exist_ok=True)
    output = folder / f"android-release-smoke-{now:%H%M%S}.json"
    report = {"ok": False, "host": "Windows synthetic", "device": "AVD", "attempts": []}
    try:
        device.install(args.apk.resolve(), sdk / "build-tools/35.0.0", report)
        with (
            tempfile.TemporaryDirectory(dir=folder) as data,
            patch.dict(os.environ, ELINK_DATA_DIR=data),
        ):
            run_host(device, report)
        report["ok"] = True
    except Exception as exc:
        report["error"] = str(exc) if isinstance(exc, ValueError) else type(exc).__name__
        raise
    finally:
        write_json(output, report)
        print(output, flush=True)


if __name__ == "__main__":
    main()
