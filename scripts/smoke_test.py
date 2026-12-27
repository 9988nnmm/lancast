#!/usr/bin/env python3
"""LanCast 协议冒烟测试（纯标准库，不依赖 Android/iOS 设备）。

覆盖 docs/PROTOCOL.md v1 的：
  - LANCAST/1 挑战-响应握手（正确/错误配对码）
  - 帧打包/增量解析（TCP 分片/粘包）
  - CONFIG schema、VIDEO AVCC、AUDIO PCM、STATUS JSON
  - 16 MiB 长度上限、截断帧、坏数据
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import socket
import struct
import threading
from typing import Any, Dict, List, Optional, Tuple

PROTOCOL_VERSION = 1
DEFAULT_PORT = 27183
MAX_FRAME_PAYLOAD = 16 * 1024 * 1024
MAX_HANDSHAKE_LINE = 128

TYPE_VIDEO = 0x01
TYPE_CONFIG = 0x02
TYPE_AUDIO = 0x03
TYPE_CONTROL = 0x04
TYPE_STATUS = 0x05

AUDIO_SAMPLE_RATE = 48000
AUDIO_CHANNELS = 2
AUDIO_BYTES_PER_FRAME = AUDIO_CHANNELS * 2  # s16le


class ProtocolError(Exception):
    """协议格式错误。"""


# ---------------------------------------------------------------------------
# 帧层
# ---------------------------------------------------------------------------
def pack_frame(frame_type: int, payload: bytes) -> bytes:
    if not isinstance(frame_type, int) or not (0 <= frame_type <= 0xFF):
        raise ValueError("frame_type must be one byte")
    if len(payload) > MAX_FRAME_PAYLOAD:
        raise ValueError("frame payload exceeds 16 MiB")
    return struct.pack(">BI", frame_type, len(payload)) + payload


class FrameReader:
    """按协议从增量字节流中切帧。feed() 可接收任意分片。"""

    def __init__(self, max_payload: int = MAX_FRAME_PAYLOAD) -> None:
        self.buf = bytearray()
        self.max_payload = max_payload
        self.bytes_received = 0

    def feed(self, data: bytes) -> List[Tuple[int, bytes]]:
        self.buf.extend(data)
        self.bytes_received += len(data)
        frames: List[Tuple[int, bytes]] = []
        while len(self.buf) >= 5:
            frame_type, length = struct.unpack(">BI", bytes(self.buf[:5]))
            if length > self.max_payload:
                raise ProtocolError(f"frame too large: {length} > {self.max_payload}")
            if len(self.buf) < 5 + length:
                break
            payload = bytes(self.buf[5:5 + length])
            del self.buf[:5 + length]
            frames.append((frame_type, payload))
        return frames


def recv_exact(reader: FrameReader, sock: socket.socket) -> Optional[Tuple[int, bytes]]:
    """同步读取一帧；EOF 返回 None。"""
    while True:
        got = reader.feed(b"")
        if got:
            raise ProtocolError("reader has buffered frames; use feed() directly")
        header = sock.recv(5)
        if not header:
            return None
        while len(header) < 5:
            chunk = sock.recv(5 - len(header))
            if not chunk:
                return None
            header += chunk
        frame_type, length = struct.unpack(">BI", header)
        if length > MAX_FRAME_PAYLOAD:
            raise ProtocolError(f"frame too large: {length}")
        data = bytearray()
        while len(data) < length:
            chunk = sock.recv(length - len(data))
            if not chunk:
                raise ProtocolError("EOF inside frame payload")
            data.extend(chunk)
        return frame_type, bytes(data)


# ---------------------------------------------------------------------------
# 握手
# ---------------------------------------------------------------------------
def auth_hmac_hex(code: str, nonce: str) -> str:
    key = code.replace("-", "").encode("utf-8")
    msg = nonce.encode("utf-8")
    return hmac.new(key, msg, hashlib.sha256).hexdigest()


def make_greeting(nonce: str) -> bytes:
    if len(nonce) != 32 or any(c not in "0123456789abcdef" for c in nonce):
        raise ValueError("nonce must be 32 lowercase hex chars")
    return f"LANCAST/{PROTOCOL_VERSION} {nonce}\n".encode("utf-8")


def parse_greeting(line: bytes) -> str:
    if len(line) > MAX_HANDSHAKE_LINE:
        raise ProtocolError("greeting line too long")
    text = line.decode("utf-8")
    if not text.endswith("\n"):
        raise ProtocolError("greeting missing newline")
    parts = text[:-1].split(" ")
    if len(parts) != 2 or parts[0] != f"LANCAST/{PROTOCOL_VERSION}":
        raise ProtocolError("unsupported greeting")
    nonce = parts[1]
    if len(nonce) != 32 or any(c not in "0123456789abcdef" for c in nonce):
        raise ProtocolError("bad nonce")
    return nonce


def server_handshake(conn: socket.socket, code: str, nonce: str) -> bool:
    conn.sendall(make_greeting(nonce))
    line = b""
    while not line.endswith(b"\n"):
        c = conn.recv(1)
        if not c:
            return False
        line += c
        if len(line) > MAX_HANDSHAKE_LINE:
            conn.sendall(b"ERR AUTH\n")
            return False
    expected = auth_hmac_hex(code, nonce).encode("utf-8")
    parts = line.strip().split(b" ")
    if len(parts) != 2 or parts[0] != b"AUTH" or not hmac.compare_digest(parts[1], expected):
        conn.sendall(b"ERR AUTH\n")
        return False
    conn.sendall(b"OK\n")
    return True


def client_handshake(conn: socket.socket, code: str) -> bool:
    buf = b""
    while b"\n" not in buf:
        chunk = conn.recv(1)
        if not chunk:
            return False
        buf += chunk
        if len(buf) > MAX_HANDSHAKE_LINE:
            return False
    nonce = parse_greeting(buf)
    conn.sendall(f"AUTH {auth_hmac_hex(code, nonce)}\n".encode("utf-8"))
    reply = b""
    while not reply.endswith(b"\n"):
        chunk = conn.recv(1)
        if not chunk:
            return False
        reply += chunk
        if len(reply) > MAX_HANDSHAKE_LINE:
            return False
    return reply == b"OK\n"


# ---------------------------------------------------------------------------
# 负载
# ---------------------------------------------------------------------------
def sps_pps_b64(seed: int = 1) -> Tuple[str, str]:
    """可重复的假 SPS/PPS 字节，只用于格式测试。"""
    sps = bytes([0x67, 0x42, 0x00, 0x1F]) + bytes([seed & 0xFF]) * 4
    pps = bytes([0x68, 0xCE, 0x3C, 0x80])
    return base64.b64encode(sps).decode(), base64.b64encode(pps).decode()


def make_config(width: int = 1080, height: int = 2400, fps: int = 60,
                bitrate: int = 16_000_000, audio: bool = True) -> Dict[str, Any]:
    sps, pps = sps_pps_b64()
    return {
        "v": 1,
        "session": "c0ffee42",
        "codec": "h264",
        "width": width,
        "height": height,
        "fps": fps,
        "bitrate": bitrate,
        "sps": [sps],
        "pps": [pps],
        "audio": audio,
        "sampleRate": AUDIO_SAMPLE_RATE,
        "channels": AUDIO_CHANNELS,
        "audioFormat": "s16le",
    }


def validate_config(cfg: Dict[str, Any]) -> None:
    required = ("v", "session", "codec", "width", "height", "fps", "bitrate",
                "sps", "pps", "audio", "sampleRate", "channels", "audioFormat")
    for key in required:
        if key not in cfg:
            raise ProtocolError(f"config missing {key}")
    if cfg["v"] != 1 or cfg["codec"] != "h264":
        raise ProtocolError("unsupported config version/codec")
    if not isinstance(cfg["width"], int) or not isinstance(cfg["height"], int):
        raise ProtocolError("width/height must be ints")
    if cfg["width"] <= 0 or cfg["height"] <= 0:
        raise ProtocolError("invalid dimensions")
    if not isinstance(cfg["fps"], int) or cfg["fps"] <= 0:
        raise ProtocolError("invalid fps")
    if not isinstance(cfg["bitrate"], int) or cfg["bitrate"] <= 0:
        raise ProtocolError("invalid bitrate")
    if not cfg["audio"] and cfg["audioFormat"] != "s16le":
        raise ProtocolError("audio disabled but format invalid")
    for name in ("sps", "pps"):
        values = cfg[name]
        if not isinstance(values, list) or not values:
            raise ProtocolError(f"{name} must be a non-empty list")
        for v in values:
            if not isinstance(v, str) or not v:
                raise ProtocolError(f"{name} entries must be non-empty base64 strings")
            raw = base64.b64decode(v, validate=True)
            if not raw:
                raise ProtocolError(f"{name} decoded empty")
            expected_nal = 7 if name == "sps" else 8
            if (raw[0] & 0x1F) != expected_nal:
                raise ProtocolError(f"{name} NAL type is not {expected_nal}")
    if cfg["sampleRate"] != 48000 or cfg["channels"] != 2:
        raise ProtocolError("v1 expects 48000 Hz stereo")
    if cfg["audioFormat"] != "s16le":
        raise ProtocolError("v1 expects s16le")


def pack_avcc(nals: List[bytes]) -> bytes:
    out = bytearray()
    for nal in nals:
        if len(nal) > 0xFFFFFFFF:
            raise ValueError("NAL too large")
        out += struct.pack(">I", len(nal)) + nal
    return bytes(out)


def parse_avcc(data: bytes) -> List[bytes]:
    nals = []
    pos = 0
    while pos < len(data):
        if len(data) - pos < 4:
            raise ProtocolError("truncated AVCC length")
        (size,) = struct.unpack(">I", data[pos:pos + 4])
        pos += 4
        if size == 0:
            raise ProtocolError("zero-length NAL")
        if len(data) - pos < size:
            raise ProtocolError("truncated AVCC NAL")
        nals.append(data[pos:pos + size])
        pos += size
    if not nals:
        raise ProtocolError("AVCC data has no NAL")
    return nals


def build_video_payload(pts_us: int, keyframe: bool, nals: List[bytes]) -> bytes:
    return struct.pack(">qB", pts_us, 1 if keyframe else 0) + pack_avcc(nals)


def parse_video_payload(payload: bytes) -> Tuple[int, bool, List[bytes]]:
    if len(payload) < 9:
        raise ProtocolError("VIDEO payload shorter than 9 bytes")
    pts_us, flags = struct.unpack(">qB", payload[:9])
    if flags & ~0x01:
        raise ProtocolError("unknown VIDEO flags")
    return pts_us, bool(flags & 0x01), parse_avcc(payload[9:])


def build_audio_payload(pts_us: int, pcm: bytes) -> bytes:
    if len(pcm) % AUDIO_BYTES_PER_FRAME != 0:
        raise ValueError("PCM length must be a multiple of 4 (stereo s16le)")
    return struct.pack(">q", pts_us) + pcm


def parse_audio_payload(payload: bytes) -> Tuple[int, bytes]:
    if len(payload) < 8:
        raise ProtocolError("AUDIO payload shorter than 8 bytes")
    (pts_us,) = struct.unpack(">q", payload[:8])
    pcm = payload[8:]
    if len(pcm) % AUDIO_BYTES_PER_FRAME != 0:
        raise ProtocolError("PCM not aligned to stereo s16le frames")
    return pts_us, pcm


def make_status(obj: Dict[str, Any]) -> bytes:
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


# ---------------------------------------------------------------------------
# 测试
# ---------------------------------------------------------------------------
PASSED: List[str] = []


def check(name: str, condition: bool, detail: str = "") -> None:
    if not condition:
        raise AssertionError(f"{name}: {detail or 'condition failed'}")
    PASSED.append(name)
    print(f"PASS  {name}")


def test_hmac_known_vector() -> None:
    code = "ABCD-EFGH-JK"
    nonce = "00112233445566778899aabbccddeeff"
    got = auth_hmac_hex(code, nonce)
    expected = hmac.new(b"ABCDEFGHJK", nonce.encode(), hashlib.sha256).hexdigest()
    check("hmac strips dashes / lowercase hex", got == expected and len(got) == 64)
    check("hmac wrong code differs",
          auth_hmac_hex("ABCD-EFGH-JL", nonce) != got)


def test_handshake_socketpair() -> None:
    nonce = "00112233445566778899aabbccddeeff"
    code = "ABCD-EFGH-JK"

    def server(sock: socket.socket, expect_ok: bool) -> None:
        try:
            ok = server_handshake(sock, code, nonce)
            if expect_ok:
                assert ok is True
            else:
                assert ok is False
        finally:
            sock.close()

    def run_case(client_code: str, expect_ok: bool, label: str) -> None:
        a, b = socket.socketpair()
        t = threading.Thread(target=server, args=(a, expect_ok), daemon=True)
        t.start()
        ok = client_handshake(b, client_code)
        b.close()
        t.join(timeout=5)
        check(label, ok is expect_ok, f"client result {ok!r}")

    run_case(code, True, "handshake valid code")
    run_case("ABCD-EFGH-JL", False, "handshake wrong code rejected")


def test_frame_roundtrip_and_fragmentation() -> None:
    frames = [
        (TYPE_CONFIG, make_status(make_config())),
        (TYPE_VIDEO, build_video_payload(123_456, True, [b"\x65\x88", b"\x06\x05"])),
        (TYPE_AUDIO, build_audio_payload(234_567, b"\x01\x02\x03\x04" * 960)),
        (TYPE_STATUS, make_status({"t": "pong"})),
        (TYPE_CONTROL, make_status({"t": "down", "id": 0, "x": 0.5, "y": 0.5})),
    ]
    stream = b"".join(pack_frame(t, p) for t, p in frames)

    whole = FrameReader()
    got_whole = whole.feed(stream)
    check("frame roundtrip (whole buffer)", got_whole == frames)

    reader = FrameReader()
    got: List[Tuple[int, bytes]] = []
    # 1 字节 + 2 字节 + 3 字节 + 剩余分批，覆盖分片与粘包
    steps = [1, 2, 3, 5, 13, len(stream)]
    pos = 0
    for step in steps:
        chunk = stream[pos:pos + step]
        if not chunk:
            continue
        pos += len(chunk)
        got.extend(reader.feed(chunk))
    if pos < len(stream):
        got.extend(reader.feed(stream[pos:]))
    check("frame incremental fragmentation", got == frames)
    check("frame reader buffer empty at end", len(reader.buf) == 0)


def test_header_endianness() -> None:
    raw = pack_frame(0x02, b"abc")
    check("frame header big-endian length",
          raw[:5] == bytes([0x02, 0x00, 0x00, 0x00, 0x03]) and raw[5:] == b"abc")
    v = build_video_payload(0x0102030405060708, False, [b"\x41"])
    check("VIDEO pts big-endian i64",
          v[:8] == bytes([0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08]))
    a = build_audio_payload(0x1122334455667788, b"\x00" * 4)
    check("AUDIO pts big-endian i64",
          a[:8] == bytes([0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88]))


def test_config_schema() -> None:
    cfg = make_config()
    validate_config(cfg)
    check("CONFIG schema valid", True)
    check("CONFIG sps/pps base64 decodes",
          base64.b64decode(cfg["sps"][0])[0] & 0x1F == 7
          and base64.b64decode(cfg["pps"][0])[0] & 0x1F == 8)

    bad = make_config()
    bad["sps"] = []
    try:
        validate_config(bad)
        ok = False
    except ProtocolError:
        ok = True
    check("CONFIG rejects empty sps", ok)

    bad2 = make_config()
    bad2["pps"] = [base64.b64encode(b"\x67\x42").decode()]
    try:
        validate_config(bad2)
        ok = False
    except ProtocolError:
        ok = True
    check("CONFIG rejects wrong pps NAL type", ok)

    no_audio = make_config(audio=False)
    validate_config(no_audio)
    check("CONFIG audio=false accepted", True)


def test_video_payload() -> None:
    nals = [b"\x65" + bytes(range(16)), b"\x41\x01\x02", b"\x06\x05"]
    payload = build_video_payload(9_000_000, True, nals)
    pts, key, got = parse_video_payload(payload)
    check("VIDEO pts/flags/AVCC parse",
          pts == 9_000_000 and key is True and got == nals)
    check("VIDEO payload starts with 8-byte pts + 1-byte flag", len(payload) == 9 + sum(4 + len(n) for n in nals))

    try:
        parse_avcc(b"\x00\x00\x00\x05\x65")
        ok = False
    except ProtocolError:
        ok = True
    check("VIDEO rejects truncated NAL", ok)

    try:
        parse_avcc(b"\x00\x00\x00\x00")
        ok = False
    except ProtocolError:
        ok = True
    check("VIDEO rejects zero-length NAL", ok)

    payload_bad_flags = struct.pack(">qB", 1, 0x80) + pack_avcc([b"\x65"])
    try:
        parse_video_payload(payload_bad_flags)
        ok = False
    except ProtocolError:
        ok = True
    check("VIDEO rejects unknown flags", ok)


def test_audio_payload() -> None:
    frames = 960
    pcm = bytes((i % 256) for i in range(frames * AUDIO_BYTES_PER_FRAME))
    payload = build_audio_payload(42, pcm)
    pts, got = parse_audio_payload(payload)
    check("AUDIO 20ms stereo s16le payload",
          pts == 42 and got == pcm and len(got) == frames * AUDIO_BYTES_PER_FRAME)
    try:
        parse_audio_payload(payload[:-1])
        ok = False
    except ProtocolError:
        ok = True
    check("AUDIO rejects unaligned PCM", ok)


def test_limits_and_errors() -> None:
    header = struct.pack(">BI", TYPE_VIDEO, MAX_FRAME_PAYLOAD + 1)
    r = FrameReader()
    try:
        r.feed(header)
        ok = False
    except ProtocolError:
        ok = True
    check("frame reader rejects >16MiB length", ok)

    r2 = FrameReader()
    try:
        # 声明 10 字节但只给 8 字节：不完整，不应产出帧也不应报错
        frames = r2.feed(struct.pack(">BI", TYPE_STATUS, 10) + b"12345678")
        check("incomplete frame waits for more data", frames == [] and len(r2.buf) == 13)
    except ProtocolError as e:
        raise AssertionError(f"incomplete frame should wait: {e}")

    try:
        pack_frame(0, b"x" * (MAX_FRAME_PAYLOAD + 1))
        ok = False
    except ValueError:
        ok = True
    check("packer rejects >16MiB payload", ok)

    # 零长度负载帧合法（未知/空状态）
    frames = FrameReader().feed(pack_frame(TYPE_STATUS, b""))
    check("empty payload frame allowed", frames == [(TYPE_STATUS, b"")])


def test_status_json() -> None:
    payload = make_status({"t": "pong"})
    obj = json.loads(payload.decode("utf-8"))
    check("STATUS pong JSON", obj == {"t": "pong"})

    notice = json.loads(make_status({"t": "notice", "level": "info", "msg": "已开始串流"}).decode("utf-8"))
    check("STATUS notice UTF-8", notice["msg"] == "已开始串流")

    control = json.loads(make_status({"t": "text", "text": "你好", "mode": "append"}).decode("utf-8"))
    check("CONTROL text UTF-8 JSON", control["text"] == "你好" and control["mode"] == "append")


def test_greeting_validation() -> None:
    line = make_greeting("00112233445566778899aabbccddeeff")
    check("greeting parse", parse_greeting(line) == "00112233445566778899aabbccddeeff")
    for bad in (b"LANCAST/2 00112233445566778899aabbccddeeff\n", b"LANCAST/1 xyz\n",
                b"LANCAST/1 00112233445566778899aabbccddeeff"):
        try:
            parse_greeting(bad)
            ok = False
        except ProtocolError:
            ok = True
        check(f"greeting rejects {bad[:16]!r}", ok)


def main() -> int:
    tests = [
        test_hmac_known_vector,
        test_greeting_validation,
        test_handshake_socketpair,
        test_frame_roundtrip_and_fragmentation,
        test_header_endianness,
        test_config_schema,
        test_video_payload,
        test_audio_payload,
        test_limits_and_errors,
        test_status_json,
    ]
    for fn in tests:
        fn()
    print(f"\nALL PASS — {len(PASSED)} checks")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
