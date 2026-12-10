/* USB device: boot keyboard plus the CLIPDONGLE drive (Zephyr device_next stack). */
#pragma once

#include <stdbool.h>
#include <stdint.h>

/* Called with the host's keyboard LED bits (bit 0 Num, 1 Caps, 2 Scroll). */
typedef void (*usb_kbd_led_cb)(uint8_t leds);

int usb_kbd_init(usb_kbd_led_cb led_cb);

/* Called with true when a PC powers the USB port, false when it goes away. */
typedef void (*usb_kbd_vbus_cb)(bool present);
void usb_kbd_set_vbus_cb(usb_kbd_vbus_cb cb);

/* True once the host has configured the keyboard interface. */
bool usb_kbd_ready(void);

/* Send one report with the given modifiers and (zero or one) key.
 * Blocks until the host has collected it. Returns 0, -ENODEV or -EAGAIN. */
int usb_kbd_send(uint8_t mods, uint8_t usage);
