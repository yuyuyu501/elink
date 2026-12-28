"""Real TCP session negotiation with deterministic media lifecycle doubles."""

from __future__ import annotations

import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PySide6.QtCore import QObject, QTimer, Signal
from PySide6.QtNetwork import (
    QAbstractSocket,
    QHostAddress,
    QNetworkProxy,
    QNetworkProxyFactory,
    QTcpSocket,
)
from PySide6.QtWidgets import QApplication

from backend.platform import Platform, PlatformInfo
from frontend.desktop import discovery, paths
from frontend.desktop import settings as user_settings
from frontend.desktop.connection import PROTOCOL, DesktopConnection, picture_settings
from frontend.desktop.service import HostSettings, ViewerSettings
from frontend.desktop.settings import UiSettings, _merge

APP = QApplication.instance() or QApplication([])


def setUpModule():
    global _test_data, _test_environment
    _test_data = tempfile.TemporaryDirectory()
    _test_environment = patch.dict(os.environ, ELINK_DATA_DIR=_test_data.name)
    _test_environment.start()


def tearDownModule():
    _test_environment.stop()
    _test_data.cleanup()


def wait_until(predicate, timeout=3, detail=None):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        APP.processEvents()
        if predicate():
            return
        time.sleep(0.005)
    raise AssertionError(f"Timed out waiting for session state: {detail() if detail else ''}")


class Media(QObject):
    host_prepared = Signal()
    frame_ready = Signal(object)
    state_changed = Signal(str, str)

    def __init__(self):
        super().__init__()
        self.running = False
        self.starts = []
        self.mode = ""
        self.inject = False
        self.fail_next = False
        self.expected_stop = False

    def expect_stop(self, *, stop_media=True):
        self.expected_stop = True

    def start_host(self, settings, *, preferred_capture=False):
        self.expected_stop = False
        self.running, self.mode = True, "host"
        self.inject = settings.allow_inject
        self.starts.append(settings)
        if self.fail_next:
            self.fail_next = False
            QTimer.singleShot(0, lambda: self.state_changed.emit("error", "encoder unavailable"))
        else:
            QTimer.singleShot(0, self.host_prepared.emit)

    def start_viewer(self, settings):
        self.expected_stop = False
        self.running, self.mode = True, "viewer"
        self.starts.append(settings)
        QTimer.singleShot(0, lambda: self.frame_ready.emit(object()))

    def stop(self):
        if self.running:
            self.running, self.mode = False, ""
            QTimer.singleShot(0, lambda: self.state_changed.emit("idle", "stopped"))

    def set_host_control(self, enabled):
        self.inject = enabled


