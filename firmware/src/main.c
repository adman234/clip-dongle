/* Clip Dongle: a USB keyboard that types text sent from the phone, and a
 * small USB drive whose files go to the phone. Bluetooth LE and NFC.
 * See ../README.md. */
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>

#include "ble_clip.h"
#include "nfc_tap.h"
#include "outbox.h"
#include "ramdisk.h"
#include "status_led.h"
#include "typer.h"
#include "usb_kbd.h"

LOG_MODULE_REGISTER(main, LOG_LEVEL_INF);

#define HID_LED_CAPS_LOCK 0x02

/* Pressing Caps Lock 5 times within 4 s on the PC opens the pairing window:
 * proof that someone is at the PC the dongle is plugged into. */
#define CAPS_TOGGLES 5
#define CAPS_WINDOW_MS 4000

static int64_t toggle_times[CAPS_TOGGLES];
static size_t toggle_idx;
static int last_caps = -1;

static void on_host_leds(uint8_t leds)
{
	int caps = (leds & HID_LED_CAPS_LOCK) ? 1 : 0;

	typer_set_host_caps_lock(caps);

	if (last_caps < 0) {
		/* First report after enumeration: just the current state. */
		last_caps = caps;
		return;
	}
	if (caps == last_caps) {
		return;
	}
	last_caps = caps;

	int64_t now = k_uptime_get();

	toggle_times[toggle_idx] = now;
	toggle_idx = (toggle_idx + 1) % CAPS_TOGGLES;
	/* toggle_idx now points at the oldest of the last 5 toggles. */
	int64_t oldest = toggle_times[toggle_idx];

	if (oldest != 0 && now - oldest <= CAPS_WINDOW_MS) {
		memset(toggle_times, 0, sizeof(toggle_times));
		ble_clip_open_pairing_window();
	}
}

static void on_vbus(bool present)
{
	ble_clip_set_usb_power(present);
	if (!present) {
		/* Unplugged: stop typing and forget whatever the PC left. */
		typer_abort();
		outbox_usb_gone();
	}
}

int main(void)
{
	int err;

	err = status_led_init();
	if (err) {
		LOG_ERR("LED init failed: %d", err);
	}

	err = ramdisk_init();
	if (err) {
		LOG_ERR("drive init failed: %d", err);
	}
	outbox_init();
	usb_kbd_set_vbus_cb(on_vbus);

	err = usb_kbd_init(on_host_leds);
	if (err) {
		status_led_set(STATUS_LED_ERROR);
		return 0;
	}

	err = ble_clip_init();
	if (err) {
		LOG_ERR("Bluetooth init failed: %d", err);
		status_led_set(STATUS_LED_ERROR);
		return 0;
	}

	err = nfc_tap_init();
	if (err) {
		/* Typing and the drive still work without NFC. */
		LOG_ERR("NFC init failed: %d", err);
	}
	LOG_INF("Clip Dongle ready");
	return 0;
}
