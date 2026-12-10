/* Sends files the PC saves on the CLIPDONGLE drive to the phone, then wipes
 * the drive.
 *
 * Over Bluetooth, on the Inbox characteristic, one frame per notification:
 *   0x10 START  u16 id, u32 size, u8 name length, name (UTF-8)
 *   0x11 DATA   u16 id, bytes
 *   0x12 END    u16 id, u32 CRC-32 (IEEE) of the file
 *   0x20 EVENT  u8 code (OUTBOX_EV_*)
 * The phone confirms each file with control op ACK (u16 id). When every file
 * on the drive is confirmed, the drive is wiped.
 *
 * The newest file that fits is also offered on the NFC tag, encrypted, for a
 * phone without Bluetooth; reading it over NFC counts as delivered too.
 */
#pragma once

#include <stdbool.h>
#include <stdint.h>

#define OUTBOX_EV_GRAB_NO_FILE 1   /* "Get PC clipboard" produced no file */
#define OUTBOX_EV_DRIVE_WIPED 2
#define OUTBOX_EV_GRAB_BUSY 3      /* typing in progress, grab not started */

void outbox_init(void);

/* Events from other modules. */
void outbox_phone_ready(void);           /* bonded phone subscribed to Inbox */
void outbox_ack(uint16_t id);            /* phone confirmed a file */
void outbox_nfc_read(void);              /* phone read the NFC copy */
void outbox_usb_gone(void);              /* PC unplugged: forget everything */

/* After the clipboard macro: if no file shows up in time, tell the phone. */
void outbox_expect_file(int timeout_ms);

/* Send an EVENT frame if a phone is listening. */
void outbox_event(uint8_t code);
