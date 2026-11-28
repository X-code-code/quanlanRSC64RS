#!/usr/bin/env python3
"""
Protocol-accurate mock Quanlan RSC-64RS (C64RS, device_type=0x39) wireless stimulator.

Matches qlsdk2 0.9.3:
  - Listens on UDP 0.0.0.0:54366 for 30-byte SHQuanLan search broadcasts
  - Connects via TCP to the advertised (ip, port) (default 19216)
  - Speaks 5A A5 framed binary commands with qlsdk2 CRC16:
      * 0x0001 Handshake
      * 0x0016 QueryBattery
      * 0x0017 GetDeviceInfo
      * 0x048C StartStimulation (parses 64-ch bitmap + 46-byte PulseStimulation records)
      * 0x0488 StopStimulation
      * 0x048D StopStimulationNotify (emitted when duration elapses)
"""

from __future__ import annotations

import argparse
import socket
import struct
import threading
import time
from typing import Dict, List, Optional, Tuple

CRC_HI = [
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
    0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
    0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
    0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
    0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
    0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
    0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
    0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
    0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
    0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
    0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40, 0x00, 0xC1, 0x81, 0x40,
    0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0, 0x80, 0x41, 0x00, 0xC1,
    0x81, 0x40, 0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41,
    0x00, 0xC1, 0x81, 0x40, 0x01, 0xC0, 0x80, 0x41, 0x01, 0xC0,
    0x80, 0x41, 0x00, 0xC1, 0x81, 0x40,
]

CRC_LO = [
    0x00, 0xC0, 0xC1, 0x01, 0xC3, 0x03, 0x02, 0xC2, 0xC6, 0x06,
    0x07, 0xC7, 0x05, 0xC5, 0xC4, 0x04, 0xCC, 0x0C, 0x0D, 0xCD,
    0x0F, 0xCF, 0xCE, 0x0E, 0x0A, 0xCA, 0xCB, 0x0B, 0xC9, 0x09,
    0x08, 0xC8, 0xD8, 0x18, 0x19, 0xD9, 0x1B, 0xDB, 0xDA, 0x1A,
    0x1E, 0xDE, 0xDF, 0x1F, 0xDD, 0x1D, 0x1C, 0xDC, 0x14, 0xD4,
    0xD5, 0x15, 0xD7, 0x17, 0x16, 0xD6, 0xD2, 0x12, 0x13, 0xD3,
    0x11, 0xD1, 0xD0, 0x10, 0xF0, 0x30, 0x31, 0xF1, 0x33, 0xF3,
    0xF2, 0x32, 0x36, 0xF6, 0xF7, 0x37, 0xF5, 0x35, 0x34, 0xF4,
    0x3C, 0xFC, 0xFD, 0x3D, 0xFF, 0x3F, 0x3E, 0xFE, 0xFA, 0x3A,
    0x3B, 0xFB, 0x39, 0xF9, 0xF8, 0x38, 0x28, 0xE8, 0xE9, 0x29,
    0xEB, 0x2B, 0x2A, 0xEA, 0xEE, 0x2E, 0x2F, 0xEF, 0x2D, 0xED,
    0xEC, 0x2C, 0xE4, 0x24, 0x25, 0xE5, 0x27, 0xE7, 0xE6, 0x26,
    0x22, 0xE2, 0xE3, 0x23, 0xE1, 0x21, 0x20, 0xE0, 0xA0, 0x60,
    0x61, 0xA1, 0x63, 0xA3, 0xA2, 0x62, 0x66, 0xA6, 0xA7, 0x67,
    0xA5, 0x65, 0x64, 0xA4, 0x6C, 0xAC, 0xAD, 0x6D, 0xAF, 0x6F,
    0x6E, 0xAE, 0xAA, 0x6A, 0x6B, 0xAB, 0x69, 0xA9, 0xA8, 0x68,
    0x78, 0xB8, 0xB9, 0x79, 0xBB, 0x7B, 0x7A, 0xBA, 0xBE, 0x7E,
    0x7F, 0xBF, 0x7D, 0xBD, 0xBC, 0x7C, 0xB4, 0x74, 0x75, 0xB5,
    0x77, 0xB7, 0xB6, 0x76, 0x72, 0xB2, 0xB3, 0x73, 0xB1, 0x71,
    0x70, 0xB0, 0x50, 0x90, 0x91, 0x51, 0x93, 0x53, 0x52, 0x92,
    0x96, 0x56, 0x57, 0x97, 0x55, 0x95, 0x94, 0x54, 0x9C, 0x5C,
    0x5D, 0x9D, 0x5F, 0x9F, 0x9E, 0x5E, 0x5A, 0x9A, 0x9B, 0x5B,
    0x99, 0x59, 0x58, 0x98, 0x88, 0x48, 0x49, 0x89, 0x4B, 0x8B,
    0x8A, 0x4A, 0x4E, 0x8E, 0x8F, 0x4F, 0x8D, 0x4D, 0x4C, 0x8C,
    0x44, 0x84, 0x85, 0x45, 0x87, 0x47, 0x46, 0x86, 0x82, 0x42,
    0x43, 0x83, 0x41, 0x81, 0x80, 0x40,
]

