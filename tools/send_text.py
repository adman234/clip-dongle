"""Send text to the Clip Dongle over Bluetooth LE and have it typed.

A test client for milestone 1, until the Android app exists.
Needs Python 3.10+ and `pip install bleak`.

    python send_text.py "hello world"
    python send_text.py --file notes.txt --delay 4

The PC running this must be paired with the dongle (pair it in Windows
Bluetooth settings while the dongle's pairing window is open). The dongle
types into whatever window has focus on the PC it is plugged into.
"""
import argparse
import asyncio
import struct
import sys

from bleak import BleakClient, BleakScanner

SVC = "6c1d0001-8f3e-4b8a-9b2e-5c4a7d3e1f00"
CTRL = "6c1d0002-8f3e-4b8a-9b2e-5c4a7d3e1f00"
STATUS = "6c1d0003-8f3e-4b8a-9b2e-5c4a7d3e1f00"

OP_BEGIN, OP_DATA, OP_COMMIT, OP_ABORT, OP_DELAY = 1, 2, 3, 4, 5
STATES = {0: "idle", 1: "receiving", 2: "typing", 3: "done", 4: "error"}
ERRORS = {0: "", 1: "USB not ready", 2: "busy", 3: "too long", 4: "aborted",
          5: "USB timeout", 6: "bad UTF-8"}
MAX_TEXT = 4096


def decode_status(raw: bytes) -> tuple[str, str, int, int, int]:
    state, err, typed, skipped, first = struct.unpack("<BBHHH", raw)
    return STATES.get(state, str(state)), ERRORS.get(err, str(err)), typed, skipped, first


async def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("text", nargs="?")
    src.add_argument("--file")
    ap.add_argument("--delay", type=int, help="ms after each key press/release (1-50)")
    ap.add_argument("--name", default="ClipDongle")
    args = ap.parse_args()

    text = open(args.file, encoding="utf-8").read() if args.file else args.text
    data = text.encode("utf-8")
    if len(data) > MAX_TEXT:
        print(f"Text is {len(data)} bytes; the dongle takes at most {MAX_TEXT}.")
        return 1

    print(f"Looking for {args.name}...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: d.name == args.name or SVC in (ad.service_uuids or []), timeout=10)
    if dev is None:
        print("Dongle not found.")
        return 1

    finished = asyncio.Event()

    def on_status(_, raw: bytearray):
        state, err, typed, skipped, first = decode_status(bytes(raw))
        extra = f", skipped {skipped} (first at {first})" if skipped else ""
        print(f"  {state} {err} typed {typed}{extra}".rstrip())
        if state in ("done", "error"):
            finished.set()

    async with BleakClient(dev) as client:
        await client.start_notify(STATUS, on_status)
        if args.delay:
            await client.write_gatt_char(CTRL, bytes([OP_DELAY, args.delay]), response=True)
        chunk = max(20, client.mtu_size - 3 - 1)
        await client.write_gatt_char(CTRL, struct.pack("<BH", OP_BEGIN, len(data)), response=True)
        for i in range(0, len(data), chunk):
            await client.write_gatt_char(CTRL, bytes([OP_DATA]) + data[i:i + chunk], response=True)
        await client.write_gatt_char(CTRL, bytes([OP_COMMIT]), response=True)
        try:
            await asyncio.wait_for(finished.wait(), timeout=60 + len(data) * 0.05)
        except asyncio.TimeoutError:
            print("No 'done' status; sending abort.")
            await client.write_gatt_char(CTRL, bytes([OP_ABORT]), response=True)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