class ConnectionTests(unittest.TestCase):
    def setUp(self):
        # These two in-process doubles model a full Windows host/controller pair.
        if sys.platform != "win32":
            self.enterContext(
                patch(
                    "frontend.desktop.connection.detect",
                    return_value=PlatformInfo(Platform.WINDOWS, "x86_64"),
                )
            )
        self.host_media, self.viewer_media = Media(), Media()
        self.host = DesktopConnection(self.host_media, "host", HostSettings())
        self.viewer = DesktopConnection(self.viewer_media, "aaaaaaaa", HostSettings())
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict(os.environ, ELINK_DATA_DIR=str(self.root)))
        self.prompts = []
        self.choice = "control"
        self.remember = False

        def decide(request):
            self.prompts.append(request)
            if self.choice is not None:
                self.host.answer_share(request, self.choice, remember=self.remember)

        self.decide = decide
        self.host.approval_requested.connect(decide)
        self.assertTrue(self.host.start(0))
        self.assertTrue(self.viewer.start(0))
        self.peer = {
            "id": "host",
            "ip": "127.0.0.1",
            "session_port": self.host.server.serverPort(),
        }
        self.applied, self.errors, self.modes = [], [], []
        self.viewer.picture_applied.connect(self.applied.append)
        self.viewer.error.connect(self.errors.append)
        self.viewer.mode_applied.connect(self.modes.append)

    def tearDown(self):
        self.viewer.close()
        self.host.close()
        APP.processEvents()
        self.viewer.deleteLater()
        self.host.deleteLater()
        APP.processEvents()

    def connect(self, control=True):
        self.viewer.connect_peer(self.peer, ViewerSettings(), control)
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")

    def probe_socket(self):
        client = QTcpSocket()
        client.setProxy(QNetworkProxy(QNetworkProxy.ProxyType.NoProxy))
        client.connectToHost("127.0.0.1", self.peer["session_port"])
        self.assertTrue(client.waitForConnected(1000))
        self.addCleanup(client.abort)
        client.write(self.host._encode("probe", id="bbbbbbbb", target="host", session="cccccccc"))
        wait_until(client.canReadLine)
        return client, json.loads(bytes(client.readLine()))

    def hangup(self):
        self.viewer.disconnect()
        wait_until(lambda: self.host.phase == self.viewer.phase == "idle")

    def pending_request(self, control=True):
        self.choice = None
        self.viewer.connect_peer(self.peer, ViewerSettings(), control)
        wait_until(lambda: self.host.pending_share is not None)
        self.assertTrue(self.viewer.waiting_for_share)
        self.assertEqual(self.host.phase, "authorizing")
        self.assertIs(self.prompts[-1], self.host.pending_share)
        return self.host.pending_share

    def test_each_session_needs_confirmation_until_remembered_and_ignores_legacy_files(self):
        phases = []
        self.host.changed.connect(lambda: phases.append(self.host.phase))
        old = [self.root / "host" / "permissions", self.root / "viewer" / "permissions"]
        self.assertFalse(any(path.parent.exists() for path in old))
        with patch("backend.network_access.grant") as grant:
            self.connect()
            self.assertTrue(self.host_media.inject)
            self.host._send("remembered")
            self.host._send("mode", control=True)
            wait_until(lambda: bool(self.modes))
            self.hangup()
            self.assertEqual(user_settings.load_share_allowlist(), {})
            self.assertFalse(any(path.exists() for path in old))
            old[0].parent.mkdir(parents=True)
            old[0].write_bytes(b"corrupt legacy permissions")
            self.peer["ip"] = "localhost"
            self.remember = True
            self.connect(False)
            self.assertFalse(self.host_media.inject)
            self.hangup()
            self.assertEqual(user_settings.load_share_allowlist(), {"aaaaaaaa": "view"})
            self.peer["ip"] = "127.0.0.1"
            self.connect(False)
            self.assertFalse(self.host_media.inject)
            self.hangup()
            grant.assert_not_called()
        self.assertEqual(phases.count("authorizing"), 2)
        self.assertEqual([r.control for r in self.prompts], [True, False])
        self.assertFalse(self.errors)
        self.assertEqual(old[0].read_bytes(), b"corrupt legacy permissions")
        self.assertFalse(old[1].exists())

    def test_fixed_identity_survives_reconnect_without_reusing_session_or_expanding_access(self):
        viewer_root = self.root / "viewer"
        paths.ensure_dirs(viewer_root)
        with patch.object(discovery, "_machine_id", return_value="a" * 16):
            self.viewer.identity = discovery.load_device_id(viewer_root)
        self.choice, self.remember = "view", True
        self.connect(False)
        first = self.prompts[0]
        self.assertEqual(first.visitor, self.viewer.identity)
        self.assertEqual(first.session, self.viewer._session_id)
        self.hangup()
        with patch.object(discovery, "_machine_id", side_effect=AssertionError):
            self.viewer.identity = discovery.load_device_id(viewer_root)
        # Keep TCP on loopback but report a different peer address on the next connection.
        with patch.object(QTcpSocket, "peerAddress", return_value=QHostAddress("192.0.2.7")):
            self.connect(False)
        self.assertEqual(self.host._connection_context["peer"], "192.0.2.7")
        self.assertEqual(self.host._visitor, first.visitor)
        self.assertNotEqual(self.viewer._session_id, first.session)
        self.assertEqual(self.host._session_id, self.viewer._session_id)
        self.assertEqual(self.prompts, [first])
        self.assertFalse(self.host_media.inject)
        self.hangup()
        self.assertTrue(self.pending_request(True).control)
        self.hangup()
        self.viewer.identity = first.visitor + "b" * 16
        self.assertEqual(self.pending_request(False).visitor, self.viewer.identity)
        self.hangup()
        self.assertTrue(self.host.clear_share_allowlist())
        self.viewer.identity = discovery.load_device_id(viewer_root)
        self.assertEqual(self.pending_request(False).visitor, first.visitor)

    def test_watch_grant_prompts_for_control_and_control_does_not_expand_watch_requests(self):
        self.choice, self.remember = "view", True
        self.connect()
        self.assertFalse(self.host_media.inject or self.viewer._control)
        self.assertEqual(self.modes, [False])
        self.assertEqual(user_settings.load_share_allowlist(), {"aaaaaaaa": "view"})
        self.hangup()
        self.choice = "control"
        self.connect()
        self.assertTrue(self.host_media.inject)
        self.assertEqual(len(self.prompts), 2)
        self.hangup()
        with patch.object(user_settings, "remember_share") as save:
            for request, enabled in ((False, True), (True, True), (True, False)):
                self.host.host.allow_inject = enabled
                self.connect(request)
                self.assertEqual(self.host_media.inject, request and enabled)
                self.hangup()
            save.assert_not_called()
        self.assertEqual(len(self.prompts), 2)
        self.assertEqual(user_settings.load_share_allowlist(), {"aaaaaaaa": "control"})
        self.viewer.identity = "bbbbbbbb"
        self.connect(False)
        self.assertEqual(self.prompts[-1].visitor, "bbbbbbbb")
        self.assertEqual(len(self.prompts), 3)

    def test_waiting_is_busy_and_cancellation_invalidates_late_decisions(self):
        first = self.pending_request()
        self.assertTrue(self.host.busy and first.can_control)
        _, rejection = self.probe_socket()
        self.assertEqual(rejection["message"], "设备正在使用中")
        deadline = self.host._started
        for kind in ("request", "select", "active", "mode", "rtc", "ping"):
            self.host._message(dict(kind=kind, session=first.session, token=1, control=True))
        self.assertEqual(self.host._started, deadline)
        self.assertEqual(self.prompts, [first])
        self.assertFalse(self.host_media.starts or self.viewer_media.starts)
        self.hangup()
        current = self.pending_request()
        self.host.answer_share(first, "control", remember=True)
        self.assertIs(self.host.pending_share, current)
        self.assertFalse(self.host_media.starts)
        self.host.host.allow_inject = False
        self.host.answer_share(current, "control", remember=True)
        self.host.answer_share(current, "control", remember=True)
        wait_until(lambda: self.host.phase == self.viewer.phase == "active")
        self.assertEqual(len(self.host_media.starts), 1)
        self.assertFalse(self.host_media.inject or self.viewer._control)
        self.assertEqual(user_settings.load_share_allowlist(), {"aaaaaaaa": "view"})

    def test_refusal_timeout_and_late_click_do_not_change_existing_grant(self):
        self.assertTrue(user_settings.remember_share("aaaaaaaa", "view"))
        for action in ("deny", "tick", "late"):
            request = self.pending_request()
            if action != "deny":
                self.host._started -= 25
            if action == "tick":
                self.host._tick()
            else:
                self.host.answer_share(
                    request, "deny" if action == "deny" else "control", remember=True
                )
            wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
            self.assertEqual(
                self.errors.pop(),
                "被控端未允许共享桌面" if action == "deny" else "被控端 Elink 确认超时",
            )
            self.assertFalse(self.host_media.starts or self.viewer_media.starts)
            self.assertEqual(user_settings.load_share_allowlist(), {"aaaaaaaa": "view"})

    def test_pending_disconnect_and_separate_media_do_not_grant_access(self):
        request = self.pending_request()
        self.viewer.socket.abort()
        wait_until(lambda: self.host.phase == self.viewer.phase == "idle")
        self.host.answer_share(request, "control", remember=True)
        self.assertFalse(self.host_media.starts)
        request = self.pending_request()
        self.host_media.running = True
        self.host.answer_share(request, "control", remember=True)
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.assertTrue(self.host_media.running)
        self.assertFalse(self.host_media.expected_stop or self.host_media.starts)
        self.assertEqual(user_settings.load_share_allowlist(), {})

    def test_first_frame_required_and_clearing_cancels_pending_save(self):
        self.remember = True
        with patch.object(self.viewer, "_send", wraps=self.viewer._send) as send:
            self.viewer_media.frame_ready.disconnect(self.viewer.frame_presented)
            self.viewer.connect_peer(self.peer, ViewerSettings(), True)
            wait_until(lambda: self.viewer.phase == "receiving")
            self.assertEqual(user_settings.load_share_allowlist(), {})
            self.assertFalse(any(call.args[0] == "active" for call in send.call_args_list))
            with self.assertRaisesRegex(ValueError, "首帧确认"):
                self.host._message(
                    dict(kind="active", id="bbbbbbbb", session=self.host._session_id)
                )
            self.assertTrue(self.host.clear_share_allowlist())
            self.viewer.frame_presented(None)
            wait_until(lambda: self.host.phase == "active")
        self.assertEqual(user_settings.load_share_allowlist(), {})
        self.hangup()
        self.host_media.fail_next = True
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        wait_until(lambda: self.errors and self.host.phase == self.viewer.phase == "idle")
        self.assertEqual(user_settings.load_share_allowlist(), {})

    def test_failed_save_warns_once_and_does_not_cache_permission(self):
        self.remember = True
        warnings = []
        self.host.share_warning.connect(warnings.append)
        with patch.object(user_settings, "remember_share", return_value=False) as save:
            self.connect()
            self.viewer.configure({"width": 1280, "height": 720, "fps": 30, "bitrate_kbps": 4000})
            wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
            save.assert_called_once_with("aaaaaaaa", "control")
        self.assertEqual(warnings, ["本次已允许，未能记住此设备"])
        self.hangup()
        self.pending_request()
        self.assertEqual(len(self.prompts), 2)

    def test_clear_ends_automatic_but_not_manually_approved_session(self):
        self.remember = True
        self.connect()
        self.assertTrue(self.host.clear_share_allowlist())
        self.assertEqual(self.host.phase, "active")
        self.hangup()
        self.connect()
        self.hangup()
        self.connect()
        self.assertEqual(len(self.prompts), 2)
        with patch.object(user_settings, "clear_share_allowlist", return_value=False):
            self.assertFalse(self.host.clear_share_allowlist())
            self.assertEqual(self.host.phase, "active")
        self.assertTrue(self.host.clear_share_allowlist())
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.pending_request()
        self.assertEqual(len(self.prompts), 3)

    def test_view_only_and_disabled_input_cannot_be_upgraded(self):
        for limit in ("watch", "input"):
            with self.subTest(limit=limit):
                self.host.host.allow_inject = limit != "input"
                self.connect(limit == "input")
                self.assertFalse(self.host_media.inject or self.viewer._control)
                self.assertFalse(self.viewer_media.starts[-1].control_enabled)
                self.viewer._send("mode", control=True)
                count = len(self.modes)
                wait_until(lambda: len(self.modes) > count)
                self.assertFalse(self.modes[-1] or self.host_media.inject)
                self.hangup()

    def test_probe_is_signaling_only_and_releases_immediately(self):
        with patch.object(user_settings, "load_share_allowlist") as read:
            client, ack = self.probe_socket()
            read.assert_not_called()
        self.assertFalse(self.prompts)
        self.assertEqual(ack["kind"], "probe_ack")
        self.assertEqual((ack["target"], ack["session"]), ("bbbbbbbb", "cccccccc"))
        self.assertIn("host", ack["roles"])
        client.write(self.host._encode("bye", id="bbbbbbbb", target="host", session="cccccccc"))
        wait_until(client.canReadLine)
        self.assertEqual(json.loads(bytes(client.readLine()))["kind"], "bye_ack")
        self.assertFalse(self.host.busy)
        self.assertFalse(self.host_media.starts or self.host_media.expected_stop)
        self.connect(False)
        self.assertFalse(self.host_media.inject)
        _, rejection = self.probe_socket()
        self.assertEqual(rejection["kind"], "error")
        self.assertEqual(self.host.phase, "active")
        self.assertEqual(len(self.host_media.starts), 1)

    def test_cancel_and_timeout_never_start_media(self):
        client, _ = self.probe_socket()
        client.abort()
        wait_until(lambda: not self.host.busy)
        client, _ = self.probe_socket()
        self.host._started -= 6
        self.host._tick()
        self.assertFalse(self.host.busy or self.host_media.starts)

    def test_capture_failure_is_terminal_and_preserves_original_detail(self):
        detail = "DXGI DuplicateOutput 0x887A0004"

        def fail_capture(settings):
            self.host_media.running = True
            self.host_media.failure_message = detail
            self.host_media.failure_details = {"type": "CaptureError", "detail": detail}
            self.host._codec_enabled = True
            self.host_media.state_changed.emit("error", "track ended")

        with patch.object(self.host_media, "start_host", side_effect=fail_capture) as start:
            self.viewer.connect_peer(self.peer, ViewerSettings(), True)
            wait_until(lambda: self.errors and self.host.phase == self.viewer.phase == "idle")
            start.assert_called_once()
            self.assertEqual(self.errors, [detail])
            self.assertFalse(self.host_media.running)

    def test_session_bypasses_application_proxy_before_listen_and_connect(self):
        if QNetworkProxyFactory.usesSystemConfiguration():
            self.addCleanup(QNetworkProxyFactory.setUseSystemConfiguration, True)
        else:
            self.addCleanup(QNetworkProxy.setApplicationProxy, QNetworkProxy.applicationProxy())
        types = QNetworkProxy.ProxyType
        connect = QTcpSocket.connectToHost

        def check_connect(sock, *args):
            self.assertEqual(sock.proxy().type(), types.NoProxy)
            return connect(sock, *args)

        with socket.socket() as proxy, patch.object(QTcpSocket, "connectToHost", check_connect):
            proxy.bind(("127.0.0.1", 0))
            proxy.listen()
            proxy.setblocking(False)
            for kind in (types.HttpProxy, types.Socks5Proxy, types.NoProxy):
                with self.subTest(proxy=kind):
                    QNetworkProxy.setApplicationProxy(QNetworkProxy(kind, *proxy.getsockname()))
                    self.host.server.close()
                    self.assertEqual(self.host.server.proxy().type(), types.NoProxy)
                    self.assertTrue(self.host.start(0))
                    self.peer["session_port"] = self.host.server.serverPort()
                    self.connect()
                    self.assertEqual(self.host_media.error_context["proxy_type"], "NoProxy")
                    self.assertEqual(
                        self.viewer_media.error_context["peer_port"], self.peer["session_port"]
                    )
                    self.viewer.disconnect()
                    wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
                    self.assertEqual(QNetworkProxy.applicationProxy().type(), kind)
                    with self.assertRaises(BlockingIOError):
                        proxy.accept()

    def test_endpoint_survives_close_and_is_reset_before_next_connection(self):
        self.connect()
        local_port = self.viewer.socket.localPort()
        self.assertEqual(self.host_media.error_context["peer_port"], local_port)
        with patch("frontend.desktop.connection.save_error", return_value="test") as report:
            self.host.socket.abort()
            wait_until(lambda: bool(self.errors))
            context = next(
                call.kwargs["context"]
                for call in report.call_args_list
                if call.kwargs["context"]["role"] == "viewer"
            )
        self.assertEqual(context["phase"], "active")
        self.assertEqual(context["socket_error"], "RemoteHostClosedError")
        self.assertEqual(context["peer"], self.peer["ip"])
        self.assertEqual(context["peer_port"], self.peer["session_port"])
        self.assertEqual(context["local_ip"], "127.0.0.1")
        self.assertEqual(context["local_port"], local_port)
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        other = {**self.peer, "ip": "192.0.2.10", "session_port": 49321}
        with (
            patch.object(QTcpSocket, "connectToHost"),
            patch("frontend.desktop.connection.save_error", return_value="test") as report,
        ):
            self.viewer.connect_peer(other, ViewerSettings(), True)
            self.viewer.socket.errorOccurred.emit(
                QAbstractSocket.SocketError.ConnectionRefusedError
            )
            context = report.call_args.kwargs["context"]
        self.assertEqual(context["phase"], "connecting")
        self.assertEqual(context["peer"], other["ip"])
        self.assertEqual(context["target_port"], other["session_port"])
        self.assertEqual(context["socket_error"], "ConnectionRefusedError")
        self.assertNotIn("local_port", context)

    def test_idle_listener_does_not_start_media_and_connection_starts_both_sides(self):
        self.assertFalse(self.host_media.starts)
        self.connect()
        self.assertTrue(self.host_media.inject)
        self.assertEqual(self.host_media.starts[0].transport, "webrtc")
        self.assertEqual(self.viewer_media.starts[0].transport, "webrtc")
        self.assertEqual(len(self.applied), 1)

    def test_watch_downgrade_reaches_active_and_pending_picture(self):
        self.connect(True)
        self.assertTrue(self.viewer._viewer.control_enabled)
        self.viewer.set_control(False)
        self.assertFalse(self.viewer._viewer.control_enabled)
        pending = ViewerSettings(control_enabled=True)
        self.viewer._live = {"viewer": pending}
        wait_until(lambda: self.modes == [False])
        self.assertFalse(self.viewer._viewer.control_enabled)
        self.assertFalse(pending.control_enabled)
        self.assertFalse(self.host_media.inject)

    def test_watch_cannot_upgrade_on_either_peer(self):
        self.connect(False)
        self.assertFalse(self.host_media.inject)
        self.viewer.set_control(True)
        self.assertEqual(self.modes, [False])
        self.viewer._send("mode", control=True)
        wait_until(lambda: self.modes == [False, False])
        self.host._send("mode", control=True)
        wait_until(lambda: len(self.modes) == 3)
        self.assertFalse(self.viewer._control or self.modes[-1])
        self.assertFalse(self.host_media.inject)
        self.assertEqual(len(self.host_media.starts), 1)

    def test_input_switch_is_checked_again_on_reconnect(self):
        self.connect()
        self.assertTrue(self.host_media.inject)
        self.hangup()
        self.host.host.allow_inject = False
        self.connect()
        self.assertFalse(self.host_media.inject)

    def test_unsupported_handshake_closes_without_request_or_media(self):
        sock = QTcpSocket()
        self.addCleanup(sock.abort)
        sock.connectToHost("127.0.0.1", self.peer["session_port"])
        self.assertTrue(sock.waitForConnected(1000))
        sock.write(
            self.host._encode("secure", id="aaaaaaaa", target="host", session="bbbbbbbb", pair=True)
        )
        wait_until(sock.canReadLine)
        self.assertEqual(json.loads(bytes(sock.readLine()))["kind"], "error")
        wait_until(lambda: not self.host.busy)
        self.assertFalse(self.host_media.starts)

    def test_picture_restart_preserves_session_and_commits_after_frames(self):
        from frontend.desktop.paths import error_dir

        reports = set(error_dir().glob("*.txt"))
        self.connect()
        old_socket = self.viewer.socket
        picture = {"width": 1280, "height": 720, "fps": 60, "bitrate_kbps": 6500}
        self.viewer.configure(picture)
        wait_until(lambda: len(self.applied) == 2)
        self.assertEqual(self.applied[-1], picture)
        self.assertIs(self.viewer.socket, old_socket)
        self.assertEqual(len(self.host_media.starts), 2)
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        new_reports = set(error_dir().glob("*.txt")) - reports
        self.assertFalse(
            new_reports, "\n".join(path.read_text(encoding="utf-8") for path in new_reports)
        )

    def test_host_is_marked_before_viewer_closes_and_restart_waits_for_host_worker(self):
        self.connect()
        original_stop = self.viewer_media.stop
        checked = []

        def stop_viewer():
            checked.append(self.host_media.expected_stop)
            original_stop()

        with patch.object(self.viewer_media, "stop", side_effect=stop_viewer):
            self.viewer.configure({"width": 1280, "height": 720, "fps": 120, "bitrate_kbps": 4000})
            wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        self.assertTrue(checked)
        self.assertTrue(all(checked))
        self.assertFalse(self.errors)

    def test_invalid_picture_does_not_stop_current_session(self):
        self.connect()
        self.viewer.configure({"width": 0})
        self.assertTrue(self.errors)
        self.assertEqual(self.viewer.phase, "active")
        self.assertEqual(len(self.host_media.starts), 1)

    def test_remote_protocol_error_is_kept_when_peer_closes_immediately(self):
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        sock = self.viewer.socket
        message = self.viewer._encode("error", message="远端编码器初始化失败")
        with (
            patch.object(sock, "bytesAvailable", return_value=len(message)),
            patch.object(
                self.viewer, "_read", side_effect=lambda: self.viewer._message(json.loads(message))
            ),
        ):
            self.viewer._socket_error(sock, QAbstractSocket.SocketError.RemoteHostClosedError)
            self.viewer._flush_remote_close(sock)
            self.viewer._finish_remote_close()
        self.assertIn("远端编码器初始化失败", self.errors)
        self.assertNotIn("对端已关闭会话连接", self.errors)

    def test_remote_host_closed_without_final_frame_keeps_generic_message(self):
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        sock = self.viewer.socket
        self.viewer._socket_error(sock, QAbstractSocket.SocketError.RemoteHostClosedError)
        self.viewer._flush_remote_close(sock)
        self.viewer._finish_remote_close()
        self.assertIn("对端已关闭会话连接", self.errors)

    def test_busy_host_rejection_reaches_viewer(self):
        self.host.phase = "active"
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        wait_until(lambda: bool(self.errors))
        self.assertIn("设备正在使用中", self.errors)
        self.assertNotIn("对端已关闭会话连接", self.errors)

    def test_picture_applies_50_mbps_to_both_sides(self):
        self.connect()
        picture = {"width": 1920, "height": 1080, "fps": 90, "bitrate_kbps": 50000}
        self.viewer.configure(picture)
        wait_until(lambda: len(self.applied) == 2)
        self.assertEqual(self.applied[-1], picture)
        self.assertEqual(self.host_media.starts[-1].bitrate_kbps, 50000)
        self.assertEqual(self.viewer_media.starts[-1].stream_bitrate_kbps, 50000)
        self.assertFalse(self.errors)

    def test_delayed_idle_from_previous_pipeline_does_not_stop_current_media(self):
        self.connect()
        self.viewer._service_state("idle", "previous pipeline stopped")
        self.viewer._tick()
        self.assertEqual(self.viewer.phase, "active")
        self.assertFalse(self.errors)
        self.viewer_media.running = False
        self.viewer._tick()
        self.assertEqual(self.viewer.phase, "stopping")

    def test_failed_update_rolls_back_previous_picture(self):
        self.connect()
        original = self.applied[-1]
        self.host_media.fail_next = True
        self.viewer.configure({"width": 1280, "height": 720, "fps": 60, "bitrate_kbps": 6500})
        wait_until(lambda: len(self.applied) == 2)
        self.assertEqual(self.applied[-1], original)
        self.assertTrue(self.errors)
        self.assertEqual(self.host_media.starts[-1].width, original["width"])

    def test_viewer_waits_for_bye_ack_but_host_stops_capture_immediately(self):
        self.connect(False)
        with patch.object(
            self.viewer_media, "expect_stop", wraps=self.viewer_media.expect_stop
        ) as stop:
            self.viewer.disconnect()
            stop.assert_called_once_with(stop_media=False)
            wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
            stop.assert_called_with()
            self.assertFalse(self.viewer_media.running)
        self.connect(False)
        with patch.object(
            self.host_media, "expect_stop", wraps=self.host_media.expect_stop
        ) as stop:
            self.host.disconnect()
            stop.assert_called_once_with(stop_media=True)
            wait_until(lambda: self.viewer.phase == self.host.phase == "idle")

    def test_disconnect_releases_media_and_listener_accepts_next_connection(self):
        self.connect()
        self.viewer.disconnect()
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.assertFalse(self.host_media.running)
        self.assertFalse(self.viewer_media.running)
        self.assertTrue(self.host.server.isListening())
        self.connect(False)

    def test_remote_failure_links_local_diagnostic_without_sending_stderr(self):
        from frontend.desktop import error_report
        from frontend.desktop.paths import error_dir

        self.connect()
        try:
            raise OSError(22, "host source failure")
        except OSError as exc:
            exc.process_diagnostics = {"exit_code": 22, "stderr": "host stderr"}
            self.host_media.failure_id = error_report.save_error(exc)
            self.host_media.failure_message = str(exc)
            self.host_media.failure_details = error_report.error_details(exc)
        with patch.object(
            self.viewer, "_remote_failure", wraps=self.viewer._remote_failure
        ) as receive:
            self.host_media.state_changed.emit("error", self.host_media.failure_message)
            wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        message = receive.call_args.args[0]
        self.assertEqual(message["diagnostic"], {"type": "OSError", "code": "unknown"})
        self.assertNotIn("host stderr", json.dumps(message))
        self.assertEqual(self.viewer.fault_id, self.host_media.failure_id)
        reports = "\n".join(path.read_text(encoding="utf-8") for path in error_dir().glob("*.txt"))
        self.assertIn('"remote"', reports)
        self.assertIn("host source failure", reports)
        self.assertIn("host stderr", reports)

    def test_either_side_and_simultaneous_close_are_normal_and_reconnectable(self):
        from frontend.desktop.paths import error_dir

        reports = set(error_dir().glob("*.txt"))
        host_errors = []
        self.host.error.connect(host_errors.append)
        for initiator in ("host", "viewer", "both"):
            self.connect()
            session_id = self.viewer._session_id
            self.assertTrue(session_id)
            self.assertEqual(session_id, self.host._session_id)
            if initiator in ("viewer", "both"):
                self.viewer.disconnect()
            if initiator in ("host", "both"):
                self.host.disconnect()
            # Late media errors during an acknowledged shutdown are expected.
            for connection in (self.viewer, self.host):
                if connection.phase == "stopping":
                    connection._service_state("error", "closed")
            wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
            self.assertFalse(self.viewer_media.running or self.host_media.running)
        self.assertFalse(self.errors or host_errors)
        self.assertEqual(set(error_dir().glob("*.txt")), reports)

    def test_cancel_while_connecting_or_updating_does_not_restart_media(self):
        from frontend.desktop.paths import error_dir

        reports = set(error_dir().glob("*.txt"))
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.connect()
        self.viewer.configure({"width": 1280, "height": 720, "fps": 120, "bitrate_kbps": 6500})
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        starts = len(self.host_media.starts)
        for _ in range(5):
            APP.processEvents()
        self.assertEqual(len(self.host_media.starts), starts)
        self.assertEqual(set(error_dir().glob("*.txt")), reports)
        self.assertFalse(self.errors)

    def test_unexpected_socket_loss_is_reported_and_old_session_messages_are_ignored(self):
        self.connect()
        self.viewer._message({"kind": "bye", "session": "old-session"})
        self.assertEqual(self.viewer.phase, "active")
        self.viewer.socket.abort()
        wait_until(lambda: self.host.phase == self.viewer.phase == "idle")
        self.assertTrue(self.viewer.fault_id or self.host.fault_id)

    def test_wrong_target_is_rejected_without_starting_media(self):
        with patch.object(user_settings, "load_share_allowlist") as read:
            self.viewer.connect_peer({**self.peer, "id": "wrong"}, ViewerSettings(), True)
            wait_until(lambda: bool(self.errors))
            read.assert_not_called()
        self.assertFalse(self.host_media.starts)

    def test_busy_host_rejects_second_connection(self):
        self.connect()
        active_socket = self.host.socket
        other = DesktopConnection(Media(), "other", HostSettings())
        errors = []
        other.error.connect(errors.append)
        try:
            other.connect_peer(self.peer, ViewerSettings(), True)
            wait_until(lambda: bool(errors))
            self.assertIn("设备正在使用中", errors)
            self.assertIs(self.host.socket, active_socket)
            self.assertEqual(self.host.phase, "active")
            self.assertTrue(self.host_media.running)
            self.assertEqual(len(self.host_media.starts), 1)
        finally:
            other.close()
            other.deleteLater()

    def test_media_becoming_busy_after_accept_rejects_only_the_pending_request(self):
        with patch.object(self.viewer, "_send_request") as send:
            self.viewer.connect_peer(self.peer, ViewerSettings(), False)
            wait_until(lambda: send.called)
        self.host_media.running = True
        self.viewer._send_request()
        wait_until(lambda: self.errors or self.host_media.starts)
        self.assertIn("设备正在使用中", self.errors)
        self.assertTrue(self.host_media.running)
        self.assertFalse(self.host_media.expected_stop or self.host_media.starts)
        self.assertIsNone(self.host.socket)
        self.assertEqual(self.host.phase, "idle")

    def test_malformed_frame_after_accept_does_not_stop_a_separate_stream(self):
        client = QTcpSocket()
        client.setProxy(QNetworkProxy(QNetworkProxy.ProxyType.NoProxy))
        self.addCleanup(client.abort)
        client.connectToHost("127.0.0.1", self.peer["session_port"])
        wait_until(lambda: self.host.phase == "connecting")
        self.host_media.running = True
        client.write(b"{}\n")
        wait_until(lambda: self.host.socket is None)
        self.assertTrue(self.host_media.running)
        self.assertFalse(self.host_media.expected_stop or self.host_media.starts)

    def test_fragmented_request_and_invalid_message_cleanup(self):
        with patch.object(self.viewer, "_send_request") as send:
            self.viewer.connect_peer(self.peer, ViewerSettings(), False)
            wait_until(lambda: send.called)
        sock = self.viewer.socket
        payload = self.viewer._encode(
            "request",
            id=self.viewer.identity,
            session=self.viewer._session_id,
            target=self.host.identity,
            control=False,
            transport="webrtc",
            picture={"width": 1280, "height": 720, "fps": 30, "bitrate_kbps": 4000},
        )
        sock.write(payload[:18])
        wait_until(lambda: bool(self.host._buffer))
        self.assertFalse(self.host_media.starts)
        sock.write(payload[18:])
        wait_until(lambda: bool(self.host_media.starts))
        sock.write(b"not json\n")
        wait_until(lambda: self.host.phase == "idle")
        self.assertFalse(self.host_media.running)

    def test_srt_only_peer_is_rejected_before_media_starts(self):
        sock = QTcpSocket()
        sock.connectToHost("127.0.0.1", self.peer["session_port"])
        wait_until(lambda: self.host.socket is not None)
        sock.write(
            DesktopConnection._encode(
                "request",
                id="legacy",
                target="host",
                control=False,
                transport="srt",
                picture={"width": 1280, "height": 720, "fps": 30, "bitrate_kbps": 4000},
            )
        )
        wait_until(lambda: self.host.phase == "idle" and sock.canReadLine())
        replies = [json.loads(line) for line in bytes(sock.readAll()).splitlines()]
        reply = next(item for item in replies if item["kind"] == "error")
        self.assertIn("WebRTC", reply["message"])
        self.assertFalse(self.prompts)
        self.assertFalse(self.host_media.starts)
        sock.abort()

    def test_timeout_stops_both_sides(self):
        self.connect()
        self.viewer._last_rx = time.monotonic() - 60
        self.viewer._tick()
        wait_until(lambda: self.host.phase == self.viewer.phase == "idle")
        self.assertTrue(any("超时" in error for error in self.errors))
        self.assertTrue(self.viewer.fault_id)
        self.assertEqual(self.host.fault_id, self.viewer.fault_id)
        from frontend.desktop.paths import error_dir

        text = "\n".join(path.read_text(encoding="utf-8") for path in error_dir().glob("*.txt"))
        self.assertIn('"source": "remote:viewer"', text)
        self.assertNotIn(f'"source": "remote:{self.viewer.identity}"', text)

    def test_recovery_starts_a_new_fault_after_rollback(self):
        from frontend.desktop.paths import error_dir

        self.connect()
        self.host_media.fail_next = True
        picture = {"width": 1280, "height": 720, "fps": 30, "bitrate_kbps": 4000}
        self.viewer.configure(picture)
        wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        previous_reports = set(error_dir().glob("*.txt"))
        self.assertEqual(self.host.fault_id, "")
        self.assertEqual(self.viewer.fault_id, "")
        self.assertEqual(self.host._fault_source, "local")
        self.viewer._last_rx = time.monotonic() - 60
        self.viewer._tick()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.assertEqual(len(set(error_dir().glob("*.txt")) - previous_reports), 1)

    def test_failed_start_releases_both_sides(self):
        self.host_media.fail_next = True
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        wait_until(lambda: self.host.phase == self.viewer.phase == "idle")
        self.assertTrue(self.errors)
        self.assertFalse(self.host_media.running)


