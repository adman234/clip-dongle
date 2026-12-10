/* RGB status LED on the XIAO nRF52840. */
#pragma once

#include <stdbool.h>

enum status_led_mode {
	STATUS_LED_OFF,
	STATUS_LED_IDLE,          /* blue blink: advertising, no phone */
	STATUS_LED_CONNECTED,     /* blue solid: phone connected */
	STATUS_LED_PAIRING,       /* purple blink: pairing window open */
	STATUS_LED_ERROR,         /* red solid */
};

int status_led_init(void);
void status_led_set(enum status_led_mode mode);

/* Green while typing; shown on top of the mode above. */
void status_led_typing(bool on);
