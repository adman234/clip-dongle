# Clip Dongle

A keychain USB device for public PCs where you're not signed in to anything. It moves text between your phone and the PC without either one installing anything:

- **Phone → PC:** the dongle is a USB keyboard and types what the phone sends.
- **PC → phone:** the dongle is also a small USB drive called **CLIPDONGLE**. Anything saved onto it is sent to the phone, turned into text and copied to the clipboard. Then the drive wipes itself.

It's built for two jobs: passing text to and from **Claude** on the phone, and moving **passwords and keys** without typing them by hand.

| Part | Where |
|---|---|
| Firmware (nRF52840: Chameleon Ultra, or Seeed XIAO nRF52840) | [firmware/](firmware/) |
| Android app | [android/](android/) |
| Full plan and design notes | [BUILD-PLAN.md](BUILD-PLAN.md) |

## Install

- **App:** install with [Obtainium](https://obtainium.imranr.dev/) from this repository's URL. Obtainium picks up each new release. Or download the APK from the releases page.
- **Firmware:** each release also has `clip-dongle-chameleon_ultra-dfu.zip`. To flash it, see [firmware/README.md](firmware/README.md#flash-the-chameleon-ultra).

## Using it

1. **Pair once.** Plug the dongle into any PC. In the app, tap **Pair** and pick ClipDongle. A new dongle accepts pairing straight away. Later, to pair a different phone, hold **button A** for 2 seconds until the light blinks purple (or press **Caps Lock 5 times** on that PC), then tap **Pair** within 2 minutes. If the dongle refuses, the app says so and what to do next.
2. **Add the two Quick Settings tiles** from the app's **Settings** dropdown (tap it to open): **Type clipboard** and **Get PC clipboard**.

From then on the app connects by itself whenever the dongle is nearby and plugged in.

### Phone → PC

**Click where the text should go on the PC first**, then use any of these:

- Copy the text, then tap the **Type clipboard** tile.
- Select text in any app, for example a reply in Claude, then pick **Type on PC** from the selection menu.
- Share text or a document from any app to **Type on PC**.
- Type it into the app's own box, with **Hide (password)** for secrets.

If Bluetooth isn't connected, the app offers to **tap the phone on the dongle** instead (NFC).

**Background:** the phone connects to the dongle only while the app or one of its tiles is in use, and disconnects 30 seconds after you leave, so there's no notification and no Bluetooth link the rest of the time. Files saved to the drive wait on the dongle until the next connection. To have text and files from the PC arrive while the app is closed, turn on **Stay connected in the background** in **Settings**. Android then shows a notification while it's connected.

**NFC only:** in **Settings**, turn on **NFC only (no Bluetooth)** to stop using Bluetooth after pairing. The phone still connects once to hand the dongle its NFC key. After that it doesn't connect over Bluetooth at all, even with the app open. Everything you send then goes by tap, up to about 3,900 characters. **Get PC clipboard** and files bigger than 3.8 KB still need Bluetooth.

### PC → phone

- **Get PC clipboard** (tile or app). Select or copy the text on the PC first. The dongle presses Ctrl+C, opens Run and types a one-line command that saves the clipboard onto its drive. Text lands on your phone's clipboard. Files copied in Explorer come across as files. This needs a PC that allows the Run dialog and PowerShell, with a US keyboard layout.
- **Save or drag a file onto the CLIPDONGLE drive:** .txt, .md, .docx, .pdf, .rtf, .odt, code, pictures and so on. It's converted to text on the phone; pictures and scanned PDFs are read with on-device OCR.
- **Tap the phone on the dongle:** the newest small file (up to about 3.8 KB) is also waiting on the dongle's NFC tag, encrypted. This works without Bluetooth.
- **Read screen (camera):** when the PC blocks USB drives, photograph the screen. The text is read on the phone.

Text from the PC goes straight onto the clipboard, quietly. A file that isn't text shows a notification with **Share**, which sends it anywhere. Two optional switches under **Settings**: a notification for text as well, and **Send to Claude** buttons, which open the Claude app with the text, or with the file itself for PDFs, pictures and Word files.

**Battery:** the dongle only turns on Bluetooth while a PC powers its USB port. Unplugged on your keys, its radio and light are off, and your phone isn't connected to it. While it is plugged in, the phone keeps the link on a slow, low-power interval and speeds it up only while text or a file is moving.

## Keycards (Chameleon Ultra only)

**Flash keycards** in the app reads and writes 125 kHz **T5577** cards held against the Chameleon. It needs Bluetooth, with the dongle plugged in.

- **The box** holds the card's number, hidden except for the last 4 characters. The eye shows it. Type or paste anything that fits, or use **Generate**, **Copy** and **Send** (types it on the PC).
- **Read** puts the card's number in the box. **Write** stores the box on a card, then reads the card back to check.
- **Two kinds of card:**
  - **20 digits:** up to 23 characters in Clip Dongle's own format. Ordinary door readers can't read it.
  - **Standard (EM4100):** 10 digits, 0-9 and A-F. This is what ordinary 125 kHz door readers read.
- **These cards aren't secure.** A T5577 has no encryption, so anyone who gets a cheap cloner close to a card can copy it, however long its number is.

## Passwords and keys

- **Typed text never touches the PC's clipboard.** Characters a US keyboard can't type are skipped, and the app tells you how many.
- **Password managers mark copied passwords as sensitive.** After typing one, the app clears the phone's clipboard.
- **Text from the PC is treated as sensitive** (you can change this). It's hidden in clipboard previews and notifications, and cleared from the phone's clipboard after 60 seconds.
- **Get PC clipboard replaces the PC's clipboard afterwards** (can be turned off). Windows' own clipboard history (Win+V), if it's turned on, keeps its copy.
- **The drive exists only in the dongle's RAM.** It's wiped once the phone has the files, and when the dongle is unplugged.
- **The links are encrypted.** Bluetooth uses LE Secure Connections with one bonded phone. The NFC tag is AES-256-GCM with a key the app gives the dongle over Bluetooth, and every tap uses a fresh challenge, so a recorded tap can't be replayed.
- **The public PC can still see what's typed.** It's a keyboard as far as the PC knows, so a keylogger on that PC sees the typed text, and the Get PC clipboard command shows briefly in Run.

## Building

- **Firmware:** see [firmware/README.md](firmware/README.md).
- **App:** needs JDK 21 and the Android SDK (platform 36). Run `cd android && ./gradlew testDebugUnitTest assembleDebug`. To build without a local SDK, use [tools/vm-android.sh](tools/vm-android.sh) in the test VM.
- **Releases** are built by GitHub Actions when a `v*` tag is pushed. The APK is signed with the key in the repository secrets `CLIPDONGLE_KEYSTORE_B64` and `CLIPDONGLE_KEYSTORE_PASSWORD`.