class SettingsAndTransportTests(unittest.TestCase):
    def test_saved_disabled_input_preferences_and_decoder_are_migrated(self):
        from frontend.desktop.settings import load

        with patch(
            "frontend.desktop.settings._read",
            return_value={
                "host": {"clipboard_enabled": False, "gamepad_enabled": False},
                "viewer": {
                    "clipboard_enabled": False,
                    "gamepad_enabled": False,
                    "decoder": "h264_pyav",
                    "codec_preferences": {"peer": {"codec": "h264", "decoder": "h264_pyav"}},
                    "protocol_preferences": {"peer": "srt", "invalid": "other"},
                },
            },
        ):
            host, viewer = load()
        self.assertTrue(host.clipboard_enabled and host.gamepad_enabled)
        self.assertTrue(viewer.clipboard_enabled and viewer.gamepad_enabled)
        self.assertEqual(viewer.decoder, "h264")
        self.assertEqual(viewer.codec_preferences["peer"], {"codec": "h264", "decoder": "h264"})
        self.assertEqual(viewer.transport, "webrtc")
        self.assertFalse(hasattr(viewer, "protocol_preferences"))

    def test_legacy_upscale_fields_are_removed_when_settings_are_saved(self):
        from frontend.desktop import settings

        picture = {"width": 2560, "height": 1440, "fps": 120, "bitrate_kbps": 30000}
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "desktop.json"
            path.write_text(
                json.dumps(
                    {
                        "viewer": {
                            "sr_enabled": True,
                            "sr_percent": 50,
                            "picture_preferences": {
                                "peer": {**picture, "sr_mode": "rtx", "sr_percent": 50}
                            },
                            "codec_preferences": {"peer": {"codec": "hevc"}},
                        }
                    }
                ),
                encoding="utf-8",
            )
            with patch.object(settings, "settings_file", return_value=path):
                host, viewer = settings.load()
                device = settings.for_device(viewer, "peer")
                self.assertEqual(
                    (
                        device.stream_width,
                        device.stream_height,
                        device.stream_fps,
                        device.stream_bitrate_kbps,
                    ),
                    (2560, 1440, 120, 30000),
                )
                settings.save(host, viewer)
            saved = json.loads(path.read_text(encoding="utf-8"))["viewer"]
            self.assertNotIn("sr_enabled", saved)
            self.assertEqual(saved["picture_preferences"]["peer"], picture)
            self.assertEqual(saved["codec_preferences"]["peer"], {"codec": "hevc"})

    def test_legacy_switches_are_ignored(self):
        settings = _merge(
            UiSettings, {"allow_discovery": False, "auto_host": True, "close_to_tray": True}
        )
        self.assertTrue(settings.close_to_tray)
        self.assertFalse(hasattr(settings, "allow_discovery"))

    def test_invalid_picture_values_are_rejected(self):
        picture = {"width": 1920, "height": 1080, "fps": 30, "bitrate_kbps": 4000}
        for update in (
            {"fps": float("nan")},
            {"width": 321},
            {"height": True},
            {"bitrate_kbps": "4000"},
        ):
            with self.assertRaises(ValueError):
                picture_settings({**picture, **update})

    def test_picture_accepts_120_fps_and_rejects_out_of_range(self):
        picture = {"width": 1920, "height": 1080, "fps": 120, "bitrate_kbps": 4000}
        self.assertEqual(picture_settings(picture)["fps"], 120)
        for value in (4, 121, float("inf")):
            with self.assertRaises(ValueError):
                picture_settings({**picture, "fps": value})

    def test_picture_bitrate_range_preserves_legacy_minimum(self):
        picture = {"width": 1920, "height": 1080, "fps": 30, "bitrate_kbps": 50000}
        for value in (300, 1000, 50000):
            self.assertEqual(
                picture_settings({**picture, "bitrate_kbps": value})["bitrate_kbps"], value
            )
        for value in (299, 50001, float("inf")):
            with self.assertRaises(ValueError):
                picture_settings({**picture, "bitrate_kbps": value})


