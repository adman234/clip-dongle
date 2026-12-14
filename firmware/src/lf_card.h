/* 125 kHz cards (T5577 and friends), on the Chameleon Ultra's LF reader.
 *
 * The dongle knows nothing about card formats: it sends timed bits and
 * records the raw signal. The app builds the commands and decodes the signal
 * (android/.../Keycard.kt), so a new format doesn't need new firmware.
 *
 * Control ops (see ble_clip.h):
 *   0x0A LFREAD   no payload: record the card's signal
 *   0x0B LFSEND   u8 start gap, u8 gap, u8 zero, u8 one (in carrier cycles of
 *                 8 us), then commands: u8 bit count, bits packed MSB first.
 *                 Each command is a start gap, then per bit the carrier on for
 *                 "zero" or "one" cycles followed by a gap.
 * Answers, on Inbox:
 *   0x30 LF DATA  u16 offset, bytes: samples, LF_SAMPLE_US apart, 8 bits
 *   0x31 LF DONE  u8 op, u8 error (0 = OK), then after LFREAD:
 *                 u16 sample count, u16 lowest and u16 highest raw ADC value
 *                 (12 bits), which were scaled to 0-255
 */
#pragma once

#include <errno.h>
#include <stddef.h>
#include <stdint.h>

#define LF_SAMPLE_US 32 /* 4 carrier cycles: 16 samples per bit at RF/64 */

#if defined(CONFIG_BOARD_CHAMELEON_ULTRA)

/* Both return at once; the result comes as an LF DONE frame.
 * 0, -EBUSY, or -EINVAL for a malformed LFSEND. */
int lf_card_read(void);
int lf_card_send(const uint8_t *cmd, size_t len);

#else /* no 125 kHz hardware */

static inline int lf_card_read(void)
{
	return -ENOTSUP;
}

static inline int lf_card_send(const uint8_t *cmd, size_t len)
{
	(void)cmd;
	(void)len;
	return -ENOTSUP;
}

#endif
