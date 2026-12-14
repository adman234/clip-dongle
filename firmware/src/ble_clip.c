#include "ble_clip.h"

#include <errno.h>
#include <string.h>

#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/uuid.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/settings/settings.h>
#include <zephyr/sys/byteorder.h>

#include <hal/nrf_power.h>

#include "lf_card.h"
#include "macro.h"
#include "nfc_tap.h"
#include "outbox.h"
#include "status_led.h"
#include "system.h"
#include "typer.h"

LOG_MODULE_REGISTER(ble_clip, LOG_LEVEL_INF);

#define PAIRING_WINDOW_SEC 120
#define UNENCRYPTED_KICK_SEC 10

#define OP_BEGIN 0x01
#define OP_DATA 0x02
#define OP_COMMIT 0x03
#define OP_ABORT 0x04
#define OP_DELAY 0x05
#define OP_ACK 0x06
#define OP_GRAB 0x07
#define OP_NFCKEY 0x08
#define OP_RESTART 0x09 /* + u8: 0 = restart, 1 = into the bootloader (update mode) */

#define OP_LFREAD 0x0A
#define OP_LFSEND 0x0B

#define ATT_ERR_BUSY 0x80
#define ATT_ERR_TOO_LONG 0x81
#define ATT_ERR_NO_USB 0x82
#define ATT_ERR_BAD_SEQ 0x83

#define CLIP_UUID(n) BT_UUID_128_ENCODE(0x6c1d0000 + (n), 0x8f3e, 0x4b8a, 0x9b2e, 0x5c4a7d3e1f00)

static const struct bt_uuid_128 svc_uuid = BT_UUID_INIT_128(CLIP_UUID(1));
static const struct bt_uuid_128 ctrl_uuid = BT_UUID_INIT_128(CLIP_UUID(2));
static const struct bt_uuid_128 status_uuid = BT_UUID_INIT_128(CLIP_UUID(3));
static const struct bt_uuid_128 inbox_uuid = BT_UUID_INIT_128(CLIP_UUID(4));

/* Inbox notifications in flight at once. */
#define INBOX_IN_FLIGHT 4
static K_SEM_DEFINE(inbox_slots, INBOX_IN_FLIGHT, INBOX_IN_FLIGHT);
static bool inbox_enabled;

static uint8_t rx_buf[TYPER_MAX_TEXT];
static size_t rx_len;
static size_t rx_expected;
static bool rx_active;

static struct bt_conn *cur_conn;
static atomic_t pairing_open;
static bool notify_enabled;

static void pairing_close_fn(struct k_work *w);
static void kick_fn(struct k_work *w);
static void adv_fn(struct k_work *w);
static K_WORK_DELAYABLE_DEFINE(pairing_close_work, pairing_close_fn);
static K_WORK_DELAYABLE_DEFINE(kick_work, kick_fn);
static K_WORK_DEFINE(adv_work, adv_fn);
static void power_fn(struct k_work *w);
static K_WORK_DEFINE(power_work, power_fn);

/* Bluetooth only runs while a PC powers the USB port: without one there is
 * nothing to type on and no drive, so on battery the radio stays off. */
static atomic_t usb_power = ATOMIC_INIT(1);
static atomic_t bt_ready;

static const struct bt_data ad[] = {
	BT_DATA_BYTES(BT_DATA_FLAGS, (BT_LE_AD_GENERAL | BT_LE_AD_NO_BREDR)),
	BT_DATA_BYTES(BT_DATA_UUID128_ALL, CLIP_UUID(1)),
};

static const struct bt_data sd[] = {
	BT_DATA(BT_DATA_NAME_COMPLETE, CONFIG_BT_DEVICE_NAME, sizeof(CONFIG_BT_DEVICE_NAME) - 1),
};

static void idle_led(void)
{
	if (!atomic_get(&usb_power)) {
		status_led_set(STATUS_LED_OFF);
	} else if (cur_conn) {
		status_led_set(STATUS_LED_CONNECTED);
	} else if (atomic_get(&pairing_open)) {
		status_led_set(STATUS_LED_PAIRING);
	} else {
		status_led_set(STATUS_LED_IDLE);
	}
}

/* ---- GATT ---------------------------------------------------------------- */

static ssize_t status_read(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			   uint16_t len, uint16_t offset);
static ssize_t ctrl_write(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			  const void *buf, uint16_t len, uint16_t offset, uint8_t flags);

static void ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	notify_enabled = (value == BT_GATT_CCC_NOTIFY);
}

static bool link_encrypted(void)
{
	return cur_conn && bt_conn_get_security(cur_conn) >= BT_SECURITY_L2;
}