class CapableMedia(Media):
    capabilities_changed = Signal()
    codec_validated = Signal(int, str)

    def __init__(self):
        super().__init__()
        self.codec_capabilities = {
            "encoders": {
                name: {"codec": codec, "state": "available"}
                for name, codec in (
                    ("h264_nvenc", "h264"),
                    ("libx264", "h264"),
                    ("libx265", "hevc"),
                    ("av1_nvenc", "av1"),
                )
            },
            "decoders": {
                name: {"codec": codec, "state": "available"}
                for name, codec in (
                    ("h264_qsv", "h264"),
                    ("h264", "h264"),
                    ("hevc", "hevc"),
                    ("av1", "av1"),
                )
            },
        }
        self.known_capabilities = self.codec_capabilities
        self.validation_failure = None
        self.validations = []
        self.delay_validation = False

    def refresh_codecs(self, _path="ffmpeg", *, refresh=False):
        if self.codec_capabilities is None:
            self.codec_capabilities = self.known_capabilities
        QTimer.singleShot(0, self.capabilities_changed.emit)

    def validate_codec(self, revision, kind, selection, picture, path):
        self.validations.append((revision, kind, dict(selection), dict(picture)))
        reason = (
            "hardware unavailable" if self.validation_failure == (kind, selection[kind]) else ""
        )
        if not self.delay_validation:
            QTimer.singleShot(0, lambda: self.codec_validated.emit(revision, reason))

    def cancel_codec_validation(self, **_):
        pass

    def start_viewer(self, settings):
        if self.fail_next:
            self.fail_next = False
            self.running, self.mode = True, "viewer"
            self.starts.append(settings)
            QTimer.singleShot(
                0, lambda: self.state_changed.emit("error", "decoder failed after preflight")
            )
        else:
            super().start_viewer(settings)


