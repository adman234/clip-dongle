#include "typer.h"

#include <errno.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>

#include "keymap.h"
#include "status_led.h"
#include "usb_kbd.h"

LOG_MODULE_REGISTER(typer, LOG_LEVEL_INF);

#define TYPER_STACK 1536
#define TYPER_PRIO 5

static uint8_t text_buf[TYPER_MAX_TEXT];
static size_t text_len;

static struct typer_status status = { .first_skipped = 0xFFFF };
static typer_status_cb status_cb;
static K_MUTEX_DEFINE(status_lock);

static K_SEM_DEFINE(start_sem, 0, 1);
static atomic_t busy;
static atomic_t abort_req;
static atomic_t host_caps;
static atomic_t delay_ms = ATOMIC_INIT(8);

static void publish(void)
{
	struct typer_status copy;

	k_mutex_lock(&status_lock, K_FOREVER);
	copy = status;
	k_mutex_unlock(&status_lock);
	if (status_cb) {
		status_cb(&copy);
	}
}

static void set_state(uint8_t state, uint8_t err)
{
	k_mutex_lock(&status_lock, K_FOREVER);
	status.state = state;
	status.error = err;
	k_mutex_unlock(&status_lock);
	publish();
}

/* Decode one UTF-8 code point. Returns bytes used, or 0 on a bad sequence. */
static size_t utf8_next(const uint8_t *s, size_t left, uint32_t *cp)
{
	uint8_t c = s[0];
	size_t n;

	if (c < 0x80) {
		*cp = c;
		return 1;
	} else if ((c & 0xE0) == 0xC0) {
		n = 2;
		*cp = c & 0x1F;
	} else if ((c & 0xF0) == 0xE0) {
		n = 3;
		*cp = c & 0x0F;
	} else if ((c & 0xF8) == 0xF0) {
		n = 4;
		*cp = c & 0x07;
	} else {
		return 0;
	}
	if (n > left) {
		return 0;
	}
	for (size_t i = 1; i < n; i++) {
		if ((s[i] & 0xC0) != 0x80) {
			return 0;
		}
		*cp = (*cp << 6) | (s[i] & 0x3F);
	}
	return n;
}

static int press_and_release(const struct key_stroke *k)
{
	uint8_t mods = k->mods;
	int err;

	/* With Caps Lock on, the host inverts letters: flip Shift to compensate. */
	if (k->is_letter && atomic_get(&host_caps)) {
		mods ^= KEYMAP_MOD_LSHIFT;
	}
	err = usb_kbd_send(mods, k->usage);
	if (err) {
		return err;
	}
	k_msleep(atomic_get(&delay_ms));
	err = usb_kbd_send(0, 0);
	if (err) {
		return err;
	}
	k_msleep(atomic_get(&delay_ms));
	return 0;
}

static void type_text(void)
{
	size_t pos = 0;
	uint16_t index = 0;

	while (pos < text_len) {
		uint32_t cp;
		struct key_stroke k;
		size_t used;

		if (atomic_get(&abort_req)) {
			usb_kbd_send(0, 0);
			set_state(TYPER_ERROR, TYPER_ERR_ABORTED);
			return;
		}
		used = utf8_next(&text_buf[pos], text_len - pos, &cp);
		if (used == 0) {
			set_state(TYPER_ERROR, TYPER_ERR_BAD_UTF8);
			return;
		}
		pos += used;

		/* CRLF -> one Enter */
		if (cp == '\r') {
			if (pos < text_len && text_buf[pos] == '\n') {
				index++;
				continue;
			}
			cp = '\n';
		}

		if (!keymap_lookup(cp, &k)) {
			k_mutex_lock(&status_lock, K_FOREVER);
			if (status.skipped == 0) {
				status.first_skipped = index;
			}
			status.skipped++;
			k_mutex_unlock(&status_lock);
			index++;
			continue;
		}

		int err = press_and_release(&k);

		if (err) {
			LOG_WRN("key send failed: %d", err);
			set_state(TYPER_ERROR, err == -EAGAIN ? TYPER_ERR_USB_TIMEOUT
							      : TYPER_ERR_USB_NOT_READY);
			return;
		}
		k_mutex_lock(&status_lock, K_FOREVER);
		status.typed++;
		k_mutex_unlock(&status_lock);
		index++;

		/* Progress update every 32 characters. */
		if ((index & 0x1F) == 0) {
			publish();
		}
	}
	set_state(TYPER_DONE, TYPER_ERR_NONE);
}

static void typer_thread(void *a, void *b, void *c)
{
	ARG_UNUSED(a);
	ARG_UNUSED(b);
	ARG_UNUSED(c);

	while (true) {
		k_sem_take(&start_sem, K_FOREVER);
		status_led_typing(true);
		type_text();
		status_led_typing(false);
		atomic_set(&busy, 0);
	}
}

K_THREAD_DEFINE(typer_tid, TYPER_STACK, typer_thread, NULL, NULL, NULL, TYPER_PRIO, 0, 0);

void typer_init(typer_status_cb cb)
{
	status_cb = cb;
}

int typer_start(const uint8_t *text, size_t len)
{
	if (len > TYPER_MAX_TEXT) {
		return -EMSGSIZE;
	}
	if (!usb_kbd_ready()) {
		set_state(TYPER_ERROR, TYPER_ERR_USB_NOT_READY);
		return -ENODEV;
	}
	if (!atomic_cas(&busy, 0, 1)) {
		return -EBUSY;
	}
	memcpy(text_buf, text, len);
	text_len = len;
	atomic_set(&abort_req, 0);

	k_mutex_lock(&status_lock, K_FOREVER);
	status = (struct typer_status){ .state = TYPER_TYPING, .first_skipped = 0xFFFF };
	k_mutex_unlock(&status_lock);
	publish();

	k_sem_give(&start_sem);
	return 0;
}

void typer_abort(void)
{
	atomic_set(&abort_req, 1);
}

void typer_set_delay_ms(uint8_t ms)
{
	atomic_set(&delay_ms, CLAMP(ms, 1, 50));
}

void typer_set_host_caps_lock(bool on)
{
	atomic_set(&host_caps, on ? 1 : 0);
}

void typer_get_status(struct typer_status *out)
{
	k_mutex_lock(&status_lock, K_FOREVER);
	*out = status;
	k_mutex_unlock(&status_lock);
}
