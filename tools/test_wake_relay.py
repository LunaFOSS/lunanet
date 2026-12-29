"""Synthetic Linux relay checks. No sockets are opened."""

import importlib.util
import io
import socket
import struct
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

spec = importlib.util.spec_from_file_location("wake_relay", Path(__file__).with_name("wake-relay.py"))
wake = importlib.util.module_from_spec(spec)
spec.loader.exec_module(wake)


@unittest.skipUnless(sys.platform.startswith("linux"), "The relay uses Linux interface bindings.")
class RelayTest(unittest.TestCase):
    def setUp(self):
        self.incoming = Mock()
        self.outgoing = Mock()
        self.args = wake.options(["--phone", "100.64.0.2", "--lan", "eth0", "--mac", "02:00:00:00:00:01"])
        self.packet = b"\xff" * 6 + bytes.fromhex("020000000001") * 16
        self.sender = ("100.64.0.2", 60000)
        self.info = {
            (b"tailscale0", 0x8915): "100.64.0.3",
            (b"eth0", 0x8915): "10.2.0.70",
            (b"eth0", 0x891B): "255.255.255.192",
            (b"eth0", 0x8919): "10.2.0.127",
        }

    def ioctl(self, _sock, operation, request):
        name = request.rstrip(b"\0")
        if operation == 0x8913:
            return struct.pack("16sH", name, 0x03)
        return struct.pack("16sH2x4s", name, socket.AF_INET, socket.inet_aton(self.info[name, operation]))

    def run_relay(self):
        with patch("fcntl.ioctl", self.ioctl), patch("sys.stdout", io.StringIO()):
            wake.relay(self.incoming, self.outgoing, self.args)

    def test_only_exact_packets_from_an_allowed_phone_reach_the_lan(self):
        self.incoming.recvfrom.side_effect = [
            (self.packet, ("100.64.0.4", 60000)),
            (b"\xff" * 6 + bytes.fromhex("020000000002") * 16, self.sender),
            (self.packet[:-1], self.sender), (self.packet + b"x", self.sender),
            (self.packet, self.sender), (self.packet, self.sender), (self.packet, self.sender),
        ]
        with patch("time.monotonic", side_effect=[10, 11, 15]), self.assertRaises(StopIteration):
            self.run_relay()
        self.incoming.setsockopt.assert_called_once_with(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"tailscale0\0")
        self.outgoing.setsockopt.assert_any_call(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, b"eth0\0")
        self.incoming.bind.assert_called_once_with(("100.64.0.3", 40009))
        self.outgoing.bind.assert_called_once_with(("10.2.0.70", 0))
        self.incoming.recvfrom.assert_called_with(103)
        self.assertEqual(self.outgoing.sendto.call_args_list, [call(self.packet, ("10.2.0.127", 9))] * 2)

    def test_changed_network_is_not_used(self):
        def handoff(_size):
            self.info[b"eth0", 0x8915] = "10.2.0.130"
            self.info[b"eth0", 0x8919] = "10.2.0.191"
            return self.packet, self.sender

        self.incoming.recvfrom.side_effect = handoff
        with self.assertRaisesRegex(ValueError, "Network changed"):
            self.run_relay()
        self.outgoing.sendto.assert_not_called()

    def test_no_unbound_fallback_or_arbitrary_broadcast(self):
        self.incoming.setsockopt.side_effect = PermissionError()
        with self.assertRaises(PermissionError):
            self.run_relay()
        self.incoming.setsockopt.side_effect = None
        self.info[b"eth0", 0x8919] = "10.2.0.255"
        with self.assertRaisesRegex(ValueError, "broadcast"):
            self.run_relay()
        self.incoming.bind.assert_not_called()
        self.outgoing.sendto.assert_not_called()


if __name__ == "__main__":
    unittest.main()