HEADER_PREFIX = b"\x5A\xA5"
HEADER_LEN = 14
UDP_DISCOVERY_PORT = 54366
DEFAULT_DEVICE_TYPE = 0x39  # C64RS
MAX_SAFE_CURRENT_MA = 2.5


def crc16(data: bytes) -> int:
    hi = 0xFF
    lo = 0xFF
    for b in data:
        idx = hi ^ b
        hi = lo ^ CRC_HI[idx]
        lo = CRC_LO[idx]
    return (hi << 8) | lo


def bitmap_to_channels(bitmap: bytes) -> List[int]:
    """Decode 64-bit little-endian channel bitmap into 1-based channel indices."""
    channels: List[int] = []
    for byte_idx, byte_val in enumerate(bitmap):
        for bit_idx in range(8):
            if byte_val & (1 << bit_idx):
                channels.append(byte_idx * 8 + bit_idx + 1)
    return channels


def pack_frame(
    cmd_code: int,
    body: bytes,
    device_id_hex: str = "39000001",
    device_type: int = DEFAULT_DEVICE_TYPE,
    pkg_type: int = 2,
) -> bytes:
    dev_id_rev = bytes.fromhex(device_id_hex)[::-1]
    packet_len = HEADER_LEN + len(body) + 2
    header = (
        HEADER_PREFIX
        + pkg_type.to_bytes(1, "little")
        + device_type.to_bytes(1, "little")
        + dev_id_rev
        + packet_len.to_bytes(4, "little")
        + cmd_code.to_bytes(2, "little")
    )
    payload = header + body
    return payload + crc16(payload).to_bytes(2, "little")


def parse_start_stim_body(body: bytes) -> Dict[str, object]:
    """Parse StimulationParadigm.to_bytes() payload."""
    if len(body) < 25:
        raise ValueError(f"StartStimulation body too short: {len(body)} bytes")
    bitmap = body[0:8]
    channels_1based = bitmap_to_channels(bitmap)
    duration_ms, interval_us, characteristic, mode, repeats = struct.unpack("<IIIBI", body[8:25])

    records = []
    offset = 25
    rec_fmt = "<BBiHHfHHIIIIIII"  # 46 bytes per PulseStimulation
    rec_size = struct.calcsize(rec_fmt)
    while offset + rec_size <= len(body):
        (
            ch_id,
            waveform,
            current_na,
            freq_hz,
            pulse_width_us,
            pw_ratio,
            pulse_interval_us,
            group_repeats,
            pulse_time_f,
            pulse_time_out,
            pulse_time_idle,
            delay_ms,
            ramp_up_ms,
            total_ms,
            ramp_down_ms,
        ) = struct.unpack_from(rec_fmt, body, offset)
        offset += rec_size
        records.append(
            {
                "channel_id_0based": ch_id,
                "waveform": waveform,
                "current_ma": current_na / 1_000_000.0,
                "frequency_hz": freq_hz,
                "pulse_width_us": pulse_width_us,
                "pulse_width_ratio": pw_ratio,
                "delay_ms": delay_ms,
                "total_ms": total_ms,
            }
        )
    return {
        "bitmap": bitmap,
        "channels_1based": channels_1based,
        "duration_ms": duration_ms,
        "interval_us": interval_us,
        "characteristic": characteristic,
        "mode": mode,
        "repeats": repeats,
        "records": records,
    }


