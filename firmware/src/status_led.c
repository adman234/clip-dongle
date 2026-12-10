#include "status_led.h"

#include <zephyr/drivers/gpio.h>
#include <zephyr/kernel.h>

/* xiao_ble: led0 = red, led1 = green, led2 = blue (active low in the board DTS). */
static const struct gpio_dt_spec led_r = GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios);
static const struct gpio_dt_spec led_g = GPIO_DT_SPEC_GET(DT_ALIAS(led1), gpios);
static const struct gpio_dt_spec led_b = GPIO_DT_SPEC_GET(DT_ALIAS(led2), gpios);

static enum status_led_mode cur_mode = STATUS_LED_OFF;
static bool blink_on;

static void blink_fn(struct k_work *w);
static K_WORK_DELAYABLE_DEFINE(blink_work, blink_fn);

static void show(bool r, bool g, bool b)
{
	gpio_pin_set_dt(&led_r, r);
	gpio_pin_set_dt(&led_g, g);
	gpio_pin_set_dt(&led_b, b);
}

static atomic_t typing;

static void apply(void)
{
	if (atomic_get(&typing)) {
		show(false, true, false);
		return;
	}
	switch (cur_mode) {
	case STATUS_LED_IDLE:
		show(false, false, blink_on);
		break;
	case STATUS_LED_PAIRING:
		show(blink_on, false, blink_on);
		break;
	case STATUS_LED_CONNECTED:
		show(false, false, true);
		break;
	case STATUS_LED_ERROR:
		show(true, false, false);
		break;
	default:
		show(false, false, false);
		break;
	}
}

static void blink_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	blink_on = !blink_on;
	apply();
	if (cur_mode == STATUS_LED_IDLE || cur_mode == STATUS_LED_PAIRING) {
		/* Short flash, long gap. */
		k_work_schedule(&blink_work, K_MSEC(blink_on ? 80 : 1500));
	}
}

int status_led_init(void)
{
	const struct gpio_dt_spec *leds[] = { &led_r, &led_g, &led_b };

	for (size_t i = 0; i < ARRAY_SIZE(leds); i++) {
		if (!gpio_is_ready_dt(leds[i])) {
			return -ENODEV;
		}
		int err = gpio_pin_configure_dt(leds[i], GPIO_OUTPUT_INACTIVE);

		if (err) {
			return err;
		}
	}
	return 0;
}

void status_led_set(enum status_led_mode mode)
{
	cur_mode = mode;
	blink_on = true;
	apply();
	if (mode == STATUS_LED_IDLE || mode == STATUS_LED_PAIRING) {
		k_work_reschedule(&blink_work, K_MSEC(80));
	} else {
		k_work_cancel_delayable(&blink_work);
	}
}

void status_led_typing(bool on)
{
	atomic_set(&typing, on ? 1 : 0);
	apply();
}
