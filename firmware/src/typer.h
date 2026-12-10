/* Types UTF-8 text through the USB keyboard, one key at a time. */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define TYPER_MAX_TEXT 4096

enum typer_state {
	TYPER_IDLE = 0,
	TYPER_RECEIVING = 1,
	TYPER_TYPING = 2,
	TYPER_DONE = 3,
	TYPER_ERROR = 4,
};

enum typer_error {
	TYPER_ERR_NONE = 0,
	TYPER_ERR_USB_NOT_READY = 1,
	TYPER_ERR_BUSY = 2,
	TYPER_ERR_TOO_LONG = 3,
	TYPER_ERR_ABORTED = 4,
	TYPER_ERR_USB_TIMEOUT = 5,
	TYPER_ERR_BAD_UTF8 = 6,
};

struct typer_status {
	uint8_t state;           /* enum typer_state */
	uint8_t error;           /* enum typer_error */
	uint16_t typed;          /* characters typed so far */
	uint16_t skipped;        /* characters the layout can't type */
	uint16_t first_skipped;  /* index of the first skipped character, 0xFFFF if none */
};

typedef void (*typer_status_cb)(const struct typer_status *st);

void typer_init(typer_status_cb cb);

/* Copy text and start typing it. Returns 0, or -EBUSY / -EMSGSIZE / -ENODEV. */
int typer_start(const uint8_t *text, size_t len);

void typer_abort(void);

/* Delay after each key press and each release, in milliseconds (1-50). */
void typer_set_delay_ms(uint8_t ms);

/* Host keyboard LED state (from the USB output report). */
void typer_set_host_caps_lock(bool on);

void typer_get_status(struct typer_status *out);
