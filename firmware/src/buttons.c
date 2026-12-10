/* Buttons, on boards that have them (Chameleon Ultra: A and B).
 *   Hold A for 2 s        open the pairing window (like Caps Lock x5)
 *   Hold A and B for 3 s  restart into the stock bootloader for a firmware update
 */
#include <zephyr/devicetree.h>

#if DT_HAS_COMPAT_STATUS_OKAY(gpio_keys)

#include <zephyr/input/input.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>

#include <hal/nrf_power.h>
#include <zephyr/sys/reboot.h>

#include "ble_clip.h"

LOG_MODULE_REGISTER(buttons, LOG_LEVEL_INF);

#define PAIR_HOLD K_SECONDS(2)
#define DFU_HOLD K_SECONDS(3)

/* The nRF5 SDK secure bootloader enters DFU mode when GPREGRET holds this. */
#define BOOTLOADER_DFU_START 0xB1

static bool a_down;
static bool b_down;

static void pair_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	ble_clip_open_pairing_window();
}

static void dfu_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	LOG_INF("restarting into the bootloader");
	nrf_power_gpregret_set(NRF_POWER, 0, BOOTLOADER_DFU_START);
	sys_reboot(SYS_REBOOT_WARM);
}

static K_WORK_DELAYABLE_DEFINE(pair_work, pair_fn);
static K_WORK_DELAYABLE_DEFINE(dfu_work, dfu_fn);

static void on_input(struct input_event *evt, void *user_data)
{
	ARG_UNUSED(user_data);

	if (evt->type != INPUT_EV_KEY) {
		return;
	}
	if (evt->code == INPUT_KEY_A) {
		a_down = evt->value != 0;
	} else if (evt->code == INPUT_KEY_B) {
		b_down = evt->value != 0;
	} else {
		return;
	}

	if (a_down && b_down) {
		k_work_cancel_delayable(&pair_work);
		k_work_reschedule(&dfu_work, DFU_HOLD);
	} else if (a_down) {
		k_work_cancel_delayable(&dfu_work);
		k_work_reschedule(&pair_work, PAIR_HOLD);
	} else {
		k_work_cancel_delayable(&pair_work);
		k_work_cancel_delayable(&dfu_work);
	}
}

INPUT_CALLBACK_DEFINE(NULL, on_input, NULL);

#endif /* gpio_keys */