class CodecConnectionTests(unittest.TestCase):
    connect = ConnectionTests.connect
    tearDown = ConnectionTests.tearDown

    def setUp(self):
        with patch(f"{__name__}.Media", CapableMedia):
            ConnectionTests.setUp(self)

    def mobile_request(self, kind="request", *, legacy=None, touch_available=False):
        probe = self.enterContext(
            patch.object(
                self.host_media, "mobile_touch_available", create=True, return_value=touch_available
            )
        )
        path = Path(__file__).resolve().parents[1] / "protocol/fixtures/v1.json"
        samples = json.loads(path.read_text(encoding="utf-8"))["mobile"]
        self.host.identity = "aaaaaaaa"
        client = QTcpSocket()
        client.setProxy(QNetworkProxy(QNetworkProxy.ProxyType.NoProxy))
        client.connectToHost("127.0.0.1", self.peer["session_port"])
        self.addCleanup(client.abort)
        wait_until(lambda: self.host.phase == "connecting")
        sent = self.enterContext(patch.object(self.host, "_send"))
        request = samples[kind] if legacy is None else dict(samples[kind], pinned=legacy)
        self.choice = None
        self.host._message(request)
        self.assertEqual(self.host.phase, "authorizing")
        self.assertEqual(len(self.prompts), 1)
        self.host._message(request)
        self.host._message(samples["select"])
        self.assertEqual(len(self.prompts), 1)
        sent.assert_not_called()
        self.assertFalse(self.host_media.inject or self.host_media.starts)
        self.host.answer_share(self.prompts[0], "control", remember=self.remember)
        oversized = dict(samples["select"]["picture"], fps=60)
        with self.assertRaises(ValueError):
            self.host._message(dict(samples["select"], picture=oversized))
        if kind == "video_request":
            caps = next(
                call.kwargs for call in sent.call_args_list if call.args[0] == "capabilities"
            )
            self.assertTrue(caps["mobile_video_v1"])
            self.assertEqual(
                list(caps["mobile_formats"]), samples["video_capabilities"]["mobile_formats"]
            )
            self.assertFalse(caps["live_settings"])
            self.host._message(samples["video_select"])
        elif kind == "high_request":
            capability = next(
                call.kwargs for call in sent.call_args_list if call.args[0] == "capabilities"
            )
            self.assertEqual(
                capability["mobile_avc_levels"], samples["high_capabilities"]["mobile_avc_levels"]
            )
            with self.assertRaises(ValueError):
                self.host._message(dict(samples["high_select"], mobile_avc_level=53))
            self.host._message(samples["high_select"])
        else:
            self.host._message(samples["select"])
        wait_until(lambda: any(call.args[0] == "ready" for call in sent.call_args_list))
        ready = next(call.kwargs for call in sent.call_args_list if call.args[0] == "ready")
        self.assertTrue(ready["mobile_session_v1"])
        requested_touch = request.get("mobile_touch_v1", False) and ready["control"]
        self.assertEqual(ready["mobile_touch_v1"], requested_touch and touch_available)
        self.assertEqual(probe.called, requested_touch)
        self.assertEqual(ready["text_input"], ready["control"])
        self.assertFalse(ready["live_settings"])
        settings = self.host_media.starts[-1]
        self.assertTrue(settings.mobile_session)
        self.assertEqual(settings.mobile_avc_level, ready.get("mobile_avc_level", 31))
        self.assertEqual(
            ready.get("mobile_avc_level"), 52 if kind in ("high_request", "video_request") else None
        )
        self.assertEqual(settings.mobile_audio, samples[kind].get("mobile_audio_v1", False))
        self.assertFalse(
            settings.allow_inject or settings.clipboard_enabled or settings.gamepad_enabled
        )
        with self.assertRaises(ValueError):
            self.host._message(samples["active"])
        with patch.object(self.host_media, "receive_rtc", create=True):
            self.host._message(
                dict(samples["active"], kind="rtc", description={"type": "answer", "sdp": "v=0"})
            )
        for revision in (None, False, True, 0, 2):
            self.host._message(dict(samples["active"], revision=revision))
            self.assertEqual(self.host.phase, "preparing")
        with self.assertRaises(ValueError):
            self.host._message(dict(samples["active"], target="dddddddd"))
        self.assertEqual(user_settings.load_share_allowlist(), {})
        self.host._message(samples["active"])
        self.assertEqual(self.host.phase, "active")
        return samples, ready["control"]

    def video_request(self):
        media = self.host_media
        media.mobile_picture = lambda p: p
        media.capture_backends = ("auto", "dxgi", "wgc")
        media.actual_capture = "wgc"
        self.enterContext(patch.object(media, "update_live", create=True))
        self.enterContext(patch.object(media, "confirm_mobile_video", create=True))
        samples, _ = self.mobile_request("video_request")
        self.assertEqual(media.starts[-1].mobile_video_revision, 1)
        self.assertTrue(media.validations[-1][3]["mobile_video_v1"])
        return samples

    def test_mobile_video_update_checks_same_format_sequence_and_capture(self):
        samples = self.video_request()
        msg = samples["video_change"]
        media = self.host_media
        self.host._message(dict(msg, revision=0))
        self.host._message(dict(msg, seq=True))
        media.update_live.assert_not_called()
        self.host._message(msg)
        self.host._message(msg)
        media.update_live.assert_called_once_with(
            1, msg["picture"], msg["selection"], capture_backend="dxgi"
        )
        media.actual_capture = "dxgi"
        self.host._live_updated(1, "")
        self.host._message(msg)
        self.assertEqual(self.host.phase, "active")
        media.confirm_mobile_video.assert_called_once_with(1, 1)
        reply = self.host._send.call_args.kwargs
        for key in ("picture", "selection", "capture_backend", "capture_actual", "seq", "message"):
            self.assertEqual(reply[key], samples["video_applied"][key])
        for n, invalid in enumerate(
            (
                dict(capture_backend="gdi"),
                dict(selection=samples["av1_select"]["selection"]),
                dict(selection=dict(msg["selection"], encoder="h264_qsv")),
            ),
            2,
        ):
            self.host._message(dict(msg, seq=n, **invalid))
            self.assertTrue(self.host._send.call_args.kwargs["message"])
        media.update_live.assert_called_once()
        self.assertEqual(len(media.starts), 1)

    def test_mobile_video_preflight_failure_retains_stream_and_next_revision(self):
        samples = self.video_request()
        media = self.host_media
        media.validation_failure = ("encoder", "av1_nvenc")
        self.host._message(samples["av1_select"])
        wait_until(lambda: self.host.phase == "active")
        self.assertEqual(self.host._send.call_args.args[0], "candidate_failed")
        self.assertEqual(self.host._selection, samples["video_select"]["selection"])
        self.assertEqual(self.host._mobile_level, 52)
        self.assertTrue(media.running and media.inject)
        media.confirm_mobile_video.assert_called_once_with(2, 0)
        self.host._message(samples["video_stopped"])
        self.host._message(dict(samples["picture_change"], revision=2))
        media.update_live.assert_called_once()
        self.assertEqual(len(media.starts), 1)

    def test_mobile_video_media_failure_rolls_back_once_without_regaining_control(self):
        samples = self.video_request()
        host, media = self.host, self.host_media
        host._message(samples["av1_select"])
        wait_until(lambda: host.phase == "updating")
        self.assertFalse(media.inject)
        host._message(dict(samples["video_stopped"], revision=1))
        host._message(dict(samples["video_stopped"], kind="mode", control=True))
        self.assertFalse(media.inject)
        self.assertEqual(len(media.starts), 1)
        host._message(dict(samples["video_stopped"], kind="mode", control=False))
        host._message(samples["video_stopped"])
        wait_until(lambda: len(media.starts) == 2 and host._ready_sent)
        self.assertEqual(media.starts[-1].mobile_avc_level, 0)
        self.assertFalse(host._send.call_args.kwargs["control"])
        self.assertNotIn("mobile_avc_level", host._send.call_args.kwargs)
        # The same Qt tick can send a heartbeat immediately after the failure reply.
        before_failure = host._send.call_count
        host._message(samples["video_media_failed"])

        def replies():
            return [
                (call.args[0], call.kwargs.get("revision"))
                for call in host._send.call_args_list[before_failure:]
                if call.args[0] != "ping"
            ]

        wait_until(replies)
        self.assertEqual(replies(), [("candidate_failed", 2)])
        host._message(dict(samples["video_restore"], revision=4))
        self.assertEqual(len(media.starts), 2)
        host._message(samples["video_restore"])
        wait_until(lambda: len(media.starts) == 3 and host._ready_sent)
        host._message(samples["video_restore"])
        self.assertEqual(media.starts[-1].mobile_avc_level, 52)
        self.assertEqual(host._selection, samples["video_select"]["selection"])
        self.assertEqual(host._revision, 3)
        self.assertTrue(host._send.call_args.kwargs["rollback"])
        with patch.object(media, "receive_rtc", create=True):
            host._message(
                dict(
                    samples["active"],
                    revision=3,
                    kind="rtc",
                    description={"type": "answer", "sdp": "v=0"},
                )
            )
        host._message(dict(samples["active"], revision=3))
        self.assertFalse(media.inject)
        self.assertEqual(host.phase, "active")
        self.assertEqual(len(self.prompts), 1)

    def test_mobile_video_rejects_false_declarations_and_cross_format_level(self):
        samples = self.video_request()
        msg = samples["hevc_select"]
        for invalid in (
            dict(mobile_avc_level=31),
            dict(capabilities=samples["video_select"]["capabilities"]),
            dict(selection=dict(msg["selection"], decoder="hevc")),
            dict(selection=dict(msg["selection"], encoder="hevc_qsv")),
        ):
            with self.assertRaises(ValueError):
                self.host._message(dict(msg, **invalid))
        self.assertEqual(self.host.phase, "active")
        self.host._message(msg)
        wait_until(lambda: self.host.phase == "updating")
        self.host._message(samples["video_stopped"])
        wait_until(lambda: self.host.phase == "preparing" and self.host._ready_sent)
        self.assertEqual(
            self.host._send.call_args.kwargs["selection"], samples["hevc_ready"]["selection"]
        )

    def test_high_mobile_live_updates_ignore_stale_replies_and_preserve_last_success(self):
        from frontend.desktop.service import mobile_dimensions

        self.enterContext(
            patch.object(self.host_media, "mobile_picture", side_effect=lambda p: p, create=True)
        )
        update = self.enterContext(patch.object(self.host_media, "update_live", create=True))
        samples, _ = self.mobile_request("high_request")
        self.assertEqual(self.host_media.validations[-1][3]["mobile_avc_level"], 52)
        self.assertEqual(mobile_dimensions(3840, 2160, (0, 0, 1920, 1080)), (1920, 1080))
        self.assertEqual(mobile_dimensions(1920, 1080, (0, 0, 1440, 2560)), (608, 1080))
        self.host._message(dict(samples["high_change"], revision=0))
        update.assert_not_called()
        self.host._message(samples["high_change"])
        self.host._message(samples["high_change"])
        self.host._live_updated(0, "")
        self.assertEqual(self.host.phase, "updating")
        self.host._live_updated(1, "")
        self.assertEqual(self.host._picture, samples["high_applied"]["picture"])
        self.host._message(samples["over_limit"])
        self.assertEqual(self.host._send.call_args.args[0], "mobile_applied")
        self.assertTrue(self.host._send.call_args.kwargs["message"])
        self.assertEqual(self.host._send.call_args.kwargs["seq"], 2)
        self.host._message(samples["high_change"])
        update.assert_called_once()
        self.host._message(dict(samples["picture_change"], seq=3))
        self.host._live_updated(1, "backend error")
        self.assertEqual(self.host._picture, samples["high_applied"]["picture"])
        self.assertEqual(self.host.phase, "active")
        self.assertFalse(_merge(HostSettings, {"mobile_avc_level": 52}).mobile_avc_level)

    def test_mobile_request_requires_the_selected_host_and_a_distinct_sender(self):
        path = Path(__file__).resolve().parents[1] / "protocol/fixtures/v1.json"
        request = json.loads(path.read_text(encoding="utf-8"))["mobile"]["request"]
        self.host.identity = request["target"]
        self.host.role, self.host.phase = "host", "connecting"
        for changes in ({"target": "dddddddd"}, {"id": self.host.identity}):
            with (
                self.subTest(changes=changes),
                self.assertRaisesRegex(ValueError, "目标设备不匹配"),
            ):
                self.host._message({**request, **changes})
            self.assertFalse(self.host._share_allowed or self.host_media.starts)

    def test_mobile_touch_is_only_advertised_after_control_and_adapter_confirmation(self):
        _, control = self.mobile_request(touch_available=True)
        self.assertTrue(control and self.host_media.starts[-1].mobile_touch)

    def test_mobile_viewer_cannot_automatically_gain_control(self):
        _, control = self.mobile_request("watch", legacy=True)
        self.assertFalse(control or self.host_media.inject)

    def test_mobile_first_frame_gates_control_and_revocation_is_final(self):
        self.remember = True
        samples, control = self.mobile_request()
        self.assertEqual(
            user_settings.load_share_allowlist(), {samples["request"]["id"]: "control"}
        )
        self.assertTrue(control and self.host_media.inject)
        for enabled in (False, True):
            self.host._message(dict(samples["active"], kind="mode", control=enabled))
            self.assertFalse(self.host_media.inject)
        self.host._message(samples["bye"])
        wait_until(lambda: self.host.phase == "idle")
        self.assertFalse(self.host._mobile or self.host._control_granted)
        self.assertFalse(_merge(HostSettings, {"mobile_session": True}).mobile_session)

    def test_mobile_watch_never_upgrades(self):
        samples, control = self.mobile_request("watch")
        self.assertFalse(control)
        self.host._message(dict(samples["active"], kind="mode", control=True))
        self.assertFalse(self.host_media.inject)

    def test_mobile_control_respects_host_input_switch(self):
        self.host.host.allow_inject = False
        _, control = self.mobile_request()
        self.assertFalse(control or self.host._control_granted)

    def test_remember_only_the_first_frame_of_the_current_codec_attempt(self):
        self.remember = True
        self.viewer_media.frame_ready.disconnect(self.viewer.frame_presented)
        self.viewer.connect_peer(self.peer, ViewerSettings(), True)
        wait_until(lambda: self.viewer.phase == "receiving")
        active = dict(kind="active", id=self.viewer.identity, session=self.viewer._session_id)
        self.host._message(active)
        for revision in (0, True, self.host._revision + 1):
            self.host._message(dict(active, revision=revision))
        self.assertEqual(self.host.phase, "preparing")
        self.assertFalse(user_settings.load_share_allowlist())
        self.viewer.frame_presented(None)
        wait_until(lambda: self.host.phase == "active")
        self.assertEqual(user_settings.load_share_allowlist(), {self.viewer.identity: "control"})

    def test_initial_capability_exchange_prefers_verified_hardware(self):
        self.connect()
        self.assertEqual(self.host_media.starts[0].encoder, "h264_nvenc")
        self.assertEqual(self.viewer_media.starts[0].decoder, "h264_qsv")
        self.assertEqual(self.host._selection, self.viewer._selection)
        self.assertTrue(self.viewer._codec_enabled)

    def test_av1_legacy_spelling_is_echoed_only_for_that_selection_and_rollback(self):
        self.connect()
        picture = dict(self.applied[-1])
        av1 = dict(picture, codec="av1", encoder="av1_nvenc", decoder="av1")
        send = self.viewer._send

        def legacy_select(kind, **values):
            if kind == "select" and values["selection"]["codec"] == "av1":
                for field in ("selection", "preference"):
                    values[field] = dict(values[field], decoder="av1_pyav")
                values["capabilities"] = {
                    "decoders": {"av1_pyav": {"codec": "av1", "state": "available"}}
                }
            send(kind, **values)

        with patch.object(self.host, "_send", wraps=self.host._send) as replies:
            with patch.object(self.viewer, "_send", side_effect=legacy_select):
                self.viewer.configure(av1)
                wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
            self.assertEqual(self.host._selection["decoder"], "av1")
            self.assertEqual(self.viewer_media.starts[-1].decoder, "av1")
            self.host_media.validation_failure = ("encoder", "libx265")
            self.viewer.configure(dict(picture, codec="hevc", encoder="libx265", decoder="hevc"))
            wait_until(lambda: len(self.applied) == 3 and self.host.phase == "active")
            self.viewer.configure(dict(picture, codec="h264", decoder="h264"))
            wait_until(lambda: len(self.applied) == 4 and self.host.phase == "active")
            self.viewer.configure(av1)
            wait_until(lambda: len(self.applied) == 5 and self.host.phase == "active")
            self.assertEqual(
                [
                    call.kwargs["selection"]["decoder"]
                    for call in replies.call_args_list
                    if call.args[0] == "ready"
                ],
                ["av1_pyav", "av1_pyav", "h264", "av1"],
            )

    def test_explicit_format_and_backends_apply_then_save(self):
        self.connect()
        options = {"codec": "hevc", "encoder": "libx265", "decoder": "hevc"}
        picture = {"width": 1280, "height": 720, "fps": 120, "bitrate_kbps": 6000}
        self.viewer.configure({**picture, **options})
        wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        self.assertEqual(self.applied[-1], picture)
        self.assertEqual(self.host_media.starts[-1].codec, "hevc")
        self.assertEqual(self.viewer_media.starts[-1].decoder, "hevc")
        self.assertEqual(self.viewer._viewer.codec_preferences["host"], options)

    def test_auto_preflight_failure_tries_next_encoder(self):
        self.host_media.validation_failure = ("encoder", "h264_nvenc")
        self.connect()
        self.assertEqual(self.host_media.starts[-1].encoder, "libx264")
        self.assertFalse(self.errors)

    def test_missing_host_ffmpeg_does_not_retry_codecs(self):
        from backend.bootstrap import FFmpegUnavailableError, prepare_environment
        from backend.config.schema import AppConfig
        from backend.media.video.codec.probe import ProbeResult
        from frontend.desktop import error_report

        def fail_start(settings):
            with patch(
                "backend.bootstrap.probe_ffmpeg", return_value=ProbeResult(error="not found")
            ):
                with self.assertRaises(FFmpegUnavailableError) as failure:
                    prepare_environment(AppConfig(mode="send"))
            self.host_media.failure_details = error_report.error_details(failure.exception)
            self.host_media.state_changed.emit("error", str(failure.exception))

        with patch.object(self.host_media, "start_host", side_effect=fail_start) as start:
            self.viewer.connect_peer(self.peer, ViewerSettings(), True)
            wait_until(lambda: self.errors and self.host.phase == self.viewer.phase == "idle")
            start.assert_called_once()
            self.assertEqual(len(self.errors), 1)
            self.assertIn("被控端无法运行 FFmpeg", self.errors[0])

    def test_auto_preflight_failure_tries_next_decoder(self):
        self.viewer_media.validation_failure = ("decoder", "h264_qsv")
        self.connect()
        self.assertEqual(self.viewer_media.starts[-1].decoder, "h264")
        self.assertFalse(self.errors)

    def test_decode_runtime_failure_tries_another_pair_and_reaches_first_frame(self):
        self.viewer_media.fail_next = True
        self.connect()
        self.assertEqual(len(self.viewer_media.starts), 2)
        self.assertEqual(self.viewer_media.starts[-1].decoder, "h264")
        self.assertFalse(self.errors)

    def test_explicit_failure_restores_previous_picture_and_keeps_new_preference(self):
        self.connect()
        original = dict(self.applied[-1])
        self.host_media.validation_failure = ("encoder", "libx265")
        self.viewer.configure(
            {**original, "codec": "hevc", "encoder": "libx265", "decoder": "hevc"}
        )
        wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        self.assertEqual(self.applied[-1], original)
        self.assertEqual(self.host_media.starts[-1].encoder, "h264_nvenc")
        self.assertEqual(
            self.viewer._viewer.codec_preferences["host"],
            {"codec": "hevc", "encoder": "libx265", "decoder": "hevc"},
        )
        self.assertTrue(self.errors)

    def test_local_preflight_rejection_keeps_existing_host_and_selection(self):
        self.connect()
        original = dict(self.viewer._selection)
        self.viewer_media.validation_failure = ("decoder", "hevc")
        picture = dict(self.applied[-1], width=1280)
        self.viewer.configure({**picture, "codec": "hevc", "encoder": "libx265", "decoder": "hevc"})
        wait_until(lambda: self.viewer.phase == "active")
        self.assertEqual(len(self.host_media.starts), 1)
        self.assertEqual(self.viewer._selection, original)
        self.assertEqual(self.viewer._picture, self.applied[-1])

    def test_new_viewer_connects_to_old_host_without_codec_extension(self):
        self.host.close()
        self.host.deleteLater()
        self.host_media = Media()
        self.host = DesktopConnection(self.host_media, "host", HostSettings())
        self.host.approval_requested.connect(self.decide)
        self.assertTrue(self.host.start(0))
        self.peer["session_port"] = self.host.server.serverPort()
        self.connect()
        self.assertFalse(self.viewer._codec_enabled)
        self.assertEqual(self.viewer_media.starts[-1].decoder, "h264")

    def test_disconnect_during_host_validation_and_stale_callback(self):
        self.connect()
        self.host_media.delay_validation = True
        self.viewer.configure(
            dict(self.applied[-1], codec="hevc", encoder="libx265", decoder="hevc")
        )
        wait_until(lambda: self.host.phase == "validating")
        revision = self.host._revision
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.host_media.codec_validated.emit(revision, "")
        self.assertEqual(len(self.host_media.starts), 1)

    def test_refresh_stops_media_then_exchanges_capabilities_and_restarts(self):
        self.connect()
        self.viewer.refresh_codecs()
        wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        self.assertEqual(len(self.host_media.starts), 2)
        self.assertFalse(self.errors)

    def test_stale_revision_and_late_validation_after_disconnect_are_ignored(self):
        self.connect()
        self.viewer._message(
            {
                "kind": "ready",
                "session": self.viewer._session_id,
                "revision": self.viewer._revision - 1,
            }
        )
        self.viewer._message(
            {
                "kind": "rtc",
                "session": self.viewer._session_id,
                "revision": self.viewer._revision - 1,
            }
        )
        self.assertEqual(self.viewer.phase, "active")
        self.viewer_media.delay_validation = True
        self.viewer.configure({**self.applied[-1], "fps": 90})
        self.assertEqual(self.viewer.phase, "validating")
        revision = self.viewer._revision
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.viewer_media.codec_validated.emit(revision, "")
        self.assertEqual(self.viewer.phase, "idle")
        self.assertEqual(len(self.host_media.starts), 1)

    def test_peer_notifications_during_encoder_failure_keep_recovery_pending(self):
        self.connect()
        self.host.phase = "preparing"
        self.host._failed_media("encoder failed")
        pending = self.host._pending_action
        self.assertEqual(self.host.phase, "negotiating")
        self.assertIsNotNone(pending)
        for kind in ("media_failed", "active"):
            self.host._message(
                {
                    "kind": kind,
                    "session": self.host._session_id,
                    "revision": self.host._revision,
                    "message": "receiver closed",
                }
            )
            self.assertEqual(self.host.phase, "negotiating")
            self.assertIs(self.host._pending_action, pending)

    def test_unavailable_saved_choice_falls_back_without_overwriting_it(self):
        options = {"codec": "hevc", "encoder": "hevc_amf", "decoder": "hevc"}
        settings = ViewerSettings(codec_preferences={"host": options})
        self.viewer.connect_peer(self.peer, settings, True)
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")
        self.assertEqual(self.viewer._viewer.codec_preferences["host"], options)
        self.assertEqual(self.host_media.starts[-1].encoder, "libx265")
        self.assertTrue(self.errors)

    def test_preferences_chosen_before_and_during_validation(self):
        self.viewer_media.delay_validation = True
        settings = ViewerSettings()
        self.viewer.connect_peer(self.peer, settings, True)
        self.viewer.configure({**self.viewer._picture, "fps": 60})
        wait_until(lambda: self.viewer.phase == "validating")
        self.assertEqual(self.viewer._picture["fps"], 60)
        for fps in (90, 120):
            self.viewer.configure({**self.viewer._picture, "fps": fps})
        self.assertEqual(self.viewer._picture["fps"], 60)
        self.assertEqual(self.viewer._viewer.picture_preferences["host"]["fps"], 120)
        self.viewer_media.delay_validation = False
        self.viewer_media.codec_validated.emit(self.viewer._revision, "")
        wait_until(lambda: len(self.applied) == 2 and self.host.phase == "active")
        self.assertEqual([p["fps"] for p in self.applied], [60, 120])


