#!/usr/bin/env python3
"""
Samport Desktop Client for Windows & Linux (and cross-platform Python/Qt6)
Native Samsung Wireless & Wired DeX (mode=2) + Phone Mirroring (mode=0) Sink
for One UI 7 / 8 / 9 (Android 15-17), Galaxy Z Fold8 (SM-F971B) & Galaxy S/Z Series.

Features:
- Dual-Engine Mode: Samsung DeX (mode=2, 1920x1080 Desktop) & Phone Mirror (mode=0, iPhone Mirroring style)
- 1-Click Fold Cover / Inner Screen Switcher (Màn ngoài 1248x1972 | Màn trong 2448x1848) via cmd device_state
- Physical Phone AMOLED Hardware Screen Power-Off (SurfaceControl POWER_MODE_OFF = 0) during Phone Mirror
- Low-Latency 1080p60 H.264 Decoding (PyAV / FFmpeg) + 48 kHz 16-bit Stereo LPCM Audio (Qt6 QAudioSink)
- Native WFD UIBC Touch, Mouse, Smooth Wheel/Trackpad Scroll, PC Right-Click Context Menu & Virtual USB HID Keyboard
- 2-Way Universal Clipboard (Ctrl+C / Ctrl+V / Ctrl+X / Ctrl+A / Ctrl+Z), Vietnamese/Unicode IME & Drag-and-Drop File Transfer
- Automatic Wireless (Wi-Fi LAN) <-> Wired (USB-C Cable) Handover & One-Time USB Auto-Provisioning
"""

from __future__ import annotations

import array
import base64
import hashlib
import hmac
import locale
import os
import platform
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import webbrowser
from pathlib import Path
from typing import Callable, Optional

from PySide6.QtCore import (
    QBuffer,
    QIODevice,
    QMimeData,
    QPoint,
    QRect,
    QSize,
    Qt,
    QTimer,
    Signal,
    QObject,
)
from PySide6.QtGui import (
    QAction,
    QColor,
    QDragEnterEvent,
    QDropEvent,
    QFont,
    QIcon,
    QImage,
    QInputMethodEvent,
    QKeyEvent,
    QMouseEvent,
    QPainter,
    QGuiApplication,
    QWheelEvent,
)
from PySide6.QtMultimedia import QAudioFormat, QAudioSink, QMediaDevices
from PySide6.QtWidgets import (
    QApplication,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

try:
    import av
except ImportError:
    av = None

_LOG_LOCK = threading.Lock()


def get_log_file_path() -> Path:
    if sys.platform.startswith("win"):
        base = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "Samport" / "logs"
    else:
        base = Path.home() / ".samport" / "logs"
    base.mkdir(parents=True, exist_ok=True)
    return base / "samport.log"


def samport_log(category: str, message: str) -> None:
    try:
        from datetime import datetime
        ts = datetime.now().strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]
        clean = str(message).replace("\n", " ").replace("\r", " ")
        line = f"{ts} [{category.upper()}] {clean}\n"
        with _LOG_LOCK:
            log_path = get_log_file_path()
            if log_path.exists() and log_path.stat().st_size > 5 * 1024 * 1024:
                rot = log_path.with_suffix(".log.1")
                if rot.exists():
                    rot.unlink(missing_ok=True)
                log_path.rename(rot)
            with open(log_path, "a", encoding="utf-8") as f:
                f.write(line)
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Localization Helper (Auto Vietnamese / English)
# ---------------------------------------------------------------------------

def is_vietnamese_locale() -> bool:
    try:
        lang, _ = locale.getdefaultlocale()
        if lang and lang.lower().startswith("vi"):
            return True
    except Exception:
        pass
    env_lang = os.environ.get("LANG", "") or os.environ.get("LC_ALL", "")
    return env_lang.lower().startswith("vi")


IS_VI = is_vietnamese_locale()


def tr(vi: str, en: str) -> str:
    return vi if IS_VI else en


# ---------------------------------------------------------------------------
# Resource & ADB Helpers
# ---------------------------------------------------------------------------

def repo_root() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys._MEIPASS)  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent


def find_resource(filename: str) -> Path:
    candidates = [
        repo_root() / "dist" / filename,
        repo_root() / "assets" / filename,
        repo_root() / filename,
        Path(__file__).resolve().parent / filename,
    ]
    for c in candidates:
        if c.exists():
            return c
    return candidates[0]


def find_adb_binary() -> str:
    found = shutil.which("adb")
    if found:
        return found
    if platform.system() == "Windows":
        local_app = os.environ.get("LOCALAPPDATA", "")
        win_candidates = [
            Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
            Path("C:/Android/platform-tools/adb.exe"),
            repo_root() / "adb.exe",
        ]
        for c in win_candidates:
            if c.is_file():
                return str(c)
        return "adb.exe"
    else:
        unix_candidates = [
            Path("/usr/bin/adb"),
            Path("/usr/local/bin/adb"),
            Path("/opt/homebrew/bin/adb"),
            Path.home() / "Android" / "Sdk" / "platform-tools" / "adb",
        ]
        for c in unix_candidates:
            if c.is_file():
                return str(c)
        return "adb"


def detect_physical_usb_serial() -> Optional[str]:
    try:
        out = subprocess.check_output(
            [find_adb_binary(), "devices"],
            stderr=subprocess.STDOUT,
            timeout=2.0,
            text=True,
        )
        for line in out.splitlines()[1:]:
            parts = line.strip().split()
            if len(parts) >= 2 and parts[1] == "device" and ":" not in parts[0]:
                return parts[0]
    except Exception:
        pass
    return None


def run_adb(args: list[str], serial: Optional[str] = None, timeout: float = 8.0) -> str:
    cmd = [find_adb_binary()]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    try:
        return subprocess.check_output(
            cmd, stderr=subprocess.STDOUT, timeout=timeout, text=True
        )
    except Exception as e:
        return str(e)


# ---------------------------------------------------------------------------
# Pairing key & daemon authentication
#
# The computer keeps a random 32-byte pairing key and installs it on the phone over
# ADB (already authenticated by USB / paired wireless debugging). Over Wi-Fi, every
# TCP :7240 connection then proves knowledge of the key with a challenge-response
# (HMAC-SHA256) before sending its normal 4-byte header. USB connections go through
# `adb forward`, so the phone sees them as loopback and needs no extra step.
# ---------------------------------------------------------------------------

PAIRING_KEY_LEN = 32
PHONE_PAIRING_KEYS_DIR = "/data/local/tmp/samport_keys"
_AUTH_CONTEXT = b"samport-auth-v1"
_PAIRING_KEY_LOCK = threading.Lock()
_PAIRING_KEY_CACHE: Optional[bytes] = None


def get_pairing_key_path() -> Path:
    if sys.platform.startswith("win"):
        base = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "Samport"
    else:
        base = Path.home() / ".samport"
    base.mkdir(parents=True, exist_ok=True)
    return base / "pairing.key"


def get_pairing_key() -> bytes:
    """Returns this computer's pairing key, creating it (mode 0600) on first use."""
    global _PAIRING_KEY_CACHE
    with _PAIRING_KEY_LOCK:
        if _PAIRING_KEY_CACHE is not None:
            return _PAIRING_KEY_CACHE
        path = get_pairing_key_path()
        try:
            data = path.read_bytes()
            if len(data) == PAIRING_KEY_LEN:
                _PAIRING_KEY_CACHE = data
                return data
        except FileNotFoundError:
            pass
        key = secrets.token_bytes(PAIRING_KEY_LEN)
        tmp = path.with_suffix(".key.tmp")
        fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, key)
        finally:
            os.close(fd)
        os.replace(str(tmp), str(path))
        _PAIRING_KEY_CACHE = key
        return key


def push_pairing_key_to_phone(serial: Optional[str]) -> None:
    """Installs this computer's pairing key on the phone over ADB (shell-only directory)."""
    try:
        key = get_pairing_key()
        key_id = hashlib.sha256(key).hexdigest()[:16]
        remote = f"{PHONE_PAIRING_KEYS_DIR}/{key_id}.key"
        run_adb(["shell", f"mkdir -p {PHONE_PAIRING_KEYS_DIR} && chmod 700 {PHONE_PAIRING_KEYS_DIR}"], serial)
        run_adb(["push", str(get_pairing_key_path()), remote], serial)
        run_adb(["shell", f"chmod 600 {remote}"], serial)
        push_pairing_key_to_phone_app(serial)
        samport_log("PAIRING", f"Installed pairing key {key_id[:8]} on phone")
    except Exception as e:
        samport_log("PAIRING", f"Failed to install pairing key: {e}")


def push_pairing_key_to_phone_app(serial: Optional[str]) -> None:
    """Gives the pairing key to the Samport APK, so it can open and seal UDP messages.

    PairingReceiver is protected by android.permission.DUMP, which only the shell user (ADB) holds.
    """
    try:
        key = get_pairing_key()
        run_adb([
            "shell", "am", "broadcast",
            "-n", "com.fold8.dex/.PairingReceiver",
            "-a", "com.fold8.dex.ADD_PAIRING_KEY",
            "-f", "0x20",  # FLAG_INCLUDE_STOPPED_PACKAGES
            "--es", "key", key.hex(),
        ], serial)
    except Exception as e:
        samport_log("PAIRING", f"Failed to give pairing key to the phone app: {e}")


# Sealed UDP messages (phone app <-> computer), see SamportCrypto.java:
#   "SP1:" + base64(keyId(8) || nonce(12) || AES-256-GCM(ts_ms(8, BE) || utf8 msg) || tag(16))
#   AES key = HMAC-SHA256(pairing key, "samport-udp-v1-enc"); AAD = "samport-udp-v1|" + direction
UDP_SEAL_PREFIX = b"SP1:"
UDP_TO_PHONE = "to-phone"
UDP_TO_DESKTOP = "to-desktop"
_UDP_MAX_SKEW_MS = 120_000
_UDP_SEEN_NONCES: dict[bytes, float] = {}
_UDP_NONCE_LOCK = threading.Lock()
_UDP_DUPLICATE = object()


def _aesgcm():
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    except ImportError as e:  # pragma: no cover - dependency listed in requirements.txt
        raise RuntimeError("the 'cryptography' package is required (pip install -r requirements.txt)") from e
    return AESGCM


def _udp_key_material() -> tuple[bytes, bytes]:
    key = get_pairing_key()
    enc_key = hmac.new(key, b"samport-udp-v1-enc", hashlib.sha256).digest()
    key_id = hashlib.sha256(key).digest()[:8]
    return enc_key, key_id


def seal_udp(message: str, direction: str = UDP_TO_PHONE) -> bytes:
    enc_key, key_id = _udp_key_material()
    nonce = secrets.token_bytes(12)
    plain = struct.pack(">q", int(time.time() * 1000)) + message.encode("utf-8")
    ct = _aesgcm()(enc_key).encrypt(nonce, plain, b"samport-udp-v1|" + direction.encode("ascii"))
    return UDP_SEAL_PREFIX + base64.b64encode(key_id + nonce + ct)


def open_udp(data: bytes, direction: str = UDP_TO_DESKTOP):
    """Returns the message, None if not authentic / too old, or _UDP_DUPLICATE for a repeated copy."""
    data = data.strip()
    if not data.startswith(UDP_SEAL_PREFIX):
        return None
    try:
        raw = base64.b64decode(data[len(UDP_SEAL_PREFIX):], validate=True)
        if len(raw) < 8 + 12 + 16 + 8:
            return None
        enc_key, key_id = _udp_key_material()
        if not hmac.compare_digest(raw[:8], key_id):
            return None
        nonce = raw[8:20]
        plain = _aesgcm()(enc_key).decrypt(nonce, raw[20:], b"samport-udp-v1|" + direction.encode("ascii"))
    except Exception:
        return None
    ts = struct.unpack(">q", plain[:8])[0]
    now = time.time()
    if abs(now * 1000 - ts) > _UDP_MAX_SKEW_MS:
        return None
    with _UDP_NONCE_LOCK:
        for n, exp in list(_UDP_SEEN_NONCES.items()):
            if exp < now:
                del _UDP_SEEN_NONCES[n]
        if nonce in _UDP_SEEN_NONCES:
            return _UDP_DUPLICATE
        if len(_UDP_SEEN_NONCES) > 4096:
            return None
        _UDP_SEEN_NONCES[nonce] = now + 2 * _UDP_MAX_SKEW_MS / 1000
    return plain[8:].decode("utf-8", errors="replace")


def _open_udp_reply(data: bytes) -> Optional[str]:
    msg = open_udp(data, UDP_TO_DESKTOP)
    return msg.strip() if isinstance(msg, str) else None


def _is_loopback_host(host: str) -> bool:
    return host in ("127.0.0.1", "localhost", "::1")


def _recv_exact_sock(sock: socket.socket, count: int) -> bytes:
    buf = bytearray()
    while len(buf) < count:
        chunk = sock.recv(count - len(buf))
        if not chunk:
            raise ConnectionError("daemon closed connection during authentication")
        buf.extend(chunk)
    return bytes(buf)


_TCP_AUTH_CONTEXT = b"samport-auth-v2"
_GCM_TAG_LEN = 16
_MAX_RECORD_PLAINTEXT = 16384


def authenticate_daemon_socket(sock: socket.socket) -> tuple[bytes, bytes]:
    """Mutual pairing handshake (see Fold8DeXDaemon.performAuthHandshake).

    Returns the (client->server, server->client) AES-256-GCM session keys.
    """
    key = get_pairing_key()
    key_id = hashlib.sha256(key).digest()[:8]
    c_nonce = secrets.token_bytes(16)
    sock.sendall(b"AUT2" + key_id + c_nonce)
    head = _recv_exact_sock(sock, 4)
    if head == b"AUNO":
        raise ConnectionError("phone does not know this computer's pairing key (connect once over USB to pair)")
    if head != b"CHAL":
        raise ConnectionError("daemon does not support pairing authentication (update the phone daemon)")
    rest = _recv_exact_sock(sock, 16 + 32)
    s_nonce, server_proof = rest[:16], rest[16:]
    expected = hmac.new(key, _TCP_AUTH_CONTEXT + c_nonce + s_nonce + b"server", hashlib.sha256).digest()
    if not hmac.compare_digest(expected, server_proof):
        raise ConnectionError("phone failed to prove the pairing key (possible impostor on the network)")
    sock.sendall(hmac.new(key, _TCP_AUTH_CONTEXT + c_nonce + s_nonce + b"client", hashlib.sha256).digest())
    if _recv_exact_sock(sock, 4) != b"AUOK":
        raise ConnectionError("phone rejected pairing key (connect once over USB to pair)")
    k_c2s = hmac.new(key, b"samport-tcp-v1|c2s" + c_nonce + s_nonce, hashlib.sha256).digest()
    k_s2c = hmac.new(key, b"samport-tcp-v1|s2c" + c_nonce + s_nonce, hashlib.sha256).digest()
    return k_c2s, k_s2c


def _record_nonce(counter: int) -> bytes:
    return b"\x00\x00\x00\x00" + struct.pack(">Q", counter)


