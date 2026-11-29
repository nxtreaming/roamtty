#!/usr/bin/env python3
"""Terminal peer for the AGY fixture. Exercise production voice transport without retaining audio."""
import math
import os
import select
import socket
import struct
import sys
import termios
import time
import tty
from contextlib import ExitStack


def media_roundtrip(connections, endpoint):
    host, port = endpoint.rsplit(":", 1)
    speaker = connections.enter_context(socket.create_connection((host, int(port)), timeout=10))
    speaker.sendall(b"JETSKI-AUDIO/1 speaker rate=24000\n")
    reader = connections.enter_context(speaker.makefile("rb"))
    if reader.readline() != b"\n" or reader.readline() != b"JETSKI-AUDIO/1 OK\n":
        raise RuntimeError("client did not acknowledge the speaker")
    mic = connections.enter_context(socket.create_connection((host, int(port)), timeout=10))
    frames = connections.enter_context(mic.makefile("rb"))
    tone = struct.pack("<480h", *(int(1200 * math.sin(i * 2 * math.pi / 48)) for i in range(480)))
    for _ in range(12):
        speaker.sendall(b"A" + struct.pack("<I", len(tone)) + tone)
        time.sleep(0.02)
    received = len(frames.read(3200))
    if received != 3200:
        raise RuntimeError("microphone stream ended early")
    return received


def main():
    if os.path.basename(sys.argv[0]) == "voice-validation-peer":
        with ExitStack() as connections:
            received = media_roundtrip(connections, f"127.0.0.1:{int(sys.argv[1])}")
            print(f"ROAMTTY_VOICE_PEER {received} 1", flush=True)
        return
    fd = sys.stdin.fileno()
    original = termios.tcgetattr(fd)
    try:
        tty.setcbreak(fd)
        print("E2E_FAKE_AGENT agy", *sys.argv[1:], flush=True)
        print("cwd=" + os.getcwd(), flush=True)
        pending = bytearray()
        with ExitStack() as connections:
            started = False
            while select.select([fd], [], [], 120)[0]:
                chunk = os.read(fd, 128)
                if not chunk:
                    return
                pending.extend(chunk)
                if b"\x1b[17~" in pending:
                    pending.clear()
                    if not started:
                        endpoint = os.environ.get("ANTIGRAVITY_MIC", "127.0.0.1:24713")
                        media_roundtrip(connections, endpoint)
                        print("E2E_VOICE_MEDIA_OK", flush=True)
                        started = True
                elif b"\x1b[18~" in pending:
                    pending.clear()
                    connections.close()
                    started = False
                    print("E2E_VOICE_HANGUP_OK", flush=True)
                elif b"\n" in pending or b"\r" in pending:
                    print("agent got:", pending.decode(errors="replace").strip(), flush=True)
                    return
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, original)


if __name__ == "__main__":
    main()