static void inbox_ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	inbox_enabled = (value == BT_GATT_CCC_NOTIFY);
	if (inbox_enabled && link_encrypted()) {
		outbox_phone_ready();
	}
}

BT_GATT_SERVICE_DEFINE(clip_svc,
	BT_GATT_PRIMARY_SERVICE(&svc_uuid),
	BT_GATT_CHARACTERISTIC(&ctrl_uuid.uuid, BT_GATT_CHRC_WRITE,
			       BT_GATT_PERM_WRITE_ENCRYPT, NULL, ctrl_write, NULL),
	BT_GATT_CHARACTERISTIC(&status_uuid.uuid, BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
			       BT_GATT_PERM_READ_ENCRYPT, status_read, NULL, NULL),
	BT_GATT_CCC(ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE_ENCRYPT),
	BT_GATT_CHARACTERISTIC(&inbox_uuid.uuid, BT_GATT_CHRC_NOTIFY, BT_GATT_PERM_NONE,
			       NULL, NULL, NULL),
	BT_GATT_CCC(inbox_ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE_ENCRYPT),
);

/* attrs: 0 service, 1 ctrl decl, 2 ctrl value, 3 status decl, 4 status value,
 * 5 status CCC, 6 inbox decl, 7 inbox value, 8 inbox CCC */
#define STATUS_ATTR (&clip_svc.attrs[4])
#define INBOX_ATTR (&clip_svc.attrs[7])

bool ble_clip_inbox_ready(void)
{
	return inbox_enabled && link_encrypted();
}

size_t ble_clip_inbox_mtu(void)
{
	struct bt_conn *c = cur_conn;

	if (!c) {
		return 20;
	}
	return MIN((size_t)bt_gatt_get_mtu(c) - 3, BLE_CLIP_INBOX_MAX);
}

static void inbox_sent(struct bt_conn *conn, void *user_data)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(user_data);
	k_sem_give(&inbox_slots);
}

int ble_clip_inbox_send(const uint8_t *data, size_t len)
{
	for (int tries = 0; tries < 50; tries++) {
		if (!ble_clip_inbox_ready()) {
			return -ENOTCONN;
		}
		if (k_sem_take(&inbox_slots, K_SECONDS(5)) != 0) {
			return -ETIMEDOUT;
		}
		struct bt_conn *c = cur_conn ? bt_conn_ref(cur_conn) : NULL;

		if (!c) {
			k_sem_give(&inbox_slots);
			return -ENOTCONN;
		}
		struct bt_gatt_notify_params p = {
			.attr = INBOX_ATTR,
			.data = data,
			.len = len,
			.func = inbox_sent,
		};
		int err = bt_gatt_notify_cb(c, &p);

		bt_conn_unref(c);
		if (err == 0) {
			return 0;
		}
		k_sem_give(&inbox_slots);
		if (err != -ENOMEM && err != -ENOBUFS) {
			return err;
		}
		k_sleep(K_MSEC(20));
	}
	return -ETIMEDOUT;
}

static void encode_status(const struct typer_status *st, uint8_t out[8])
{
	out[0] = st->state;
	out[1] = st->error;
	sys_put_le16(st->typed, &out[2]);
	sys_put_le16(st->skipped, &out[4]);
	sys_put_le16(st->first_skipped, &out[6]);
}

static ssize_t status_read(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			   uint16_t len, uint16_t offset)
{
	struct typer_status st;
	uint8_t raw[8];

	typer_get_status(&st);
	encode_status(&st, raw);
	return bt_gatt_attr_read(conn, attr, buf, len, offset, raw, sizeof(raw));
}

static void on_typer_status(const struct typer_status *st)
{
	uint8_t raw[8];

	if (!cur_conn || !notify_enabled) {
		return;
	}
	encode_status(st, raw);
	(void)bt_gatt_notify(cur_conn, STATUS_ATTR, raw, sizeof(raw));
}

