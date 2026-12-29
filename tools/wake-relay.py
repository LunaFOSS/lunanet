#!/usr/bin/env python3
"""Relay approved Wake-on-LAN packets from Tailscale to one Linux LAN interface."""

import argparse
import ipaddress
import re
import socket
import struct
import sys
import time

TAILNET = ipaddress.IPv4Network("100.64.0.0/10")
PRIVATE_LANS = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
MAGIC_SIZE = 102
COOLDOWN = 5


def phone(value):
    try:
        address = ipaddress.IPv4Address(value)
        if address in TAILNET:
            return str(address)
    except ValueError:
        pass
    raise argparse.ArgumentTypeError("enter the phone’s Tailscale IPv4 address")


def magic_packet(value):
    if re.fullmatch(r"[0-9a-fA-F]{2}([:-][0-9a-fA-F]{2}){5}", value):
        mac = bytes.fromhex(value.replace(":", "").replace("-", ""))
        if any(mac) and not mac[0] & 1:
            return b"\xff" * 6 + mac * 16
    raise argparse.ArgumentTypeError("enter a nonzero unicast MAC with six colon-separated octets")


def interface(value):
    name = value.encode()
    if not 1 <= len(name) < 16 or b"\0" in name or b":" in name:
        raise argparse.ArgumentTypeError("invalid Linux interface name")
    return name


def options(argv):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--tailscale", default="tailscale0", type=interface, help="Tailscale interface (default tailscale0)")
    parser.add_argument("--lan", required=True, type=interface, help="LAN interface on the target device’s network")
    parser.add_argument("--phone", required=True, action="append", type=phone, help="allowed Tailscale IPv4 (repeatable)")
    parser.add_argument("--mac", required=True, action="append", type=magic_packet, help="allowed target MAC (repeatable)")
    parser.add_argument("--port", type=int, default=40009, help="incoming UDP port (default 40009)")
    args = parser.parse_args(argv)
    if args.tailscale == args.lan:
        parser.error("select separate Tailscale and LAN interfaces")
    if not 1 <= args.port <= 65535:
        parser.error("select a UDP port between 1 and 65535")
    return args


def addresses(sock, args):
    import fcntl

    # Linux struct ifreq starts with IFNAMSIZ bytes and a union. sockaddr_in
    # stores four address bytes after the two-byte family and port.
    def read(name, operation):
        return fcntl.ioctl(sock, operation, name.ljust(40, b"\0"))

    def ipv4(name, operation):
        info = read(name, operation)
        if struct.unpack_from("H", info, 16)[0] != socket.AF_INET:
            raise ValueError("Expected an IPv4 interface.")
        return ipaddress.IPv4Address(info[20:24])

    flags = struct.unpack_from("H", read(args.lan, 0x8913), 16)[0]  # SIOCGIFFLAGS
    if flags & 0x1B != 0x03:  # UP and BROADCAST, excluding LOOPBACK and POINTOPOINT
        raise ValueError("Choose an active LAN interface that supports broadcast.")
    tail = ipv4(args.tailscale, 0x8915)  # SIOCGIFADDR
    if tail not in TAILNET:
        raise ValueError("The selected Tailscale interface needs a Tailscale IPv4 address.")
    local = ipv4(args.lan, 0x8915)
    mask = ipv4(args.lan, 0x891B)  # SIOCGIFNETMASK
    lan = ipaddress.IPv4Network((local, str(mask)), strict=False)
    if lan.prefixlen > 30 or not any(lan.subnet_of(block) for block in PRIVATE_LANS):
        raise ValueError("Select a private IPv4 LAN with a broadcast address.")
    if lan.broadcast_address != ipv4(args.lan, 0x8919) or local in (lan.network_address, lan.broadcast_address):
        raise ValueError("LAN broadcast settings do not match the assigned prefix.")
    return str(tail), str(local), str(lan.broadcast_address)


def relay(incoming, outgoing, args):
    incoming.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, args.tailscale + b"\0")
    outgoing.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, args.lan + b"\0")
    outgoing.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    outgoing.setsockopt(socket.SOL_SOCKET, socket.SO_DONTROUTE, 1)
    initial = addresses(incoming, args)
    tail, local, broadcast = initial
    incoming.bind((tail, args.port))
    outgoing.bind((local, 0))
    phones = set(args.phone)
    packets = set(args.mac)
    next_allowed = {}
    print("Wake relay ready. Press Ctrl+C to stop.", flush=True)
    while True:
        # One extra byte prevents a longer message with a valid prefix from matching.
        packet, (sender, _) = incoming.recvfrom(MAGIC_SIZE + 1)
        if sender not in phones or packet not in packets:
            continue
        now = time.monotonic()
        if now < next_allowed.get(packet, 0):
            continue
        if addresses(incoming, args) != initial:
            raise ValueError("Network changed. Review the interfaces and restart the relay.")
        outgoing.sendto(packet, (broadcast, 9))
        next_allowed[packet] = now + COOLDOWN


def main():
    if not sys.platform.startswith("linux"):
        sys.exit("The wake relay requires Linux.")
    args = options(sys.argv[1:])
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as incoming, socket.socket(
                socket.AF_INET, socket.SOCK_DGRAM) as outgoing:
            relay(incoming, outgoing, args)
    except KeyboardInterrupt:
        return
    except OSError:
        sys.exit("Wake relay stopped. Check interface names, device binding permissions and UDP port availability.")
    except ValueError as error:
        sys.exit(str(error))


if __name__ == "__main__":
    main()