class SecureDaemonSocket:
    """Socket-like wrapper that encrypts traffic with AES-256-GCM records after the handshake.

    Supports what the client code uses: sendall, send, recv, settimeout, setsockopt, close and
    the context-manager protocol. Anything else is delegated to the underlying socket.
    """

    def __init__(self, sock: socket.socket, k_c2s: bytes, k_s2c: bytes) -> None:
        aesgcm = _aesgcm()
        self._sock = sock
        self._enc = aesgcm(k_c2s)
        self._dec = aesgcm(k_s2c)
        self._send_ctr = 0
        self._recv_ctr = 0
        self._rbuf = b""
        self._eof = False
        self._send_lock = threading.Lock()

    def sendall(self, data: bytes) -> None:
        view = memoryview(bytes(data))
        with self._send_lock:
            out = bytearray()
            for off in range(0, len(view), _MAX_RECORD_PLAINTEXT):
                ct = self._enc.encrypt(_record_nonce(self._send_ctr), bytes(view[off:off + _MAX_RECORD_PLAINTEXT]), None)
                self._send_ctr += 1
                out += struct.pack(">I", len(ct)) + ct
            if out:
                self._sock.sendall(bytes(out))

    def send(self, data: bytes) -> int:
        self.sendall(data)
        return len(data)

    def _read_record(self) -> bool:
        hdr = b""
        while len(hdr) < 4:
            chunk = self._sock.recv(4 - len(hdr))
            if not chunk:
                if hdr:
                    raise ConnectionError("truncated record")
                self._eof = True
                return False
            hdr += chunk
        n = struct.unpack(">I", hdr)[0]
        if n < _GCM_TAG_LEN or n > _MAX_RECORD_PLAINTEXT + _GCM_TAG_LEN:
            raise ConnectionError("bad record length")
        ct = _recv_exact_sock(self._sock, n)
        try:
            self._rbuf = self._dec.decrypt(_record_nonce(self._recv_ctr), ct, None)
        except Exception as e:
            raise ConnectionError("record authentication failed") from e
        self._recv_ctr += 1
        return True

    def recv(self, bufsize: int) -> bytes:
        while not self._rbuf:
            if self._eof or not self._read_record():
                return b""
        out, self._rbuf = self._rbuf[:bufsize], self._rbuf[bufsize:]
        return out

    def settimeout(self, value: Optional[float]) -> None:
        self._sock.settimeout(value)

    def setsockopt(self, *args) -> None:
        self._sock.setsockopt(*args)

    def close(self) -> None:
        self._sock.close()

    def __enter__(self) -> "SecureDaemonSocket":
        return self

    def __exit__(self, *exc) -> None:
        self.close()

    def __getattr__(self, name: str):
        return getattr(self._sock, name)


def connect_daemon(host: str, timeout: float, port: int = 7240):
    """Opens a TCP connection to the phone daemon.

    Over the USB tunnel (loopback) the plain socket is returned. Over the network the connection
    is mutually authenticated with the pairing key and encrypted (SecureDaemonSocket).
    """
    s = socket.create_connection((host, port), timeout=timeout)
    if _is_loopback_host(host):
        return s
    try:
        k_c2s, k_s2c = authenticate_daemon_socket(s)
        return SecureDaemonSocket(s, k_c2s, k_s2c)
    except Exception as e:
        samport_log("PAIRING", f"Daemon authentication with {host} failed: {e}")
        s.close()
        raise


# ---------------------------------------------------------------------------
# WFD UIBC Client (Touch / Mouse / Scroll / Pinch / Virtual USB HID Keyboard)
# ---------------------------------------------------------------------------

class UIBCClient:
    def __init__(self) -> None:
        self._sock: Optional[socket.socket] = None
        self._lock = threading.Lock()
        self.stream_width = 1920
        self.stream_height = 1080

    def connect(self, host: str, port: int) -> bool:
        self.close()
        try:
            s = socket.create_connection((host, port), timeout=5.0)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self._sock = s
            threading.Timer(0.15, self.send_hid_keyboard_init).start()
            return True
        except Exception:
            return False

    def close(self) -> None:
        with self._lock:
            s = self._sock
            self._sock = None
        if s is not None:
            try:
                s.close()
            except Exception:
                pass

    def _send(self, pkt: bytes) -> None:
        with self._lock:
            s = self._sock
            if s is None:
                return
            try:
                s.sendall(pkt)
            except Exception:
                pass

    def send_hid_keyboard_init(self) -> None:
        """
        Registers virtual kernel /dev/uhid USB keyboard ("DeX keyboard") inside libsecuibc.so
        so Samsung HoneyBoard never pops up on Display 0 when typing from PC.
        """
        pkt = bytes([
            0x00, 0x01, 0x00, 18,
            0x01,  # USB
            0x00,  # Keyboard
            0x00,  # InputReport
            0x00, 0x08,
            0, 0, 0, 0, 0, 0, 0, 0,
            0x00,
        ])
        self._send(pkt)

    def send_touch(self, action: int, x: int, y: int, pointer_id: int = 0) -> None:
        max_w = max(1, self.stream_width - 1)
        max_h = max(1, self.stream_height - 1)
        cx = max(0, min(max_w, int(x)))
        cy = max(0, min(max_h, int(y)))
        pkt = struct.pack(
            ">BBHBHBBHHB",
            0x00, 0x00, 14,
            action & 0xFF, 6,
            1, pointer_id & 0xFF,
            cx, cy,
            0x00,
        )
        self._send(pkt)

    def send_multi_touch(self, action: int, p0: tuple[int, int], p1: tuple[int, int]) -> None:
        max_w = max(1, self.stream_width - 1)
        max_h = max(1, self.stream_height - 1)
        x0 = max(0, min(max_w, int(p0[0])))
        y0 = max(0, min(max_h, int(p0[1])))
        x1 = max(0, min(max_w, int(p1[0])))
        y1 = max(0, min(max_h, int(p1[1])))
        # 2 pointers: payload length = 1 + 2 * 5 = 11 bytes -> total = 4 + 3 + 11 = 18 bytes
        pkt = struct.pack(
            ">BBHBHBBHHBHH",
            0x00, 0x00, 18,
            action & 0xFF, 11,
            2,
            0, x0, y0,
            1, x1, y1,
        )
        self._send(pkt)


class DaemonInputClient:
    """Persistent TCP_NODELAY binary mouse hover & wheel scroll client (TCP :7240 "INPT")."""

    def __init__(self) -> None:
        self._sock: Optional[socket.socket] = None
        self._lock = threading.Lock()
        self._host = ""
        self._port = 7240
        self._closed = True
        self._last_retry = 0.0

    def connect(self, host: str, port: int = 7240) -> None:
        with self._lock:
            self._host = host
            self._port = port
            self._closed = False
            self._ensure_connected_locked()

    def close(self) -> None:
        with self._lock:
            self._closed = True
            if self._sock is not None:
                try:
                    self._sock.close()
                except Exception:
                    pass
                self._sock = None

    def _ensure_connected_locked(self) -> bool:
        if self._sock is not None:
            return True
        if self._closed or not self._host:
            return False
        now = time.monotonic()
        if now - self._last_retry < 1.0:
            return False
        self._last_retry = now
        try:
            s = connect_daemon(self._host, timeout=2.0, port=self._port)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:
                s.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, 0xB8)  # DSCP EF (Wi-Fi WMM interactive priority)
            except Exception:
                pass
            s.sendall(b"INPT")
            self._sock = s
            return True
        except Exception:
            return False

    def _send_packet(self, ptype: int, nx: float, ny: float, vx: float = 0.0, vy: float = 0.0) -> None:
        pkt = struct.pack(">Bffff", ptype & 0xFF, float(nx), float(ny), float(vx), float(vy))
        with self._lock:
            if not self._ensure_connected_locked() or self._sock is None:
                return
            try:
                self._sock.sendall(pkt)
            except Exception:
                try:
                    self._sock.close()
                except Exception:
                    pass
                self._sock = None

    def send_hover(self, nx: float, ny: float) -> None:
        self._send_packet(1, nx, ny, 0.0, 0.0)

    def send_scroll(self, nx: float, ny: float, hscroll: float, vscroll: float) -> None:
        self._send_packet(2, nx, ny, hscroll, vscroll)

    def send_key(self, action: int, key1: int, key2: int = 0) -> None:
        pkt = struct.pack(
            ">BBHBHBHH",
            0x00, 0x00, 12,
            action & 0xFF, 5,
            0x00,
            key1 & 0xFFFF,
            key2 & 0xFFFF,
        )
        self._send(pkt)


# ---------------------------------------------------------------------------
# MPEG-TS Demuxer (PID 0x1011 H.264 1080p60 + PID 0x1100 WFD LPCM 48kHz Stereo)
# ---------------------------------------------------------------------------

