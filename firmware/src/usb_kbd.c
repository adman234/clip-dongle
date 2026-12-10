#include "usb_kbd.h"

#include <errno.h>
#include <string.h>

#include <zephyr/device.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/usb/class/hid.h>
#include <zephyr/usb/class/usbd_hid.h>
#include <zephyr/usb/usbd.h>

LOG_MODULE_REGISTER(usb_kbd, LOG_LEVEL_INF);

/* Zephyr's sample VID/PID: fine for development, replace before sharing. */
#define CLIP_USB_VID 0x2FE3
#define CLIP_USB_PID 0x0100

#define KB_REPORT_LEN 8
#define REPORT_TIMEOUT K_MSEC(250)

static const uint8_t hid_report_desc[] = HID_KEYBOARD_REPORT_DESC();

static const struct device *hid_dev = DEVICE_DT_GET_ONE(zephyr_hid_device);
static usb_kbd_led_cb led_callback;
static atomic_t iface_ready;
static K_SEM_DEFINE(report_done, 0, 1);
static uint8_t report[KB_REPORT_LEN];
static K_MUTEX_DEFINE(send_lock);

/* ---- HID class callbacks ---------------------------------------------- */

static void kb_iface_ready(const struct device *dev, const bool ready)
{
	ARG_UNUSED(dev);
	LOG_INF("HID interface %s", ready ? "ready" : "not ready");
	atomic_set(&iface_ready, ready ? 1 : 0);
}

static int kb_get_report(const struct device *dev, const uint8_t type, const uint8_t id,
			 const uint16_t len, uint8_t *const buf)
{
	ARG_UNUSED(dev);
	ARG_UNUSED(type);
	ARG_UNUSED(id);
	if (len < KB_REPORT_LEN) {
		return -ENOTSUP;
	}
	memset(buf, 0, KB_REPORT_LEN);
	return KB_REPORT_LEN;
}

static void handle_leds(uint16_t len, const uint8_t *buf)
{
	if (len >= 1 && led_callback) {
		led_callback(buf[0]);
	}
}

static int kb_set_report(const struct device *dev, const uint8_t type, const uint8_t id,
			 const uint16_t len, const uint8_t *const buf)
{
	ARG_UNUSED(dev);
	ARG_UNUSED(id);
	if (type == HID_REPORT_TYPE_OUTPUT) {
		handle_leds(len, buf);
		return 0;
	}
	return -ENOTSUP;
}

static void kb_output_report(const struct device *dev, const uint16_t len,
			     const uint8_t *const buf)
{
	ARG_UNUSED(dev);
	handle_leds(len, buf);
}

static void kb_set_idle(const struct device *dev, const uint8_t id, const uint32_t duration)
{
	ARG_UNUSED(dev);
	ARG_UNUSED(id);
	ARG_UNUSED(duration);
}

static uint32_t kb_get_idle(const struct device *dev, const uint8_t id)
{
	ARG_UNUSED(dev);
	ARG_UNUSED(id);
	return 0;
}

static void kb_set_protocol(const struct device *dev, const uint8_t proto)
{
	ARG_UNUSED(dev);
	LOG_INF("protocol: %s", proto == HID_PROTOCOL_BOOT ? "boot" : "report");
}

static void kb_input_report_done(const struct device *dev, const uint8_t *const rpt)
{
	ARG_UNUSED(dev);
	ARG_UNUSED(rpt);
	k_sem_give(&report_done);
}

static const struct hid_device_ops kb_ops = {
	.iface_ready = kb_iface_ready,
	.get_report = kb_get_report,
	.set_report = kb_set_report,
	.set_idle = kb_set_idle,
	.get_idle = kb_get_idle,
	.set_protocol = kb_set_protocol,
	.input_report_done = kb_input_report_done,
	.output_report = kb_output_report,
};

/* ---- USB device ---------------------------------------------------------- */

