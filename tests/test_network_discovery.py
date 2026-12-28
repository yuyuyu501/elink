"""Network discovery tests without requiring remote computers."""

import json
import os
import socket
import sys
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import MagicMock, mock_open, patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PySide6.QtCore import QCoreApplication
from PySide6.QtNetwork import (
    QHostAddress,
    QNetworkInterface,
    QNetworkProxy,
    QNetworkProxyFactory,
    QUdpSocket,
)

from backend.platform import Platform, PlatformInfo
from frontend.desktop import discovery, paths
from frontend.desktop.discovery import DISCOVERY_PORTS, PEER_TTL_S, PROTOCOL, DiscoveryService
from frontend.desktop.network_candidates import candidate_addresses, network_candidates
from frontend.desktop.network_interfaces import network_interfaces

APP = QCoreApplication.instance() or QCoreApplication([])
PEER = {
    "proto": PROTOCOL,
    "kind": "announce",
    "id": "a" * 16,
    "name": "Remote",
    "platform": "Windows",
    "version": "0.6.0",
    "hosting": True,
    "srt_port": 9000,
    "control_port": 7000,
}
ANDROID_QUERY = {
    "proto": PROTOCOL,
    "kind": "query",
    "id": "c" * 16,
    "name": "Android client",
    "platform": "Android",
    "hosting": False,
    "session_port": 0,
    "roles": [],
}


def interface(ip="192.168.1.2", prefix=24, broadcast="192.168.1.255", **extra):
    return {
        "index": 2,
        "name": "Ethernet",
        "up": True,
        "loopback": False,
        "can_broadcast": True,
        "addresses": [{"ip": ip, "prefix": prefix, "broadcast": broadcast}],
        **extra,
    }


class InterfaceTests(unittest.TestCase):
    def test_inventory_keeps_physical_virtual_and_inactive_interfaces(self):
        flags = QNetworkInterface.InterfaceFlag
        entries = []
        for index, (name, state) in enumerate(
            (
                ("Ethernet", flags.IsUp | flags.IsRunning | flags.CanBroadcast),
                ("Virtual adapter", flags.IsUp | flags.IsRunning),
                ("Disconnected", flags.CanBroadcast),
            )
        ):
            adapter = MagicMock()
            adapter.index.return_value = index
            adapter.humanReadableName.return_value = name
            adapter.flags.return_value = state
            entry = MagicMock()
            entry.ip.return_value.toString.return_value = "192.168.1.2"
            entry.prefixLength.return_value = 24
            entry.broadcast.return_value.toString.return_value = "192.168.1.255"
            adapter.addressEntries.return_value = [entry]
            entries.append(adapter)
        with patch.object(QNetworkInterface, "allInterfaces", return_value=entries):
            inventory = network_interfaces()
        self.assertEqual(
            [item["name"] for item in inventory], ["Ethernet", "Virtual adapter", "Disconnected"]
        )
        self.assertFalse(inventory[-1]["up"])
        self.assertEqual(inventory[0]["addresses"][0]["prefix"], 24)


