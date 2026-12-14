/* "Clip" Bluetooth LE service.
 *
 * Service   6c1d0001-8f3e-4b8a-9b2e-5c4a7d3e1f00
 * Control   6c1d0002-...  write (encrypted)
 *   0x01 BEGIN    u16 total length (little endian)
 *   0x02 DATA     text bytes, appended (UTF-8)
 *   0x03 COMMIT   type the received text (length must equal BEGIN's)
 *   0x04 ABORT    stop typing / drop received text
 *   0x05 DELAY    u8 milliseconds after each key press and release (1-50)
 *   0x06 ACK      u16 file id: the phone has the file (see outbox.h)
 *   0x07 GRAB     u8 flags (MACRO_GRAB_*): save the PC's clipboard to the
 *                 drive with a typed command (see macro.h)
 *   0x08 NFCKEY   32 bytes: AES-256 key for the NFC tag (see nfc_tap.h)
 *   0x09 RESTART  u8: 0 = restart, 1 = restart into the bootloader (update mode)
 *   0x0A LFREAD, 0x0B LFSEND: 125 kHz cards, see lf_card.h
 * Status    6c1d0003-...  read + notify (encrypted), 8 bytes:
 *   u8 state, u8 error, u16 typed, u16 skipped, u16 first_skipped (LE)
 * Inbox     6c1d0004-...  notify (encrypted): files from the drive, see outbox.h
 *   (and 125 kHz card signals, see lf_card.h)
 * ATT errors on Control: 0x80 busy, 0x81 too long, 0x82 USB not ready,
 *   0x83 bad sequence.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Largest Inbox notification: ATT MTU 247 - 3. */
#define BLE_CLIP_INBOX_MAX 244

int ble_clip_init(void);

/* Allow a new phone to pair for 120 s. The new bond replaces the old one. */
void ble_clip_open_pairing_window(void);

/* A PC powers the USB port (or stopped). Without it Bluetooth is off. */
void ble_clip_set_usb_power(bool present);

/* A bonded phone is connected, encrypted and subscribed to Inbox. */
bool ble_clip_inbox_ready(void);

/* Largest notification payload on the current connection. */
size_t ble_clip_inbox_mtu(void);

/* Queue one Inbox notification. Blocks while too many are in flight.
 * Returns 0, -ENOTCONN or -ETIMEDOUT. */
int ble_clip_inbox_send(const uint8_t *data, size_t len);
