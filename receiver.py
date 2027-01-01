#!/usr/bin/env python3
"""
Yamaha XMAX 300 (2025/2026 4.2" TFT CCU) — NaviLite Desktop Simulator (receiver.py)

Calibrated for:
- Target Dash: Yamaha XMAX 300 4.2" TFT (16:9 physical 480x272 @ 131.36 PPI = 92.8mm x 52.6mm,
  with 480x234 NaviLite active viewport = 92.8mm x 45.2mm).
- Host Monitor: 27-inch 2K QHD (2560x1440 -> 108.79 physical PPI) with Windows 125% scaling.
  Uses Windows Per-Monitor DPI Awareness v2 to bypass Windows 125% DWM bilinear blur so 1 pixel
  in Tkinter = 1 true hardware pixel on the 27" 2K panel, and provides a 1:1 Real-World Physical
  4.2-inch mode (拿實體尺量螢幕剛好就是 4.2 吋 / 9.3cm 寬！).
"""

from __future__ import annotations

import argparse
import ctypes
import io
import math
import os
import queue
import random
import re
import socket
import struct
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

from PIL import Image, ImageDraw


def enable_windows_per_monitor_dpi_awareness() -> None:
    """
    Disable Windows 125% / 150% DWM bitmap stretching so Tkinter renders 1:1 to physical
    monitor pixels (2560x1440 on a 27" 2K display).
    """
    if os.name != "nt":
        return
    try:
        # DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
        ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
        return
    except Exception:
        pass
    try:
        # PROCESS_PER_MONITOR_DPI_AWARE = 2
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
        return
    except Exception:
        pass
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


MAGIC = b"nAl@"
HEADER_SIZE = 12
CRC_SIZE = 4

# NaviLite Frame Types
FRAME_MOBILE_REQUEST = 1   # dash -> phone
FRAME_MCU_RESPONSE = 5     # dash -> phone
FRAME_MCU_UPDATE = 6       # phone <-> dash

# Payload Data Types
PDT_VALUE = 0
PDT_POINTER = 1

# NaviLite Service IDs (docs/PROTOCOL.md)
SVC_IMAGE = 0
SVC_ROAD_NAME = 3
SVC_IMAGE_STOPPED = 20
SVC_AUTH_REQUEST = 33
SVC_CMD_STOP_ROUTE = 49
SVC_CMD_ZOOM_IN = 51
SVC_CMD_ZOOM_OUT = 52
SVC_ESN_UPDATE = 66
SVC_IMAGE_ACK = 80
SVC_ESN_ACK = 81
SVC_SEC_DATA = 83
SVC_SEC_DATA_ACK = 84
SVC_SIM_IGNITION_OFF = 254  # Simulator-only trigger: peer actively closes TCP socket (EOF)

# Physical geometry of Yamaha 4.2" automotive TFT (480x272 full panel -> 131.36 PPI)
# Active NaviLite viewport on XMAX 300 is 480x234 (480x272 minus top 38px Yamaha native status bar).
XMAX_PANEL_DIAG_INCH = 4.2
XMAX_FULL_PANEL_W = 480
XMAX_FULL_PANEL_H = 272
XMAX_TFT_PPI = math.hypot(XMAX_FULL_PANEL_W, XMAX_FULL_PANEL_H) / XMAX_PANEL_DIAG_INCH  # 131.362 PPI


@dataclass(frozen=True)
class CcuModelProfile:
    key: str
    label: str
    part_number: str
    expected_width: int
    expected_height: int


PROFILES: dict[str, CcuModelProfile] = {
    "xmax_234": CcuModelProfile(
        key="xmax_234",
        label="2026 Yamaha XMAX 300 CCU (006-B3952-03 · 原生 480×234)",
        part_number="006-B3952-03",
        expected_width=480,
        expected_height=234,
    ),
    "yamaha_240": CcuModelProfile(
        key="yamaha_240",
        label="Yamaha 480×240 Profile (006-B4160-00 · 原生 480×240)",
        part_number="006-B4160-00",
        expected_width=480,
        expected_height=240,
    ),
}


