# Clip Dongle firmware

The dongle is a USB keyboard that types text from the paired phone, plus a small RAM-only USB drive whose files go to the phone. It talks to the phone over Bluetooth LE and NFC. Built with the nRF Connect SDK (Zephyr). See [../BUILD-PLAN.md](../BUILD-PLAN.md) for the whole project.

## Boards

| Board | Build target | Firmware file |
|---|---|---|
| **Chameleon Ultra** (the device Adam ordered) | `chameleon_ultra` (board files in [boards/rrg/chameleon_ultra](boards/rrg/chameleon_ultra)) | `dist/clip-dongle-chameleon_ultra-dfu.zip` |
| Seeed XIAO nRF52840 | `xiao_ble` | `dist/clip-dongle-xiao_ble.uf2` |

## What it does

- **USB:** a standard boot keyboard (no driver needed), US layout. Characters the layout can't type are skipped and reported back. If Caps Lock is on, it flips Shift for letters so the text still comes out right.
- **USB drive "CLIPDONGLE"** (128 KB, FAT12, in RAM only; [src/ramdisk.c](src/ramdisk.c), [src/fat.c](src/fat.c)):
  - When the PC has stopped writing for about a second, every complete file in the drive's root goes to the phone over Bluetooth ([src/outbox.h](src/outbox.h)).
  - Once the phone confirms every file, the drive is wiped. It reports "no medium" for 3 s so Windows drops its cached copy, then comes back empty.
  - Unplugging also wipes it.
  - Folders, hidden files, dot files, Office lock files and .tmp files are ignored.
- **Get PC clipboard** ([src/macro.h](src/macro.h)): on request from the phone, the dongle presses Ctrl+C, then Win+R, then types a one-line PowerShell command. The command saves the clipboard (text, or files copied in Explorer) onto the CLIPDONGLE drive and then replaces the PC's clipboard with a space. If no file arrives within 8 s, the phone is told.
- **NFC tag** ([src/nfc_tap.h](src/nfc_tap.h)): a Type 4 tag holding the newest small file from the drive (up to about 3.8 KB), encrypted with AES-256-GCM. The phone can also write text to it to be typed. Each write must answer a fresh challenge, so a recorded tap can't be replayed. The key comes from the app over Bluetooth.
- **Bluetooth:** a "Clip" service. The protocol is described in [src/ble_clip.h](src/ble_clip.h). Writing and reading need an encrypted, bonded link.
  - The dongle uses a fixed Bluetooth address, so Android's companion-device service can tell when it's nearby. Its advertised name identifies it as a Clip Dongle either way.
- **125 kHz cards** (Chameleon Ultra only; [src/lf_card.h](src/lf_card.h)): sends timed bits to a card and records its signal. The app does the rest, in [Keycard.kt](../android/app/src/main/java/com/adman234/clipdongle/Keycard.kt): card formats, T5577 commands and decoding. The carrier, its gaps and the samples are timed by hardware (PWM0 and the ADC), so Bluetooth can't disturb them.
- **Pairing:**
  - While no phone is paired, pairing is open.
  - After that, a new phone can pair only after someone opens a 2-minute window. Either **press Caps Lock 5 times within 4 seconds** on the PC the dongle is plugged into, or **hold button A for 2 seconds** (Chameleon Ultra). The new pairing replaces the old one.
  - A connection that isn't encrypted is dropped after 10 seconds.
- **Status LED** (on the Chameleon Ultra, the middle two slot LEDs, 4 and 5):

  | Colour | Meaning |
  |---|---|
  | Blue blink | Waiting for a phone |
  | Purple blink | Pairing window open |
  | Blue solid | Phone connected |
  | Green | Typing |
  | Red | Error |

## Build

In the Linux test VM (see the top of [../tools/vm-build.sh](../tools/vm-build.sh)):

```sh
NCS_VER=v3.4.3 bash ~/work/clip-dongle/tools/vm-build.sh
```

That builds both boards. On a machine with the nRF Connect SDK, the plain command is `west build -b chameleon_ultra firmware -- -DBOARD_ROOT=$PWD/firmware`. The board folder has to be passed explicitly, because sysbuild doesn't look in the app's own `boards/` folder.

## Flash the Chameleon Ultra

The device keeps its stock bootloader, so you can always go back to the official Chameleon firmware the same way.

1. **Put it in update (DFU) mode:**
   - From stock firmware: unplug it, then **hold B while plugging it in**. LEDs 4 and 5 blink.
   - From this firmware: **hold A and B together for 3 seconds**.
2. **Flash the package.** Use one of:
   - **PC:**
     ```sh
     nrfutil device program --firmware clip-dongle-chameleon_ultra-dfu.zip --traits nordicDfu
     ```
     `nrfutil` is Nordic's command-line tool. Install it, then run `nrfutil install device`.
   - **Phone:** Nordic's **nRF Device Firmware Update** app can send the zip over Bluetooth, because the stock bootloader also accepts Bluetooth updates.
3. **To go back to the stock firmware:** flash `ultra-dfu-app.zip` from the [ChameleonUltra releases](https://github.com/RfidResearchGroup/ChameleonUltra/releases) the same way.

**How the package is signed:** the stock bootloader only accepts packages signed with the Chameleon project's key. That key is published in the project's repository, so the build script fetches it from a fixed commit. Third-party copies of the device might use a different bootloader. If yours rejects the package, the fallback is flashing through the SWD test pads with a debug probe, for example a Raspberry Pi Pico running Raspberry Pi's "debugprobe" firmware.

**How this firmware leaves the hardware:** the readers are switched off, except while the app uses a 125 kHz card. The HF antenna is switched to the nRF52840's own NFC tag interface, ready for milestone 4.

## Flash the XIAO nRF52840

1. Double-tap reset. A drive appears.
2. Copy the `.uf2` file onto it.

## Test without the Android app

Pair the PC with "ClipDongle" in Bluetooth settings while pairing is open. Then run:

```sh
pip install bleak
python ../tools/send_text.py "hello from the dongle"
```

The text is typed into whatever window has focus on the PC the dongle is plugged into.

## Tests

[tests/run_fat_test.sh](tests/run_fat_test.sh) checks the FAT code against real tools: `fsck.fat`, and files written by mtools. It runs in CI and in `vm-build.sh`.

## Not done yet

- Sending files from the phone to the PC's drive
- Sleep on battery when unplugged
- Other keyboard layouts (typing and the Get PC clipboard command assume US)
- Battery level
- Its own USB VID/PID: it uses Zephyr's sample IDs 0x2FE3/0x0100 for now
- Debug log output: the USB serial log is off for now