class MockRSC64RS:
    def __init__(
        self,
        udp_port: int = UDP_DISCOVERY_PORT,
        device_id_hex: str = "39000001",
        device_name: str = "MOCK-RSC64RS-01",
        max_safe_ma: float = MAX_SAFE_CURRENT_MA,
    ) -> None:
        self.udp_port = udp_port
        self.device_id_hex = device_id_hex
        self.device_name = device_name
        self.max_safe_ma = max_safe_ma
        self._stop_event = threading.Event()
        self._conn_lock = threading.Lock()
        self._tcp_sock: Optional[socket.socket] = None
        self._active_target: Optional[Tuple[str, int]] = None
        self._stim_timer: Optional[threading.Timer] = None
        self._stim_active = False
        self.history: List[Dict[str, object]] = []

    def start(self) -> None:
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        udp.bind(("0.0.0.0", self.udp_port))
        udp.settimeout(0.5)
        print(f"[MockRSC64RS] Listening for UDP discovery on 0.0.0.0:{self.udp_port} ({self.device_name})")

        try:
            while not self._stop_event.is_set():
                try:
                    data, addr = udp.recvfrom(1024)
                except socket.timeout:
                    continue
                parsed = self._parse_udp_search(data, addr[0])
                if parsed is None:
                    continue
                target_ip, target_port = parsed
                with self._conn_lock:
                    if self._tcp_sock is not None and self._active_target == (target_ip, target_port):
                        continue
                threading.Thread(
                    target=self._connect_and_serve,
                    args=(target_ip, target_port),
                    daemon=True,
                ).start()
        finally:
            udp.close()

    def stop(self) -> None:
        self._stop_event.set()
        self._cancel_stim_timer()
        with self._conn_lock:
            if self._tcp_sock is not None:
                try:
                    self._tcp_sock.close()
                except OSError:
                    pass
                self._tcp_sock = None

    def _parse_udp_search(self, data: bytes, sender_ip: str) -> Optional[Tuple[str, int]]:
        if len(data) != 30 or not data.startswith(b"SHQuanLan\x00"):
            return None
        expected_crc = int.from_bytes(data[28:30], "little")
        actual_crc = crc16(data[:28])
        if expected_crc != actual_crc:
            print(f"[MockRSC64RS] Ignoring UDP packet with bad CRC from {sender_ip}")
            return None
        ip_str = socket.inet_ntoa(data[22:26])
        if ip_str == "0.0.0.0":
            ip_str = sender_ip
        port = int.from_bytes(data[26:28], "big")
        return ip_str, port

    def _connect_and_serve(self, target_ip: str, target_port: int) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(5.0)
        try:
            print(f"[MockRSC64RS] Connecting to client TCP server {target_ip}:{target_port}...")
            sock.connect((target_ip, target_port))
            sock.settimeout(0.5)
        except OSError as exc:
            print(f"[MockRSC64RS] TCP connect to {target_ip}:{target_port} failed: {exc}")
            sock.close()
            return

        with self._conn_lock:
            if self._tcp_sock is not None:
                try:
                    self._tcp_sock.close()
                except OSError:
                    pass
            self._tcp_sock = sock
            self._active_target = (target_ip, target_port)

        print(f"[MockRSC64RS] Connected to {target_ip}:{target_port}")
        buf = bytearray()
        try:
            while not self._stop_event.is_set():
                try:
                    chunk = sock.recv(4096)
                    if not chunk:
                        break
                    buf.extend(chunk)
                    while True:
                        frame = self._pop_frame(buf)
                        if frame is None:
                            break
                        cmd_code, body = frame
                        self._handle_command(sock, cmd_code, body)
                except socket.timeout:
                    continue
        except OSError as exc:
            print(f"[MockRSC64RS] TCP session ended: {exc}")
        finally:
            self._cancel_stim_timer()
            with self._conn_lock:
                if self._tcp_sock is sock:
                    self._tcp_sock = None
                    self._active_target = None
            sock.close()
            print(f"[MockRSC64RS] Disconnected from {target_ip}:{target_port}")

    @staticmethod
    def _pop_frame(buf: bytearray) -> Optional[Tuple[int, bytes]]:
        while len(buf) >= 2 and (buf[0] != 0x5A or buf[1] != 0xA5):
            del buf[0]
        if len(buf) < HEADER_LEN + 2:
            return None
        pkt_len = int.from_bytes(buf[8:12], "little")
        if pkt_len < HEADER_LEN + 2 or pkt_len > 65536:
            del buf[0]
            return None
        if len(buf) < pkt_len:
            return None
        raw = bytes(buf[:pkt_len])
        del buf[:pkt_len]
        expected_crc = int.from_bytes(raw[-2:], "little")
        if crc16(raw[:-2]) != expected_crc:
            print("[MockRSC64RS] Dropped TCP frame with CRC mismatch")
            return None
        cmd_code = int.from_bytes(raw[12:14], "little")
        body = raw[HEADER_LEN:-2]
        return cmd_code, body

    def _send_frame(self, sock: socket.socket, cmd_code: int, body: bytes) -> None:
        frame = pack_frame(cmd_code, body, device_id_hex=self.device_id_hex, device_type=DEFAULT_DEVICE_TYPE)
        with self._conn_lock:
            if self._tcp_sock is sock:
                sock.sendall(frame)

    def _cancel_stim_timer(self) -> None:
        if self._stim_timer is not None:
            self._stim_timer.cancel()
            self._stim_timer = None
        self._stim_active = False

    def _handle_command(self, sock: socket.socket, cmd_code: int, body: bytes) -> None:
        now_ms = int(time.time() * 1000)
        ts = now_ms.to_bytes(8, "little")

        if cmd_code == 0x0017:  # GetDeviceInfo
            dev_id = bytes.fromhex(self.device_id_hex)
            dev_type = DEFAULT_DEVICE_TYPE.to_bytes(4, "little")
            sw_ver = bytes.fromhex("01000200")
            hw_ver = bytes.fromhex("01000000")
            name_bytes = self.device_name.encode("utf-8")[:16].ljust(16, b"\x00")
            flag = (0).to_bytes(4, "little")
            resp = ts + b"\x00" + dev_id + dev_type + sw_ver + hw_ver + name_bytes + flag
            self._send_frame(sock, 0x0017, resp)
            print(f"[MockRSC64RS] -> Sent DeviceInfo ({self.device_name}, id={self.device_id_hex})")

        elif cmd_code == 0x0001:  # Handshake
            self._send_frame(sock, 0x0001, ts + b"\x00")

        elif cmd_code == 0x0016:  # QueryBattery
            resp = ts + b"\x00" + (4120).to_bytes(2, "little") + bytes([92, 100, 0])
            self._send_frame(sock, 0x0016, resp)

        elif cmd_code == 0x048C:  # StartStimulation
            parsed = parse_start_stim_body(body)
            records = parsed["records"]
            over_limit = [r for r in records if abs(r["current_ma"]) > self.max_safe_ma]
            if over_limit:
                print(f"[MockRSC64RS] SAFETY REJECT: current > {self.max_safe_ma} mA: {over_limit}")
                resp = ts + b"\x01" + parsed["bitmap"] + b"\x02"
                self._send_frame(sock, 0x048C, resp)
                return

            self._cancel_stim_timer()
            self._stim_active = True
            self.history.append({"event": "start", **parsed})
            summary = ", ".join(
                f"ch{r['channel_id_0based'] + 1}:{r['current_ma']:.2f}mA@{r['frequency_hz']}Hz/{r['pulse_width_us']}us"
                for r in records
            )
            print(f"[MockRSC64RS] [STIM START] duration={parsed['duration_ms']}ms | {summary}")
            resp = ts + b"\x00" + parsed["bitmap"] + b"\x00"
            self._send_frame(sock, 0x048C, resp)

            duration_sec = max(0.05, parsed["duration_ms"] / 1000.0)
            bitmap = parsed["bitmap"]

            def _finish() -> None:
                if not self._stim_active:
                    return
                self._stim_active = False
                done_ts = int(time.time() * 1000).to_bytes(8, "little")
                try:
                    self._send_frame(sock, 0x048D, done_ts + b"\x00" + bitmap + b"\x00")
                    print("[MockRSC64RS] [STIM DONE] -> Sent 0x048D notify")
                except OSError:
                    pass

            self._stim_timer = threading.Timer(duration_sec, _finish)
            self._stim_timer.daemon = True
            self._stim_timer.start()

        elif cmd_code == 0x0488:  # StopStimulation
            self._cancel_stim_timer()
            self.history.append({"event": "stop"})
            print("[MockRSC64RS] [STIM STOP]")
            self._send_frame(sock, 0x0488, ts + b"\x00")

        else:
            print(f"[MockRSC64RS] Unhandled cmd=0x{cmd_code:04X} ({len(body)}B)")


