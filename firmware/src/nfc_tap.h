/* NFC tap, both ways, through the nRF52840's tag interface (NFC Type 4 Tag).
 *
 * The tag holds one NDEF message:
 *   record 1  MIME "application/vnd.clipdongle", payload:
 *     0x00                                  not set up (no key yet)
 *     0x01 challenge[16] flags              flags bit 0: a file follows
 *          [nonce[12] ciphertext tag[16]]   plaintext: u8 name length, name, file bytes
 *   record 2  Android Application Record "com.adman234.clipdongle" (opens the app)
 *
 * The phone sends text to type by writing a message whose first record is
 *   MIME "application/vnd.clipdongle", payload 0x02 nonce[12] ciphertext tag[16]
 * with plaintext = UTF-8 text.
 *
 * AES-256-GCM with the key the app set over Bluetooth (NFCKEY op). The
 * associated data is "CD1", the direction byte (0x01 or 0x02) and the current
 * challenge, so a recorded write can't be replayed: the challenge changes
 * after every write and every new file.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define NFC_TAP_KEY_LEN 32
/* Largest name + file that fits on the tag. */
#define NFC_TAP_MAX_DATA 3800

/* After settings are loaded. */
int nfc_tap_init(void);

/* A key is set and NFC emulation is running. */
bool nfc_tap_ready(void);

/* Store a new key (from the phone over an encrypted Bluetooth link). */
int nfc_tap_set_key(const uint8_t key[NFC_TAP_KEY_LEN]);

/* Offer a file on the tag; name NULL removes it. */
void nfc_tap_offer(const char *name, const uint8_t *data, size_t len);
