/* Text to HID key conversion (US layout for milestone 1). */
#pragma once

#include <stdbool.h>
#include <stdint.h>

#define KEYMAP_MOD_LSHIFT 0x02

struct key_stroke {
	uint8_t mods;    /* HID modifier bits */
	uint8_t usage;   /* HID keyboard usage ID */
	bool is_letter;  /* a-z / A-Z: Caps Lock inverts their case */
};

/* Map one Unicode code point to a key stroke. Returns false when the
 * layout has no key for it (the caller skips and reports it). */
bool keymap_lookup(uint32_t cp, struct key_stroke *out);