class LiveMedia(CapableMedia):
    live_updated = Signal(int, str)
    capture_backends = ("auto", "dxgi", "dxcam", "wgc")
    actual_capture = "dxgi"

    def __init__(self):
        super().__init__()
        self.updates = []
        self.capture_updates = []
        self.fail_update = False

    def update_live(self, revision, picture, selection, viewer=None, *, capture_backend=None):
        if capture_backend:
            self.capture_updates.append(capture_backend)
            if not self.fail_update:
                self.actual_capture = "dxgi" if capture_backend == "auto" else capture_backend
        self.updates.append((dict(picture), dict(selection), viewer))
        reason = "live update rejected" if self.fail_update else ""
        self.fail_update = False
        QTimer.singleShot(0, lambda: self.live_updated.emit(revision, reason))


class LiveConnectionTests(unittest.TestCase):
    @unittest.skipUnless(sys.platform == "win32", "Windows desktop capture")
    def test_windows_hybrid_choices_do_not_probe_or_send_routes_during_negotiation(self):
        from backend.config.schema import WINDOWS_CAPTURE_BACKENDS
        from backend.media.video.capture.windows import dxgi_capture as dx
        from frontend.desktop.service import SessionService

        region = (0, 0, 1920, 1080)
        service = SessionService()
        with (
            patch("frontend.desktop.service._display_region", return_value=region),
            patch.object(dx, "target_display", return_value=object()) as selected,
            patch.object(dx, "copy_outputs") as probe,
            patch.object(
                self.host_media,
                "capture_backends_for",
                create=True,
                side_effect=service.capture_backends_for,
            ),
        ):
            self.connect()
            selected.assert_called_with(region)
            probe.assert_not_called()
            self.assertEqual(self.viewer.capture_choices, ("auto", *WINDOWS_CAPTURE_BACKENDS))
            self.assertEqual(
                set(self.host._capture_status()), {"capture_backend", "capture_actual"}
            )
            self.viewer.configure({"capture_backend": "d3d11"})
            self.deliver_live_frame(self.applied[-1]["width"], self.applied[-1]["height"])
            self.assertEqual(self.viewer.capture_actual, "d3d11")
            self.assertEqual(self.viewer._viewer.capture_preferences, {"host": "d3d11"})

    def test_host_negotiates_selected_display_without_overwriting_saved_choice(self):
        self.host.host.display_index = 1
        self.host_media.actual_capture = "wgc"
        settings = ViewerSettings(capture_preferences={"host": "dxgi"})
        with patch.object(
            self.host_media, "capture_backends_for", create=True, return_value=("auto", "wgc")
        ) as choices:
            self.viewer.connect_peer(self.peer, settings, True)
            wait_until(lambda: self.viewer.phase == self.host.phase == "active")
            choices.assert_called_once_with(1)
        self.assertEqual(self.viewer.capture_choices, ("auto", "wgc"))
        self.assertEqual(self.host_media.starts[-1].capture_backend, "auto")
        self.assertEqual(self.viewer.capture_actual, "wgc")
        self.viewer.configure({"capture_backend": "dxgi"})
        self.assertFalse(self.host_media.capture_updates)
        self.assertEqual(self.viewer._viewer.capture_preferences, {"host": "dxgi"})

    def test_manual_switch_rejection_preserves_wgc_picture_control_and_preference(self):
        self.connect()
        picture = dict(self.applied[-1])
        self.viewer.configure({"capture_backend": "wgc"})
        self.deliver_live_frame(picture["width"], picture["height"])
        self.host_media.fail_update = True
        self.viewer.configure({"capture_backend": "dxgi"})
        wait_until(lambda: self.errors and self.viewer.phase == self.host.phase == "active")
        self.assertEqual(self.host_media.capture_updates, ["wgc", "dxgi"])
        self.assertEqual(self.viewer.capture_actual, "wgc")
        self.assertEqual(self.viewer.capture_policy, "wgc")
        self.assertEqual(self.viewer.requested_capture, "wgc")
        self.assertFalse(self.viewer.capture_pending)
        self.assertEqual(self.viewer._viewer.capture_preferences, {"host": "wgc"})
        self.assertEqual(self.host._picture, picture)
        self.assertTrue(self.host_media.inject and self.host_media.running)
        self.assertEqual(len(self.host_media.starts), 1)

    @unittest.skipUnless(sys.platform == "win32", "Windows desktop capture")
    def test_capture_switch_diagnostics_stay_on_host(self):
        from concurrent.futures import Future
        from unittest.mock import Mock

        from backend.media.video.capture.windows.dxgi_desktop_duplication import CaptureError
        from frontend.desktop.service import SessionService
        from frontend.desktop.settings import PICTURE_KEYS

        service = SessionService()
        service._mode, service._pipeline, service._rtc_runtime = "host", Mock(), Mock()
        service._pipeline.capture.backend = "wgc"
        settings = service._host_live = HostSettings(capture_backend="wgc")
        picture = {key: getattr(settings, key) for key in PICTURE_KEYS}
        results = []
        service.live_updated.connect(lambda seq, reason: results.append((seq, reason)))
        future = Future()
        future.set_exception(CaptureError("DuplicateOutput", detail="0x887A0004"))
        with (
            patch.object(service, "capture_backends_for", return_value=("auto", "dxgi", "wgc")),
            patch("asyncio.run_coroutine_threadsafe", return_value=future),
            self.assertLogs("elink.frontend.desktop.service", level="WARNING") as logs,
        ):
            service.update_live(3, picture, {"encoder": settings.encoder}, capture_backend="dxgi")
            wait_until(lambda: results)
        self.assertIn("0x887A0004", logs.output[0])
        self.assertEqual(results, [(3, "无法应用所选采集方式，已保留原采集方式")])
        self.assertEqual(service.actual_capture, "wgc")

    def test_unavailable_saved_capture_falls_back_without_overwriting_preference(self):
        settings = ViewerSettings(capture_preferences={"host": "wgc"})
        self.host_media._host_live = HostSettings(capture_backend="auto")
        self.viewer.connect_peer(self.peer, settings, True)
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")
        self.assertEqual(self.host_media.starts[-1].capture_backend, "wgc")
        self.assertEqual(self.viewer.capture_policy, "auto")
        self.assertFalse(self.viewer.capture_pending)
        self.assertEqual(self.viewer._viewer.capture_preferences, {"host": "wgc"})
        self.assertIn("自动", self.errors[-1])

    def test_capture_queues_latest_rejects_stale_confirmation_and_reconnects(self):
        self.host.host.capture_backend = "dxcam"
        self.connect()
        self.assertEqual(self.host_media.starts[-1].capture_backend, "auto")
        picture = self.applied[-1]
        self.viewer.configure({"capture_backend": "wgc"})
        self.viewer.configure({"capture_backend": "dxcam"})
        self.viewer.configure({"capture_backend": "dxgi"})
        self.viewer.configure(dict(picture, bitrate_kbps=9000))
        wait_until(lambda: self.viewer.phase == "receiving")
        self.assertEqual(self.viewer._viewer.capture_preferences, {})
        self.viewer_media.frame_ready.emit(object())
        self.assertEqual(self.viewer.capture_policy, "wgc")
        self.viewer._message(
            dict(
                proto=PROTOCOL,
                kind="live_applied",
                session=self.viewer._session_id,
                revision=self.viewer._revision - 1,
                capture_backend="dxcam",
            )
        )
        self.deliver_live_frame(picture["width"], picture["height"])
        self.assertEqual(self.host_media.capture_updates, ["wgc", "dxgi"])
        self.assertEqual(self.host_media.updates[0][0], picture)
        self.assertEqual(self.host_media.updates[1][0]["bitrate_kbps"], 9000)
        self.assertEqual(self.host.host.capture_backend, "dxcam")
        self.assertEqual(len(self.host_media.starts), 1)
        saved = self.viewer._viewer
        self.assertEqual(saved.capture_preferences, {"host": "dxgi"})
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.viewer.connect_peer(self.peer, saved, True)
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")
        self.assertEqual(self.host_media.starts[-1].capture_backend, "dxgi")
        self.assertFalse(self.errors)

    def test_capture_rejection_preserves_policy_and_auto_reports_fallback(self):
        self.connect()
        self.host_media.actual_capture = "gdi"
        self.viewer._ping_token = time.monotonic()
        self.viewer._send("ping", token=self.viewer._ping_token)
        wait_until(lambda: self.viewer.capture_actual == "gdi")
        self.host_media.fail_update = True
        self.viewer.configure({"capture_backend": "wgc"})
        wait_until(lambda: self.errors and self.viewer.phase == "active")
        self.assertFalse(self.viewer.capture_pending)
        self.assertEqual(self.viewer.capture_policy, "auto")
        self.assertFalse(self.viewer._viewer.capture_preferences)
        self.viewer.configure({"capture_backend": "gdi"})
        self.assertEqual(self.host_media.capture_updates, ["wgc"])
        self.assertTrue(self.host_media.inject and self.host_media.running)

    def test_legacy_host_keeps_local_capture(self):
        self.host_media.capture_backends = ()
        self.host.host.capture_backend = "dxcam"
        self.connect()
        self.assertFalse(self.viewer.capture_choices)
        self.assertEqual(self.host_media.starts[-1].capture_backend, "dxcam")

    connect = ConnectionTests.connect
    tearDown = ConnectionTests.tearDown

    def setUp(self):
        with patch(f"{__name__}.Media", LiveMedia):
            ConnectionTests.setUp(self)

    def deliver_live_frame(self, width, height):
        from types import SimpleNamespace

        wait_until(lambda: self.viewer.phase == "receiving", detail=lambda: self.errors)
        self.viewer_media.frame_ready.emit(SimpleNamespace(width=width, height=height))
        self.assertEqual(self.viewer.phase, "active")

    def test_live_device_modes_save_on_selection_and_reconnect(self):
        self.connect()
        picture = self.applied[-1]
        preference = {"codec": "h264", "encoder_device": "cpu", "decoder_device": "gpu"}
        self.viewer.configure({**picture, **preference})
        self.assertEqual(self.viewer._viewer.codec_preferences["host"], preference)
        self.deliver_live_frame(picture["width"], picture["height"])
        self.assertEqual(self.host_media.updates[-1][1]["encoder"], "libx264")
        self.assertEqual(self.viewer_media.updates[-1][1]["decoder"], "h264_qsv")
        self.assertEqual(self.viewer._viewer.codec_preferences["host"], preference)

        self.host_media.fail_update = True
        self.viewer.configure({**picture, **preference, "decoder_device": "cpu"})
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")
        self.assertTrue(self.errors)
        self.assertEqual(self.viewer._selection["decoder"], "h264_qsv")
        self.assertEqual(
            self.viewer._viewer.codec_preferences["host"], {**preference, "decoder_device": "cpu"}
        )

        settings = self.viewer._viewer
        self.viewer.disconnect()
        wait_until(lambda: self.viewer.phase == self.host.phase == "idle")
        self.viewer.connect_peer(self.peer, settings, True)
        wait_until(lambda: self.viewer.phase == self.host.phase == "active")
        self.assertEqual(self.host_media.starts[-1].encoder, "libx264")
        self.assertEqual(self.viewer_media.starts[-1].decoder, "h264")

    def test_unchanged_picture_does_nothing_and_live_update_keeps_media(self):
        self.connect()
        self.viewer.configure(self.applied[-1])
        self.assertFalse(self.viewer_media.updates)
        picture = dict(self.applied[-1], width=640, height=360, fps=120)
        self.viewer.configure(picture)
        self.deliver_live_frame(640, 360)
        self.assertEqual(len(self.applied), 2)
        self.assertEqual(self.applied[-1], picture)
        self.assertEqual(len(self.host_media.starts), 1)
        self.assertEqual(len(self.viewer_media.starts), 1)
        self.assertEqual(len(self.host_media.updates), 1)
        self.assertFalse(self.errors)

    def test_host_failure_restores_viewer_and_keeps_connection(self):
        self.connect()
        previous = dict(self.applied[-1])
        self.host_media.fail_update = True
        self.viewer.configure(dict(previous, fps=120))
        wait_until(lambda: bool(self.errors) and self.viewer.phase == "active")
        self.assertEqual(self.viewer._picture, previous)
        self.assertEqual(len(self.viewer_media.updates), 2)
        self.assertTrue(self.viewer_media.running and self.host_media.running)
        self.assertEqual(len(self.host_media.starts), 1)

    def test_local_decoder_switch_does_not_restart_media(self):
        self.connect()
        picture = self.applied[-1]
        self.viewer.configure(dict(picture, codec="h264", encoder="h264_nvenc", decoder="h264"))
        self.deliver_live_frame(picture["width"], picture["height"])
        self.assertEqual(len(self.applied), 2)
        self.assertEqual(self.viewer._selection["decoder"], "h264")
        self.assertEqual(len(self.host_media.starts), 1)
        self.assertEqual(len(self.viewer_media.starts), 1)
        self.assertFalse(self.errors)


class AdaptiveConnectionTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        import asyncio
        from types import SimpleNamespace

        from backend.qos.congestion_control import VideoAdaptation
        from backend.transport.webrtc.peer_connection import RtcSession

        self.rtc = RtcSession.__new__(RtcSession)
        self.rtc._update_lock = asyncio.Lock()
        self.rtc._closing = False
        self.rtc._adaptation = VideoAdaptation(60, 10000)
        self.rtc.settings = HostSettings(fps=60, bitrate_kbps=10000)
        self.rtc.encoder = SimpleNamespace(stream=SimpleNamespace(width=1920, height=1080))
        self.rtc.service = SimpleNamespace(
            _stop=threading.Event(), _host_live=self.rtc.settings, stats=SimpleNamespace(extra={})
        )

    async def test_manual_picture_replaces_previous_recovery_and_reconnect_starts_clean(self):
        from unittest.mock import AsyncMock

        rtc = self.rtc
        rtc._apply_picture = AsyncMock()
        old = rtc._adaptation
        await rtc._adjust_video(old, 45, 8000, "resource")
        self.assertEqual(
            (rtc.service._host_live.fps, rtc.service._host_live.bitrate_kbps), (60, 10000)
        )
        await rtc.reconfigure(
            dict(width=1920, height=1080, fps=30, bitrate_kbps=4000), {"encoder": "libx264"}
        )
        await rtc._adjust_video(old, 60, 10000, "recover")
        self.assertEqual(rtc._apply_picture.await_count, 2)
        self.assertEqual((rtc._adaptation.target_fps, rtc._adaptation.target_kbps), (30, 4000))
        self.assertNotIn("adaptation_reason", rtc.service.stats.extra)
        rtc.service._stop.set()
        await rtc._adjust_video(rtc._adaptation, 20, 3000, "network")
        self.assertEqual(rtc._apply_picture.await_count, 2)

    async def test_capture_only_keeps_adaptive_limits_and_restores_backend_after_encoder_failure(
        self,
    ):
        from concurrent.futures import Future
        from contextlib import nullcontext
        from types import SimpleNamespace
        from unittest.mock import Mock

        from backend.config.schema import VideoEncodeConfig
        from backend.media.stream import StreamInfo

        rtc = self.rtc
        rtc._effective_fps = 30
        rtc.config = SimpleNamespace(encode=VideoEncodeConfig(bitrate_kbps=5000))
        rtc._encode_ahead = SimpleNamespace(ordered_update=nullcontext)
        success, failure = Future(), Future()
        success.set_result(None)
        failure.set_exception(RuntimeError("keyframe missing"))
        rtc.encoder.stream = StreamInfo(width=1920, height=1080, framerate=30)
        rtc.encoder.request_update = Mock(return_value=failure)
        capture = SimpleNamespace(
            backend="dxgi", config=SimpleNamespace(backend="auto"), gpu_enabled=False
        )
        video = SimpleNamespace(
            kind="video", capture=capture, request_update=Mock(return_value=success)
        )
        rtc.tracks = [video]
        with self.assertRaisesRegex(RuntimeError, "keyframe missing"):
            await rtc.reconfigure(
                dict(width=1920, height=1080, fps=60, bitrate_kbps=10000, capture_backend="wgc"),
                {"encoder": "libx264"},
            )
        change, restore = [c.args[0] for c in video.request_update.call_args_list]
        self.assertEqual(
            (change["fps"], change["bitrate_kbps"], change["capture_backend"]), (30, 5000, "wgc")
        )
        self.assertEqual((restore["capture_backend"], restore["restore_backend"]), ("auto", "dxgi"))
        self.assertFalse(restore["gpu_enabled"])
        self.assertTrue(rtc.encoder.force_keyframe)
        self.assertEqual(rtc.settings.capture_backend, "auto")
        self.assertFalse(rtc.service._stop.is_set())

    async def test_failed_downshift_rolls_back_capture_without_stopping_control(self):
        from concurrent.futures import Future
        from contextlib import nullcontext
        from types import SimpleNamespace
        from unittest.mock import Mock

        from backend.config.schema import VideoEncodeConfig
        from backend.media.stream import StreamInfo

        rtc = self.rtc
        rtc._effective_fps = 60
        rtc.config = SimpleNamespace(encode=VideoEncodeConfig(bitrate_kbps=10000))
        rtc._encode_ahead = SimpleNamespace(ordered_update=nullcontext)
        success, failure = Future(), Future()
        success.set_result(None)
        failure.set_exception(RuntimeError("encoder refused new settings"))
        rtc.encoder.stream = StreamInfo(width=1920, height=1080, framerate=60)
        rtc.encoder.request_update = Mock(return_value=failure)
        video = SimpleNamespace(kind="video", request_update=Mock(return_value=success))
        rtc.tracks = [video]
        await rtc._adjust_video(rtc._adaptation, 45, 8000, "resource")
        self.assertEqual(
            [call.args[0]["fps"] for call in video.request_update.call_args_list], [45, 60]
        )
        self.assertEqual((rtc._effective_fps, rtc.config.encode.bitrate_kbps), (60, 10000))
        self.assertFalse(rtc.service._stop.is_set())
        self.assertEqual(rtc.service.stats.extra["adaptation_reason"], "resource-failed")