def run_self_test() -> None:
    """In-process round-trip test verifying UDP discovery + TCP GetDeviceInfo/Start/Stop."""
    test_udp_port = 54399
    mock = MockRSC64RS(udp_port=test_udp_port)
    mock_thread = threading.Thread(target=mock.start, daemon=True)
    mock_thread.start()
    time.sleep(0.2)

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    tcp_port = srv.getsockname()[1]

    # Build exact 30-byte qlsdk2 UDP discovery packet
    udp_body = (
        b"SHQuanLan\x00"
        + (0x0010).to_bytes(2, "little")
        + bytes.fromhex("F0FFFFFFFFFFFFFFFF01")
        + socket.inet_aton("127.0.0.1")
        + tcp_port.to_bytes(2, "big")
    )
    udp_pkt = udp_body + crc16(udp_body).to_bytes(2, "little")
    assert len(udp_pkt) == 30

    udp_sender = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp_sender.sendto(udp_pkt, ("127.0.0.1", test_udp_port))
    udp_sender.close()

    srv.settimeout(3.0)
    conn, _ = srv.accept()
    conn.settimeout(3.0)

    def recv_one() -> Tuple[int, bytes]:
        data = bytearray()
        while True:
            data.extend(conn.recv(4096))
            popped = MockRSC64RS._pop_frame(data)
            if popped is not None:
                return popped

    # 1) GetDeviceInfo
    conn.sendall(pack_frame(0x0017, b""))
    cmd, body = recv_one()
    assert cmd == 0x0017 and body[8] == 0
    dev_name = body[25:41].decode("utf-8").rstrip("\x00")
    assert dev_name == "MOCK-RSC64RS-01"

    # 2) StartStimulation (ch 1 & ch 9, 1.2mA, 50Hz, 200us, 0.25s)
    ch1_rec = struct.pack(
        "<BBiHHfHHIIIIIII",
        0, 1, int(1.2 * 1_000_000), 50, 200, 1.0, 0, 1, 0, 0, 0, 0, 0, 250, 0
    )
    ch9_rec = struct.pack(
        "<BBiHHfHHIIIIIII",
        8, 1, int(0.8 * 1_000_000), 50, 200, 1.0, 0, 1, 0, 0, 0, 0, 0, 250, 0
    )
    bitmap = (1 << 0) | (1 << 8)
    stim_body = bitmap.to_bytes(8, "little") + struct.pack("<IIIBI", 250, 25000, 1, 0, 0) + ch1_rec + ch9_rec
    conn.sendall(pack_frame(0x048C, stim_body))
    cmd, body = recv_one()
    assert cmd == 0x048C and body[8] == 0

    # 3) StopStimulation
    conn.sendall(pack_frame(0x0488, b"\x00\x00\x00\x00"))
    cmd, body = recv_one()
    assert cmd == 0x0488 and body[8] == 0

    conn.close()
    srv.close()
    mock.stop()
    print("[SelfTest] PASSED: UDP discovery, GetDeviceInfo, StartStimulation, StopStimulation")


def main() -> None:
    parser = argparse.ArgumentParser(description="Mock Quanlan RSC-64RS Wireless Stimulator")
    parser.add_argument("--udp-port", type=int, default=UDP_DISCOVERY_PORT)
    parser.add_argument("--device-name", default="MOCK-RSC64RS-01")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        return

    mock = MockRSC64RS(udp_port=args.udp_port, device_name=args.device_name)
    try:
        mock.start()
    except KeyboardInterrupt:
        mock.stop()


if __name__ == "__main__":
    main()