static ssize_t ctrl_write(struct bt_conn *conn, const struct bt_gatt_attr *attr,
			  const void *buf, uint16_t len, uint16_t offset, uint8_t flags)
{
	const uint8_t *p = buf;

	ARG_UNUSED(conn);
	ARG_UNUSED(attr);
	ARG_UNUSED(flags);

	if (offset != 0) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_OFFSET);
	}
	if (len < 1) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
	}

	switch (p[0]) {
	case OP_BEGIN:
		if (len != 3) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		rx_expected = sys_get_le16(&p[1]);
		if (rx_expected > sizeof(rx_buf)) {
			rx_active = false;
			return BT_GATT_ERR(ATT_ERR_TOO_LONG);
		}
		rx_len = 0;
		rx_active = true;
		break;

	case OP_DATA:
		if (!rx_active) {
			return BT_GATT_ERR(ATT_ERR_BAD_SEQ);
		}
		if (rx_len + (len - 1) > rx_expected) {
			rx_active = false;
			return BT_GATT_ERR(ATT_ERR_TOO_LONG);
		}
		memcpy(&rx_buf[rx_len], &p[1], len - 1);
		rx_len += len - 1;
		break;

	case OP_COMMIT: {
		if (!rx_active || rx_len != rx_expected) {
			rx_active = false;
			return BT_GATT_ERR(ATT_ERR_BAD_SEQ);
		}
		rx_active = false;
		int err = typer_start(rx_buf, rx_len);

		if (err == -EBUSY) {
			return BT_GATT_ERR(ATT_ERR_BUSY);
		} else if (err == -ENODEV) {
			return BT_GATT_ERR(ATT_ERR_NO_USB);
		} else if (err) {
			return BT_GATT_ERR(ATT_ERR_TOO_LONG);
		}
		break;
	}

	case OP_ABORT:
		rx_active = false;
		typer_abort();
		break;

	case OP_DELAY:
		if (len != 2) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		typer_set_delay_ms(p[1]);
		break;

	case OP_ACK:
		if (len != 3) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		outbox_ack(sys_get_le16(&p[1]));
		break;

	case OP_GRAB: {
		if (len != 2) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		int err = macro_grab(p[1]);

		if (err == -EBUSY) {
			return BT_GATT_ERR(ATT_ERR_BUSY);
		} else if (err) {
			return BT_GATT_ERR(ATT_ERR_NO_USB);
		}
		break;
	}

	case OP_NFCKEY:
		if (len != 1 + NFC_TAP_KEY_LEN) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		if (nfc_tap_set_key(&p[1]) != 0) {
			return BT_GATT_ERR(BT_ATT_ERR_UNLIKELY);
		}
		break;

	case OP_RESTART:
		/* Only a bonded device gets here: the characteristic needs encryption. */
		if (len != 2 || p[1] > 1) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		system_restart_later(p[1] == 1);
		break;

	case OP_LFREAD:
	case OP_LFSEND: {
		int err = p[0] == OP_LFREAD ? lf_card_read() : lf_card_send(&p[1], len - 1);

		if (err == -EBUSY) {
			return BT_GATT_ERR(ATT_ERR_BUSY);
		} else if (err == -ENOTSUP) {
			return BT_GATT_ERR(BT_ATT_ERR_NOT_SUPPORTED);
		} else if (err) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		break;
	}

	default:
		return BT_GATT_ERR(BT_ATT_ERR_NOT_SUPPORTED);
	}
	return len;
}

/* ---- Advertising and connections ------------------------------------------ */

static void adv_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	if (!atomic_get(&bt_ready) || !atomic_get(&usb_power)) {
		return;
	}
	int err = bt_le_adv_start(BT_LE_ADV_CONN_FAST_2, ad, ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));

	if (err && err != -EALREADY) {
		LOG_ERR("advertising failed: %d", err);
	}
}

static void power_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	if (!atomic_get(&bt_ready)) {
		return;
	}
	if (atomic_get(&usb_power)) {
		adv_fn(NULL);
	} else {
		bt_le_adv_stop();
		if (cur_conn) {
			bt_conn_disconnect(cur_conn, BT_HCI_ERR_REMOTE_POWER_OFF);
		}
	}
	idle_led();
}

void ble_clip_set_usb_power(bool present)
{
	LOG_INF("USB power %s", present ? "on" : "off");
	atomic_set(&usb_power, present ? 1 : 0);
	k_work_submit(&power_work);
}

static void kick_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	/* Only a bonded phone (encrypted link) may stay connected, except while
	 * the pairing window is open. */
	if (cur_conn && bt_conn_get_security(cur_conn) < BT_SECURITY_L2 &&
	    !atomic_get(&pairing_open)) {
		LOG_INF("dropping unencrypted connection");
		bt_conn_disconnect(cur_conn, BT_HCI_ERR_AUTH_FAIL);
	}
}

static void connected(struct bt_conn *conn, uint8_t err)
{
	if (err) {
		return;
	}
	if (cur_conn) {
		bt_conn_disconnect(conn, BT_HCI_ERR_CONN_LIMIT_EXCEEDED);
		return;
	}
	if (!atomic_get(&usb_power)) {
		/* Unplugged while this connection was being made. */
		bt_conn_disconnect(conn, BT_HCI_ERR_REMOTE_POWER_OFF);
		return;
	}
	cur_conn = bt_conn_ref(conn);
	notify_enabled = false;
	inbox_enabled = false;
	rx_active = false;
	k_work_reschedule(&kick_work, K_SECONDS(UNENCRYPTED_KICK_SEC));
	idle_led();
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
	LOG_INF("disconnected (0x%02x)", reason);
	if (conn == cur_conn) {
		bt_conn_unref(cur_conn);
		cur_conn = NULL;
		rx_active = false;
		inbox_enabled = false;
		k_work_cancel_delayable(&kick_work);
	}
	idle_led();
}

