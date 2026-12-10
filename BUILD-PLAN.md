# Clip Dongle — build plan

A keychain USB device for public PCs that moves text and small files between the PC and Adam's Pixel 11 Pro XL, with nothing installed on the PC.

## What it does

| Direction | How you use it | What happens |
|---|---|---|
| Phone → PC (text) | Tap the "Send clipboard" Quick Settings tile, or tap the phone on the dongle | The phone sends its clipboard over Bluetooth (or NFC). The dongle types it as a USB keyboard. |
| PC → phone (files) | Drag a file onto the dongle's drive in Explorer | The dongle sends the file to the phone. The phone turns it into text, copies the text to the clipboard and saves the original file. |
| PC → phone (clipboard text) | Paste into Notepad and save it to the dongle's drive | Same as files. |
| Phone → PC (files) | Share a file to the app | The file appears on the dongle's drive. |
| Locked-down PC (USB drives blocked) | Camera tile | The dongle opens Notepad, pastes and enlarges the text; the phone reads it with on-device text recognition (OCR). |

The dongle shows up as one USB device with two parts: a keyboard and a drive. If a PC blocks USB drives, the keyboard part still works.

## Hardware

### Is there an off-the-shelf board with USB-A, USB-C, Bluetooth and NFC?

No. Nothing found has both plugs:

- **Nordic nRF52840 Dongle (PCA10059):** USB-A only. NFC antenna pads aren't documented.
- **Makerdiary nRF52840 MDK USB Dongle:** USB-A only, 42 × 18 mm. Its NFC pins are broken out (shared with P0.09/P0.10), so you add a coil. No extra flash, so the drive would be about 500–700 KB.
- **Seeed XIAO nRF52840:** USB-C socket (not a plug), NFC pads on the back, 2 MB extra flash (QSPI). Best for development.

### Device now: Chameleon Ultra (ordered 2026-12-10)
Adam ordered a **Chameleon Ultra**, a third-party copy from Amazon at $44.77:
- It's a finished, keychain-sized nRF52840 device with an NFC antenna, a battery, buttons A/B, 8 slot LEDs and USB-C. It's open hardware.
- The firmware has a board definition for it (`chameleon_ultra`) and is flashed as a signed DFU package through its stock bootloader. See firmware/README.md.
- It needs a USB-C male → USB-A male adapter.
- If a copy's bootloader rejects the package, the fallback is an SWD probe, for example a Raspberry Pi Pico running "debugprobe".