requires_host = unittest.skipUnless(sys.platform == "win32", "实媒体双端集成需要 Windows 被控服务")


class MediaIntegrationTests(unittest.TestCase):
    @requires_host
    def test_live_pressure_keeps_cursor_and_manual_update_on_same_connection(self):
        from dataclasses import replace

        from backend.qos.congestion_control import VideoAdaptation
        from scripts.benchmark_remote import run

        decide = VideoAdaptation.decide
        applied = []

        def pressure(controller, sample, fps, kbps):
            applied.append((fps, kbps))
            return decide(controller, replace(sample, available_mb=500, encode_ms=70), fps, kbps)

        with patch.object(VideoAdaptation, "decide", pressure):
            result = run(
                seconds=3.6,
                width=320,
                height=240,
                fps=60,
                bitrate=4,
                synthetic=True,
                warmup=0,
                display="cpu",
                decoder="h264",
                updates=[(320, 240, 30)],
            )
        self.assertFalse(result["errors"])
        self.assertIn((45, 3200), applied)
        self.assertGreater(result["cursor"]["pts"], 90000 * 2)
        (change,) = result["updates"]
        self.assertTrue(change["control_preserved"] and change["transport_preserved"])
        self.assertEqual(change["applied"]["fps"], 30)
        self.assertTrue(change["pts_monotonic"])
        self.assertTrue(result["closed_cleanly"] and result["workers_stopped"])

    @requires_host
    def test_webrtc_handshake_reports_transport_state(self):
        from aiortc import RTCPeerConnection

        from scripts.benchmark_remote import run

        channels = {}
        create = RTCPeerConnection.createDataChannel

        def record(pc, label, **options):
            channel = create(pc, label, **options)
            channels[label] = (channel.ordered, channel.maxRetransmits, channel.maxPacketLifeTime)
            return channel

        with patch.object(RTCPeerConnection, "createDataChannel", record):
            result = run(
                seconds=0.1,
                width=320,
                height=240,
                fps=30,
                synthetic=True,
                warmup=0,
                display="cpu",
                decoder="h264",
            )
        self.assertFalse(result["errors"], result)
        self.assertEqual(channels["control"], (True, None, None))
        self.assertEqual(channels["motion"], (False, None, None))
        reports = {
            side: result[side]["session"]["extra"].get("rtc_transport")
            for side in ("host", "viewer")
        }
        for side, transport in reports.items():
            self.assertIsInstance(transport, dict, f"{side}: {result[side]}")
            self.assertEqual(transport.get("connection_state"), "connected", reports)
            self.assertEqual(transport.get("ice_state"), "completed", reports)
            self.assertEqual(transport.get("dtls_state"), "connected", reports)
            self.assertTrue(transport.get("selected_pairs"), reports)

    def test_webrtc_transport_diagnostic_handles_failed_closed_and_unselected_ice(self):
        from types import SimpleNamespace

        from backend.transport.webrtc.ice import describe_runtime_ice
        from backend.transport.webrtc.peer_connection import RtcSession

        class Service:
            def __init__(self):
                self.stats = SimpleNamespace(extra={})
                self._stop = threading.Event()
                self._expected_stop = threading.Event()

        for connection, ice, dtls, peer_closed in (
            ("failed", "failed", "failed", False),
            ("closed", "closed", "closed", True),
            ("connecting", "checking", "connecting", False),
        ):
            service = Service()
            session = RtcSession.__new__(RtcSession)
            session.service = service
            ice_transport = SimpleNamespace(
                _connection=SimpleNamespace(_nominated={}),
                iceGatherer=SimpleNamespace(getLocalCandidates=lambda: []),
            )
            dtls_transport = SimpleNamespace(state=dtls, transport=ice_transport)
            transceiver = SimpleNamespace(sender=SimpleNamespace(transport=dtls_transport))
            session.pc = SimpleNamespace(
                connectionState=connection,
                iceConnectionState=ice,
                getTransceivers=lambda: [transceiver],
                sctp=None,
            )
            session._closing = False
            session.fail = lambda exc: setattr(session, "_failure", exc)
            session._failure = None
            # Diagnostic refresh is expected to tolerate absent nominated pairs,
            # including transports already closed by aiortc.
            describe_runtime_ice(session.pc)
            diagnostic = session._transport_snapshot()
            self.assertIsInstance(diagnostic, dict, connection)
            self.assertEqual(diagnostic["connection_state"], connection)
            self.assertEqual(diagnostic["ice_state"], ice)
            self.assertEqual(diagnostic["dtls_state"], dtls)
            self.assertEqual(diagnostic["selected_pairs"], [])
            self.assertEqual(diagnostic["local_candidates"], [])
            self.assertEqual(service.stats.extra["rtc_transport"], diagnostic)
            if peer_closed:
                self.assertTrue(diagnostic["local_candidates"] == [])

    @requires_host
    def test_webrtc_reconfigures_real_media_and_recovers_failed_encoder(self):
        from backend.media.video.codec.inprocess import InprocessEncoder
        from scripts.benchmark_remote import run

        original = InprocessEncoder.encode

        def encode(adapter, frame):
            if adapter.stream.width == 352 and threading.current_thread().name.startswith(
                "asyncio"
            ):
                raise RuntimeError("injected encoder failure")
            return original(adapter, frame)

        with patch.object(InprocessEncoder, "encode", encode):
            result = run(
                seconds=0.2,
                width=320,
                height=240,
                fps=60,
                synthetic=True,
                warmup=0,
                display="cpu",
                updates=[(640, 360, 120), (352, 240, 90), (320, 240, 30)],
            )
        self.assertEqual(len(result["updates"]), 3, result)
        for change, size in zip(result["updates"], ([640, 360], [640, 360], [320, 240])):
            self.assertEqual(change["phases"], ["active", "active"], change)
            self.assertEqual(change["last_frame_size"], size)
            self.assertGreaterEqual(change["frames"], 10)
            self.assertTrue(change["transport_preserved"])
            self.assertTrue(change["control_preserved"])
            self.assertTrue(change["audio_preserved"])
            self.assertTrue(change["pts_monotonic"])
        self.assertTrue(result["closed_cleanly"])
        self.assertTrue(result["workers_stopped"])
        self.assertTrue(
            any("injected encoder failure" in error for error in result["errors"]), result["errors"]
        )

    @requires_host
    def test_webrtc_missing_packet_recovers_on_same_session_and_paints(self):
        from backend.qos.stats import VideoMetrics
        from backend.transport.webrtc.media_track import VideoJitterBuffer
        from scripts.benchmark_remote import run

        original_add = VideoJitterBuffer.add
        original_record = VideoMetrics.record
        dropped, recovered, painted = [], [], []

        def drop_once(buffer, packet):
            if not dropped and buffer.queue.last_output is not None:
                dropped.append((buffer, time.monotonic()))
                return False, None  # Permanent hole after aiortc NACK processing.
            return original_add(buffer, packet)

        def record(metrics, stage=None, pts=None, **options):
            original_record(metrics, stage, pts, **options)
            if dropped and dropped[0][0].metrics is metrics and dropped[0][0].queue.generation:
                if stage == "decoded":
                    recovered.append(pts)
                if stage == "drawn" and pts in recovered:
                    painted.append(time.monotonic())

        with (
            patch.object(VideoJitterBuffer, "add", drop_once),
            patch.object(VideoMetrics, "record", record),
        ):
            result = run(
                seconds=1.5,
                width=320,
                height=240,
                fps=30,
                synthetic=True,
                warmup=0,
                display="cpu",
                decoder="h264",
                updates=[(320, 240, 60)],
            )
        self.assertFalse(result["errors"], result["errors"])
        self.assertTrue(painted, "recovery must reach the preview, not just the decoder")
        self.assertLess(painted[0] - dropped[0][1], 5)
        self.assertTrue(result["closed_cleanly"] and result["workers_stopped"])
        change = result["updates"][0]
        self.assertTrue(
            change["control_preserved"]
            and change["audio_preserved"]
            and change["transport_preserved"]
        )

    @requires_host
    def test_webrtc_uses_real_media_and_stops_workers(self):
        from scripts.benchmark_remote import run

        result = run(
            seconds=0.5,
            width=320,
            height=240,
            fps=60,
            synthetic=True,
            warmup=0,
            display="cpu",
            decoder="h264",
        )
        self.assertFalse(result["errors"])
        self.assertGreater(result["frames"], 10)
        self.assertTrue(result["closed_cleanly"])
        self.assertTrue(result["workers_stopped"])
        self.assertEqual(result["host"]["settings"]["transport"], "webrtc")
        self.assertEqual(result["viewer"]["settings"]["decoder"], "h264")
        measurement = result["measurement"]
        self.assertEqual(measurement["display_mode"], "cpu")
        self.assertGreater(measurement["drawn_fps"], 0)
        self.assertLessEqual(measurement["drawn_fps"], measurement["delivered_fps"] + 2)


if __name__ == "__main__":
    unittest.main()