USBD_DEVICE_DEFINE(clip_usbd, DEVICE_DT_GET(DT_NODELABEL(zephyr_udc0)), CLIP_USB_VID,
		   CLIP_USB_PID);

USBD_DESC_LANG_DEFINE(clip_lang);
USBD_DESC_MANUFACTURER_DEFINE(clip_mfr, "Clip Dongle");
USBD_DESC_PRODUCT_DEFINE(clip_product, "Clip Dongle");
USBD_DESC_CONFIG_DEFINE(clip_fs_cfg_desc, "FS Configuration");

/* Bus powered, no remote wakeup, 100 mA. */
USBD_CONFIGURATION_DEFINE(clip_fs_config, 0, 100, &clip_fs_cfg_desc);

static usb_kbd_vbus_cb vbus_callback;

/* On boards that sense VBUS (all nRF52840 boards), the stack is enabled when
 * a PC powers the port and disabled when it goes away. */
static void msg_cb(struct usbd_context *const ctx, const struct usbd_msg *const msg)
{
	if (!usbd_can_detect_vbus(ctx)) {
		return;
	}
	if (msg->type == USBD_MSG_VBUS_READY) {
		if (usbd_enable(ctx)) {
			LOG_ERR("usbd_enable failed");
		}
		if (vbus_callback) {
			vbus_callback(true);
		}
	} else if (msg->type == USBD_MSG_VBUS_REMOVED) {
		if (usbd_disable(ctx)) {
			LOG_ERR("usbd_disable failed");
		}
		if (vbus_callback) {
			vbus_callback(false);
		}
	}
}

void usb_kbd_set_vbus_cb(usb_kbd_vbus_cb cb)
{
	vbus_callback = cb;
}

int usb_kbd_init(usb_kbd_led_cb led_cb)
{
	int err;

	led_callback = led_cb;

	if (!device_is_ready(hid_dev)) {
		LOG_ERR("HID device not ready");
		return -ENODEV;
	}
	err = hid_device_register(hid_dev, hid_report_desc, sizeof(hid_report_desc), &kb_ops);
	if (err) {
		LOG_ERR("hid_device_register: %d", err);
		return err;
	}

	err = usbd_add_descriptor(&clip_usbd, &clip_lang);
	err = err ? err : usbd_add_descriptor(&clip_usbd, &clip_mfr);
	err = err ? err : usbd_add_descriptor(&clip_usbd, &clip_product);
	err = err ? err : usbd_add_configuration(&clip_usbd, USBD_SPEED_FS, &clip_fs_config);
	err = err ? err : usbd_register_all_classes(&clip_usbd, USBD_SPEED_FS, 1, NULL);
	err = err ? err : usbd_device_set_code_triple(&clip_usbd, USBD_SPEED_FS, 0, 0, 0);
	err = err ? err : usbd_msg_register_cb(&clip_usbd, msg_cb);
	err = err ? err : usbd_init(&clip_usbd);
	if (!err && !usbd_can_detect_vbus(&clip_usbd)) {
		err = usbd_enable(&clip_usbd);
	}
	if (err) {
		LOG_ERR("USB device setup failed: %d", err);
	}
	return err;
}

bool usb_kbd_ready(void)
{
	return atomic_get(&iface_ready) != 0;
}

int usb_kbd_send(uint8_t mods, uint8_t usage)
{
	int err;

	if (!usb_kbd_ready()) {
		return -ENODEV;
	}
	k_mutex_lock(&send_lock, K_FOREVER);
	memset(report, 0, sizeof(report));
	report[0] = mods;
	report[2] = usage;
	k_sem_reset(&report_done);
	err = hid_device_submit_report(hid_dev, sizeof(report), report);
	if (!err && k_sem_take(&report_done, REPORT_TIMEOUT) != 0) {
		err = -EAGAIN;
	}
	k_mutex_unlock(&send_lock);
	return err;
}