static void recycled(void)
{
	k_work_submit(&adv_work);
}

static void security_changed(struct bt_conn *conn, bt_security_t level, enum bt_security_err err)
{
	ARG_UNUSED(conn);
	LOG_INF("security level %d (err %d)", level, err);
	if (!err && level >= BT_SECURITY_L2 && inbox_enabled) {
		outbox_phone_ready();
	}
}

BT_CONN_CB_DEFINE(conn_cbs) = {
	.connected = connected,
	.disconnected = disconnected,
	.recycled = recycled,
	.security_changed = security_changed,
};

/* ---- Pairing ------------------------------------------------------------------ */

static enum bt_security_err pairing_accept(struct bt_conn *conn,
					   const struct bt_conn_pairing_feat *const feat)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(feat);
	if (atomic_get(&pairing_open)) {
		return BT_SECURITY_ERR_SUCCESS;
	}
	LOG_WRN("pairing refused: window closed");
	return BT_SECURITY_ERR_PAIR_NOT_ALLOWED;
}

static void auth_cancel(struct bt_conn *conn)
{
	ARG_UNUSED(conn);
}

static struct bt_conn_auth_cb auth_cb = {
	.pairing_accept = pairing_accept,
	.cancel = auth_cancel,
};

struct keep_only {
	const bt_addr_le_t *keep;
};

static void drop_other_bond(const struct bt_bond_info *info, void *user_data)
{
	struct keep_only *k = user_data;

	if (!bt_addr_le_eq(&info->addr, k->keep)) {
		bt_unpair(BT_ID_DEFAULT, &info->addr);
	}
}

static void pairing_complete(struct bt_conn *conn, bool bonded)
{
	LOG_INF("paired (bonded=%d)", bonded);
	if (!bonded) {
		return;
	}
	struct keep_only k = { .keep = bt_conn_get_dst(conn) };

	bt_foreach_bond(BT_ID_DEFAULT, drop_other_bond, &k);
	atomic_set(&pairing_open, 0);
	k_work_cancel_delayable(&pairing_close_work);
	idle_led();
}

static void pairing_failed(struct bt_conn *conn, enum bt_security_err reason)
{
	ARG_UNUSED(conn);
	LOG_WRN("pairing failed: %d", reason);
}

static struct bt_conn_auth_info_cb auth_info_cb = {
	.pairing_complete = pairing_complete,
	.pairing_failed = pairing_failed,
};

static void pairing_close_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	atomic_set(&pairing_open, 0);
	LOG_INF("pairing window closed");
	idle_led();
	/* An unbonded phone connected during the window must go now. */
	k_work_reschedule(&kick_work, K_NO_WAIT);
}

void ble_clip_open_pairing_window(void)
{
	atomic_set(&pairing_open, 1);
	k_work_reschedule(&pairing_close_work, K_SECONDS(PAIRING_WINDOW_SEC));
	LOG_INF("pairing window open for %d s", PAIRING_WINDOW_SEC);
	idle_led();
}

static void count_bond(const struct bt_bond_info *info, void *user_data)
{
	ARG_UNUSED(info);
	(*(int *)user_data)++;
}

int ble_clip_init(void)
{
	int err;
	int bonds = 0;

	typer_init(on_typer_status);

	err = bt_conn_auth_cb_register(&auth_cb);
	if (err) {
		return err;
	}
	err = bt_conn_auth_info_cb_register(&auth_info_cb);
	if (err) {
		return err;
	}
	/* Before bt_enable(): it loads the bonds from this partition. */
	system_storage_check();
	err = bt_enable(NULL);
	if (err) {
		return err;
	}
	settings_load();

	bt_foreach_bond(BT_ID_DEFAULT, count_bond, &bonds);
	if (bonds == 0) {
		/* First use: stay open until a phone bonds. */
		atomic_set(&pairing_open, 1);
		LOG_INF("no bonded phone: pairing open");
	}
	/* VBUS events may have come before Bluetooth was up: read it now. */
	atomic_set(&usb_power, nrf_power_usbregstatus_vbusdet_get(NRF_POWER) ? 1 : 0);
	atomic_set(&bt_ready, 1);
	idle_led();
	k_work_submit(&adv_work);
	return 0;
}