class WFDStreamDemuxer:
    def __init__(
        self,
        on_video_frame: Callable[[QImage], None],
        on_audio_pcm_le: Callable[[bytes], None],
    ) -> None:
        self.on_video_frame = on_video_frame
        self.on_audio_pcm_le = on_audio_pcm_le
        self.video_pes = bytearray()
        self.audio_pes = bytearray()
        self.total_bytes = 0
        self.decoded_frames = 0
        self.decoded_audio_pkts = 0
        self._codec = None
        if av is not None:
            try:
                self._codec = av.CodecContext.create("h264", "r")
                self._codec.thread_type = "SLICE"
            except Exception:
                self._codec = None

    def feed_rtp_payload(self, ts_bytes: bytes) -> None:
        self.total_bytes += len(ts_bytes)
        n = len(ts_bytes)
        idx = 0
        while idx < n and ts_bytes[idx] != 0x47:
            idx += 1

        while idx + 188 <= n:
            if ts_bytes[idx] != 0x47:
                idx += 1
                continue
            b1 = ts_bytes[idx + 1]
            b2 = ts_bytes[idx + 2]
            b3 = ts_bytes[idx + 3]
            pusi = (b1 & 0x40) != 0
            pid = ((b1 & 0x1F) << 8) | b2
            afc = (b3 >> 4) & 0x03

            if (afc & 0x01) != 0:
                payload_offset = 4
                if (afc & 0x02) != 0:
                    adapt_len = ts_bytes[idx + 4]
                    payload_offset = 5 + adapt_len
                if payload_offset < 188:
                    payload = ts_bytes[idx + payload_offset : idx + 188]
                    if pid == 0x1011:
                        if pusi:
                            if self.video_pes:
                                self._process_video_pes(bytes(self.video_pes))
                                self.video_pes.clear()
                            self.video_pes.extend(payload)
                        elif self.video_pes:
                            self.video_pes.extend(payload)
                        if len(self.video_pes) >= 6:
                            pes_len = (self.video_pes[4] << 8) | self.video_pes[5]
                            if pes_len > 0 and len(self.video_pes) >= 6 + pes_len:
                                self._process_video_pes(bytes(self.video_pes))
                                self.video_pes.clear()
                    elif pid == 0x1100:
                        if pusi:
                            if self.audio_pes:
                                self._process_audio_pes(bytes(self.audio_pes))
                                self.audio_pes.clear()
                            self.audio_pes.extend(payload)
                        elif self.audio_pes:
                            self.audio_pes.extend(payload)
                        if len(self.audio_pes) >= 6:
                            pes_len = (self.audio_pes[4] << 8) | self.audio_pes[5]
                            if pes_len > 0 and len(self.audio_pes) >= 6 + pes_len:
                                self._process_audio_pes(bytes(self.audio_pes))
                                self.audio_pes.clear()
            idx += 188

    def _process_audio_pes(self, pes: bytes) -> None:
        if len(pes) <= 14:
            return
        if not (pes[0] == 0x00 and pes[1] == 0x00 and pes[2] == 0x01):
            return
        pes_payload_len = (pes[4] << 8) | pes[5]
        pes_end = min(len(pes), 6 + pes_payload_len) if pes_payload_len > 0 else len(pes)
        pes_hdr_len = pes[8]
        # 9-byte fixed PES header + pes_hdr_len + 4-byte WFD LPCM sub-header (0xA0 0x06 0x00 0x11)
        pcm_start = 9 + pes_hdr_len + 4
        if pcm_start + 4 > pes_end:
            return
        aligned_len = ((pes_end - pcm_start) // 4) * 4
        if aligned_len <= 0:
            return
        be_pcm = pes[pcm_start : pcm_start + aligned_len]
        # Byte-swap 16-bit Big-Endian WFD LPCM to 16-bit Little-Endian for Windows WASAPI / Linux PipeWire
        samples = array.array("h")
        samples.frombytes(be_pcm)
        if sys.byteorder == "little":
            samples.byteswap()
        self.decoded_audio_pkts += 1
        self.on_audio_pcm_le(samples.tobytes())

    def _process_video_pes(self, pes: bytes) -> None:
        if len(pes) <= 9 or self._codec is None:
            return
        es_offset = 0
        if pes[0] == 0x00 and pes[1] == 0x00 and pes[2] == 0x01:
            es_offset = 9 + pes[8]
        if es_offset >= len(pes):
            return
        nal_bytes = pes[es_offset:]
        try:
            packet = av.Packet(nal_bytes)
            frames = self._codec.decode(packet)
            for frame in frames:
                rgb = frame.to_ndarray(format="rgb24")
                h, w, ch = rgb.shape
                img = QImage(rgb.data, w, h, ch * w, QImage.Format.Format_RGB888).copy()
                self.decoded_frames += 1
                self.on_video_frame(img)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# Native WFD RTSP + RTP-over-TCP + UIBC Sink Session
# ---------------------------------------------------------------------------

class WFDSinkSession:
    def __init__(
        self,
        use_wifi_lan: bool,
        phone_ip: str,
        notify_phone_ip: str,
        fps: int,
        wfd_mode: int,
        fold_inner_screen: bool,
        already_triggered_on_phone: bool,
        serial: Optional[str],
        send_daemon_cmd: Callable[[str], Optional[str]],
        send_phone_udp: Callable[[str, str], None],
        on_video_frame: Callable[[QImage], None],
        on_audio_pcm_le: Callable[[bytes], None],
        on_session_ended: Callable[[], None],
    ) -> None:
        self.use_wifi_lan = use_wifi_lan
        self.phone_ip = phone_ip
        self.notify_phone_ip = notify_phone_ip or phone_ip
        self.fps = fps
        self.wfd_mode = wfd_mode
        self.fold_inner_screen = fold_inner_screen
        self.already_triggered_on_phone = already_triggered_on_phone
        self.serial = serial
        self.send_daemon_cmd = send_daemon_cmd
        self.send_phone_udp = send_phone_udp
        self.on_session_ended = on_session_ended
        self.suppress_disconnect_cleanup = False
        self.uibc = UIBCClient()
        self.daemon_input = DaemonInputClient()
        self.demuxer = WFDStreamDemuxer(on_video_frame, on_audio_pcm_le)
        self.is_running = False
        self._rtsp_sock: Optional[socket.socket] = None
        self._rtp_srv_sock: Optional[socket.socket] = None
        self._rtp_conn_sock: Optional[socket.socket] = None
        self._thread: Optional[threading.Thread] = None

    def start(self) -> None:
        if self.is_running:
            return
        self.is_running = True
        self._thread = threading.Thread(target=self._run_loop, name="SamportWFDThread", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self.is_running = False
        self.uibc.close()
        self.daemon_input.close()
        for s in (self._rtp_conn_sock, self._rtp_srv_sock, self._rtsp_sock):
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass
        self._rtp_conn_sock = None
        self._rtp_srv_sock = None
        self._rtsp_sock = None

    def _recv_exact(self, sock: socket.socket, count: int) -> Optional[bytes]:
        buf = bytearray()
        while len(buf) < count and self.is_running:
            try:
                chunk = sock.recv(count - len(buf))
                if not chunk:
                    return None
                buf.extend(chunk)
            except socket.timeout:
                continue
            except Exception:
                return None
        return bytes(buf) if len(buf) == count else None

    def _run_loop(self) -> None:
        try:
            listen_ip = self.phone_ip if self.use_wifi_lan else "127.0.0.1"
            connect_host = self.phone_ip if self.use_wifi_lan else "127.0.0.1"

            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", 19000))
            srv.listen(1)
            srv.settimeout(8.0)
            self._rtp_srv_sock = srv

            if self.use_wifi_lan:
                if not self.already_triggered_on_phone and self.serial:
                    run_adb(["forward", "--remove-all"], self.serial)
                    run_adb(["reverse", "--remove-all"], self.serial)
            else:
                run_adb(["forward", "--remove-all"], self.serial)
                run_adb(["reverse", "--remove-all"], self.serial)
                run_adb(["forward", "tcp:7236", "tcp:7236"], self.serial)
                run_adb(["forward", "tcp:7240", "tcp:7240"], self.serial)
                run_adb(["reverse", "tcp:19000", "tcp:19000"], self.serial)

            if self.already_triggered_on_phone:
                time.sleep(0.35)
            else:
                wfd_cfg_cmd = (
                    "mkdir -p /sdcard/Documents/wfd && "
                    "printf 'width 1920\\nheight 1080\\nfps 60\\nvideo_codec R1_H.264\\naudio_codec LPCM\\nhdcp 0\\nr2 0\\n"
                    "bitrate_min 20971520\\nbitrate_init 29360128\\nbitrate_max 37748736\\nqp_min 10\\nqp_max 20\\n' "
                    "> /sdcard/Documents/wfd/wfdconfig.txt && chmod 644 /sdcard/Documents/wfd/wfdconfig.txt"
                )
                if not self.use_wifi_lan and self.serial:
                    run_adb(["shell", wfd_cfg_cmd], self.serial)
                transport_tok = "WIFI" if self.use_wifi_lan else "USB"
                res_w = getattr(self, "target_width", 1920)
                res_h = getattr(self, "target_height", 1080)
                res_suffix = f":{res_w}x{res_h}:{transport_tok}" if self.wfd_mode == 2 else f":{transport_tok}"
                auth_tok = getattr(self, "auth_token", "")
                auth_suffix = f":AUTH={auth_tok}" if auth_tok else ""
                cmd_str = f"START_WFD_DEX:{listen_ip}:{self.wfd_mode}{res_suffix}{auth_suffix}"
                samport_log("WFD", f"Sending {cmd_str}")
                resp = self.send_daemon_cmd(cmd_str)
                if resp and resp.startswith("OK:STARTED:"):
                    samport_log("WFD", f"Daemon started WFD: {resp}")
                    time.sleep(0.65)
                else:
                    samport_log("WFD", f"Daemon rejected/failed START_WFD_DEX: {resp}")
                    return

            rtsp = socket.create_connection((connect_host, 7236), timeout=8.0)
            self._rtsp_sock = rtsp
            if self.notify_phone_ip and self.notify_phone_ip != "127.0.0.1":
                self.send_phone_udp(self.notify_phone_ip, f"MAC_DEX_CONNECTED:{self.wfd_mode}")

            rtsp_buf = b""
            my_cseq = 1
            session_id: Optional[str] = None
            uibc_port: Optional[int] = None

            def recv_rtsp_msg() -> Optional[tuple[str, int, str]]:
                nonlocal rtsp_buf
                while b"\r\n\r\n" not in rtsp_buf:
                    if not self.is_running:
                        return None
                    chunk = rtsp.recv(4096)
                    if not chunk:
                        return None
                    rtsp_buf += chunk
                hdr_part, rtsp_buf = rtsp_buf.split(b"\r\n\r\n", 1)
                headers = hdr_part.decode("utf-8", errors="replace")
                content_len = 0
                cseq = 1
                for line in headers.split("\r\n"):
                    low = line.lower()
                    if low.startswith("content-length:"):
                        content_len = int(line.split(":", 1)[1].strip())
                    elif low.startswith("cseq:"):
                        cseq = int(line.split(":", 1)[1].strip())
                while len(rtsp_buf) < content_len:
                    if not self.is_running:
                        return None
                    chunk = rtsp.recv(4096)
                    if not chunk:
                        return None
                    rtsp_buf += chunk
                body = rtsp_buf[:content_len].decode("utf-8", errors="replace")
                rtsp_buf = rtsp_buf[content_len:]
                return headers, cseq, body

            while self.is_running:
                msg = recv_rtsp_msg()
                if msg is None:
                    return
                headers, cseq, body = msg
                first_line = headers.split("\r\n")[0]
                if first_line.startswith("OPTIONS"):
                    m1 = f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nPublic: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\r\n\r\n"
                    rtsp.sendall(m1.encode())
                    m2 = f"OPTIONS * RTSP/1.0\r\nCSeq: {my_cseq}\r\nRequire: org.wfa.wfd1.0\r\n\r\n"
                    my_cseq += 1
                    rtsp.sendall(m2.encode())
                elif first_line.startswith("GET_PARAMETER"):
                    if "wfd_video_formats" in body:
                        m3_body = (
                            "wfd_video_formats: 38 00 03 3f 003fffff ffffffff 0003ffff 00 0000 0000 00 none none\r\n"
                            "wfd_audio_codecs: LPCM 00000002 00\r\n"
                            "wfd_client_rtp_ports: RTP/AVP/TCP;unicast 19000 0 mode=play\r\n"
                            "wfd_content_protection: none\r\n"
                            "wfd_uibc_capability: input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch, Gesture;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB;port=none\r\n"
                            "wfd_sec_screensharing: yes\r\n"
                            "wfd_sec_portrait_display: disable\r\n"
                            "wfd_sec_rotation: none\r\n"
                            "wfd_sec_hw_rotation: none\r\n"
                            f"wfd_sec_framerate: {self.fps}\r\n"
                        )
                        m3 = f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Type: text/parameters\r\nContent-Length: {len(m3_body)}\r\n\r\n{m3_body}"
                        rtsp.sendall(m3.encode())
                    else:
                        rtsp.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n\r\n".encode())
                elif first_line.startswith("SET_PARAMETER"):
                    if "port=" in body:
                        for token in body.replace("\r", ";").replace("\n", ";").split(";"):
                            if token.strip().startswith("port="):
                                try:
                                    uibc_port = int(token.strip().split("=")[1])
                                except Exception:
                                    pass
                    rtsp.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n\r\n".encode())
                    if "wfd_trigger_method: SETUP" in body:
                        setup_req = f"SETUP rtsp://{listen_ip}/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: {my_cseq}\r\nTransport: RTP/AVP/TCP;unicast;client_port=19000\r\n\r\n"
                        my_cseq += 1
                        rtsp.sendall(setup_req.encode())
                        conn, _ = srv.accept()
                        conn.settimeout(2.0)
                        try:
                            conn.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
                            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                        except Exception:
                            pass
                        self._rtp_conn_sock = conn
                elif first_line.startswith("RTSP/1.0 200 OK"):
                    if "Transport:" in headers and session_id is None:
                        for line in headers.split("\r\n"):
                            if line.lower().startswith("session:"):
                                session_id = line.split(":", 1)[1].split(";")[0].strip()
                        if uibc_port:
                            if not self.use_wifi_lan:
                                run_adb(["forward", f"tcp:{uibc_port}", f"tcp:{uibc_port}"], self.serial)
                            self.uibc.connect(connect_host, uibc_port)
                        self.daemon_input.connect(connect_host, 7240)
                        sid = session_id or "0"
                        play_req = f"PLAY rtsp://{listen_ip}/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: {my_cseq}\r\nSession: {sid}\r\n\r\n"
                        my_cseq += 1
                        rtsp.sendall(play_req.encode())
                    elif session_id is not None and cseq >= 3:
                        break

            # Start RTSP Keep-Alive thread
            def keep_alive_loop(init_buf: bytes) -> None:
                ka_buf = init_buf
                while self.is_running and self._rtsp_sock is not None:
                    try:
                        chunk = self._rtsp_sock.recv(2048)
                        if not chunk:
                            break
                        ka_buf += chunk
                        while b"\r\n\r\n" in ka_buf:
                            hdr_part, ka_buf = ka_buf.split(b"\r\n\r\n", 1)
                            hdr_str = hdr_part.decode("utf-8", errors="replace")
                            ka_cseq = 1
                            ka_len = 0
                            for line in hdr_str.split("\r\n"):
                                low = line.lower()
                                if low.startswith("cseq:"):
                                    ka_cseq = int(line.split(":", 1)[1].strip())
                                elif low.startswith("content-length:"):
                                    ka_len = int(line.split(":", 1)[1].strip())
                            if ka_len > 0 and len(ka_buf) >= ka_len:
                                ka_buf = ka_buf[ka_len:]
                            if hdr_str.startswith(("GET_PARAMETER", "SET_PARAMETER", "OPTIONS")):
                                self._rtsp_sock.sendall(f"RTSP/1.0 200 OK\r\nCSeq: {ka_cseq}\r\n\r\n".encode())
                    except Exception:
                        break

            threading.Thread(target=keep_alive_loop, args=(rtsp_buf,), daemon=True).start()

            stream_start = time.monotonic()
            sent_auto_unlock = False
            rtp_conn = self._rtp_conn_sock
            while self.is_running and rtp_conn is not None:
                len_bytes = self._recv_exact(rtp_conn, 2)
                if not len_bytes:
                    break
                pkt_len = (len_bytes[0] << 8) | len_bytes[1]
                if pkt_len <= 12:
                    break
                pkt = self._recv_exact(rtp_conn, pkt_len)
                if not pkt:
                    break
                self.demuxer.feed_rtp_payload(pkt[12:])
                if not sent_auto_unlock and (time.monotonic() - stream_start) >= 1.1:
                    sent_auto_unlock = True
                    threading.Thread(target=lambda: self.send_daemon_cmd("ENSURE_WFD_AUDIO"), daemon=True).start()
                    if self.wfd_mode == 2:
                        self.uibc.send_touch(0, 960, 540)
                        threading.Timer(0.045, lambda: self.uibc.send_touch(1, 960, 540)).start()
        except Exception:
            pass
        finally:
            self.stop()
            if not self.suppress_disconnect_cleanup:
                if self.notify_phone_ip and self.notify_phone_ip != "127.0.0.1":
                    self.send_phone_udp(self.notify_phone_ip, "MAC_DEX_DISCONNECTED")
                self.send_daemon_cmd("STOP_WFD_DEX")
                if not self.use_wifi_lan and self.serial:
                    run_adb(["forward", "--remove-all"], self.serial)
                    run_adb(["reverse", "--remove-all"], self.serial)
            self.on_session_ended()


# ---------------------------------------------------------------------------
# Interactive Display Widget (DeX 16:9 & Phone Mirror Zero-Pillarbox Crop)
# ---------------------------------------------------------------------------

class DeXInteractiveWidget(QWidget):
    def __init__(
        self,
        is_phone_mirror: bool,
        phone_w: float,
        phone_h: float,
        uibc: UIBCClient,
        daemon_input: Optional[DaemonInputClient],
        on_special_key: Callable[[int], None],
        on_right_click: Callable[[int, int], None],
        on_commit_text: Callable[[int, str], None],
        on_command_shortcut: Callable[[str], None],
        on_files_dropped: Callable[[list[Path]], None],
    ) -> None:
        super().__init__()
        self.is_phone_mirror = is_phone_mirror
        self.phone_display_w = phone_w
        self.phone_display_h = phone_h
        self.stream_w = 1920.0
        self.stream_h = 1080.0
        self.uibc = uibc
        self.daemon_input = daemon_input
        self.on_special_key = on_special_key
        self.on_right_click = on_right_click
        self.on_commit_text = on_commit_text
        self.on_command_shortcut = on_command_shortcut
        self.on_files_dropped = on_files_dropped

        self._current_image: Optional[QImage] = None
        self._last_drag_time = 0.0
        self._last_hover_time = 0.0
        self._last_hover_nx = -1.0
        self._last_hover_ny = -1.0
        self._is_scrolling = False
        self._scroll_x = 960.0
        self._scroll_y = 540.0
        self._scroll_vel_x = 0.0
        self._scroll_vel_y = 0.0
        self._last_sig_scroll_ts = 0.0
        self._scroll_timer = QTimer(self)
        self._scroll_timer.setSingleShot(True)
        self._scroll_timer.timeout.connect(self._finish_scroll_drag)
        self._displayed_preedit = ""

        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setAttribute(Qt.WidgetAttribute.WA_InputMethodEnabled, True)
        self.setAcceptDrops(True)
        self.setMouseTracking(True)

    def update_frame(self, image: QImage) -> None:
        iw = image.width()
        ih = image.height()
        if iw > 0 and ih > 0 and (iw != int(self.stream_w) or ih != int(self.stream_h)):
            self.stream_w = float(iw)
            self.stream_h = float(ih)
            self.uibc.stream_width = iw
            self.uibc.stream_height = ih
        self._current_image = image
        self.update()

    def _compute_video_rect(self) -> QRect:
        bw = max(1.0, float(self.width()))
        bh = max(1.0, float(self.height()))
        sw = max(1.0, self.stream_w)
        sh = max(1.0, self.stream_h)
        wfd_aspect = sw / sh
        phone_aspect = max(0.2, self.phone_display_w / max(1.0, self.phone_display_h))

        if self.is_phone_mirror and phone_aspect < wfd_aspect:
            view_aspect = bw / bh
            if view_aspect > phone_aspect:
                pw = bh * phone_aspect
                px = (bw - pw) / 2.0
                py = 0.0
                ph = bh
            else:
                pw = bw
                ph = bw / phone_aspect
                px = 0.0
                py = (bh - ph) / 2.0
            layer_h = ph
            layer_w = layer_h * wfd_aspect
            layer_x = (px + pw / 2.0) - (layer_w / 2.0)
            layer_y = py
            return QRect(int(round(layer_x)), int(round(layer_y)), int(round(layer_w)), int(round(layer_h)))
        else:
            cur_aspect = bw / bh
            if cur_aspect > wfd_aspect:
                vw = bh * wfd_aspect
                return QRect(int(round((bw - vw) / 2.0)), 0, int(round(vw)), int(round(bh)))
            else:
                vh = bw / wfd_aspect
                return QRect(0, int(round((bh - vh) / 2.0)), int(round(bw)), int(round(vh)))

    def _active_x_bounds(self) -> tuple[float, float]:
        sw = max(1.0, self.stream_w)
        sh = max(1.0, self.stream_h)
        wfd_aspect = sw / sh
        phone_aspect = max(0.2, self.phone_display_w / max(1.0, self.phone_display_h))
        if self.is_phone_mirror and phone_aspect < wfd_aspect:
            real_w = sh * phone_aspect
            pillar = (sw - real_w) / 2.0
            return pillar + 20.0, sw - pillar - 20.0
        return 40.0, sw - 40.0

    def _dex_coords(self, pos: QPoint) -> tuple[int, int]:
        vrect = self._compute_video_rect()
        sw = max(1.0, self.stream_w)
        sh = max(1.0, self.stream_h)
        norm_x = (pos.x() - vrect.x()) / max(1.0, float(vrect.width()))
        norm_y = (pos.y() - vrect.y()) / max(1.0, float(vrect.height()))
        dx = max(0, min(int(sw) - 1, int(norm_x * sw)))
        dy = max(0, min(int(sh) - 1, int(norm_y * sh)))
        return dx, dy

    def paintEvent(self, event) -> None:  # type: ignore[override]
        painter = QPainter(self)
        painter.fillRect(self.rect(), QColor(0, 0, 0))
        if self._current_image is not None:
            painter.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform, True)
            vrect = self._compute_video_rect()
            painter.drawImage(vrect, self._current_image)

    def _finish_scroll_drag(self) -> None:
        if not self._is_scrolling:
            return
        self._is_scrolling = False
        now = time.monotonic()
        xb_min, xb_max = self._active_x_bounds()
        max_y = max(100.0, self.stream_h - 40.0)
        if (now - self._last_sig_scroll_ts) < 0.085 and (self._scroll_vel_x ** 2 + self._scroll_vel_y ** 2) ** 0.5 >= 4.0:
            s1x = max(xb_min, min(xb_max, self._scroll_x + self._scroll_vel_x * 0.65))
            s1y = max(40.0, min(max_y, self._scroll_y + self._scroll_vel_y * 0.65))
            s2x = max(xb_min, min(xb_max, s1x + self._scroll_vel_x * 0.65))
            s2y = max(40.0, min(max_y, s1y + self._scroll_vel_y * 0.65))
            self.uibc.send_touch(2, int(round(s1x)), int(round(s1y)))
            self.uibc.send_touch(1, int(round(s2x)), int(round(s2y)))
        else:
            self.uibc.send_touch(1, int(round(self._scroll_x)), int(round(self._scroll_y)))
        self._scroll_vel_x = 0.0
        self._scroll_vel_y = 0.0

    def mousePressEvent(self, event: QMouseEvent) -> None:  # type: ignore[override]
        self._finish_scroll_drag()
        self.setFocus()
        x, y = self._dex_coords(event.position().toPoint())
        if event.button() == Qt.MouseButton.LeftButton:
            self.uibc.send_touch(0, x, y)
        elif event.button() == Qt.MouseButton.RightButton:
            if self.is_phone_mirror or (event.modifiers() & Qt.KeyboardModifier.ControlModifier):
                self.on_special_key(4)  # Android BACK
            else:
                self.on_right_click(x, y)
        elif event.button() == Qt.MouseButton.MiddleButton:
            self.on_special_key(4)

    def _norm_display_coords(self, pos: QPoint) -> tuple[float, float]:
        bw = max(1.0, float(self.width()))
        bh = max(1.0, float(self.height()))
        sw = max(1.0, self.stream_w)
        sh = max(1.0, self.stream_h)
        wfd_aspect = sw / sh
        phone_aspect = max(0.2, self.phone_display_w / max(1.0, self.phone_display_h))
        if self.is_phone_mirror and phone_aspect < wfd_aspect:
            view_aspect = bw / bh
            if view_aspect > phone_aspect:
                cw = bh * phone_aspect
                cx, cy, ch = (bw - cw) / 2.0, 0.0, bh
            else:
                ch = bw / phone_aspect
                cx, cy, cw = 0.0, (bh - ch) / 2.0, bw
        else:
            cur_aspect = bw / bh
            if cur_aspect > wfd_aspect:
                cw = bh * wfd_aspect
                cx, cy, ch = (bw - cw) / 2.0, 0.0, bh
            else:
                ch = bw / wfd_aspect
                cx, cy, cw = 0.0, (bh - ch) / 2.0, bw
        nx = max(0.0, min(1.0, (pos.x() - cx) / max(1.0, cw)))
        ny = max(0.0, min(1.0, (pos.y() - cy) / max(1.0, ch)))
        return nx, ny

    def mouseMoveEvent(self, event: QMouseEvent) -> None:  # type: ignore[override]
        if not (event.buttons() & Qt.MouseButton.LeftButton):
            if self.daemon_input is not None:
                now = time.monotonic()
                if now - self._last_hover_time >= 0.016:
                    nx, ny = self._norm_display_coords(event.position().toPoint())
                    if abs(nx - self._last_hover_nx) >= 0.0005 or abs(ny - self._last_hover_ny) >= 0.0005:
                        self._last_hover_time = now
                        self._last_hover_nx = nx
                        self._last_hover_ny = ny
                        self.daemon_input.send_hover(nx, ny)
            return
        now = time.monotonic()
        if now - self._last_drag_time < 0.004:
            return
        self._last_drag_time = now
        x, y = self._dex_coords(event.position().toPoint())
        self.uibc.send_touch(2, x, y)

    def mouseReleaseEvent(self, event: QMouseEvent) -> None:  # type: ignore[override]
        if event.button() == Qt.MouseButton.LeftButton:
            x, y = self._dex_coords(event.position().toPoint())
            self.uibc.send_touch(1, x, y)

    def wheelEvent(self, event: QWheelEvent) -> None:  # type: ignore[override]
        pixel_delta = event.pixelDelta()
        angle_delta = event.angleDelta()
        if pixel_delta.isNull() and self.daemon_input is not None:
            # Physical discrete mouse wheel -> native Android MotionEvent.ACTION_SCROLL (SOURCE_MOUSE)
            self._finish_scroll_drag()
            v_notches = float(angle_delta.y()) / 120.0
            h_notches = -float(angle_delta.x()) / 120.0
            if abs(v_notches) >= 0.01 or abs(h_notches) >= 0.01:
                vscroll = max(-4.5, min(4.5, v_notches * 1.9))
                hscroll = max(-4.5, min(4.5, h_notches * 1.9))
                nx, ny = self._norm_display_coords(event.position().toPoint())
                self.daemon_input.send_scroll(nx, ny, hscroll, vscroll)
                return
        if not pixel_delta.isNull():
            dx = float(pixel_delta.x()) * 2.05
            dy = float(pixel_delta.y()) * 2.05
        else:
            dx = (float(angle_delta.x()) / 120.0) * 72.0
            dy = (float(angle_delta.y()) / 120.0) * 72.0
        hypot_len = (dx * dx + dy * dy) ** 0.5
        if hypot_len < 0.25:
            return

        now = time.monotonic()
        xb_min, xb_max = self._active_x_bounds()
        sh = max(200.0, self.stream_h)
        min_y = 40.0
        max_y = sh - 40.0
        anchor_x, anchor_y = self._dex_coords(event.position().toPoint())

        if not self._is_scrolling:
            start_x = max(xb_min + 30.0, min(xb_max - 30.0, float(anchor_x)))
            start_y = max(80.0, min(sh - 80.0, float(anchor_y)))
            self._is_scrolling = True
            self._scroll_vel_x = dx
            self._scroll_vel_y = dy
            self._last_sig_scroll_ts = now
            self.uibc.send_touch(0, int(round(start_x)), int(round(start_y)))
            ux = dx / hypot_len
            uy = dy / hypot_len
            primer_x = max(xb_min, min(xb_max, start_x + ux * 12.0))
            primer_y = max(min_y, min(max_y, start_y + uy * 12.0))
            self.uibc.send_touch(2, int(round(primer_x)), int(round(primer_y)))
            self._scroll_x = max(xb_min, min(xb_max, primer_x + dx))
            self._scroll_y = max(min_y, min(max_y, primer_y + dy))
            self.uibc.send_touch(2, int(round(self._scroll_x)), int(round(self._scroll_y)))
        else:
            if hypot_len >= 3.0:
                self._scroll_vel_x = self._scroll_vel_x * 0.35 + dx * 0.65
                self._scroll_vel_y = self._scroll_vel_y * 0.35 + dy * 0.65
                self._last_sig_scroll_ts = now
            next_x = self._scroll_x + dx
            next_y = self._scroll_y + dy
            if next_x < xb_min + 20.0 or next_x > xb_max - 20.0 or next_y < 65.0 or next_y > (sh - 65.0):
                self.uibc.send_touch(1, int(round(self._scroll_x)), int(round(self._scroll_y)))
                reset_x = max(xb_min + 45.0, min(xb_max - 45.0, float(anchor_x)))
                reset_y = max(120.0, min(sh - 120.0, float(anchor_y)))
                self.uibc.send_touch(0, int(round(reset_x)), int(round(reset_y)))
                ux = dx / hypot_len
                uy = dy / hypot_len
                primer_x = max(xb_min, min(xb_max, reset_x + ux * 12.0))
                primer_y = max(min_y, min(max_y, reset_y + uy * 12.0))
                self.uibc.send_touch(2, int(round(primer_x)), int(round(primer_y)))
                next_x = primer_x + dx
                next_y = primer_y + dy
            self._scroll_x = max(xb_min, min(xb_max, next_x))
            self._scroll_y = max(min_y, min(max_y, next_y))
            self.uibc.send_touch(2, int(round(self._scroll_x)), int(round(self._scroll_y)))

        self._scroll_timer.start(140)

    def keyPressEvent(self, event: QKeyEvent) -> None:  # type: ignore[override]
        mods = event.modifiers()
        if mods & (Qt.KeyboardModifier.ControlModifier | Qt.KeyboardModifier.MetaModifier):
            key = event.key()
            if mods & Qt.KeyboardModifier.ShiftModifier:
                if key == Qt.Key.Key_S:
                    self.on_command_shortcut("CAPTURE_SCREENSHOT")
                    return
                elif key == Qt.Key.Key_C:
                    self.on_command_shortcut("PULL_LATEST_IMAGE")
                    return
                elif key == Qt.Key.Key_U:
                    self.on_command_shortcut("HANDOFF_URL_TO_PHONE")
                    return
            if key == Qt.Key.Key_A:
                self.on_command_shortcut("SELECT_ALL")
                return
            elif key == Qt.Key.Key_C:
                self.on_command_shortcut("COPY")
                return
            elif key == Qt.Key.Key_X:
                self.on_command_shortcut("CUT")
                return
            elif key == Qt.Key.Key_V:
                self.on_command_shortcut("PASTE")
                return
            elif key == Qt.Key.Key_Z:
                self.on_command_shortcut("REDO" if (mods & Qt.KeyboardModifier.ShiftModifier) else "UNDO")
                return
            elif key == Qt.Key.Key_BracketLeft:
                self.on_special_key(4)
                return
            elif key == Qt.Key.Key_F:
                win = self.window()
                if win.isFullScreen():
                    win.showNormal()
                else:
                    win.showFullScreen()
                return

        key = event.key()
        if key in (Qt.Key.Key_Return, Qt.Key.Key_Enter):
            self.uibc.send_key(3, 13)
            self.uibc.send_key(4, 13)
            return
        elif key == Qt.Key.Key_Backspace:
            self.uibc.send_key(3, 8)
            self.uibc.send_key(4, 8)
            return
        elif key == Qt.Key.Key_Tab:
            self.uibc.send_key(3, 9)
            self.uibc.send_key(4, 9)
            return
        elif key == Qt.Key.Key_Escape:
            self.uibc.send_key(3, 27)
            self.uibc.send_key(4, 27)
            return
        elif key == Qt.Key.Key_Left:
            self.on_special_key(21)
            return
        elif key == Qt.Key.Key_Right:
            self.on_special_key(22)
            return
        elif key == Qt.Key.Key_Down:
            self.on_special_key(20)
            return
        elif key == Qt.Key.Key_Up:
            self.on_special_key(19)
            return
        elif key == Qt.Key.Key_F11:
            win = self.window()
            if win.isFullScreen():
                win.showNormal()
            else:
                win.showFullScreen()
            return

        txt = event.text()
        if txt:
            if len(txt) == 1 and 32 <= ord(txt) <= 126:
                code = ord(txt)
                self.uibc.send_key(3, code)
                self.uibc.send_key(4, code)
            else:
                self.on_commit_text(0, txt)

    def inputMethodEvent(self, event: QInputMethodEvent) -> None:  # type: ignore[override]
        commit_str = event.commitString()
        preedit_str = event.preeditString()
        target = commit_str if commit_str else preedit_str
        old_chars = list(self._displayed_preedit)
        new_chars = list(target)
        common = 0
        while common < min(len(old_chars), len(new_chars)) and old_chars[common] == new_chars[common]:
            common += 1
        del_count = len(old_chars) - common
        append_str = "".join(new_chars[common:])
        self._displayed_preedit = "" if commit_str else preedit_str
        if del_count > 0 or append_str:
            self.on_commit_text(del_count, append_str)
        event.accept()

    def dragEnterEvent(self, event: QDragEnterEvent) -> None:  # type: ignore[override]
        if event.mimeData().hasUrls():
            event.acceptProposedAction()

    def dropEvent(self, event: QDropEvent) -> None:  # type: ignore[override]
        paths = []
        for url in event.mimeData().urls():
            if url.isLocalFile():
                p = Path(url.toLocalFile())
                if p.exists():
                    paths.append(p)
        if paths:
            self.on_files_dropped(paths)
            event.acceptProposedAction()


# ---------------------------------------------------------------------------
# Main Samport Controller & Windows / Linux UI
# ---------------------------------------------------------------------------

class BridgeSignals(QObject):
    video_frame = Signal(QImage)
    audio_pcm = Signal(bytes)
    session_ended = Signal(object)
    udp_trigger = Signal(str)
    status_updated = Signal()
    continuity_updated = Signal()
    incoming_notif = Signal(str)
    incoming_handoff = Signal(str)
    incoming_call = Signal(str)
    toast_message = Signal(str, str)
    ui_dispatch = Signal(object)


class SamportMainWindow(QMainWindow):
    def __init__(self) -> None:
        super().__init__()
        self.signals = BridgeSignals()
        self.signals.video_frame.connect(self._on_video_frame)
        self.signals.audio_pcm.connect(self._on_audio_pcm)
        self.signals.session_ended.connect(self._on_session_ended)
        self.signals.udp_trigger.connect(self._on_udp_trigger)
        self.signals.status_updated.connect(self._update_toggle_ui)
        self.signals.continuity_updated.connect(self._update_tray_ui)
        self.signals.incoming_notif.connect(self._process_incoming_notification)
        self.signals.incoming_handoff.connect(self._process_incoming_handoff_url)
        self.signals.incoming_call.connect(self._present_incoming_call_dialog)
        self.signals.toast_message.connect(self._show_tray_toast)
        self.signals.ui_dispatch.connect(self._run_on_ui)
        self._is_connecting = False
        self._connect_gen = 0
        self._last_udp_discovery_ts = 0.0
        self._daemon_recovery_lock = threading.Lock()

        self.wfd_session: Optional[WFDSinkSession] = None
        self.display_win: Optional[QMainWindow] = None
        self.display_widget: Optional[DeXInteractiveWidget] = None
        self.audio_sink: Optional[QAudioSink] = None
        self.audio_io = None

        self.selected_wfd_mode = 2  # 2 = Samsung DeX, 0 = Phone Mirror
        self.selected_fold_inner = False  # False = Cover (1248x1972), True = Inner (2448x1848)
        self.phone_logical_size = (1248.0, 1972.0)
        self.active_serial: Optional[str] = None
        self.active_wifi_ip: str = ""
        self.auto_provisioned_serial: Optional[str] = None
        self.user_initiated_stop = False
        self.is_switching_transport = False
        self._last_trigger_ts = 0.0

        # Samport Continuity Suite State
        self.tray_icon: Optional[QSystemTrayIcon] = None
        self.phone_battery = -1
        self.phone_charging = False
        self.phone_dnd = False
        self.phone_hotspot = False
        self.phone_call_state = 0
        self.last_presented_call_state = 0
        self.phone_caller = ""
        self.phone_media_title = ""
        self.phone_media_artist = ""
        self.phone_device_name = "Samsung Galaxy"
        self.phone_is_foldable = False
        self.proximity_lock_enabled = False
        self.has_ever_connected_phone = False
        self.last_phone_seen_ts = 0.0
        self.did_trigger_proximity_lock = False
        self._recent_notif_keys: list[str] = []
        self._last_handoff_url = ""
        self._last_handoff_ts = 0.0

        self._build_launcher_ui()
        self._build_system_tray()
        self._setup_audio_output()
        self._start_udp_listener()

        self._poll_timer = QTimer(self)
        self._poll_timer.timeout.connect(self._periodic_check)
        self._poll_timer.start(2000)
        self._periodic_check()

    def _setup_audio_output(self) -> None:
        try:
            fmt = QAudioFormat()
            fmt.setSampleRate(48000)
            fmt.setChannelCount(2)
            fmt.setSampleFormat(QAudioFormat.SampleFormat.Int16)
            dev = QMediaDevices.defaultAudioOutput()
            if not dev.isNull():
                self.audio_sink = QAudioSink(dev, fmt, self)
                self.audio_sink.setBufferSize(19200)
                self.audio_io = self.audio_sink.start()
        except Exception:
            self.audio_sink = None
            self.audio_io = None

    def _build_launcher_ui(self) -> None:
        self.setWindowTitle("Samport")
        self.setFixedSize(320, 392)
        self.setStyleSheet("QMainWindow { background-color: #060A2E; }")

        icon_path = find_resource("samport-icon.png")
        if icon_path.exists():
            self.setWindowIcon(QIcon(str(icon_path)))

        central = QWidget(self)
        self.setCentralWidget(central)
        layout = QVBoxLayout(central)
        layout.setContentsMargins(32, 26, 32, 26)
        layout.setSpacing(10)
        layout.setAlignment(Qt.AlignmentFlag.AlignCenter)

        logo_lbl = QLabel()
        logo_lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
        if icon_path.exists():
            pix = QIcon(str(icon_path)).pixmap(88, 88)
            logo_lbl.setPixmap(pix)
        layout.addWidget(logo_lbl)

        title_lbl = QLabel("Samport")
        title_lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
        title_lbl.setFont(QFont("Segoe UI", 20, QFont.Weight.Bold))
        title_lbl.setStyleSheet("color: #FFFFFF;")
        layout.addWidget(title_lbl)

        self.status_lbl = QLabel(tr("Bấm Bắt đầu trên điện thoại", "Tap Start on your phone"))
        self.status_lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.status_lbl.setFont(QFont("Segoe UI", 10, QFont.Weight.Medium))
        self.status_lbl.setStyleSheet("color: #A0A8B8; margin-bottom: 10px;")
        layout.addWidget(self.status_lbl)

        # Single Connect Button (DeX / Mirror mode is chosen on the phone)
        self.btn_toggle = QPushButton(tr("Kết nối", "Connect"))
        self.btn_toggle.setFixedSize(200, 48)
        self.btn_toggle.setFont(QFont("Segoe UI", 13, QFont.Weight.Bold))
        self.btn_toggle.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_toggle.clicked.connect(self._on_toggle_clicked)
        layout.addWidget(self.btn_toggle, 0, Qt.AlignmentFlag.AlignCenter)

        self.phone_remote_ready = False
        self.phone_preferred_mode = 2
        self.waiting_mirror_auth = False
        self.pending_auth_token = ""
        self.auth_cancel_flag = False
        samport_log("APP", f"Samport Desktop launched (log: {get_log_file_path()})")
        self._update_toggle_ui()

    def _pill_tab_style(self, active: bool, radius: int) -> str:
        if active:
            return f"QPushButton {{ background-color: #2563EB; color: #FFFFFF; border: none; border-radius: {radius}px; font-weight: bold; }}"
        return f"QPushButton {{ background-color: transparent; color: #A0A8B8; border: none; border-radius: {radius}px; font-weight: bold; }}"

    def _update_toggle_ui(self) -> None:
        if hasattr(self, "tb_btn_cover") and self.tb_btn_cover is not None:
            self.tb_btn_cover.setStyleSheet(self._pill_tab_style(not self.selected_fold_inner, 11))
            self.tb_btn_inner.setStyleSheet(self._pill_tab_style(self.selected_fold_inner, 11))

        if getattr(self, "waiting_mirror_auth", False):
            self.status_lbl.setText(tr("Xác thực vân tay / mật khẩu trên điện thoại...", "Authenticate on your phone..."))
            self.status_lbl.setStyleSheet("color: #38BDF8; margin-bottom: 10px;")
            self.btn_toggle.setText(tr("Hủy", "Cancel"))
            self.btn_toggle.setStyleSheet(
                "QPushButton { background-color: #DA3633; color: #FFFFFF; border: none; border-radius: 24px; font-weight: bold; }"
            )
        elif self.wfd_session is not None and self.wfd_session.is_running:
            if self.wfd_session.wfd_mode == 0:
                self.status_lbl.setText(
                    tr(f"Đang chiếu {self.phone_device_name} (Wi-Fi)", f"Mirroring {self.phone_device_name} (Wi-Fi)")
                    if self.wfd_session.use_wifi_lan
                    else tr(f"Đang chiếu {self.phone_device_name} (USB-C)", f"Mirroring {self.phone_device_name} (USB-C)")
                )
            else:
                self.status_lbl.setText(
                    tr("Đang phát DeX (Wi-Fi)", "DeX Active (Wi-Fi)")
                    if self.wfd_session.use_wifi_lan
                    else tr("Đang phát DeX (USB-C)", "DeX Active (USB-C)")
                )
            self.status_lbl.setStyleSheet("color: #3FB950; margin-bottom: 10px;")
            self.btn_toggle.setText(tr("Ngắt kết nối", "Disconnect"))
            self.btn_toggle.setStyleSheet(
                "QPushButton { background-color: #DA3633; color: #FFFFFF; border: none; border-radius: 24px; font-weight: bold; }"
            )
        elif getattr(self, "phone_remote_ready", False):
            mode_name = "Mirror" if getattr(self, "phone_preferred_mode", 2) == 0 else "DeX"
            self.status_lbl.setText(tr(f"Sẵn sàng • {mode_name}", f"Ready • {mode_name}"))
            self.status_lbl.setStyleSheet("color: #38BDF8; margin-bottom: 10px;")
            self.btn_toggle.setText(tr("Kết nối", "Connect"))
            self.btn_toggle.setStyleSheet(
                "QPushButton { background-color: #2563EB; color: #FFFFFF; border: none; border-radius: 24px; font-weight: bold; }"
            )
        else:
            self.status_lbl.setText(tr("Bấm Bắt đầu trên điện thoại", "Tap Start on your phone"))
            self.status_lbl.setStyleSheet("color: #A0A8B8; margin-bottom: 10px;")
            self.btn_toggle.setText(tr("Kết nối", "Connect"))
            self.btn_toggle.setStyleSheet(
                "QPushButton { background-color: #2563EB; color: #FFFFFF; border: none; border-radius: 24px; font-weight: bold; }"
            )

    def _switch_wfd_mode(self, mode: int) -> None:
        if self.selected_wfd_mode == mode:
            return
        self.selected_wfd_mode = mode
        self._update_toggle_ui()
        if self.wfd_session is not None:
            self.status_lbl.setText(tr("Đang chuyển chế độ...", "Switching mode..."))
            self._start_session()

    def _switch_fold_screen(self, inner: bool) -> None:
        self.selected_fold_inner = inner
        self.phone_logical_size = (2448.0, 1848.0) if inner else (1248.0, 1972.0)
        self._update_toggle_ui()
        self._apply_phone_window_geometry()
        if self.wfd_session is not None and self.wfd_session.wfd_mode == 0:
            threading.Thread(
                target=lambda: (
                    self.send_daemon_cmd_sync("SET_FOLD_SCREEN:INNER" if inner else "SET_FOLD_SCREEN:OUTER"),
                    self._poll_phone_display_size(),
                ),
                daemon=True,
            ).start()

    def _phone_mirror_window_size(self) -> tuple[int, int]:
        w, h = self.phone_logical_size
        aspect = max(0.2, w / max(1.0, h))
        if aspect < 0.85:
            th = 740
            return int(round(th * aspect)), th
        elif aspect > 1.15:
            tw = 860
            return tw, int(round(tw / aspect))
        else:
            th = 720
            return int(round(th * aspect)), th

    def _apply_phone_window_geometry(self) -> None:
        if self.display_widget is not None and self.display_widget.is_phone_mirror:
            self.display_widget.phone_display_w = self.phone_logical_size[0]
            self.display_widget.phone_display_h = self.phone_logical_size[1]
            self.display_widget.update()
        if self.display_win is not None and self.wfd_session is not None and self.wfd_session.wfd_mode == 0:
            iw, ih = self._phone_mirror_window_size()
            self.display_win.resize(iw, ih + 34)

    def _on_toggle_clicked(self) -> None:
        if getattr(self, "waiting_mirror_auth", False):
            self.auth_cancel_flag = True
            tok = getattr(self, "pending_auth_token", "")
            self.waiting_mirror_auth = False
            self.pending_auth_token = ""
            samport_log("AUTH", f"User cancelled Mirror auth on PC (token={tok})")
            if tok:
                threading.Thread(target=lambda: self.send_daemon_cmd_sync(f"CANCEL_AUTH:{tok}"), daemon=True).start()
            self._update_toggle_ui()
        if getattr(self, "_is_connecting", False):
            self._is_connecting = False
            self._connect_gen += 1
            samport_log("CONNECT", "User cancelled pending connection on PC")
            self._update_toggle_ui()
        elif self.wfd_session is not None:
            self._stop_session()
        else:
            self._start_session()

    def _run_on_ui(self, fn) -> None:
        try:
            if callable(fn):
                fn()
        except Exception as exc:
            samport_log("UI_ERR", f"UI dispatch error: {exc}")

    def _start_session(self) -> None:
        if self._is_connecting:
            return
        self.user_initiated_stop = False
        self.auth_cancel_flag = False
        self._is_connecting = True
        self._connect_gen += 1
        my_gen = self._connect_gen
        samport_log("CONNECT", f"User clicked Connect on PC (gen={my_gen})")
        self.status_lbl.setText(tr("Đang kiểm tra trạng thái điện thoại...", "Checking phone status..."))
        self.btn_toggle.setText(tr("Hủy", "Cancel"))

        def worker():
            try:
                usb_serial = detect_physical_usb_serial()
                use_wifi = not bool(usb_serial)
                target_ip = self.active_wifi_ip or ""
                probe_daemon_alive = True

                if usb_serial:
                    self.active_serial = usb_serial
                    run_adb(["forward", "tcp:7240", "tcp:7240"], usb_serial)
                else:
                    probe = self.probe_phone_apk_over_udp()
                    if probe is not None:
                        target_ip = probe["ip"]
                        probe_daemon_alive = probe["daemon_alive"]
                        if target_ip:
                            self.active_wifi_ip = target_ip
                        self.phone_remote_ready = probe["ready"]
                        self.phone_preferred_mode = probe["mode"]
                    if not target_ip:
                        samport_log("CONNECT", "Phone not found on USB or Wi-Fi")
                        def _not_found():
                            if self._connect_gen != my_gen:
                                return
                            self._is_connecting = False
                            self._update_toggle_ui()
                            self.status_lbl.setText(tr("Không tìm thấy điện thoại", "Phone not found"))
                        self.signals.ui_dispatch.emit(_not_found)
                        return

                if self._connect_gen != my_gen or not self._is_connecting:
                    return
                host = target_ip if use_wifi else "127.0.0.1"
                cfg = ""
                if (not use_wifi) or probe_daemon_alive:
                    for attempt in range(3):
                        resp = self.send_daemon_cmd_to_host(host, "GET_REMOTE_CONFIG") or ""
                        if resp.startswith("REMOTE_CONFIG:"):
                            cfg = resp
                            break
                        if attempt < 2:
                            time.sleep(0.25)

                if not cfg.startswith("REMOTE_CONFIG:"):
                    if self._connect_gen != my_gen or not self._is_connecting:
                        return
                    self.signals.ui_dispatch.emit(
                        lambda: self.status_lbl.setText(tr("Đang khởi động lại dịch vụ điện thoại...", "Recovering phone service..."))
                    )
                    if self._recover_phone_daemon_if_needed(use_wifi, usb_serial, target_ip):
                        for attempt in range(5):
                            resp = self.send_daemon_cmd_to_host(host, "GET_REMOTE_CONFIG") or ""
                            if resp.startswith("REMOTE_CONFIG:"):
                                cfg = resp
                                break
                            if attempt < 4:
                                time.sleep(0.25)

                if self._connect_gen != my_gen or not self._is_connecting:
                    return
                if not cfg.startswith("REMOTE_CONFIG:"):
                    samport_log("CONNECT", f"Phone daemon unreachable ({host}:7240)")
                    def _unreach():
                        if self._connect_gen != my_gen:
                            return
                        self._is_connecting = False
                        self._update_toggle_ui()
                        self.status_lbl.setText(
                            tr("Dịch vụ điện thoại chưa chạy — cắm cáp USB 1 lần", "Phone service offline — connect USB once")
                            if use_wifi
                            else tr("Không kết nối được điện thoại", "Cannot reach phone")
                        )
                    self.signals.ui_dispatch.emit(_unreach)
                    return

                parts = cfg[len("REMOTE_CONFIG:"):].split(":")
                ready = len(parts) >= 1 and parts[0].strip() == "1"
                mode = 0 if (len(parts) >= 2 and parts[1].strip() == "0") else 2
                self.phone_remote_ready = ready
                self.phone_preferred_mode = mode
                self.selected_wfd_mode = mode

                if not ready:
                    samport_log("CONNECT", "Blocked: phone is NOT Ready")
                    def _not_ready():
                        if self._connect_gen != my_gen:
                            return
                        self._is_connecting = False
                        self._update_toggle_ui()
                        self.status_lbl.setText(tr("Hãy mở Samport trên điện thoại và bấm Bắt đầu", "Open Samport on phone and tap Start"))
                    self.signals.ui_dispatch.emit(_not_ready)
                    return

                mode_label = "Mirror" if mode == 0 else "DeX"
                samport_log("CONNECT", f"Phone Ready in {mode_label} mode -> opening {mode_label} ({'Wi-Fi' if use_wifi else 'USB'})")
                def _open():
                    if self._connect_gen != my_gen or not self._is_connecting:
                        return
                    self._is_connecting = False
                    self._open_display_window(use_wifi_lan=use_wifi, phone_ip=host, already_triggered=False)
                    self._update_toggle_ui()
                self.signals.ui_dispatch.emit(_open)
            except Exception as exc:
                samport_log("CONNECT_ERR", f"Connect worker error: {exc}")
                def _err():
                    if self._connect_gen != my_gen:
                        return
                    self._is_connecting = False
                    self._update_toggle_ui()
                    self.status_lbl.setText(tr("Lỗi kết nối", "Connection error"))
                self.signals.ui_dispatch.emit(_err)

        threading.Thread(target=worker, daemon=True).start()

    def _stop_session(self) -> None:
        self.user_initiated_stop = True
        self._is_connecting = False
        self._connect_gen += 1
        s = self.wfd_session
        self.wfd_session = None
        if s is not None:
            s.stop()
        self._close_display_window()
        if self.active_wifi_ip:
            self.send_udp_to_phone(self.active_wifi_ip, "MAC_REQUEST_STOP")
        threading.Thread(target=lambda: self.send_daemon_cmd_sync("STOP_WFD_DEX"), daemon=True).start()
        self._update_toggle_ui()
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def _close_display_window(self) -> None:
        win = self.display_win
        self.display_win = None
        self.display_widget = None
        self.tb_btn_cover = None
        self.tb_btn_inner = None
        if win is not None:
            win.close()

    def _open_display_window(self, use_wifi_lan: bool, phone_ip: str, already_triggered: bool, auth_token: str = "") -> None:
        if self.wfd_session is not None:
            prev = self.wfd_session
            self.wfd_session = None
            prev.suppress_disconnect_cleanup = True
            prev.stop()
        self._close_display_window()

        is_phone_mode = self.selected_wfd_mode == 0
        if is_phone_mode:
            self.phone_logical_size = (2448.0, 1848.0) if self.selected_fold_inner else (1248.0, 1972.0)
            win_w, win_h = self._phone_mirror_window_size()
        else:
            win_w, win_h = 1360, 765

        dwin = QMainWindow()
        dwin.setWindowTitle(
            tr("Samport — Điện thoại", "Samport — Phone Mirror")
            if is_phone_mode
            else "Samport — Samsung DeX"
        )
        dwin.setStyleSheet("QMainWindow { background-color: #000000; }")

        container = QWidget(dwin)
        vbox = QVBoxLayout(container)
        vbox.setContentsMargins(0, 0, 0, 0)
        vbox.setSpacing(0)

        # In Phone Mirror mode, attach a compact header bar with Màn ngoài | Màn trong switcher
        self.tb_btn_cover = None
        self.tb_btn_inner = None
        if is_phone_mode:
            hbar = QWidget()
            hbar.setFixedHeight(34)
            hbar.setStyleSheet("background-color: #060A2E;")
            hlayout = QHBoxLayout(hbar)
            hlayout.setContentsMargins(10, 4, 10, 4)
            hlayout.addStretch()

            pill = QWidget()
            pill.setFixedSize(164, 26)
            pill.setStyleSheet("background-color: #11183C; border-radius: 13px;")
            prow = QHBoxLayout(pill)
            prow.setContentsMargins(2, 2, 2, 2)
            prow.setSpacing(2)

            self.tb_btn_cover = QPushButton(tr("Màn ngoài", "Cover"))
            self.tb_btn_cover.setFixedSize(78, 22)
            self.tb_btn_cover.setCursor(Qt.CursorShape.PointingHandCursor)
            self.tb_btn_cover.clicked.connect(lambda: self._switch_fold_screen(False))

            self.tb_btn_inner = QPushButton(tr("Màn trong", "Inner"))
            self.tb_btn_inner.setFixedSize(78, 22)
            self.tb_btn_inner.setCursor(Qt.CursorShape.PointingHandCursor)
            self.tb_btn_inner.clicked.connect(lambda: self._switch_fold_screen(True))

            prow.addWidget(self.tb_btn_cover)
            prow.addWidget(self.tb_btn_inner)
            hlayout.addWidget(pill)
            vbox.addWidget(hbar)

        session_holder: list[Optional[WFDSinkSession]] = [None]
        session = WFDSinkSession(
            use_wifi_lan=use_wifi_lan,
            phone_ip=phone_ip,
            notify_phone_ip=self.active_wifi_ip or phone_ip,
            fps=60,
            wfd_mode=self.selected_wfd_mode,
            fold_inner_screen=self.selected_fold_inner,
            already_triggered_on_phone=already_triggered,
            serial=self.active_serial,
            send_daemon_cmd=self.send_daemon_cmd_sync,
            send_phone_udp=self.send_udp_to_phone,
            on_video_frame=lambda img: self.signals.video_frame.emit(img),
            on_audio_pcm_le=lambda pcm: self.signals.audio_pcm.emit(pcm),
            on_session_ended=lambda: self.signals.session_ended.emit(session_holder[0]),
        )
        session_holder[0] = session
        res_pref = getattr(self, "selected_dex_res", "auto")
        if res_pref == "1080p":
            tw, th, tfps = 1920, 1080, 60
        elif res_pref == "1440p":
            tw, th, tfps = 2560, 1440, 60
        elif res_pref == "4k":
            tw, th, tfps = 3840, 2160, 30
        else:
            # Auto: detect primary monitor physical pixel resolution (4K/5K -> 1440p60, standard -> 1080p60)
            tw, th, tfps = 1920, 1080, 60
            try:
                sc = self.screen() or QApplication.primaryScreen()
                if sc is not None:
                    dpr = max(1.0, float(sc.devicePixelRatio()))
                    sz = sc.size()
                    if int(round(sz.width() * dpr)) >= 3400 or int(round(sz.height() * dpr)) >= 2000:
                        tw, th, tfps = 2560, 1440, 60
            except Exception:
                pass
        session.target_width = 1920 if is_phone_mode else tw
        session.target_height = 1080 if is_phone_mode else th
        session.fps = 60 if is_phone_mode else tfps
        session.auth_token = auth_token

        vwidget = DeXInteractiveWidget(
            is_phone_mirror=is_phone_mode,
            phone_w=self.phone_logical_size[0],
            phone_h=self.phone_logical_size[1],
            uibc=session.uibc,
            daemon_input=session.daemon_input,
            on_special_key=self._send_dex_keyevent,
            on_right_click=self._send_dex_right_click,
            on_commit_text=self._commit_text_sync,
            on_command_shortcut=self._handle_command_shortcut,
            on_files_dropped=self._handle_files_dropped,
        )
        vbox.addWidget(vwidget, 1)
        dwin.setCentralWidget(container)
        dwin.resize(win_w, win_h + (34 if is_phone_mode else 0))

        orig_close = dwin.closeEvent

        def on_dwin_close(ev) -> None:
            if self.display_win is dwin and self.wfd_session is not None:
                self._stop_session()
            if orig_close:
                orig_close(ev)

        dwin.closeEvent = on_dwin_close  # type: ignore[method-assign]
        self.hide()
        dwin.show()
        vwidget.setFocus()

        self.display_win = dwin
        self.display_widget = vwidget
        self.wfd_session = session
        session.start()
        self._update_toggle_ui()

    def _on_video_frame(self, img: QImage) -> None:
        if self.display_widget is not None:
            self.display_widget.update_frame(img)

    def _on_audio_pcm(self, pcm_le: bytes) -> None:
        if self.audio_io is not None:
            try:
                self.audio_io.write(pcm_le)
            except Exception:
                pass

    def _on_session_ended(self, ended_session=None) -> None:
        if ended_session is not None and self.wfd_session is not ended_session:
            return
        if self.is_switching_transport:
            return
        was_wired = self.wfd_session is not None and not self.wfd_session.use_wifi_lan
        ended_mode = self.wfd_session.wfd_mode if self.wfd_session is not None else self.selected_wfd_mode
        self.wfd_session = None
        self._close_display_window()
        self._update_toggle_ui()
        if was_wired and not self.user_initiated_stop:
            def _handover_worker():
                if detect_physical_usb_serial() is not None:
                    self.signals.ui_dispatch.emit(lambda: (self.showNormal(), self.raise_(), self.activateWindow()))
                    return
                probe = self.probe_phone_apk_over_udp()
                wifi_ip = (probe["ip"] if probe else "") or (self.active_wifi_ip or "")
                ready_ok = False
                if wifi_ip:
                    self.active_wifi_ip = wifi_ip
                    cfg = self.send_daemon_cmd_to_host(wifi_ip, "GET_REMOTE_CONFIG") or ""
                    if cfg.startswith("REMOTE_CONFIG:"):
                        p = cfg[len("REMOTE_CONFIG:"):].split(":")
                        ready_ok = len(p) >= 1 and p[0].strip() == "1"
                def _apply_handover():
                    if wifi_ip and ready_ok and self.wfd_session is None and not self.user_initiated_stop:
                        self.selected_wfd_mode = ended_mode
                        self.status_lbl.setText(tr("Đang chuyển sang Không dây...", "Switching to Wireless..."))
                        self._open_display_window(use_wifi_lan=True, phone_ip=wifi_ip, already_triggered=False)
                        self._update_toggle_ui()
                    else:
                        self.showNormal()
                        self.raise_()
                        self.activateWindow()
                self.signals.ui_dispatch.emit(_apply_handover)
            threading.Thread(target=_handover_worker, daemon=True).start()
            return
        self.showNormal()
        self.raise_()
        self.activateWindow()

    def send_daemon_cmd_to_host(self, host: str, cmd: str) -> Optional[str]:
        if not host:
            return None
        is_long_cmd = cmd.startswith("START_WFD_DEX:") or cmd == "STOP_WFD_DEX" or cmd.startswith("SET_FOLD_SCREEN:")
        recv_timeout = 6.0 if is_long_cmd else 2.0
        try:
            with connect_daemon(host, timeout=2.0) as s:
                s.settimeout(recv_timeout)
                s.sendall(f"CMD\n{cmd}\n".encode("utf-8"))
                data = bytearray()
                while True:
                    chunk = s.recv(4096)
                    if not chunk:
                        break
                    data.extend(chunk)
                    if b"\n" in chunk:
                        break
                text = data.decode("utf-8", errors="replace").strip()
                if text:
                    return text
        except Exception:
            pass
        return None

    def probe_phone_apk_over_udp(self) -> Optional[dict]:
        targets = ["255.255.255.255"]
        if self.active_wifi_ip and self.active_wifi_ip != "127.0.0.1":
            targets.insert(0, self.active_wifi_ip)
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                s.settimeout(0.45)
                sealed_discover = seal_udp("MAC_DISCOVER")
                for host in targets:
                    try:
                        s.sendto(sealed_discover, (host, 7238))
                    except Exception:
                        pass
                data, _ = s.recvfrom(65535)
                reply = _open_udp_reply(data)
                if not reply or not reply.startswith("FOLD8_APK_HERE:"):
                    return None
                parts = reply.split(":")
                if len(parts) < 4:
                    return None
                return {
                    "ip": parts[1].strip(),
                    "has_perm": parts[2].strip() == "1",
                    "daemon_alive": parts[3].strip() == "1",
                    "active": len(parts) >= 5 and parts[4].strip() == "1",
                    "ready": len(parts) >= 6 and parts[5].strip() == "1",
                    "mode": 0 if (len(parts) >= 7 and parts[6].strip() == "0") else 2,
                }
        except Exception:
            return None

    def send_udp_request_to_phone(self, phone_ip: str, message: str, timeout: float = 5.5) -> Optional[str]:
        if not phone_ip:
            return None
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.settimeout(timeout)
                s.sendto(seal_udp(message), (phone_ip, 7238))
                data, _ = s.recvfrom(65535)
                return _open_udp_reply(data)
        except Exception:
            return None

    def _ensure_daemon_running_locked(self, target_serial: Optional[str], force_replace: bool = False) -> None:
        # Always (re)install this computer's pairing key: the daemon reloads keys on every
        # authentication, so this works even when the daemon is already running.
        push_pairing_key_to_phone(target_serial)
        jar = find_resource("fold8-dex-daemon.jar")
        if not jar.exists():
            return
        ps_out = run_adb(["shell", "ps -ef 2>/dev/null | grep '[F]old8DeXDaemon' || true"], target_serial)
        is_running = bool(ps_out.strip())
        try:
            local_sha = hashlib.sha256(jar.read_bytes()).hexdigest()
        except Exception:
            local_sha = ""
        remote_sha = run_adb(
            ["shell", "sha256sum /data/local/tmp/fold8-dex-daemon.jar 2>/dev/null | awk '{print $1}'"],
            target_serial,
        ).strip().lower()
        jar_matches = bool(local_sha) and local_sha == remote_sha
        if is_running and jar_matches and not force_replace:
            samport_log("DAEMON", "Fold8DeXDaemon already running with matching binary -> skipping pkill/restart")
            return
        if is_running and not jar_matches:
            samport_log("DAEMON", f"Replacing outdated Fold8DeXDaemon binary (remote={remote_sha[:8]}, local={local_sha[:8]})")
        run_adb(["push", str(jar), "/data/local/tmp/fold8-dex-daemon.jar"], target_serial)
        if is_running:
            run_adb(["shell", "pkill -f '^app_process.*Fold8DeXDaemon' >/dev/null 2>&1 || true"], target_serial)
            time.sleep(0.3)
        run_adb([
            "shell",
            "nohup setsid app_process -Djava.class.path=/data/local/tmp/fold8-dex-daemon.jar /data/local/tmp com.fold8.dex.Fold8DeXDaemon >/dev/null 2>&1 < /dev/null &",
        ], target_serial)
        time.sleep(0.45)

    def _recover_phone_daemon_if_needed(self, use_wifi: bool, usb_serial: Optional[str], wifi_ip: str) -> bool:
        if (not use_wifi) and usb_serial:
            with self._daemon_recovery_lock:
                run_adb(["forward", "tcp:7240", "tcp:7240"], usb_serial)
                if (self.send_daemon_cmd_to_host("127.0.0.1", "PING") or "").startswith("PONG"):
                    return True
                samport_log("RECOVERY", f"Ensuring daemon running over USB ({usb_serial})")
                self._ensure_daemon_running_locked(usb_serial, force_replace=False)
                run_adb(["forward", "tcp:7240", "tcp:7240"], usb_serial)
                if wifi_ip:
                    self.send_udp_request_to_phone(wifi_ip, "MAC_SYNC_CONFIG", timeout=1.5)
                for _ in range(8):
                    if (self.send_daemon_cmd_to_host("127.0.0.1", "PING") or "").startswith("PONG"):
                        return True
                    time.sleep(0.25)
                return False

        if use_wifi and wifi_ip:
            with self._daemon_recovery_lock:
                if (self.send_daemon_cmd_to_host(wifi_ip, "PING") or "").startswith("PONG"):
                    return True
                samport_log("RECOVERY", f"Requesting passive wireless bootstrap from {wifi_ip}")
                resp = self.send_udp_request_to_phone(wifi_ip, "MAC_REQUEST_BOOTSTRAP", timeout=6.0) or ""
                if resp.startswith("OK:DAEMON_ALREADY_ALIVE"):
                    return True
                if resp.startswith("OK:BOOTSTRAP:"):
                    parts = resp.split(":")
                    b_ip = parts[2] if len(parts) >= 3 and parts[2] else wifi_ip
                    b_port = int(parts[3]) if len(parts) >= 4 and parts[3].isdigit() else 0
                    if b_port > 0:
                        target = f"{b_ip}:{b_port}"
                        _, out = run_adb(["connect", target], None, timeout=6.0)
                        if "connected to" in out.lower():
                            self._ensure_daemon_running_locked(target, force_replace=False)
                            run_adb(["shell", "settings", "put", "global", "adb_wifi_enabled", "0"], target)
                            run_adb(["disconnect", target], None, timeout=3.0)
                            self.send_udp_request_to_phone(b_ip, "MAC_SYNC_CONFIG", timeout=1.8)
                            for _ in range(6):
                                if (self.send_daemon_cmd_to_host(b_ip, "PING") or "").startswith("PONG"):
                                    return True
                                time.sleep(0.25)
        return False

    # -----------------------------------------------------------------------
    # Daemon TCP :7240 & UDP :7238/:7239 Commands
    # -----------------------------------------------------------------------

    def _daemon_target_hosts(self) -> list[str]:
        hosts = []
        is_wired = self.wfd_session is not None and not self.wfd_session.use_wifi_lan
        if is_wired:
            hosts.append("127.0.0.1")
        if self.active_wifi_ip and self.active_wifi_ip != "127.0.0.1":
            hosts.append(self.active_wifi_ip)
        if not is_wired:
            hosts.append("127.0.0.1")
        return hosts

    def send_daemon_cmd_sync(self, cmd: str) -> Optional[str]:
        is_long_cmd = cmd.startswith("START_WFD_DEX:") or cmd == "STOP_WFD_DEX" or cmd.startswith("SET_FOLD_SCREEN:")
        recv_timeout = 6.0 if is_long_cmd else 2.0
        for host in self._daemon_target_hosts():
            try:
                with connect_daemon(host, timeout=2.0) as s:
                    s.settimeout(recv_timeout)
                    s.sendall(f"CMD\n{cmd}\n".encode("utf-8"))
                    data = bytearray()
                    while True:
                        chunk = s.recv(4096)
                        if not chunk:
                            break
                        data.extend(chunk)
                        if b"\n" in chunk:
                            break
                    text = data.decode("utf-8", errors="replace").strip()
                    if text:
                        return text
            except Exception:
                pass
        return None

    def send_udp_to_phone(self, phone_ip: str, message: str) -> None:
        targets = ["255.255.255.255"]
        if phone_ip and phone_ip != "127.0.0.1" and phone_ip not in targets:
            targets.insert(0, phone_ip)
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                data = seal_udp(message)
                for host in targets:
                    try:
                        s.sendto(data, (host, 7238))
                    except Exception:
                        pass
        except Exception:
            pass

    def _start_udp_listener(self) -> None:
        def loop() -> None:
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                s.bind(("0.0.0.0", 7237))
                last_reject_log = 0.0
                while True:
                    data, addr = s.recvfrom(65535)
                    # Only sealed messages from a paired phone are accepted (see SamportCrypto.java).
                    opened = open_udp(data, UDP_TO_DESKTOP)
                    if opened is _UDP_DUPLICATE:
                        continue
                    if not isinstance(opened, str):
                        if time.monotonic() - last_reject_log > 10.0:
                            last_reject_log = time.monotonic()
                            samport_log("SECURITY", f"Ignored unauthenticated UDP message from {addr[0]}")
                        continue
                    msg = opened.strip()
                    if msg.startswith("FOLD8_QUERY_USB"):
                        has_usb = 1 if detect_physical_usb_serial() is not None else 0
                        s.sendto(seal_udp(f"MAC_USB_STATUS:{has_usb}", UDP_TO_PHONE), addr)
                    else:
                        self.signals.udp_trigger.emit(msg)
            except Exception:
                pass

        threading.Thread(target=loop, daemon=True).start()

    def _on_udp_trigger(self, msg: str) -> None:
        now = time.monotonic()
        if msg.startswith("FOLD8_WFD_USB_READY:") or msg.startswith("FOLD8_WFD_READY:"):
            parts = msg.split(":")
            if len(parts) >= 2 and parts[1]:
                self.active_wifi_ip = parts[1]
            samport_log("UDP", f"Ignored unsolicited phone trigger (passive model): {msg}")
        elif msg.startswith("FOLD8_NEED_BOOTSTRAP:") or msg.startswith("FOLD8_NEED_DAEMON_BOOTSTRAP:"):
            parts = msg.split(":")
            if len(parts) >= 3 and parts[1]:
                if self.wfd_session is not None or self._is_connecting:
                    samport_log("BOOTSTRAP", f"Ignored UDP bootstrap ({msg}) while session/Connect is active")
                    return
                ip = parts[1].strip()
                port = int(parts[2].strip()) if parts[2].strip().isdigit() else 0
                self.active_wifi_ip = ip
                samport_log("BOOTSTRAP", f"Phone requested passive wireless daemon bootstrap ({ip}:{port})")
                def _boot_worker():
                    with self._daemon_recovery_lock:
                        if (self.send_daemon_cmd_to_host(ip, "PING") or "").startswith("PONG"):
                            return
                        if port > 0:
                            target = f"{ip}:{port}"
                            _, out = run_adb(["connect", target], None, timeout=6.0)
                            if "connected to" in out.lower():
                                self._ensure_daemon_running_locked(target, force_replace=False)
                                run_adb(["shell", "settings", "put", "global", "adb_wifi_enabled", "0"], target)
                                run_adb(["disconnect", target], None, timeout=3.0)
                                self.send_udp_request_to_phone(ip, "MAC_SYNC_CONFIG", timeout=1.8)
                threading.Thread(target=_boot_worker, daemon=True).start()
        elif msg.startswith("FOLD8_STOP_DEX:") or msg.startswith("FOLD8_WFD_STOPPED"):
            samport_log("SESSION", f"Received stop signal from phone: {msg}")
            self._stop_session()
        elif msg.startswith("FOLD8_NOTIF:"):
            self._process_incoming_notification(msg[len("FOLD8_NOTIF:"):])
        elif msg.startswith("FOLD8_HANDOFF_URL:"):
            self._process_incoming_handoff_url(msg[len("FOLD8_HANDOFF_URL:"):])

    def _periodic_check(self) -> None:
        def worker() -> None:
            usb_serial = detect_physical_usb_serial()
            if usb_serial and self.auto_provisioned_serial != usb_serial:
                self.auto_provisioned_serial = usb_serial
                self.active_serial = usb_serial
                self._provision_phone(usb_serial)

            if self.wfd_session is not None and self.wfd_session.is_running:
                if self.wfd_session.use_wifi_lan and usb_serial and not self.is_switching_transport:
                    self.is_switching_transport = True
                    self.active_serial = usb_serial
                    self.signals.ui_dispatch.emit(
                        lambda: (
                            self._open_display_window(use_wifi_lan=False, phone_ip="127.0.0.1", already_triggered=False),
                            setattr(self, "is_switching_transport", False),
                        )
                    )
                    return
                if self.wfd_session.wfd_mode == 0:
                    self._poll_phone_display_size()
            elif usb_serial:
                self.active_serial = usb_serial
                run_adb(["forward", "tcp:7240", "tcp:7240"], usb_serial)

            now_mono = time.monotonic()
            if (not self.active_wifi_ip) or (now_mono - self._last_udp_discovery_ts >= 12.0):
                self._last_udp_discovery_ts = now_mono
                probe = self.probe_phone_apk_over_udp()
                if probe is not None and probe["ip"]:
                    self.active_wifi_ip = probe["ip"]
                    self.phone_remote_ready = probe["ready"]
                    self.phone_preferred_mode = probe["mode"]
                    self.signals.status_updated.emit()

            self._poll_continuity_state()

        threading.Thread(target=worker, daemon=True).start()

    def _poll_phone_display_size(self) -> None:
        resp = self.send_daemon_cmd_sync("GET_PHONE_DISPLAY_SIZE")
        if not resp or not resp.startswith("DISPLAY_SIZE:"):
            return
        try:
            dims = resp.split(":", 1)[1].split("x")
            pw, ph = float(dims[0]), float(dims[1])
            if pw >= 400 and ph >= 400:
                changed = abs(self.phone_logical_size[0] - pw) > 2.0 or abs(self.phone_logical_size[1] - ph) > 2.0
                self.phone_logical_size = (pw, ph)
                is_inner = max(pw, ph) > 2100.0 and min(pw, ph) > 1600.0
                if self.selected_fold_inner != is_inner:
                    self.selected_fold_inner = is_inner
                    self.signals.status_updated.emit()
                if changed:
                    self.signals.ui_dispatch.emit(self._apply_phone_window_geometry)
        except Exception:
            pass

    def _provision_phone(self, serial: str) -> None:
        with self._daemon_recovery_lock:
            if self.wfd_session is not None:
                return
            apk = find_resource("Samport.apk")
            if apk.exists():
                run_adb(["install", "-r", str(apk)], serial, timeout=25.0)
                run_adb(["shell", "pm", "grant", "com.fold8.dex", "android.permission.WRITE_SECURE_SETTINGS"], serial)
                run_adb(["shell", "pm", "grant", "com.fold8.dex", "android.permission.POST_NOTIFICATIONS"], serial)
                run_adb(["shell", "dumpsys", "deviceidle", "whitelist", "+com.fold8.dex"], serial)
            self._ensure_daemon_running_locked(serial, force_replace=False)

    def _send_dex_keyevent(self, keycode: int) -> None:
        threading.Thread(
            target=lambda: self.send_daemon_cmd_sync(f"KEYEVENT:{keycode}"),
            daemon=True,
        ).start()

    def _send_dex_right_click(self, x: int, y: int) -> None:
        threading.Thread(
            target=lambda: self.send_daemon_cmd_sync(f"RIGHT_CLICK:{x}:{y}"),
            daemon=True,
        ).start()

    def _commit_text_sync(self, del_count: int, text: str) -> None:
        b64 = base64.b64encode(text.encode("utf-8")).decode("ascii")
        threading.Thread(
            target=lambda: self.send_daemon_cmd_sync(f"COMMIT_TEXT:{del_count}:{b64}"),
            daemon=True,
        ).start()

    def _handle_command_shortcut(self, action: str) -> None:
        if action == "CAPTURE_SCREENSHOT":
            self._capture_screenshot_to_clipboard()
            return
        elif action == "PULL_LATEST_IMAGE":
            self._pull_latest_image_to_clipboard()
            return
        elif action == "HANDOFF_URL_TO_PHONE":
            self._handoff_url_to_phone()
            return
        elif action in ("SELECT_ALL", "UNDO", "REDO"):
            threading.Thread(target=lambda: self.send_daemon_cmd_sync(action), daemon=True).start()
        elif action == "PASTE":
            cb = QGuiApplication.clipboard()
            text = cb.text() if cb else ""
            if not text and cb is not None:
                img = cb.image()
                if not img.isNull():
                    self._paste_qimage_to_phone(img)
                    return
            if text:
                b64 = base64.b64encode(text.encode("utf-8")).decode("ascii")
                threading.Thread(
                    target=lambda: self.send_daemon_cmd_sync(f"PASTE_CLIP:{b64}"),
                    daemon=True,
                ).start()
        elif action in ("COPY", "CUT"):
            cmd = "CUT_CLIP" if action == "CUT" else "COPY_CLIP"

            def copy_worker() -> None:
                resp = self.send_daemon_cmd_sync(cmd)
                if resp and resp.startswith("CLIP_DATA:"):
                    b64 = resp[len("CLIP_DATA:"):]
                    if b64:
                        try:
                            txt = base64.b64decode(b64).decode("utf-8")
                            self.signals.ui_dispatch.emit(lambda t=txt: QGuiApplication.clipboard().setText(t))
                        except Exception:
                            pass

            threading.Thread(target=copy_worker, daemon=True).start()

    def _handle_files_dropped(self, paths: list[Path]) -> None:
        def upload_worker() -> None:
            for p in paths:
                if not p.is_file():
                    continue
                name_bytes = p.name.encode("utf-8")
                fsize = p.stat().st_size
                for host in self._daemon_target_hosts():
                    try:
                        with connect_daemon(host, timeout=4.0) as s:
                            hdr = b"FILE" + struct.pack(">I", len(name_bytes)) + name_bytes + struct.pack(">Q", fsize)
                            s.sendall(hdr)
                            with open(p, "rb") as f:
                                while True:
                                    chunk = f.read(65536)
                                    if not chunk:
                                        break
                                    s.sendall(chunk)
                            resp = s.recv(1024).decode("utf-8", errors="replace")
                            if resp.startswith("OK:"):
                                break
                    except Exception:
                        pass

        threading.Thread(target=upload_worker, daemon=True).start()

    # -----------------------------------------------------------------------
    # Samport Continuity Suite (System Tray, Auto-OTP, Screenshot/Image Clipboard, Calls, Media & Web Handoff)
    # -----------------------------------------------------------------------

    def _build_system_tray(self) -> None:
        if not QSystemTrayIcon.isSystemTrayAvailable():
            return
        tray = QSystemTrayIcon(self)
        icon_path = find_resource("samport-icon.png")
        if icon_path.exists():
            tray.setIcon(QIcon(str(icon_path)))
        tray.setToolTip("Samport Continuity Suite")

        menu = QMenu(self)
        self.act_header = QAction(tr("Galaxy • Chưa kết nối", "Galaxy • Disconnected"), self)
        self.act_header.setEnabled(False)
        menu.addAction(self.act_header)

        act_show = QAction(tr("Mở Samport", "Open Samport"), self)
        act_show.triggered.connect(lambda: (self.showNormal(), self.raise_(), self.activateWindow()))
        menu.addAction(act_show)

        menu.addSeparator()

        act_connect = QAction(tr("Kết nối / Ngắt kết nối", "Connect / Disconnect"), self)
        act_connect.triggered.connect(self._on_toggle_clicked)
        menu.addAction(act_connect)

        menu.addSeparator()

        tools_menu = menu.addMenu(tr("Tiện ích", "Continuity"))

        act_scrn = QAction(tr("Chụp màn hình vào Clipboard (Ctrl+Shift+S)", "Capture Screenshot to Clipboard (Ctrl+Shift+S)"), self)
        act_scrn.triggered.connect(self._capture_screenshot_to_clipboard)
        tools_menu.addAction(act_scrn)

        act_pull_img = QAction(tr("Lấy ảnh mới nhất vào Clipboard (Ctrl+Shift+C)", "Pull Latest Photo to Clipboard (Ctrl+Shift+C)"), self)
        act_pull_img.triggered.connect(self._pull_latest_image_to_clipboard)
        tools_menu.addAction(act_pull_img)

        act_push_img = QAction(tr("Gửi ảnh Clipboard sang điện thoại", "Send Clipboard Image to Phone"), self)
        act_push_img.triggered.connect(self._send_clipboard_image_menu)
        tools_menu.addAction(act_push_img)

        tools_menu.addSeparator()

        act_handoff = QAction(tr("Mở Link Clipboard trên điện thoại (Ctrl+Shift+U)", "Open Clipboard URL on Phone (Ctrl+Shift+U)"), self)
        act_handoff.triggered.connect(self._handoff_url_to_phone)
        tools_menu.addAction(act_handoff)

        act_pull_url = QAction(tr("Mở trang web từ điện thoại lên PC", "Open Phone Web Page on PC"), self)
        act_pull_url.triggered.connect(self._pull_browser_url_from_phone)
        tools_menu.addAction(act_pull_url)

        tools_menu.addSeparator()

        self.act_now_playing = QAction(tr("Điều khiển Nhạc", "Media Controls"), self)
        self.act_now_playing.setEnabled(False)
        tools_menu.addAction(self.act_now_playing)

        act_play = QAction(tr("Phát / Tạm dừng", "Play / Pause"), self)
        act_play.triggered.connect(lambda: threading.Thread(target=lambda: self.send_daemon_cmd_sync("MEDIA_CTRL:PLAY_PAUSE"), daemon=True).start())
        tools_menu.addAction(act_play)

        act_next = QAction(tr("Bài tiếp theo", "Next Track"), self)
        act_next.triggered.connect(lambda: threading.Thread(target=lambda: self.send_daemon_cmd_sync("MEDIA_CTRL:NEXT"), daemon=True).start())
        tools_menu.addAction(act_next)

        act_prev = QAction(tr("Bài trước đó", "Previous Track"), self)
        act_prev.triggered.connect(lambda: threading.Thread(target=lambda: self.send_daemon_cmd_sync("MEDIA_CTRL:PREV"), daemon=True).start())
        tools_menu.addAction(act_prev)

        tools_menu.addSeparator()

        self.act_dnd = QAction(tr("Không làm phiền (DND)", "Do Not Disturb"), self)
        self.act_dnd.setCheckable(True)
        self.act_dnd.triggered.connect(self._toggle_dnd_menu)
        tools_menu.addAction(self.act_dnd)

        self.act_hotspot = QAction(tr("Điểm phát sóng 5G", "5G Hotspot"), self)
        self.act_hotspot.setCheckable(True)
        self.act_hotspot.triggered.connect(self._toggle_hotspot_menu)
        tools_menu.addAction(self.act_hotspot)

        act_ring = QAction(tr("Đổ chuông tìm điện thoại", "Ring Phone"), self)
        act_ring.triggered.connect(self._ring_phone_menu)
        tools_menu.addAction(act_ring)

        self.act_prox_lock = QAction(tr("Tự động khóa PC khi đi xa", "Auto-Lock PC When Away"), self)
        self.act_prox_lock.setCheckable(True)
        self.act_prox_lock.triggered.connect(self._toggle_proximity_lock_menu)
        tools_menu.addAction(self.act_prox_lock)

        prefs_menu = menu.addMenu(tr("Tùy chọn", "Preferences"))
        res_menu = prefs_menu.addMenu(tr("Độ phân giải DeX", "DeX Resolution"))
        self.selected_dex_res = getattr(self, "selected_dex_res", "auto")
        self._res_actions = {}
        for res_key, res_label in [
            ("auto", tr("Tự động theo màn hình (Auto)", "Automatic for Display")),
            ("1080p", "1080p Full HD (1920x1080 • 60fps)"),
            ("1440p", "1440p QHD (2560x1440 • 60fps)"),
            ("4k", "4K UHD (3840x2160 • 30fps)"),
        ]:
            act_r = QAction(res_label, self)
            act_r.setCheckable(True)
            act_r.setChecked(self.selected_dex_res == res_key)
            act_r.triggered.connect(lambda checked=False, k=res_key: self._set_dex_resolution(k))
            res_menu.addAction(act_r)
            self._res_actions[res_key] = act_r

        prefs_menu.addSeparator()
        act_logs = QAction(tr("Mở nhật ký thao tác (Logs)", "Open Action Logs"), self)
        act_logs.triggered.connect(self._open_action_logs)
        prefs_menu.addAction(act_logs)

        menu.addSeparator()

        act_quit = QAction(tr("Thoát Samport", "Quit Samport"), self)
        act_quit.triggered.connect(QApplication.instance().quit)
        menu.addAction(act_quit)

        tray.setContextMenu(menu)
        tray.show()
        self.tray_icon = tray

    def _open_action_logs(self) -> None:
        log_path = get_log_file_path()
        samport_log("LOGS", f"User opened action logs: {log_path}")
        try:
            if sys.platform.startswith("win"):
                os.startfile(str(log_path))
            elif sys.platform == "darwin":
                subprocess.Popen(["open", str(log_path)])
            else:
                subprocess.Popen(["xdg-open", str(log_path)])
        except Exception:
            pass

    def _set_dex_resolution(self, key: str) -> None:
        self.selected_dex_res = key
        for k, act in getattr(self, "_res_actions", {}).items():
            act.setChecked(k == key)
        if self.wfd_session is not None and self.selected_wfd_mode == 2:
            self._start_session()

    def _update_tray_ui(self) -> None:
        if self.tray_icon is None:
            return
        dev = self.phone_device_name
        if self.phone_battery >= 0:
            charge_txt = tr(" (Đang sạc)", " (Charging)") if self.phone_charging else ""
            self.tray_icon.setToolTip(f"Samport • {dev} ({self.phone_battery}%{charge_txt})")
            batt_word = tr("Pin", "Battery")
            self.act_header.setText(f"{dev} • {batt_word} {self.phone_battery}%{charge_txt}")
        else:
            self.tray_icon.setToolTip("Samport Continuity Suite")
            self.act_header.setText(tr(f"{dev} • Chưa kết nối", f"{dev} • Disconnected"))

        if self.phone_media_title:
            artist = f" — {self.phone_media_artist}" if self.phone_media_artist else ""
            self.act_now_playing.setText(f"{self.phone_media_title}{artist}")
        else:
            self.act_now_playing.setText(tr(f"Điều khiển Nhạc trên {dev}", f"Media Controls ({dev})"))

        self.act_hotspot.setChecked(self.phone_hotspot)
        self.act_dnd.setChecked(self.phone_dnd)
        self.act_prox_lock.setChecked(self.proximity_lock_enabled)

    def _show_tray_toast(self, title: str, message: str) -> None:
        if self.tray_icon is not None:
            self.tray_icon.showMessage(title, message, QSystemTrayIcon.MessageIcon.Information, 4500)

    def _decode_b64_utf8(self, b64: str) -> str:
        if not b64:
            return ""
        try:
            return base64.b64decode(b64).decode("utf-8", errors="replace")
        except Exception:
            return ""

    def _poll_continuity_state(self) -> None:
        now = time.monotonic()
        resp = self.send_daemon_cmd_sync("GET_CONTINUITY_STATE")
        if not resp or not resp.startswith("STATE:"):
            if self.last_phone_seen_ts > 0 and (now - self.last_phone_seen_ts) > 10.0:
                self.phone_battery = -1
                self.signals.continuity_updated.emit()
            if (
                self.proximity_lock_enabled
                and self.has_ever_connected_phone
                and not self.did_trigger_proximity_lock
                and self.last_phone_seen_ts > 0
                and (now - self.last_phone_seen_ts) > 30.0
            ):
                self.did_trigger_proximity_lock = True
                self._lock_pc_screen_now()
            return

        self.last_phone_seen_ts = now
        self.has_ever_connected_phone = True
        self.did_trigger_proximity_lock = False

        parts = resp[len("STATE:"):].split(":")
        if len(parts) < 8:
            return
        try:
            self.phone_battery = int(parts[0])
        except Exception:
            self.phone_battery = -1
        self.phone_charging = parts[1] == "1"
        self.phone_dnd = parts[2] == "1"
        self.phone_hotspot = parts[3] == "1"
        try:
            call_st = int(parts[4])
        except Exception:
            call_st = 0
        caller = self._decode_b64_utf8(parts[5])
        self.phone_media_title = self._decode_b64_utf8(parts[6])
        self.phone_media_artist = self._decode_b64_utf8(parts[7])
        pending_notif_b64 = parts[9] if len(parts) >= 10 else ""
        pending_handoff_b64 = parts[10] if len(parts) >= 11 else ""
        if len(parts) >= 12:
            dname = self._decode_b64_utf8(parts[11]).strip()
            if dname:
                self.phone_device_name = dname
        if len(parts) >= 13:
            new_fold = parts[12] == "1"
            if new_fold != self.phone_is_foldable:
                self.phone_is_foldable = new_fold
                self.signals.status_updated.emit()
        if len(parts) >= 14:
            new_ready = parts[13] == "1"
            new_mode = 0 if (len(parts) >= 15 and parts[14] == "0") else 2
            if new_ready != getattr(self, "phone_remote_ready", False) or new_mode != getattr(self, "phone_preferred_mode", 2):
                self.phone_remote_ready = new_ready
                self.phone_preferred_mode = new_mode
                if self.wfd_session is None:
                    self.selected_wfd_mode = new_mode
                self.signals.status_updated.emit()

        self.signals.continuity_updated.emit()

        if pending_notif_b64:
            payload = self._decode_b64_utf8(pending_notif_b64)
            if payload:
                self.signals.incoming_notif.emit(payload)
        if pending_handoff_b64:
            self.signals.incoming_handoff.emit(pending_handoff_b64)

        prev_call = self.last_presented_call_state
        self.phone_call_state = call_st
        self.phone_caller = caller
        self.last_presented_call_state = call_st
        if call_st == 1 and prev_call != 1:
            self.signals.incoming_call.emit(caller)

    def _process_incoming_notification(self, payload: str) -> None:
        parts = payload.split(":")
        if len(parts) < 3:
            return
        app_label = self._decode_b64_utf8(parts[0]).strip()
        title = self._decode_b64_utf8(parts[1]).strip()
        text = self._decode_b64_utf8(parts[2]).strip()
        pkg = self._decode_b64_utf8(parts[4]).strip() if len(parts) >= 5 else ""

        dedup_key = f"{pkg}|{app_label}|{title}|{text}"
        if dedup_key in self._recent_notif_keys:
            return
        self._recent_notif_keys.append(dedup_key)
        if len(self._recent_notif_keys) > 30:
            self._recent_notif_keys.pop(0)

        disp_title = title or app_label or self.phone_device_name
        source_tag = tr(f"từ {self.phone_device_name}", f"from {self.phone_device_name}")
        sub = f"{app_label} • {source_tag}" if (app_label and app_label.lower() != disp_title.lower()) else source_tag
        self._show_tray_toast(disp_title, f"{sub}\n{text}" if text else sub)

    def _process_incoming_handoff_url(self, b64_url: str) -> None:
        url = self._decode_b64_utf8(b64_url).strip()
        if not url:
            return
        now = time.monotonic()
        if url == self._last_handoff_url and (now - self._last_handoff_ts) < 4.0:
            return
        self._last_handoff_url = url
        self._last_handoff_ts = now
        webbrowser.open(url)
        self._show_tray_toast(
            tr("Đã mở liên kết từ điện thoại", "Opened Link from Phone"),
            url,
        )

    def _present_incoming_call_dialog(self, caller: str) -> None:
        disp = caller or tr("Số đang gọi đến", "Incoming Caller")
        box = QMessageBox(self)
        box.setWindowTitle(tr("Cuộc gọi đến", "Incoming Call"))
        box.setText(tr(f"Người gọi: {disp}\nBạn muốn xử lý cuộc gọi này như thế nào?", f"Caller: {disp}\nHow would you like to handle this call?"))
        btn_ans = box.addButton(tr("Nghe máy (Loa ngoài)", "Answer (Speakerphone)"), QMessageBox.ButtonRole.AcceptRole)
        btn_rej = box.addButton(tr("Từ chối cuộc gọi", "Reject Call"), QMessageBox.ButtonRole.DestructiveRole)
        btn_sms = box.addButton(tr("Từ chối & Nhắn SMS bận", "Reject & Send Busy SMS"), QMessageBox.ButtonRole.ActionRole)
        box.addButton(tr("Đóng", "Dismiss"), QMessageBox.ButtonRole.RejectRole)
        box.exec()
        clicked = box.clickedButton()
        if clicked == btn_ans:
            threading.Thread(target=lambda: self.send_daemon_cmd_sync("CALL_ACTION:ANSWER_SPEAKER"), daemon=True).start()
        elif clicked == btn_rej:
            threading.Thread(target=lambda: self.send_daemon_cmd_sync("CALL_ACTION:REJECT"), daemon=True).start()
        elif clicked == btn_sms:
            threading.Thread(target=lambda: self.send_daemon_cmd_sync("CALL_ACTION:REJECT_SMS"), daemon=True).start()

    def _request_phone_binary_image(self, magic4: bytes) -> Optional[bytes]:
        for host in self._daemon_target_hosts():
            try:
                with connect_daemon(host, timeout=4.0) as s:
                    s.sendall(magic4)
                    hdr = bytearray()
                    while len(hdr) < 8:
                        c = s.recv(8 - len(hdr))
                        if not c:
                            break
                        hdr.extend(c)
                    if len(hdr) < 8 or bytes(hdr[:4]) != b"OKIM":
                        continue
                    length = struct.unpack(">I", bytes(hdr[4:8]))[0]
                    if length <= 64 or length > 35 * 1024 * 1024:
                        continue
                    buf = bytearray()
                    while len(buf) < length:
                        chunk = s.recv(min(65536, length - len(buf)))
                        if not chunk:
                            break
                        buf.extend(chunk)
                    if len(buf) == length:
                        return bytes(buf)
            except Exception:
                pass
        return None

    def _capture_screenshot_to_clipboard(self) -> None:
        self.status_lbl.setText(tr("Đang chụp màn hình...", "Capturing screenshot..."))

        def worker() -> None:
            raw = self._request_phone_binary_image(b"SCRN")
            if not raw:
                return
            img = QImage.fromData(raw)
            if not img.isNull():
                self.signals.ui_dispatch.emit(
                    lambda im=img: (
                        QGuiApplication.clipboard().setImage(im),
                        self.status_lbl.setText(tr("Đã copy ảnh chụp màn hình", "Screenshot copied")),
                        self._show_tray_toast(
                            tr("Đã chụp màn hình vào Clipboard", "Screenshot Copied to Clipboard"),
                            tr("Nhấn Ctrl+V để dán ngay vào ứng dụng trên PC", "Press Ctrl+V to paste into any app"),
                        ),
                    )
                )

        threading.Thread(target=worker, daemon=True).start()

    def _pull_latest_image_to_clipboard(self) -> None:
        self.status_lbl.setText(tr("Đang lấy ảnh mới nhất từ điện thoại...", "Pulling latest image from phone..."))

        def worker() -> None:
            raw = self._request_phone_binary_image(b"GIMG")
            if not raw:
                return
            img = QImage.fromData(raw)
            if not img.isNull():
                self.signals.ui_dispatch.emit(
                    lambda im=img: (
                        QGuiApplication.clipboard().setImage(im),
                        self.status_lbl.setText(tr("Đã copy ảnh từ điện thoại vào Clipboard", "Phone photo copied to Clipboard")),
                        self._show_tray_toast(
                            tr("Đã lấy ảnh mới nhất từ điện thoại vào Clipboard", "Latest Phone Photo Copied to Clipboard"),
                            tr("Nhấn Ctrl+V để dán ngay vào ứng dụng trên PC", "Press Ctrl+V to paste into any app"),
                        ),
                    )
                )

        threading.Thread(target=worker, daemon=True).start()

    def _send_clipboard_image_menu(self) -> None:
        cb = QGuiApplication.clipboard()
        if cb is not None and not cb.image().isNull():
            self._paste_qimage_to_phone(cb.image())

    def _paste_qimage_to_phone(self, img: QImage) -> None:
        qbuf = QBuffer()
        qbuf.open(QIODevice.OpenModeFlag.WriteOnly)
        img.save(qbuf, "PNG")
        png_bytes = bytes(qbuf.data())
        if not png_bytes:
            return

        def worker() -> None:
            for host in self._daemon_target_hosts():
                try:
                    with connect_daemon(host, timeout=4.0) as s:
                        s.sendall(b"PIMG" + struct.pack(">I", len(png_bytes)) + png_bytes)
                        resp = s.recv(512).decode("utf-8", errors="replace")
                        if resp.startswith("OK:"):
                            self.signals.toast_message.emit(
                                tr("Đã gửi ảnh từ Clipboard PC sang điện thoại", "Sent PC Clipboard Image to Phone"),
                                tr("Đã lưu vào Bộ sưu tập (Pictures/Samport) & Download", "Saved to Gallery (Pictures/Samport) & Download"),
                            )
                            break
                except Exception:
                    pass

        threading.Thread(target=worker, daemon=True).start()

    def _handoff_url_to_phone(self) -> None:
        cb = QGuiApplication.clipboard()
        url = cb.text().strip() if cb else ""
        if not (url.startswith("https://") or url.startswith("http://")):
            self._show_tray_toast(
                tr("Hãy copy URL (http/https) vào Clipboard trước", "Copy a URL to Clipboard first"),
                tr("Nhấn Ctrl+C vào thanh địa chỉ trình duyệt rồi bấm Ctrl+Shift+U", "Copy browser address bar URL then press Ctrl+Shift+U"),
            )
            return
        b64 = base64.b64encode(url.encode("utf-8")).decode("ascii")
        threading.Thread(
            target=lambda: (
                self.send_daemon_cmd_sync(f"OPEN_URL:{b64}"),
                self.signals.toast_message.emit(
                    tr("Đã mở trang web trên điện thoại", "Opened Web Page on Phone"),
                    url,
                ),
            ),
            daemon=True,
        ).start()

    def _pull_browser_url_from_phone(self) -> None:
        def worker() -> None:
            resp = self.send_daemon_cmd_sync("GET_BROWSER_URL")
            if resp and resp.startswith("BROWSER_URL:"):
                url = self._decode_b64_utf8(resp[len("BROWSER_URL:"):]).strip()
                if url:
                    webbrowser.open(url)
                    self.signals.toast_message.emit(
                        tr("Đã mở trang web từ điện thoại lên PC", "Opened Phone Web Page on PC"),
                        url,
                    )

        threading.Thread(target=worker, daemon=True).start()

    def _toggle_hotspot_menu(self) -> None:
        val = "0" if self.phone_hotspot else "1"
        self.phone_hotspot = not self.phone_hotspot
        self._update_tray_ui()
        threading.Thread(target=lambda: self.send_daemon_cmd_sync(f"TOGGLE_HOTSPOT:{val}"), daemon=True).start()

    def _toggle_dnd_menu(self) -> None:
        val = "0" if self.phone_dnd else "1"
        self.phone_dnd = not self.phone_dnd
        self._update_tray_ui()
        threading.Thread(target=lambda: self.send_daemon_cmd_sync(f"SET_DND:{val}"), daemon=True).start()

    def _ring_phone_menu(self) -> None:
        threading.Thread(
            target=lambda: (
                self.send_daemon_cmd_sync("RING_PHONE:AUTO"),
                self.signals.toast_message.emit(
                    tr("Đã gửi lệnh đổ chuông tìm điện thoại", "Triggered Find My Phone Ring"),
                    tr("Nhấn lại mục này để tắt chuông sớm", "Click again to stop ringing early"),
                ),
            ),
            daemon=True,
        ).start()

    def _toggle_proximity_lock_menu(self) -> None:
        self.proximity_lock_enabled = not self.proximity_lock_enabled
        self.did_trigger_proximity_lock = False
        self._update_tray_ui()

    def _lock_pc_screen_now(self) -> None:
        try:
            if platform.system() == "Windows":
                subprocess.Popen(["rundll32.exe", "user32.dll,LockWorkStation"])
            else:
                subprocess.Popen(["loginctl", "lock-session"])
        except Exception:
            pass


def main() -> None:
    app = QApplication(sys.argv)
    app.setApplicationName("Samport")
    win = SamportMainWindow()
    win.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