class NetworkCandidateTests(unittest.TestCase):
    def test_neighbors_and_host_routes_filter_and_deduplicate_by_interface(self):
        interfaces = [
            interface(),
            interface(
                ip="100.98.115.92", prefix=32, broadcast="100.98.115.92", index=26, name="VPN"
            ),
            interface(ip="127.0.0.1", loopback=True, index=1, name="Loopback"),
        ]
        neighbors = [
            {"ip": "192.168.1.10", "interface_index": 2, "state": 5},
            {"ip": "192.168.1.10", "interface_index": 2, "state": 4},
            {"ip": "100.122.191.87", "interface_index": 26, "state": 5},
            {"ip": "100.122.191.88", "interface_index": 26, "state": 0},
            {"ip": "10.0.0.2", "interface_index": 9, "state": 5},
        ]
        routes = [
            {"ip": "100.122.191.87", "interface_index": 26, "prefix_length": 32},
            {"ip": "100.122.191.89", "interface_index": 26, "prefix_length": 32},
            {"ip": "192.168.2.0", "interface_index": 2, "prefix_length": 24},
            {"ip": "192.168.1.1", "interface_index": 2, "prefix_length": 32},
            {"ip": "192.168.1.10", "interface_index": 2, "prefix_length": 32},
        ]
        self.assertEqual(
            candidate_addresses(interfaces, neighbors, routes),
            [
                {"ip": "192.168.1.1", "interface_index": 2},
                {"ip": "192.168.1.10", "interface_index": 2},
                {"ip": "100.122.191.87", "interface_index": 26},
                {"ip": "100.122.191.89", "interface_index": 26},
            ],
        )

    def test_non_windows_keeps_broadcast_discovery_available(self):
        with (
            patch("frontend.desktop.network_candidates.os.name", "posix"),
            patch("sys.platform", "darwin"),
        ):
            self.assertEqual(network_candidates([interface()]), [])

    def test_linux_neighbors_are_resolved_active_and_unique(self):
        rows = ["bad row", "bad 0x1 0x2 aa:bb:cc:dd:ee:ff * lan"]
        for ip, flags, dev in [
            ("10", "0x2", "lan"),
            ("10", "0x2", "lan"),
            ("11", "0x0", "lan"),
            ("12", "invalid", "lan"),
            ("2", "0x2", "lan"),
            ("255", "0x2", "lan"),
            ("13", "0x2", "down"),
            ("14", "0x2", "gone"),
        ]:
            rows.append(f"192.168.1.{ip} 0x1 {flags} aa:bb:cc:dd:ee:ff * {dev}")
        with (
            patch("sys.platform", "linux"),
            patch("builtins.open", mock_open(read_data="\n".join(rows))),
            patch("socket.if_nametoindex", side_effect=[2, 3, OSError()]),
        ):
            self.assertEqual(
                network_candidates([interface(), interface(index=3, up=False)]),
                [{"ip": "192.168.1.10", "interface_index": 2}],
            )

    def test_linux_unavailable_neighbors_keep_broadcast(self):
        for opener in (mock_open(read_data=""), MagicMock(side_effect=PermissionError)):
            with patch("sys.platform", "linux"), patch("builtins.open", opener):
                self.assertEqual(network_candidates([interface()]), [])


class DeviceIdentityTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.dict(os.environ, ELINK_DATA_DIR=str(self.root)))
        paths.ensure_dirs(self.root)
        self.path = self.root / "config" / "device_id.txt"

    def test_first_start_keeps_old_identity_then_ignores_network_and_version_changes(self):
        with (
            patch.object(socket, "gethostname", return_value="test-machine"),
            patch.object(discovery.uuid, "getnode", return_value=1234),
        ):
            old = discovery._machine_id()
            self.assertEqual(len(old), 16)
            with patch.object(discovery, "_machine_id", wraps=discovery._machine_id) as generate:
                self.assertEqual(discovery.load_device_id(self.root), old)
                generate.assert_called_once_with()
        self.assertEqual(self.path.read_text(encoding="ascii").strip(), old)
        with (
            patch.object(socket, "gethostname", return_value="renamed"),
            patch.object(discovery.uuid, "getnode", return_value=4321),
            patch.object(discovery, "__version__", "9.0.0"),
            patch.object(discovery, "QSaveFile", side_effect=AssertionError),
        ):
            self.assertNotEqual(discovery._machine_id(), old)
            with patch.object(discovery, "_machine_id", side_effect=AssertionError):
                self.assertEqual(discovery.load_device_id(self.root), old)
                self.assertEqual(DiscoveryService(instance_id="a" * 32).identity, "a" * 32)

    def test_valid_ids_are_not_truncated_or_rewritten(self):
        for size in (8, 16, 32, 64):
            raw = b"f" * size + b"\r\n"
            self.path.write_bytes(raw)
            with patch.object(discovery, "QSaveFile", side_effect=AssertionError):
                self.assertEqual(discovery.load_device_id(self.root), "f" * size)
            self.assertEqual(self.path.read_bytes(), raw)

    def test_corrupt_or_inaccessible_identity_is_never_regenerated(self):
        self.enterContext(patch.object(discovery, "_machine_id", side_effect=AssertionError))
        for raw in (b"", b"a" * 7, b"b" * 65, b"not-an-id", b"a" * 16 + b"\nother", b"\xff"):
            self.path.write_bytes(raw)
            with self.assertRaisesRegex(RuntimeError, "设备 ID"):
                discovery.load_device_id(self.root)
            self.assertEqual(self.path.read_bytes(), raw)
        with (
            patch.object(Path, "open", side_effect=PermissionError),
            self.assertRaisesRegex(RuntimeError, "读取.*设备 ID"),
        ):
            discovery.load_device_id(self.root)

    def test_failed_initial_save_or_mismatched_readback_does_not_return_a_temporary_id(self):
        self.enterContext(patch.object(discovery, "_machine_id", return_value="a" * 16))
        for failure in ("open", "write", "commit", "readback"):
            with self.subTest(failure=failure), patch.object(discovery, "QSaveFile") as save:
                file = save.return_value
                file.open.return_value = failure != "open"
                file.write.side_effect = (lambda data: len(data) - 1) if failure == "write" else len
                file.commit.return_value = failure != "commit"
                if failure == "readback":
                    file.commit.side_effect = lambda: bool(self.path.write_bytes(b"b" * 16))
                with self.assertRaisesRegex(RuntimeError, "设备 ID"):
                    discovery.load_device_id(self.root)
                if failure == "write":
                    file.cancelWriting.assert_called_once()
                    file.commit.assert_not_called()
                if failure == "readback":
                    self.assertEqual(self.path.read_bytes(), b"b" * 16)
                else:
                    self.assertFalse(self.path.exists())