### Phase 1: development hardware (decided 2026-12-09, now an alternative)
Adam first chose the **Seeed XIAO nRF52840**; the firmware still builds for it (`xiao_ble`). No off-the-shelf board is both tiny and USB-A with Bluetooth: development boards are thumb-drive sized, and nano-receiver-sized dongles aren't reprogrammable.
- Seeed XIAO nRF52840 (the plain version; "Sense" isn't needed). 21 × 17.5 mm, USB-C socket, NFC pads on the back, 2 MB QSPI flash.
- A small 13.56 MHz flexible NFC antenna made for nRF52 boards, plus the two tuning capacitors if the board doesn't have them
- A tiny **USB-A male → USB-C male** adapter (both ends male: the XIAO has a socket) to plug straight into a PC. Use a short USB-C cable while developing.
- Later: a 3D-printed keychain shell that holds the XIAO and adapter as one piece

### Phase 1.5 (option): nano size
For Logitech-receiver size (plug plus about 6–8 mm), the only route is a custom circuit board shaped as the plug, without NFC: an NFC coil needs about 15 × 15 mm that sticks out of the PC.

### Phase 2: custom keychain PCB, dual-plug "flash drive" style
- **Raytac MDBT50Q** (nRF52840 module with a built-in antenna and pre-certified radio, so no RF design work)
- **USB-A male plug on one end, USB-C male plug on the other.** Wire both to the same USB data lines; only one is ever plugged in. At full speed (12 Mbit/s) the unused plug's short trace doesn't matter. The C plug needs 5.1 kΩ resistors on CC1/CC2.
- **2–4 MB QSPI flash** (W25Q16 or W25Q32) for the drive
- **NFC coil drawn as copper traces on the PCB** at the A-plug end, the part that sticks out of the PC, plus tuning capacitors to resonate at 13.56 MHz. Keep it away from the plug's metal shell.
- One button, one RGB LED, no battery. It is powered by USB, so NFC works only while it's plugged in, which is when it's needed anyway.
- 3D-printed shell with a keyring hole (can be modelled in SolidCraft)
- Rough cost: about $15–25 per board for 5 boards assembled at JLCPCB. Check current prices.

## Firmware (nRF Connect SDK / Zephyr)

Why this SDK: it has a USB keyboard + drive (HID + MSC) composite device, Bluetooth LE, QSPI flash, and Nordic's NFC type 4 tag library, including a sample of a tag the phone can write to. The Arduino nRF52 core is weaker on NFC.

### Modules
1. **USB composite device:** a boot-protocol keyboard (HID) and a drive (MSC). The drive is a custom disk driver on top of the QSPI flash that also notifies the file watcher whenever the PC writes.
2. **Typing engine:** converts text to key presses using a keyboard-layout table (US by default; others selectable from the app). About 8 ms per key, adjustable. Handles newline and tab. Characters the layout can't type are reported back to the phone instead of being dropped silently.
3. **File watcher:**
   - On each write from the PC, mark the drive changed and wait until it has been quiet for about 750 ms.
   - Parse the FAT filesystem (FAT12, about 2 MB): the root folder only, including long filenames.
   - Skip hidden and system files, `System Volume Information`, empty files and `~$` temp files.
   - Follow the file's chain of storage blocks, hash it, and queue it to send.
4. **Wipe / insert:** after the phone confirms it received a file, the dongle tells Windows the drive was removed, formats a fresh empty drive, and tells Windows it's back. Windows then reloads it. Phone → PC files use the same trick: build the drive with the new file on it, then "insert" it.
5. **Bluetooth LE:**
   - A custom service with a control channel and a data channel.
   - For files, a faster direct channel (L2CAP "connection-oriented channel", supported since Android 10), with packet-size extension and the faster 2M radio mode.
   - **Bonded and encrypted connections only (LE Secure Connections).** Pairing is done by NFC tap, which passes the pairing key over NFC (called "out-of-band" pairing). The dongle has no screen to show a passkey.
6. **NFC (type 4 tag emulation):**
   - **Read:** the tag holds an Android app record (so tapping opens the app) and the dongle's Bluetooth address. A tap is the trigger to connect and pull the data. Small text can travel in the tag itself.
   - **Write:** the phone writes short text, which the dongle types.
   - The payload is signed with a key agreed at pairing (HMAC), so a stranger's phone can't make the dongle type.
7. **Button:**
   - Short press: retype the last text.
   - Long press (about 5 s): forget the paired phone and wipe the drive.
8. **LED:** idle, connected, typing, receiving, error.
9. **Firmware updates:**
   - Development: UF2 drag-and-drop (the XIAO ships with a UF2 bootloader).
   - Later: MCUboot plus a Bluetooth update page on GitHub Pages, matching how Adam flashes ESP32 boards.

### Safety rules in firmware
- The dongle types only for a bonded phone, and only after a tap or tile press on that phone. There is no auto-typing at plug-in.
- It sends only keys the text needs: no Win key and no shortcuts, except a fixed, built-in list of shortcuts for the Notepad/OCR helper.
- Rate limit, plus a cap on how many characters one send can type.

## Android app (Kotlin, for the Pixel 11 Pro XL)

- **Pairing:** Android's CompanionDeviceManager, started by an NFC tap (out-of-band pairing). This lets the app use Bluetooth in the background and get "dongle nearby" events without asking for location permission.
- **Quick Settings tiles:**
  - "Send clipboard": opens an invisible screen (needed to read the clipboard on Android 10+), reads the clipboard, sends it and closes. Target under 1 s.
  - "Grab from PC (camera)": the OCR fallback.
- **NFC:**
  - An intent filter for the app's own NDEF type plus an Android app record, so a tap opens the app even when it isn't running.
  - A "tap to send" screen that uses foreground reader mode to write the tag.
- **Receiving files:**
  - Save to `Downloads/ClipDongle` (via MediaStore).
  - Convert to text and copy it to the clipboard, marked sensitive (`EXTRA_IS_SENSITIVE`) so the clipboard preview hides it.
  - Optionally clear the clipboard after N seconds.
  - Show a notification: "Copied from PC: <file name>".
- **Converters:**
  - .txt, .md, .csv, .json: read as-is.
  - .html: jsoup.
  - .rtf: a simple stripper.
  - .docx, .xlsx, .pptx: unzip and pull the text from the XML (handle `w:p`, `w:t`, `w:tab`, `w:br`).
  - .pdf: PdfBox-Android text, with a fallback to PdfRenderer plus ML Kit OCR for scanned pages.
  - .doc (old Word): Apache POI, optional because it's heavy.
- **Sending files:** the Android share menu → the file appears on the dongle's drive.
- **OCR fallback:** ML Kit Text Recognition v2, on-device. Characters that are easy to confuse (0/O, 1/l/I) are highlighted for checking before copying.
- **Settings:** keyboard layout, typing speed, clipboard auto-clear, forget dongle.

## Security notes

- Anyone who can control the dongle can type into the PC, so access is bonded-only and every message is signed (see above).
- The PC can still see anything typed or saved: a keylogger on a public PC captures dongle typing just like hand typing.
- Traces left on the PC:
  - The original file you dragged stays wherever it came from.
  - Windows 11 Notepad restores unsaved tabs, so the Notepad helper closes its tab with "Don't save".
  - Explorer may list the drive under recent items.
- Losing the dongle exposes no stored secrets apart from the pairing key. A long press wipes it, and the app can forget it.
- Respect the PC owner's rules on USB devices.

## Milestones

**Status (2026-12-10):**
- Milestones 1–5 are written: firmware for the Chameleon Ultra and XIAO, plus the Android app.
- Builds, unit tests and the FAT test pass. Nothing has been tried on hardware yet; the Chameleon arrives soon.
- Changes from the plan below:
  - The drive is 128 KB of RAM, not QSPI flash. The Chameleon has no flash chip, and RAM means nothing survives a power cut.
  - "Get PC clipboard" types a one-line command, so selected text can come across without saving a file by hand.
  - NFC uses AES-256-GCM with a per-tap challenge, not signatures.
  - Phone → PC files are not done.

1. **Keyboard over Bluetooth:** XIAO + Zephyr, USB keyboard typing text received over Bluetooth. Test with the nRF Connect phone app.
2. **Drive:** USB drive on QSPI flash, FAT parsing, detect a dropped file, send it over Bluetooth to a test script, wipe/insert cycle.
3. **App MVP:** pairing, "Send clipboard" tile, receive .txt → clipboard.
4. **NFC:** tap opens the app, tap-to-pair, tap-to-send (phone writes the tag), signed payloads.
5. **Converters:** .docx/.pdf/.html converters, phone → PC files, OCR fallback.
6. **Hardware:** custom A+C PCB and 3D-printed shell.
7. **Polish:** Bluetooth firmware updates from GitHub Pages, keyboard layouts, LED states.

### Test matrix
- Windows 11 and 10, macOS, ChromeOS. Typing works everywhere; check the drive behaviour on each.
- A Windows VM with the "Removable Disks: Deny all access" policy, to check the keyboard still works when USB drives are blocked.
- Non-US keyboard layouts.
- Large files (fill the 128 KB drive) and many small files.
- A PC with antivirus scanning the drive as files arrive.

## Open questions for Adam
- Name for the device and app?
- Which keyboard layouts besides US?
- Largest file it should handle: the Chameleon Ultra's RAM drive is 128 KB. Bigger needs hardware with a flash chip.
- Should it also work on Macs and Chromebooks, or is Windows enough?

## Sources
- [Nordic nRF52840 Dongle](https://www.nordicsemi.com/Products/Development-hardware/nRF52840-Dongle)
- [Makerdiary nRF52840 MDK USB Dongle — hardware](https://wiki.makerdiary.com/nrf52840-mdk-usb-dongle/hardware/)
- [Nordic nRF52840 DK — NFC antenna interface](https://docs.nordicsemi.com/r/bundle/ug_nrf52840_dk/page/ug/dk/hw_nfc_if.html)
- [TinyUSB (MTP class, an alternative to the plain drive)](https://github.com/hathach/tinyusb)