def _build_crc32_mpeg2_table() -> list[int]:
    table: list[int] = []
    for i in range(256):
        c = (i << 24) & 0xFFFFFFFF
        for _ in range(8):
            if c & 0x80000000:
                c = ((c << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                c = (c << 1) & 0xFFFFFFFF
        table.append(c)
    return table


_CRC_TABLE = _build_crc32_mpeg2_table()


def crc32_mpeg2(data: bytes) -> int:
    """CRC-32/MPEG-2: poly 0x04C11DB7, init 0xFFFFFFFF, no reflection, xorout 0."""
    c = 0xFFFFFFFF
    for b in data:
        c = ((c << 8) & 0xFFFFFFFF) ^ _CRC_TABLE[((c >> 24) ^ b) & 0xFF]
    return c


def build_frame(frame_type: int, service_type: int, pdt: int, payload: bytes) -> bytes:
    header = struct.pack(
        "<4sBBBIB",
        MAGIC,
        1,
        frame_type & 0xFF,
        service_type & 0xFF,
        len(payload),
        pdt & 0xFF,
    )
    crc = crc32_mpeg2(header + payload)
    return header + struct.pack("<I", crc) + payload


@dataclass
class ParsedFrame:
    version: int
    frame_type: int
    service_type: int
    pdt: int
    crc_ok: bool
    expected_crc: int
    actual_crc: int
    payload: bytes


class SocketFrameReader:
    def __init__(self, sock: socket.socket) -> None:
        self.sock = sock
        self.buf = bytearray()

    def _fill(self, n: int) -> None:
        while len(self.buf) < n:
            chunk = self.sock.recv(16384)
            if not chunk:
                raise ConnectionError("Phone closed connection")
            self.buf.extend(chunk)

    def next_frame(self) -> ParsedFrame:
        self._fill(HEADER_SIZE + CRC_SIZE)
        dropped = 0
        while self.buf[:4] != MAGIC:
            del self.buf[0]
            dropped += 1
            self._fill(HEADER_SIZE + CRC_SIZE)
        if dropped:
            print(f"[WARN] Resynced stream after dropping {dropped} garbage byte(s)")

        _, ver, ftype, stype, size, pdt = struct.unpack("<4sBBBIB", bytes(self.buf[:HEADER_SIZE]))
        if size > 8 * 1024 * 1024:
            raise ValueError(f"Unreasonable payload size: {size}")
        total = HEADER_SIZE + CRC_SIZE + size
        self._fill(total)

        header_bytes = bytes(self.buf[:HEADER_SIZE])
        (actual_crc,) = struct.unpack("<I", bytes(self.buf[HEADER_SIZE:HEADER_SIZE + CRC_SIZE]))
        payload = bytes(self.buf[HEADER_SIZE + CRC_SIZE:total])
        del self.buf[:total]

        expected_crc = crc32_mpeg2(header_bytes + payload)
        return ParsedFrame(
            version=ver,
            frame_type=ftype,
            service_type=stype,
            pdt=pdt,
            crc_ok=(actual_crc == expected_crc),
            expected_crc=expected_crc,
            actual_crc=actual_crc,
            payload=payload,
        )


def find_adb_executable() -> Optional[str]:
    """Locate adb.exe from local.properties, ANDROID_HOME, or PATH."""
    repo_root = Path(__file__).resolve().parent
    local_props = repo_root / "local.properties"
    if local_props.exists():
        text = local_props.read_text(encoding="utf-8", errors="ignore")
        m = re.search(r"^sdk\.dir=(.+)$", text, flags=re.MULTILINE)
        if m:
            raw = m.group(1).strip().replace("\\:", ":").replace("\\\\", "\\")
            candidate = Path(raw) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if candidate.exists():
                return str(candidate)
    env_sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if env_sdk:
        candidate = Path(env_sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
        if candidate.exists():
            return str(candidate)
    return "adb"


def setup_adb_reverse(port: int) -> tuple[bool, str]:
    """Automatically configure `adb reverse tcp:<port> tcp:<port>` for connected USB phones."""
    adb = find_adb_executable()
    if not adb:
        return False, "找不到 adb"
    try:
        res = subprocess.run(
            [adb, "devices", "-l"],
            capture_output=True,
            text=True,
            timeout=4,
            creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
        )
        lines = [ln.strip() for ln in res.stdout.splitlines()[1:] if ln.strip()]
        online = [ln for ln in lines if " device " in f" {ln} "]
        if not online:
            if any("unauthorized" in ln for ln in lines):
                return False, "手機已接上，請在 S23U 螢幕點選「允許 USB 偵錯」"
            return False, "尚未偵測到 USB 手機（目前可透過 Wi-Fi 區網連線）"

        physical = [ln for ln in online if not ln.startswith("emulator-")]
        target_line = physical[0] if physical else online[0]
        chosen = target_line.split()[0]
        model_match = re.search(r"model:(\S+)", target_line)
        model_name = model_match.group(1) if model_match else chosen

        rev = subprocess.run(
            [adb, "-s", chosen, "reverse", f"tcp:{port}", f"tcp:{port}"],
            capture_output=True,
            text=True,
            timeout=4,
            creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
        )
        if rev.returncode == 0:
            tag = "實體手機" if physical else "模擬器"
            return True, f"USB 已綁定 ({tag})：{model_name} (adb reverse tcp:{port} -> PC)"
        return False, f"adb reverse 失敗：{rev.stderr.strip()}"
    except Exception as exc:
        return False, f"ADB 檢查略過：{exc}"


def get_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


class XmaxSimulatorServer:
    """Handles TCP connections and runs the Yamaha CCU NaviLite protocol state machine."""

    BT_SPP_BYTES_PER_SEC = 145 * 1024
    CCU_DECODE_OVERHEAD_SEC = 0.012

    def __init__(
        self,
        host: str,
        port: int,
        initial_profile: str = "xmax_234",
        simulate_bt_bandwidth: bool = True,
        strict_viewport_check: bool = True,
        verbose: bool = False,
        event_queue: Optional[queue.Queue] = None,
    ) -> None:
        self.host = host
        self.port = port
        self.profile_key = initial_profile
        self.simulate_bt_bandwidth = simulate_bt_bandwidth
        self.strict_viewport_check = strict_viewport_check
        self.verbose = verbose
        self.event_queue = event_queue

        self._running = False
        self._server_sock: Optional[socket.socket] = None
        self._client_sock: Optional[socket.socket] = None
        self._client_lock = threading.Lock()

    @property
    def profile(self) -> CcuModelProfile:
        return PROFILES[self.profile_key]

    def _emit(self, kind: str, **data) -> None:
        if self.event_queue is not None:
            self.event_queue.put((kind, data))

    def start(self) -> None:
        self._running = True
        threading.Thread(target=self._accept_loop, name="xmax-accept", daemon=True).start()

    def stop(self) -> None:
        self._running = False
        self.disconnect_client()
        if self._server_sock:
            try:
                self._server_sock.close()
            except OSError:
                pass

    def disconnect_client(self) -> None:
        with self._client_lock:
            sock = self._client_sock
            self._client_sock = None
        if sock:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def simulate_ignition_off(self) -> bool:
        """Actively sever the active client TCP connection from the CCU receiver side (simulating bike ignition OFF / BT EOF)."""
        with self._client_lock:
            had_client = self._client_sock is not None
        print("[XMAX-CCU] [IGNITION OFF] Receiver actively severing socket -> sending passive EOF to phone!")
        self.disconnect_client()
        self._emit("ignition_off", had_client=had_client)
        return had_client

    def send_dash_command(self, service_type: int, payload: bytes = b"", pdt: int = PDT_VALUE) -> bool:
        frame = build_frame(FRAME_MOBILE_REQUEST, service_type, pdt, payload)
        with self._client_lock:
            sock = self._client_sock
            if not sock:
                return False
            try:
                sock.sendall(frame)
                print(f"[XMAX-CCU -> PHONE] Sent dashboard command service={service_type} ({len(payload)}B)")
                return True
            except OSError:
                return False

    def _accept_loop(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.port))
        srv.listen(2)
        self._server_sock = srv
        lan_str = ", ".join(f"{ip}:{self.port}" for ip in get_lan_ips())
        print(f"[XMAX-CCU] Listening on 0.0.0.0:{self.port} (USB: 127.0.0.1:{self.port} | Wi-Fi LAN: {lan_str})")
        print(f"[XMAX-CCU] Active Profile: {self.profile.label}")
        self._emit("status", text=f"等待手機連線 (Port {self.port})…")

        while self._running:
            try:
                client, addr = srv.accept()
            except OSError:
                break
            self.disconnect_client()
            with self._client_lock:
                self._client_sock = client
            threading.Thread(
                target=self._handle_session,
                args=(client, addr),
                name="xmax-session",
                daemon=True,
            ).start()

    def _handle_session(self, client: socket.socket, addr: tuple[str, int]) -> None:
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        prof = self.profile
        print(f"\n[XMAX-CCU] === Phone connected from {addr[0]}:{addr[1]} ===")
        print(f"[XMAX-CCU] Emulating CCU Part={prof.part_number} (Expected Viewport={prof.expected_width}x{prof.expected_height})")
        self._emit("connected", peer=f"{addr[0]}:{addr[1]}", profile=prof)

        try:
            reader = SocketFrameReader(client)

            esn_payload = b"XMAX300-2026-SIM\x00"
            client.sendall(build_frame(FRAME_MCU_UPDATE, SVC_ESN_UPDATE, PDT_POINTER, esn_payload))
            print("[XMAX-CCU] -> Sent MCU_ESN_UPDATE (66)")

            got_esn_ack = False
            while not got_esn_ack:
                f = reader.next_frame()
                self._check_crc(f)
                if f.service_type == SVC_ESN_ACK:
                    got_esn_ack = True
                    print("[XMAX-CCU] <- Got MCU_ESN_UPDATE_ACK (81)")

            got_auth_req = False
            while not got_auth_req:
                f = reader.next_frame()
                self._check_crc(f)
                if f.service_type == SVC_AUTH_REQUEST:
                    got_auth_req = True
                    print(f"[XMAX-CCU] <- Got AUTH_REQUEST (33) payload={f.payload.hex()}")

            nonce = bytes(random.getrandbits(8) for _ in range(4))
            plain_sec = prof.part_number.encode("ascii") + nonce
            obfuscated_sec = bytes(b ^ 0x0A for b in plain_sec)
            client.sendall(build_frame(FRAME_MCU_UPDATE, SVC_SEC_DATA, PDT_POINTER, obfuscated_sec))
            print(f"[XMAX-CCU] -> Sent AUTH_REQUEST_SEC_DATA (83) part={prof.part_number} nonce={nonce.hex()}")

            authenticated = False
            while not authenticated:
                f = reader.next_frame()
                self._check_crc(f)
                if f.service_type == SVC_SEC_DATA_ACK:
                    if f.payload != nonce:
                        raise ValueError(f"AUTH FAILED: expected nonce {nonce.hex()}, got {f.payload.hex()}")
                    authenticated = True
                    print("[XMAX-CCU] <- Got valid AUTH_REQUEST_SEC_DATA_ACK (84) — Authenticated!")
                    self._emit("authenticated", profile=prof)

            window_start = time.perf_counter()
            window_frames = 0
            window_bytes = 0
            total_frames = 0
            current_fps = 0.0
            road_name = ""

            while self._running:
                recv_t0 = time.perf_counter()
                f = reader.next_frame()
                self._check_crc(f)

                if f.service_type == SVC_IMAGE:
                    if len(f.payload) < 4:
                        continue
                    img_type = f.payload[0]
                    (seq,) = struct.unpack("<H", f.payload[1:3])
                    jpeg_bytes = f.payload[3:]
                    jpeg_kb = len(jpeg_bytes) / 1024.0

                    sim_delay_s = 0.0
                    if self.simulate_bt_bandwidth:
                        wire_bytes = HEADER_SIZE + CRC_SIZE + len(f.payload)
                        target_dt = (wire_bytes / self.BT_SPP_BYTES_PER_SEC) + self.CCU_DECODE_OVERHEAD_SEC
                        elapsed_dt = time.perf_counter() - recv_t0
                        if target_dt > elapsed_dt:
                            sim_delay_s = target_dt - elapsed_dt
                            time.sleep(sim_delay_s)

                    img = Image.open(io.BytesIO(jpeg_bytes))
                    img.load()
                    width, height = img.size
                    active_prof = self.profile
                    size_ok = (
                        width == active_prof.expected_width and height == active_prof.expected_height
                    )

                    ack_payload = struct.pack("<H", seq)
                    with self._client_lock:
                        if self._client_sock is client:
                            client.sendall(build_frame(FRAME_MCU_RESPONSE, SVC_IMAGE_ACK, PDT_VALUE, ack_payload))

                    total_frames += 1
                    window_frames += 1
                    window_bytes += len(jpeg_bytes)
                    now = time.perf_counter()
                    window_elapsed = now - window_start

                    if window_elapsed >= 1.0:
                        current_fps = window_frames / window_elapsed
                        avg_kb = (window_bytes / max(1, window_frames)) / 1024.0
                        size_tag = "OK" if size_ok else f"MISMATCH(expect {active_prof.expected_width}x{active_prof.expected_height})"
                        bt_tag = "BT-Sim" if self.simulate_bt_bandwidth else "Raw-TCP"
                        print(
                            f"[XMAX-CCU] Bitmap: {width}x{height} [{size_tag}] | "
                            f"JPEG: {jpeg_kb:5.1f} KB (avg {avg_kb:4.1f} KB) | "
                            f"FPS: {current_fps:4.1f} ({bt_tag}) | Seq: #{seq}"
                        )
                        window_start = now
                        window_frames = 0
                        window_bytes = 0
                    elif self.verbose or total_frames == 1:
                        print(
                            f"[XMAX-CCU] Frame #{total_frames} (seq={seq}, type={img_type}) | "
                            f"Bitmap: {width}x{height} | JPEG: {jpeg_kb:.2f} KB | CRC: OK"
                        )

                    self._emit(
                        "frame",
                        image=img,
                        raw_jpeg=jpeg_bytes,
                        width=width,
                        height=height,
                        size_ok=size_ok or not self.strict_viewport_check,
                        expected_w=active_prof.expected_width,
                        expected_h=active_prof.expected_height,
                        jpeg_kb=jpeg_kb,
                        fps=current_fps if current_fps > 0 else (1.0 / max(0.001, now - recv_t0)),
                        seq=seq,
                        total_frames=total_frames,
                        road_name=road_name,
                        sim_ms=int(sim_delay_s * 1000),
                    )
                elif f.service_type == SVC_ROAD_NAME:
                    road_name = f.payload.decode("utf-8", errors="replace")
                elif f.service_type == SVC_IMAGE_STOPPED:
                    print("[XMAX-CCU] <- IMAGE_STOPPED_UPDATE (20)")
                elif f.service_type == SVC_SIM_IGNITION_OFF:
                    print("[XMAX-CCU] <- Got SVC_SIM_IGNITION_OFF (254) from test UI — actively closing CCU socket!")
                    self.simulate_ignition_off()
                    break

        except (ConnectionError, OSError) as exc:
            print(f"[XMAX-CCU] Disconnected: {exc}")
        except Exception as exc:
            print(f"[XMAX-CCU] Session error: {exc}")
        finally:
            with self._client_lock:
                if self._client_sock is client:
                    self._client_sock = None
            try:
                client.close()
            except OSError:
                pass
            self._emit("disconnected")

    @staticmethod
    def _check_crc(frame: ParsedFrame) -> None:
        if not frame.crc_ok:
            print(
                f"[XMAX-CCU] [CRC FAIL] service={frame.service_type} "
                f"expected=0x{frame.expected_crc:08x} actual=0x{frame.actual_crc:08x}"
            )


def draw_yamaha_left_zoom_overlay(img: Image.Image) -> Image.Image:
    """Draw the firmware-forced Yamaha left `+` / `-` overlay INSIDE x=0..45px of the 480x234 nav viewport."""
    out = img.convert("RGBA")
    overlay = Image.new("RGBA", out.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    # Left-side Yamaha firmware '+' / '-' overlay (x: 2..45, mid-section y: 52..182 inside 234px viewport)
    d.rounded_rectangle([2, 52, 45, 108], radius=6, fill=(16, 24, 38, 215), outline=(100, 181, 246, 225), width=1)
    d.text((19, 72), "+", fill=(255, 255, 255, 250))
    d.rounded_rectangle([2, 126, 45, 182], radius=6, fill=(16, 24, 38, 215), outline=(100, 181, 246, 225), width=1)
    d.text((21, 146), "-", fill=(255, 255, 255, 250))
    return Image.alpha_composite(out, overlay).convert("RGB")


def wrap_in_xmax_42_bezel(nav_img: Image.Image, road_name: str = "", show_chrome: bool = True) -> Image.Image:
    """
    Wrap the 480x234 (or 480x240) NaviLite viewport inside the full 480x272 (4.2-inch 16:9 @ 131.36 PPI)
    Yamaha TFT display frame: top 38px Yamaha native status bar (Clock, Signal, BT, APP, Battery) +
    bottom 480x234 full usable NaviLite canvas (zero bottom crop).
    """
    if not show_chrome:
        return nav_img.convert("RGB")

    w = nav_img.width
    nav_h = nav_img.height
    total_h = max(XMAX_FULL_PANEL_H, nav_h)
    top_h = total_h - nav_h  # 38px top Yamaha OEM status bar for 480x234 canvas

    full = Image.new("RGB", (w, total_h), (6, 9, 15))
    d = ImageDraw.Draw(full)

    if top_h > 0:
        d.rectangle([0, 0, w - 1, top_h - 1], fill=(6, 9, 15))
        d.line([0, top_h - 1, w - 1, top_h - 1], fill=(30, 58, 95), width=1)
        ty = max(2, (top_h - 12) // 2)
        d.text((12, ty), "12:30   SIGNAL   BT", fill=(226, 232, 240))
        if road_name:
            d.text((175, ty), road_name[:26], fill=(185, 205, 225))
        d.rounded_rectangle([358, ty - 2, 392, ty + 13], radius=3, outline=(56, 189, 248), width=1)
        d.text((365, ty), "APP", fill=(125, 211, 252))
        d.text((406, ty), "BAT 100%", fill=(74, 222, 128))

    # Paste active 480x234 NaviLite JPEG viewport across the entire bottom canvas
    full.paste(nav_img.convert("RGB"), (0, top_h))

    return full


def draw_physical_cm_ruler(width_px: int, monitor_ppi: float) -> Image.Image:
    """
    Draw a true physical 0..10 cm ruler calibrated to `monitor_ppi` so the user can hold a real
    ruler against their 27" 2K monitor to verify 1:1 real-world millimeter accuracy!
    """
    px_per_cm = monitor_ppi / 2.54
    px_per_mm = px_per_cm / 10.0
    ruler_w = max(width_px, int(round(10.2 * px_per_cm)) + 24)
    ruler_h = 34
    im = Image.new("RGB", (ruler_w, ruler_h), (17, 21, 28))
    d = ImageDraw.Draw(im)

    x0 = (ruler_w - width_px) // 2
    # Mark exact 9.28 cm width of the 4.2" TFT active screen above the ruler
    d.line([x0, 2, x0 + width_px - 1, 2], fill=(79, 195, 247), width=2)

    for mm in range(0, 101):
        x = x0 + int(round(mm * px_per_mm))
        if x >= ruler_w - 2:
            break
        if mm % 10 == 0:
            cm = mm // 10
            d.line([x, 6, x, 20], fill=(255, 213, 79), width=1)
            d.text((x - 3, 21), f"{cm}", fill=(230, 238, 245))
        elif mm % 5 == 0:
            d.line([x, 10, x, 20], fill=(160, 180, 200), width=1)
        else:
            d.line([x, 14, x, 20], fill=(90, 105, 125), width=1)

    d.text((x0 + int(round(10.1 * px_per_cm)), 18), "cm (實體尺校準)", fill=(144, 164, 174))
    return im


def compute_monitor_ppi(screen_px_w: int, screen_px_h: int, diag_inch: float) -> float:
    return math.hypot(screen_px_w, screen_px_h) / max(10.0, diag_inch)


def run_gui(server: XmaxSimulatorServer, port: int, monitor_inch: float = 27.0) -> None:
    # MUST enable Per-Monitor DPI Awareness BEFORE creating Tk() so Windows 125% scaling
    # does NOT blur/stretch our pixels!
    enable_windows_per_monitor_dpi_awareness()

    import tkinter as tk
    from tkinter import ttk
    from PIL import ImageTk

    root = tk.Tk()
    # Physical monitor resolution (now true 2560x1440 on 27" 2K even when Windows is set to 125%!)
    phys_screen_w = root.winfo_screenwidth()
    phys_screen_h = root.winfo_screenheight()
    # Compensate Tk widget font DPI so UI buttons/labels stay comfortable at 125% on 2K monitor
    detected_ppi = compute_monitor_ppi(phys_screen_w, phys_screen_h, monitor_inch)
    root.tk.call("tk", "scaling", detected_ppi / 72.0)

    root.title("Yamaha XMAX 300 (2026) — 4.2\" TFT 真實尺寸模擬器 (已針對 27\" 2K @ 125% 去除系統模糊)")
    root.configure(bg="#11151C")

    # View modes:
    #   "real_42" -> Exact physical 4.2" size on user's 27" 2K monitor (~398x194 px = 9.28cm x 4.52cm!)
    #   "1x"      -> 1:1 hardware pixel-for-pixel (480x234 physical monitor pixels, zero resampling)
    #   "2x"      -> 2x Nearest-Neighbor pixel inspection (960x468)
    #   "3x"      -> 3x Nearest-Neighbor pixel microscope (1440x702)
    view_mode_var = tk.StringVar(value="real_42")
    diag_inch_var = tk.DoubleVar(value=monitor_inch)
    overlay_var = tk.BooleanVar(value=True)   # Default ON in real-size mode so you see real XMAX +/- buttons!
    bezel_var = tk.BooleanVar(value=True)     # Show full 4.2" 480x272 Yamaha top/bottom status bezel + cm ruler
    bt_sim_var = tk.BooleanVar(value=server.simulate_bt_bandwidth)
    strict_var = tk.BooleanVar(value=server.strict_viewport_check)
    profile_var = tk.StringVar(value=server.profile_key)

    last_frame_data: dict = {}

    # --- Top Info Bar ---
    top_frame = tk.Frame(root, bg="#181E29", padx=14, pady=8)
    top_frame.pack(fill=tk.X)

    status_lbl = tk.Label(
        top_frame,
        text=f"等待 S23 Ultra 連線 (TCP Port {port})…",
        fg="#4FC3F7",
        bg="#181E29",
        font=("Microsoft JhengHei UI", 10, "bold"),
        anchor="w",
    )
    status_lbl.pack(fill=tk.X)

    monitor_info_lbl = tk.Label(
        top_frame,
        text=(
            f"螢幕校準：偵測到實體解析度 {phys_screen_w}×{phys_screen_h} ({monitor_inch:.1f}\" = {detected_ppi:.1f} PPI，已繞過 Windows 125% 模糊放大) "
            f"| XMAX 4.2\" 面板 = {XMAX_TFT_PPI:.1f} PPI (9.28 × 5.26 cm)"
        ),
        fg="#80CBC4",
        bg="#181E29",
        font=("Microsoft JhengHei UI", 8),
        anchor="w",
    )
    monitor_info_lbl.pack(fill=tk.X, pady=(2, 0))

    adb_lbl = tk.Label(
        top_frame,
        text="正在檢查 USB ADB 狀態…",
        fg="#A5D6A7",
        bg="#181E29",
        font=("Microsoft JhengHei UI", 8),
        anchor="w",
    )
    adb_lbl.pack(fill=tk.X, pady=(2, 0))

    lan_ips = ", ".join(f"{ip}:{port}" for ip in get_lan_ips())
    lan_lbl = tk.Label(
        top_frame,
        text=f"連線位址 ── USB 偵錯線: 127.0.0.1:{port}  |  Wi-Fi 區網: {lan_ips}",
        fg="#90A4AE",
        bg="#181E29",
        font=("Consolas", 8),
        anchor="w",
    )
    lan_lbl.pack(fill=tk.X, pady=(2, 0))

    # --- Telemetry Metrics Bar ---
    metrics_lbl = tk.Label(
        root,
        text="Bitmap: -- × --  |  JPEG: -- KB  |  FPS: --  |  Seq: --  |  CRC: --",
        fg="#FFD54F",
        bg="#0D1017",
        font=("Consolas", 10, "bold"),
        pady=6,
    )
    metrics_lbl.pack(fill=tk.X)

    # --- Center TFT Viewport Canvas ---
    canvas_wrap = tk.Frame(root, bg="#07090D", padx=24, pady=18)
    canvas_wrap.pack(fill=tk.BOTH, expand=True)

    dash_bezel_frame = tk.Frame(
        canvas_wrap,
        bg="#1A202C",
        padx=14,
        pady=12,
        highlightthickness=2,
        highlightbackground="#2D3748",
    )
    dash_bezel_frame.pack(expand=True)

    bezel_title_lbl = tk.Label(
        dash_bezel_frame,
        text="YAMAHA XMAX 300  ·  4.2\" TFT 真實物理尺寸 (拿尺量下方刻度 0~9.3 cm = 實車大小，建議退後約 65cm 騎乘視距觀看)",
        fg="#90A4AE",
        bg="#1A202C",
        font=("Microsoft JhengHei UI", 8),
    )
    bezel_title_lbl.pack(pady=(0, 6))

    img_label = tk.Label(dash_bezel_frame, bg="#000000", bd=0, highlightthickness=1, highlightbackground="#37474F")
    img_label.pack()

    ruler_label = tk.Label(dash_bezel_frame, bg="#11151C", bd=0)
    ruler_label.pack(pady=(6, 0))

    def make_standby_image() -> Image.Image:
        p = server.profile
        im = Image.new("RGB", (p.expected_width, p.expected_height), (10, 16, 28))
        d = ImageDraw.Draw(im)
        d.rectangle([0, 0, p.expected_width - 1, p.expected_height - 1], outline=(35, 90, 160), width=1)
        d.text((135, 78), "YAMAHA XMAX 300 (2026) CCU", fill=(90, 180, 255))
        d.text((118, 104), f"Part: {p.part_number}  Viewport: {p.expected_width}x{p.expected_height}", fill=(180, 200, 220))
        d.text((112, 132), "Waiting for Pillion on Galaxy S23 Ultra...", fill=(120, 140, 165))
        return im

    def refresh_canvas() -> None:
        mode = view_mode_var.get()
        cur_inch = diag_inch_var.get()
        cur_mon_ppi = compute_monitor_ppi(phys_screen_w, phys_screen_h, cur_inch)
        monitor_info_lbl.configure(
            text=(
                f"螢幕校準：實體解析度 {phys_screen_w}×{phys_screen_h} ({cur_inch:.1f}\" = {cur_mon_ppi:.1f} PPI，已關閉 Windows 125% 雙線性模糊) "
                f"| XMAX 4.2\" 原生 = {XMAX_TFT_PPI:.1f} PPI (寬 9.28 cm)"
            )
        )

        if "image" in last_frame_data:
            base: Image.Image = last_frame_data["image"]
            size_ok: bool = last_frame_data["size_ok"]
            road_name = last_frame_data.get("road_name", "")
            if not size_ok:
                err = base.convert("RGB").copy()
                d = ImageDraw.Draw(err)
                d.rectangle([18, 55, err.width - 19, err.height - 55], fill=(120, 10, 10), outline=(255, 70, 70), width=2)
                d.text((34, 82), "YAMAHA CCU: CONNECTION ERROR", fill=(255, 255, 255))
                d.text(
                    (34, 106),
                    f"Frame {last_frame_data['width']}x{last_frame_data['height']} != CCU {last_frame_data['expected_w']}x{last_frame_data['expected_h']}",
                    fill=(255, 220, 180),
                )
                base = err
            elif overlay_var.get():
                base = draw_yamaha_left_zoom_overlay(base)
        else:
            road_name = ""
            base = make_standby_image()
            if overlay_var.get():
                base = draw_yamaha_left_zoom_overlay(base)

        # Optionally embed inside full 4.2" 480x272 Yamaha top/bottom status bezel
        framed = wrap_in_xmax_42_bezel(base, road_name=road_name, show_chrome=bezel_var.get())

        if mode == "real_42":
            # Exact physical millimeter match: Monitor_PPI / XMAX_131.36_PPI (~0.828x on 27" 2560x1440)
            phys_ratio = cur_mon_ppi / XMAX_TFT_PPI
            target_w = max(1, int(round(framed.width * phys_ratio)))
            target_h = max(1, int(round(framed.height * phys_ratio)))
            # High-quality area/Lanczos resample ONLY for simulating real physical 4.2" eye perception on 109 PPI monitor
            disp = framed.resize((target_w, target_h), Image.Resampling.LANCZOS)
            bezel_title_lbl.configure(
                text=(
                    f"YAMAHA XMAX 300 · 真實 4.2 吋實車物理尺寸 ({target_w}×{target_h} 螢幕像素 = 9.28×"
                    f"{framed.height / XMAX_TFT_PPI * 2.54:.2f} cm，距離螢幕約 65cm 即為真實騎乘視覺大小)"
                ),
                fg="#80DEEA",
            )
            ruler_img = draw_physical_cm_ruler(target_w, cur_mon_ppi)
            tk_ruler = ImageTk.PhotoImage(ruler_img)
            ruler_label.configure(image=tk_ruler)
            ruler_label.image = tk_ruler
            ruler_label.pack(pady=(6, 0))
        else:
            scale = {"1x": 1, "2x": 2, "3x": 3}.get(mode, 1)
            if scale > 1:
                disp = framed.resize((framed.width * scale, framed.height * scale), Image.Resampling.NEAREST)
            else:
                disp = framed
            bezel_title_lbl.configure(
                text=f"像素點對點檢視 ({scale}x 無插值硬體像素：{disp.width}×{disp.height} px，專門檢查 1px 銳利度與 JPEG 蚊噪)",
                fg="#FFE082",
            )
            ruler_label.pack_forget()

        tk_img = ImageTk.PhotoImage(disp)
        img_label.configure(image=tk_img)
        img_label.image = tk_img

    # --- Controls Panel ---
    ctrl = tk.Frame(root, bg="#181E29", padx=14, pady=10)
    ctrl.pack(fill=tk.X)

    row1 = tk.Frame(ctrl, bg="#181E29")
    row1.pack(fill=tk.X, pady=(0, 6))

    tk.Label(row1, text="顯示尺寸模式：", fg="#80DEEA", bg="#181E29", font=("Microsoft JhengHei UI", 9, "bold")).pack(side=tk.LEFT)
    for val, txt in [
        ("real_42", "★ 真實 4.2 吋實車大小 (27\" 2K 1:1 公分校準)"),
        ("1x", "1x 原生像素 (480×234 點對點)"),
        ("2x", "2x 像素放大"),
        ("3x", "3x 顯微檢視"),
    ]:
        tk.Radiobutton(
            row1,
            text=txt,
            variable=view_mode_var,
            value=val,
            command=refresh_canvas,
            fg="#FFFFFF" if val == "real_42" else "#CFD8DC",
            bg="#181E29",
            selectcolor="#263238",
            activebackground="#181E29",
            activeforeground="#80DEEA",
            font=("Microsoft JhengHei UI", 9, "bold" if val == "real_42" else "normal"),
        ).pack(side=tk.LEFT, padx=5)

    tk.Label(row1, text=" | 螢幕吋數:", fg="#B0BEC5", bg="#181E29", font=("Microsoft JhengHei UI", 8)).pack(side=tk.LEFT, padx=(8, 2))
    inch_spin = ttk.Spinbox(
        row1,
        from_=13.0,
        to=49.0,
        increment=0.5,
        textvariable=diag_inch_var,
        width=5,
        command=refresh_canvas,
    )
    inch_spin.pack(side=tk.LEFT)
    inch_spin.bind("<Return>", lambda _e: refresh_canvas())

    row2 = tk.Frame(ctrl, bg="#181E29")
    row2.pack(fill=tk.X, pady=(2, 6))

    tk.Checkbutton(
        row2,
        text="顯示左側原廠 +/- 縮放鍵遮擋",
        variable=overlay_var,
        command=refresh_canvas,
        fg="#FFCC80",
        bg="#181E29",
        selectcolor="#263238",
        activebackground="#181E29",
    ).pack(side=tk.LEFT, padx=(0, 10))

    tk.Checkbutton(
        row2,
        text="顯示完整 4.2\" 儀表上下狀態欄外框 (480×272)",
        variable=bezel_var,
        command=refresh_canvas,
        fg="#81D4FA",
        bg="#181E29",
        selectcolor="#263238",
        activebackground="#181E29",
    ).pack(side=tk.LEFT, padx=(0, 10))

    def on_toggle_bt() -> None:
        server.simulate_bt_bandwidth = bt_sim_var.get()

    tk.Checkbutton(
        row2,
        text="模擬真實藍牙 SPP 頻寬 (~145 KB/s)",
        variable=bt_sim_var,
        command=on_toggle_bt,
        fg="#CE93D8",
        bg="#181E29",
        selectcolor="#263238",
        activebackground="#181E29",
    ).pack(side=tk.LEFT, padx=(0, 10))

    def on_toggle_strict() -> None:
        server.strict_viewport_check = strict_var.get()
        refresh_canvas()

    tk.Checkbutton(
        row2,
        text="嚴格檢驗解析度",
        variable=strict_var,
        command=on_toggle_strict,
        fg="#EF9A9A",
        bg="#181E29",
        selectcolor="#263238",
        activebackground="#181E29",
    ).pack(side=tk.LEFT)

    row3 = tk.Frame(ctrl, bg="#181E29")
    row3.pack(fill=tk.X, pady=(4, 0))

    tk.Label(row3, text="車機料號：", fg="#CFD8DC", bg="#181E29", font=("Microsoft JhengHei UI", 8)).pack(side=tk.LEFT)
    profile_combo = ttk.Combobox(
        row3,
        textvariable=profile_var,
        values=list(PROFILES.keys()),
        state="readonly",
        width=13,
    )
    profile_combo.pack(side=tk.LEFT, padx=(4, 12))

    def on_profile_change(_event=None) -> None:
        server.profile_key = profile_var.get()
        server.disconnect_client()
        last_frame_data.clear()
        refresh_canvas()

    profile_combo.bind("<<ComboboxSelected>>", on_profile_change)

    tk.Button(
        row3,
        text="把手 [+] 切歌 (svc 51)",
        command=lambda: server.send_dash_command(SVC_CMD_ZOOM_IN),
        bg="#263238",
        fg="#FFFFFF",
        relief=tk.FLAT,
        padx=8,
    ).pack(side=tk.LEFT, padx=3)
    tk.Button(
        row3,
        text="把手 [-] 切歌 (svc 52)",
        command=lambda: server.send_dash_command(SVC_CMD_ZOOM_OUT),
        bg="#263238",
        fg="#FFFFFF",
        relief=tk.FLAT,
        padx=8,
    ).pack(side=tk.LEFT, padx=3)

    def on_sim_ignition_off() -> None:
        server.simulate_ignition_off()
        last_frame_data.clear()
        refresh_canvas()

    tk.Button(
        row3,
        text="🔌 模擬熄火 (車機端斷線)",
        command=on_sim_ignition_off,
        bg="#B71C1C",
        fg="#FFFFFF",
        activebackground="#D32F2F",
        activeforeground="#FFFFFF",
        relief=tk.FLAT,
        padx=10,
    ).pack(side=tk.LEFT, padx=6)

    def save_snapshot() -> None:
        if "image" not in last_frame_data:
            return
        out_dir = Path(__file__).resolve().parent / "captures"
        out_dir.mkdir(exist_ok=True)
        ts = time.strftime("%Y%m%d_%H%M%S")
        w, h = last_frame_data["width"], last_frame_data["height"]
        jpg_path = out_dir / f"xmax_{ts}_{w}x{h}.jpg"
        png_path = out_dir / f"xmax_{ts}_{w}x{h}.png"
        jpg_path.write_bytes(last_frame_data["raw_jpeg"])
        last_frame_data["image"].save(png_path)
        print(f"[XMAX-CCU] Saved snapshot -> {png_path} & {jpg_path}")
        status_lbl.configure(text=f"已存檔：{png_path.name} ({last_frame_data['jpeg_kb']:.1f} KB)")

    tk.Button(
        row3,
        text="擷取原始幀 (PNG + JPG)",
        command=save_snapshot,
        bg="#1B5E20",
        fg="#FFFFFF",
        relief=tk.FLAT,
        padx=10,
    ).pack(side=tk.RIGHT, padx=4)

    def manual_adb_reverse() -> None:
        ok, msg = setup_adb_reverse(port)
        adb_lbl.configure(text=msg, fg="#81C784" if ok else "#FFB74D")

    tk.Button(
        row3,
        text="重新綁定 USB",
        command=manual_adb_reverse,
        bg="#0D47A1",
        fg="#FFFFFF",
        relief=tk.FLAT,
        padx=10,
    ).pack(side=tk.RIGHT, padx=4)

    def poll_adb() -> None:
        def worker() -> None:
            ok, msg = setup_adb_reverse(port)
            root.after(0, lambda: adb_lbl.configure(text=msg, fg="#81C784" if ok else "#FFB74D"))

        threading.Thread(target=worker, daemon=True).start()
        root.after(5000, poll_adb)

    def poll_events() -> None:
        assert server.event_queue is not None
        try:
            updated_frame = False
            while True:
                try:
                    kind, data = server.event_queue.get_nowait()
                except queue.Empty:
                    break
                if kind == "connected":
                    prof: CcuModelProfile = data["profile"]
                    status_lbl.configure(
                        text=f"已連線 ({data['peer']}) — 握手中 ({prof.part_number})…",
                        fg="#FFF176",
                    )
                elif kind == "authenticated":
                    prof = data["profile"]
                    status_lbl.configure(
                        text=f"S23U 驗證通過 — {prof.part_number} (目標視窗 {prof.expected_width}×{prof.expected_height})",
                        fg="#69F0AE",
                    )
                elif kind == "frame":
                    last_frame_data.update(data)
                    updated_frame = True
                elif kind == "ignition_off":
                    last_frame_data.clear()
                    updated_frame = False
                    refresh_canvas()
                    status_lbl.configure(
                        text=f"🔌 已模擬熄火（由車機接收端主動切斷 TCP 連線 / EOF）— 等待下次手動啟動 (Port {port})…",
                        fg="#FF8A80",
                    )
                elif kind == "disconnected":
                    status_lbl.configure(text=f"手機已斷線 — 等待重新連線 (Port {port})…", fg="#4FC3F7")

            if updated_frame and "image" in last_frame_data:
                d = last_frame_data
                ok_str = "1:1 OK" if d["size_ok"] else f"SIZE ERR (expect {d['expected_w']}×{d['expected_h']})"
                metrics_lbl.configure(
                    text=(
                        f"Bitmap: {d['width']} × {d['height']} [{ok_str}]  |  "
                        f"JPEG: {d['jpeg_kb']:5.1f} KB  |  "
                        f"FPS: {d['fps']:4.1f}  |  "
                        f"Seq: #{d['seq']}  |  CRC: OK"
                    ),
                    fg="#FFD54F" if d["size_ok"] else "#FF5252",
                )
                refresh_canvas()
        finally:
            root.after(16, poll_events)

    refresh_canvas()
    poll_adb()
    poll_events()

    def on_close() -> None:
        server.stop()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    root.mainloop()


def run_self_test() -> int:
    test_frame = build_frame(6, 0x54, 1, bytes.fromhex("b0a04756"))
    crc_hex = test_frame[12:16].hex()
    assert crc_hex == "24f0735b", f"CRC mismatch: got {crc_hex}, expected 24f0735b"
    print("[SELF-TEST] CRC-32/MPEG-2 vector verified (24f0735b == 24f0735b)")
    mon_ppi = compute_monitor_ppi(2560, 1440, 27.0)
    phys_w = round(480 * (mon_ppi / XMAX_TFT_PPI))
    phys_cm = phys_w / mon_ppi * 2.54
    print(f"[SELF-TEST] 27\" 2K ({mon_ppi:.2f} PPI) -> XMAX 4.2\" ({XMAX_TFT_PPI:.2f} PPI) = {phys_w}px ({phys_cm:.2f} cm)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Yamaha XMAX 300 (2026) NaviLite CCU Simulator")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=28220, help="TCP port (default: 28220)")
    parser.add_argument("--monitor-inch", type=float, default=27.0, help="Host monitor diagonal in inches (default: 27.0)")
    parser.add_argument(
        "--profile",
        choices=list(PROFILES.keys()),
        default="xmax_234",
        help="Simulated CCU model: xmax_234 (006-B3952-03, 480x234) or yamaha_240 (006-B4160-00, 480x240)",
    )
    parser.add_argument("--no-bt-throttle", action="store_true", help="Disable Bluetooth SPP ~145KB/s bandwidth simulation")
    parser.add_argument("--no-strict-size", action="store_true", help="Do not flag viewport size mismatches")
    parser.add_argument("--headless", action="store_true", help="Run console-only without Tkinter window")
    parser.add_argument("--verbose", action="store_true", help="Log every frame and setup packet")
    parser.add_argument("--self-test", action="store_true", help="Run automated protocol self-test and exit")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    ok, adb_msg = setup_adb_reverse(args.port)
    print(f"[XMAX-CCU] ADB Check: {adb_msg}")

    q: Optional[queue.Queue] = None if args.headless else queue.Queue()
    server = XmaxSimulatorServer(
        host=args.host,
        port=args.port,
        initial_profile=args.profile,
        simulate_bt_bandwidth=not args.no_bt_throttle,
        strict_viewport_check=not args.no_strict_size,
        verbose=args.verbose,
        event_queue=q,
    )
    server.start()

    if args.headless:
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            server.stop()
        return 0

    run_gui(server, args.port, monitor_inch=args.monitor_inch)
    return 0


if __name__ == "__main__":
    sys.exit(main())