class DiscoveryTests(unittest.TestCase):
    def test_mobile_requires_windows_host_with_listener(self):
        for platform in (Platform.WINDOWS, Platform.LINUX):
            with patch(
                "frontend.desktop.discovery.detect", return_value=PlatformInfo(platform, "x86_64")
            ):
                service = DiscoveryService(instance_id="bbbbbbbb")
                self.assertFalse(service._payload("announce")["mobile_session_v1"])
                service.set_connection(49321, False)
                self.assertEqual(
                    service._payload("announce")["mobile_session_v1"], platform == Platform.WINDOWS
                )
                service.set_connection(0, False)
                self.assertFalse(service._payload("announce")["mobile_session_v1"])
                service.deleteLater()

    def test_obsolete_capability_is_neither_cached_nor_announced(self):
        service = DiscoveryService(instance_id="bbbbbbbb")
        with patch("backend.network_access.grant") as grant:
            service._remember(dict(PEER, pair_tls=True), "192.0.2.9")
            self.assertNotIn("pair_tls", service.peers()[0])
            self.assertNotIn("pair_tls", service._payload("announce"))
            grant.assert_not_called()

    def test_listener_follows_newest_path_without_adapter_preference(self):
        msg = {**PEER, "session_port": 49321}
        for ip, interface in (
            ("100.64.0.2", "Tailscale"),
            ("192.168.1.10", "Ethernet"),
            ("26.0.0.2", "Radmin VPN"),
            ("10.77.0.2", "Other virtual adapter"),
            ("100.64.0.2", "Tailscale"),
        ):
            with self.subTest(interface=interface):
                self.service._remember(msg, ip, interface)
                (peer,) = self.service.peers()
                self.assertEqual((peer["ip"], peer["interface"]), (ip, interface))
        self.assertEqual(len(peer["addresses"]), 4)

    def test_latest_host_path_updates_port_busy_and_roles_together(self):
        self.enterContext(patch("frontend.desktop.discovery.time.monotonic", return_value=100))
        self.service._remember({**PEER, "session_port": 41000}, "192.168.1.10")
        self.service._remember(
            {**PEER, "session_port": 42000, "busy": True, "roles": ["host", "viewer"]},
            "192.168.2.10",
        )
        (peer,) = self.service.peers()
        self.assertEqual(
            (peer["ip"], peer["session_port"], peer["busy"], peer["roles"]),
            ("192.168.2.10", 42000, True, ["host", "viewer"]),
        )
        self.service._remember({**PEER, "session_port": 43000}, "192.168.1.10")
        (peer,) = self.service.peers()
        self.assertEqual(
            (peer["ip"], peer["session_port"], peer["busy"]), ("192.168.1.10", 43000, False)
        )

    def test_confirm_after_close_needs_fresh_announcement(self):
        ds = self.service
        ds._running = True
        seen = []
        ds.peers_changed.connect(lambda peers: seen.append(peers))
        msg = {**PEER, "session_port": 40001}
        ip = "192.168.1.10"
        ds._remember(msg, ip)
        ds._publish()
        with patch.object(ds, "_send_to_ports") as send:
            ds.confirm_after_close(ds.peers()[0])
            self.assertEqual(seen[-1][0]["confirmation"], "pending")
            self.assertEqual(send.call_args.args[2].toString(), ip)
            ds._remember(msg, ip)
            ds._publish()
            self.assertNotIn("confirmation", seen[-1][0])
            self.assertFalse(ds._retry.isActive())
            ds.confirm_after_close(ds.peers()[0])
            ds._remember({**msg, "busy": True}, ip)
            self.assertTrue(ds.peers()[0]["busy"] and ds._retry.isActive())
            ds._remember(msg, ip)
            self.assertFalse(ds.peers()[0]["busy"] or ds._retry.isActive())

    def test_refresh_cancels_on_selection_timeout_and_shutdown(self):
        ds = self.service
        ds._running = True
        ds._remember({**PEER, "session_port": 40001}, "192.168.1.10")
        with patch.object(ds, "_send_to_ports") as send:
            ds.confirm_after_close(ds.peers()[0])
            ds.cancel_other_refresh("other")
            ds._refresh_target()
            self.assertEqual(send.call_count, 1)
            ds.confirm_after_close(ds.peers()[0])
            with patch(
                "frontend.desktop.discovery.time.monotonic", return_value=ds._target_deadline
            ):
                ds._refresh_target()
            self.assertEqual(ds.peers()[0]["confirmation"], "timeout")
            self.assertFalse(ds._retry.isActive())
            ds.confirm_after_close(ds.peers()[0])
            ds.stop()
            ds._refresh_target()
            self.assertEqual(send.call_count, 3)
            self.assertFalse(ds._retry.isActive())

    def test_roles_and_legacy_addresses(self):
        self.service._remember({**PEER, "session_port": 49321}, "192.168.1.11")
        (peer,) = self.service.peers()
        self.assertEqual(peer["roles"], ["host"])
        self.assertFalse(peer["probe_only"])
        self.service._remember(
            {**PEER, "session_port": 49321, "roles": ["host"], "probe_only": True}, "192.168.1.10"
        )
        (peer,) = self.service.peers()
        self.assertEqual(len(peer["addresses"]), 2)
        self.assertTrue(peer["probe_only"])

    @unittest.skipUnless(sys.platform == "win32", "仅 Windows 客户端开放被控监听")
    def test_listener_readiness_and_busy_state_are_announced(self):
        service = DiscoveryService(instance_id="c" * 16)
        service.set_connection(49321, False)
        payload = service._payload("announce")
        self.assertFalse(payload["hosting"])
        self.assertTrue(payload["probe_only"])
        self.assertIn("host", payload["roles"])
        self.assertEqual(payload["session_port"], 49321)
        self.assertFalse(payload["busy"])
        service.set_connection(49321, True)
        payload = service._payload("announce")
        service._remember(payload, "192.168.1.15")
        self.assertTrue(service.peers()[0]["busy"])
        self.assertEqual(service.peers()[0]["session_port"], 49321)
        service.deleteLater()

    def setUp(self):
        self.service = DiscoveryService(port=0, instance_id="b" * 16)

    def tearDown(self):
        self.service.stop()
        self.service.deleteLater()
        APP.processEvents()

    def test_listener_and_rebound_tunnel_use_direct_udp_before_bind(self):
        if QNetworkProxyFactory.usesSystemConfiguration():
            self.addCleanup(QNetworkProxyFactory.setUseSystemConfiguration, True)
        else:
            self.addCleanup(QNetworkProxy.setApplicationProxy, QNetworkProxy.applicationProxy())
        types = QNetworkProxy.ProxyType
        bind = QUdpSocket.bind

        def check_bind(sock, *args):
            self.assertEqual(sock.proxy().type(), types.NoProxy)
            return bind(sock, *args)

        receiver = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(receiver.close)
        receiver.bind(("127.0.0.1", 0))
        receiver.settimeout(1)

        def check_query(source):
            self.service._ports = (receiver.getsockname()[1],)
            self.service._candidates = [{"ip": "127.0.0.1", "interface_index": 2}]
            self.service._last_targeted_queries.clear()
            self.service._send_query()
            data, sender = receiver.recvfrom(2048)
            self.assertEqual(sender[0], source)
            self.assertEqual(json.loads(data)["kind"], "query")

        with (
            socket.socket() as proxy,
            patch.object(QUdpSocket, "bind", check_bind),
            patch("frontend.desktop.discovery.network_interfaces") as interfaces,
            patch("frontend.desktop.discovery.network_candidates", return_value=[]),
        ):
            proxy.bind(("127.0.0.1", 0))
            proxy.listen()
            proxy.setblocking(False)
            for kind in (types.HttpProxy, types.Socks5Proxy, types.NoProxy):
                with self.subTest(proxy=kind):
                    QNetworkProxy.setApplicationProxy(QNetworkProxy(kind, *proxy.getsockname()))
                    interfaces.return_value = [interface("127.0.0.1", 32, "", can_broadcast=False)]
                    self.service._ports = (0,)
                    self.assertTrue(self.service.start())
                    check_query("127.0.0.1")
                    old = self.service._bindings["127.0.0.1"][0]
                    interfaces.return_value = [interface("127.0.0.2", 32, "", can_broadcast=False)]
                    self.service.refresh()
                    self.assertFalse(old.isOpen())
                    self.assertEqual(set(self.service._bindings), {"127.0.0.2"})
                    check_query("127.0.0.2")
                    self.service.stop()
                    self.assertEqual(QNetworkProxy.applicationProxy().type(), kind)
                    with self.assertRaises(BlockingIOError):
                        proxy.accept()

    def test_interface_changes_replace_bound_sockets(self):
        interfaces = [
            interface(ip="127.0.0.1", loopback=True),
            interface(ip="169.254.1.2", up=False),
            interface(ip="127.0.0.2", name="Test adapter"),
        ]
        with patch("frontend.desktop.discovery.network_interfaces", return_value=interfaces):
            self.service._update_interfaces()
        self.assertEqual(set(self.service._bindings), {"127.0.0.2"})
        old_socket = self.service._bindings["127.0.0.2"][0]
        with patch(
            "frontend.desktop.discovery.network_interfaces",
            return_value=[
                interface(ip="127.0.0.3", name="Changed adapter"),
            ],
        ):
            self.service._update_interfaces()
        self.assertEqual(set(self.service._bindings), {"127.0.0.3"})
        self.assertFalse(old_socket.isOpen())
        self.service._running = True
        self.service.stop()
        self.assertFalse(self.service._bindings)

    def test_broadcast_uses_each_eligible_subnet_but_not_host_tunnels(self):
        ethernet, wifi, tunnel = MagicMock(), MagicMock(), MagicMock()
        self.service._ports = DISCOVERY_PORTS
        self.service._bindings = {
            "192.168.1.2": (ethernet, {**interface(), **interface()["addresses"][0]}),
            "10.0.0.2": (wifi, {"can_broadcast": True, "prefix": 24, "broadcast": "10.0.0.255"}),
            "100.64.0.2": (
                tunnel,
                {"can_broadcast": True, "prefix": 32, "broadcast": "100.64.0.2"},
            ),
        }
        self.service._broadcast(PEER)
        self.assertEqual(ethernet.writeDatagram.call_args.args[1].toString(), "192.168.1.255")
        self.assertEqual(wifi.writeDatagram.call_args.args[1].toString(), "10.0.0.255")
        for sender in (ethernet, wifi):
            self.assertEqual(
                tuple(call.args[2] for call in sender.writeDatagram.call_args_list), DISCOVERY_PORTS
            )
        tunnel.writeDatagram.assert_not_called()
        self.service._bindings.clear()

    def test_query_broadcast_does_not_list_peers_without_elink_messages(self):
        with patch.object(self.service, "_broadcast") as send:
            self.service._send_query()
        message = send.call_args.args[0]
        self.assertEqual(message["kind"], "query")
        self.assertEqual(message["proto"], PROTOCOL)
        self.assertEqual(self.service.peers(), [])

    def test_network_paths_merge_and_expire_independently(self):
        with patch("frontend.desktop.discovery.time.monotonic", return_value=100):
            self.service._remember(PEER, "192.168.1.10", "Ethernet")
        with patch("frontend.desktop.discovery.time.monotonic", return_value=110):
            self.service._remember(PEER, "192.168.2.10", "Virtual adapter")
            peers = self.service.peers()
        self.assertEqual(len(peers), 1)
        self.assertEqual(peers[0]["ip"], "192.168.1.10")
        self.assertEqual(len(peers[0]["addresses"]), 2)
        with patch("frontend.desktop.discovery.time.monotonic", return_value=100 + PEER_TTL_S + 1):
            self.service._prune(100 + PEER_TTL_S + 1)
            self.assertEqual(self.service.peers()[0]["ip"], "192.168.2.10")
        self.service._prune(110 + PEER_TTL_S + 1)
        self.assertEqual(self.service.peers(), [])

    def test_query_is_answered_but_only_announce_registers_peer(self):
        receiver = MagicMock()
        receiver.hasPendingDatagrams.side_effect = [True, True, False]
        receiver.pendingDatagramSize.return_value = 200
        receiver.readDatagram.side_effect = [
            (b'{"proto":"other"}', QHostAddress("192.168.1.10"), 49320),
            (json.dumps({**PEER, "kind": "query"}).encode(), QHostAddress("192.168.1.10"), 51234),
        ]
        receiver.localAddress.return_value = QHostAddress("192.168.1.2")
        self.service._bindings = {"192.168.1.2": (receiver, {"name": "Ethernet"})}
        self.service._read_datagrams(receiver)
        self.assertEqual(self.service.peers(), [])
        reply = json.loads(bytes(receiver.writeDatagram.call_args.args[0]))
        self.assertEqual(reply["kind"], "announce")
        self.assertEqual(receiver.writeDatagram.call_args.args[2], 51234)

        receiver.hasPendingDatagrams.side_effect = [True, False]
        receiver.readDatagram.side_effect = [
            (json.dumps(PEER).encode(), QHostAddress("192.168.1.10"), 49320),
        ]
        self.service._read_datagrams(receiver)
        self.assertEqual(len(self.service.peers()), 1)
        self.assertEqual(self.service.peers()[0]["interface"], "Ethernet")
        self.service._bindings.clear()

    def test_windows_answers_android_loopback_query_without_registering_peer(self):
        windows = PlatformInfo(Platform.WINDOWS, "x86_64")
        self.enterContext(patch("frontend.desktop.discovery.detect", return_value=windows))
        loopback = QHostAddress("127.0.0.1")
        client = QUdpSocket()
        self.addCleanup(client.close)
        self.assertTrue(client.bind(loopback, 0))
        listener = self.service._socket
        self.assertTrue(listener.bind(QHostAddress("0.0.0.0"), 0))
        self.addCleanup(listener.close)
        query = json.dumps(ANDROID_QUERY).encode()
        for port, busy in ((49321, False), (49322, True), (0, False)):
            self.service.set_connection(port, busy)
            self.assertEqual(
                client.writeDatagram(query, loopback, listener.localPort()), len(query)
            )
            deadline = time.monotonic() + 2
            while not client.hasPendingDatagrams() and time.monotonic() < deadline:
                APP.processEvents()
                time.sleep(0.005)
            self.assertTrue(client.hasPendingDatagrams(), "missing Android discovery reply")
            data, address, source_port = client.readDatagram(client.pendingDatagramSize())
            self.assertEqual((address, source_port), (loopback, listener.localPort()))
            reply = json.loads(bytes(data))
            self.assertEqual(reply["kind"], "announce")
            self.assertEqual(reply["id"], self.service.identity)
            self.assertEqual(reply["session_port"], port)
            self.assertEqual(reply["busy"], busy)
            self.assertEqual(reply["probe_only"], bool(port))
            self.assertEqual("host" in reply["roles"], bool(port))
            self.assertFalse(client.hasPendingDatagrams())
            self.assertEqual(self.service._peers, {})

    def test_loopback_exception_is_limited_to_android_queries_on_windows_listener(self):
        listener = MagicMock()
        self.enterContext(patch.object(self.service, "_socket", listener))

        def check(data, ip="127.0.0.1", port=51234, platform=Platform.WINDOWS, receiver=listener):
            receiver.hasPendingDatagrams.side_effect = [True, False]
            receiver.pendingDatagramSize.return_value = len(data)
            receiver.readDatagram.return_value = data, QHostAddress(ip), port
            info = PlatformInfo(platform, "x86_64")
            with patch("frontend.desktop.discovery.detect", return_value=info):
                self.service._read_datagrams(receiver)
            receiver.writeDatagram.assert_not_called()
            self.assertEqual(self.service._peers, {})

        for change in (
            {"kind": "announce"},
            {"id": self.service.identity},
            {"id": "bad"},
            {"platform": "Windows"},
            {"hosting": True},
            {"session_port": 49321},
            {"roles": ["host"]},
            {"session_port": False},
        ):
            with self.subTest(change=change):
                check(json.dumps({**ANDROID_QUERY, **change}).encode())
        for invalid in (b"not json", b"\xff", b"x" * 2049):
            check(invalid)
        query = json.dumps(ANDROID_QUERY).encode()
        check(query, platform=Platform.LINUX)
        check(query, receiver=MagicMock())
        check(query, port=0)
        check(query, ip="::1")
        check(query, ip="0.0.0.0")

    def test_primary_and_fallback_listeners_discover_each_other(self):
        if sys.platform != "win32":
            self.enterContext(
                patch(
                    "frontend.desktop.discovery.detect",
                    return_value=PlatformInfo(Platform.WINDOWS, "x86_64"),
                )
            )
        reservations = [QUdpSocket(), QUdpSocket()]
        for sock in reservations:
            self.assertTrue(sock.bind(QHostAddress("0.0.0.0"), 0))
        primary, fallback = ports = tuple(sock.localPort() for sock in reservations)
        for sock in reservations:
            sock.close()

        peer = DiscoveryService(instance_id=PEER["id"])
        self.addCleanup(peer.deleteLater)
        self.addCleanup(peer.stop)
        self.service._ports = peer._ports = ports
        self.service.set_connection(49321, False)
        peer.set_connection(49322, False)
        with (
            patch(
                "frontend.desktop.discovery.network_interfaces",
                return_value=[interface(ip="127.0.0.1", can_broadcast=False)],
            ),
            patch(
                "frontend.desktop.discovery.network_candidates",
                return_value=[{"ip": "127.0.0.1", "interface_index": 2}],
            ),
            patch(
                "frontend.desktop.discovery._valid_ip",
                return_value=True,
            ),
        ):
            self.assertTrue(self.service.start())
            self.assertTrue(peer.start())
            self.assertEqual(self.service._socket.localPort(), primary)
            self.assertEqual(peer._socket.localPort(), fallback)
            for service in (self.service, peer):
                ((sender, _),) = service._bindings.values()
                self.assertNotIn(sender.localPort(), ports)
                service._last_targeted_queries.clear()
                service.refresh()
            deadline = time.monotonic() + 2
            while not (self.service.peers() and peer.peers()) and time.monotonic() < deadline:
                APP.processEvents()
                time.sleep(0.005)
            self.assertEqual(
                [(p["id"], p["session_port"]) for p in self.service.peers()],
                [(peer.identity, 49322)],
            )
            self.assertEqual(
                [(p["id"], p["session_port"]) for p in peer.peers()],
                [(self.service.identity, 49321)],
            )
            self.service.set_name("工作电脑")
            deadline = time.monotonic() + 1
            while peer.peers()[0]["name"] != "工作电脑" and time.monotonic() < deadline:
                APP.processEvents()
                time.sleep(0.005)
            self.assertEqual(
                [(p["id"], p["name"]) for p in peer.peers()], [(self.service.identity, "工作电脑")]
            )

    def test_rename_announcement_updates_display_name_across_multiple_paths(self):
        with patch("frontend.desktop.discovery.time.monotonic", return_value=100):
            self.service._remember(PEER, "192.168.1.10", "Ethernet")
        with patch("frontend.desktop.discovery.time.monotonic", return_value=101):
            self.service._remember({**PEER, "name": "Renamed"}, "192.168.2.10", "Virtual adapter")
            peers = self.service.peers()
        self.assertEqual(
            [(peer["id"], peer["name"], peer["ip"]) for peer in peers],
            [(PEER["id"], "Renamed", "192.168.1.10")],
        )

    def test_candidates_are_queried_once_per_interval_through_matching_interface(self):
        first, second = MagicMock(), MagicMock()
        first_interface = {**interface(), **interface()["addresses"][0]}
        second_data = interface(ip="100.98.115.92", prefix=32, index=26, name="VPN")
        second_interface = {**second_data, **second_data["addresses"][0]}
        self.service._bindings = {
            "192.168.1.2": (first, first_interface),
            "100.98.115.92": (second, second_interface),
        }
        self.service._candidates = [
            {"ip": "100.122.191.87", "interface_index": 26},
            {"ip": "192.168.1.10", "interface_index": 2},
        ]
        with patch("frontend.desktop.discovery.time.monotonic", return_value=100):
            self.service._send_query()
        self.assertEqual(
            [call.args[1].toString() for call in first.writeDatagram.call_args_list].count(
                "192.168.1.10"
            ),
            1,
        )
        self.assertEqual(
            [call.args[1].toString() for call in second.writeDatagram.call_args_list],
            ["100.122.191.87"],
        )
        with patch("frontend.desktop.discovery.time.monotonic", return_value=102):
            self.service._send_query()
        self.assertEqual(
            [call.args[1].toString() for call in first.writeDatagram.call_args_list].count(
                "192.168.1.10"
            ),
            1,
        )
        self.assertEqual(
            [call.args[1].toString() for call in second.writeDatagram.call_args_list].count(
                "100.122.191.87"
            ),
            1,
        )
        self.service._bindings.clear()


if __name__ == "__main__":
    unittest.main()
