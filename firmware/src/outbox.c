#include "outbox.h"

#include <errno.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/crc.h>

#include "ble_clip.h"
#include "fat.h"
#include "nfc_tap.h"
#include "ramdisk.h"

LOG_MODULE_REGISTER(outbox, LOG_LEVEL_INF);

#define MAX_FILES 16
#define ACK_TIMEOUT K_SECONDS(15)

#define FR_START 0x10
#define FR_DATA 0x11
#define FR_END 0x12
#define FR_EVENT 0x20

struct tracked {
	uint16_t first_cluster;
	uint32_t size;
	uint8_t dir_index;
	bool delivered;
};

static struct fat_file files[MAX_FILES];
static struct tracked done[MAX_FILES];
static int done_count;

static K_SEM_DEFINE(kick, 0, 1);
static K_SEM_DEFINE(ack_sem, 0, 1);
static atomic_t acked_id;
static atomic_t nfc_was_read;
static atomic_t usb_gone;
static int64_t grab_deadline;   /* 0 = not waiting for a grabbed file */
static struct tracked nfc_offered;
static bool nfc_has_offer;

static uint8_t nfc_copy[NFC_TAP_MAX_DATA];
static uint16_t next_id = 1;

static bool same_file(const struct fat_file *f, const struct tracked *t)
{
	return f->dir_index == t->dir_index && f->first_cluster == t->first_cluster &&
	       f->size == t->size;
}

static struct tracked *find_done(const struct fat_file *f)
{
	for (int i = 0; i < done_count; i++) {
		if (same_file(f, &done[i])) {
			return &done[i];
		}
	}
	return NULL;
}

static void mark_done(const struct fat_file *f)
{
	if (find_done(f) || done_count >= MAX_FILES) {
		return;
	}
	done[done_count++] = (struct tracked){
		.first_cluster = f->first_cluster,
		.size = f->size,
		.dir_index = f->dir_index,
		.delivered = true,
	};
}

/* ---- Bluetooth transfer ---------------------------------------------------- */

struct sender {
	uint8_t frame[BLE_CLIP_INBOX_MAX];
	size_t used;
	size_t cap;
	uint16_t id;
	uint32_t crc;
};

static int flush(struct sender *s)
{
	if (s->used <= 3) {
		return 0;
	}
	int err = ble_clip_inbox_send(s->frame, s->used);

	s->used = 3;
	return err;
}

static int add_bytes(const uint8_t *data, size_t len, void *user)
{
	struct sender *s = user;

	s->crc = crc32_ieee_update(s->crc, data, len);
	while (len > 0) {
		size_t n = MIN(len, s->cap - s->used);

		memcpy(&s->frame[s->used], data, n);
		s->used += n;
		data += n;
		len -= n;
		if (s->used == s->cap) {
			int err = flush(s);

			if (err) {
				return err;
			}
		}
	}
	return 0;
}

static int send_file(const struct fat_file *f)
{
	static struct sender s;
	size_t name_len = strlen(f->name);
	int err;

	s.cap = MIN(ble_clip_inbox_mtu(), sizeof(s.frame));
	s.id = next_id++;
	s.crc = 0;

	s.frame[0] = FR_START;
	sys_put_le16(s.id, &s.frame[1]);
	sys_put_le32(f->size, &s.frame[3]);
	name_len = MIN(name_len, s.cap - 8);
	s.frame[7] = name_len;
	memcpy(&s.frame[8], f->name, name_len);
	err = ble_clip_inbox_send(s.frame, 8 + name_len);
	if (err) {
		return err;
	}

	s.frame[0] = FR_DATA;
	sys_put_le16(s.id, &s.frame[1]);
	s.used = 3;
	err = fat_walk(ramdisk_data(), RAMDISK_SECTORS, f, add_bytes, &s);
	err = err ? err : flush(&s);
	if (err) {
		return err;
	}

	uint8_t end[7] = {FR_END};

	sys_put_le16(s.id, &end[1]);
	sys_put_le32(s.crc, &end[3]);
	k_sem_reset(&ack_sem);
	err = ble_clip_inbox_send(end, sizeof(end));
	if (err) {
		return err;
	}

	/* Wait for the phone to confirm this file. */
	int64_t until = k_uptime_get() + 15000;

	while (k_uptime_get() < until) {
		if (k_sem_take(&ack_sem, ACK_TIMEOUT) != 0) {
			break;
		}
		if ((uint16_t)atomic_get(&acked_id) == s.id) {
			LOG_INF("phone has %s (%u bytes)", f->name, f->size);
			return 0;
		}
	}
	return -ETIMEDOUT;
}

void outbox_event(uint8_t code)
{
	uint8_t frame[2] = {FR_EVENT, code};

	if (ble_clip_inbox_ready()) {
		(void)ble_clip_inbox_send(frame, sizeof(frame));
	}
}

/* ---- NFC copy ---------------------------------------------------------------- */

struct copier {
	size_t used;
};

static int copy_bytes(const uint8_t *data, size_t len, void *user)
{
	struct copier *c = user;

	memcpy(&nfc_copy[c->used], data, len);
	c->used += len;
	return 0;
}

static void offer_on_nfc(const struct fat_file *f)
{
	struct copier c = {0};
	struct tracked t = {f->first_cluster, f->size, f->dir_index, false};

	if (nfc_has_offer && same_file(f, &nfc_offered)) {
		return;
	}
	if (f->size > sizeof(nfc_copy) - strlen(f->name) - 1 || !nfc_tap_ready()) {
		return;
	}
	if (fat_walk(ramdisk_data(), RAMDISK_SECTORS, f, copy_bytes, &c) == 0) {
		nfc_tap_offer(f->name, nfc_copy, c.used);
		nfc_offered = t;
		nfc_has_offer = true;
	}
}

/* ---- Main loop ----------------------------------------------------------------- */

static void forget_all(void)
{
	done_count = 0;
	nfc_has_offer = false;
	nfc_tap_offer(NULL, NULL, 0);
}

static void outbox_thread(void *a, void *b, void *c)
{
	ARG_UNUSED(a);
	ARG_UNUSED(b);
	ARG_UNUSED(c);

	for (;;) {
		k_timeout_t wait = K_FOREVER;

		if (grab_deadline) {
			int64_t left = grab_deadline - k_uptime_get();

			wait = left > 0 ? K_MSEC(left) : K_NO_WAIT;
		}
		(void)k_sem_take(&kick, wait);

		if (atomic_cas(&usb_gone, 1, 0)) {
			ramdisk_wipe_now();
			forget_all();
			grab_deadline = 0;
			continue;
		}

		int n = fat_list(ramdisk_data(), RAMDISK_SECTORS, files, MAX_FILES);
		int pending = 0;

		if (grab_deadline) {
			if (n > 0) {
				grab_deadline = 0;
			} else if (k_uptime_get() >= grab_deadline) {
				grab_deadline = 0;
				outbox_event(OUTBOX_EV_GRAB_NO_FILE);
			}
		}

		if (atomic_cas(&nfc_was_read, 1, 0) && nfc_has_offer) {
			for (int i = 0; i < n; i++) {
				if (same_file(&files[i], &nfc_offered)) {
					mark_done(&files[i]);
				}
			}
		}

		for (int i = 0; i < n; i++) {
			if (!find_done(&files[i])) {
				pending++;
			}
		}
		if (n > 0 && pending > 0) {
			/* Newest file last in the directory. */
			offer_on_nfc(&files[n - 1]);
		}

		if (pending > 0 && ble_clip_inbox_ready()) {
			for (int i = 0; i < n; i++) {
				if (find_done(&files[i])) {
					continue;
				}
				int err = send_file(&files[i]);

				if (err) {
					LOG_WRN("sending %s failed: %d", files[i].name, err);
					break;
				}
				mark_done(&files[i]);
				pending--;
			}
		}

		if (n > 0 && pending == 0) {
			/* Everything is on the phone: give the PC an empty drive. */
			ramdisk_wipe();
			forget_all();
			outbox_event(OUTBOX_EV_DRIVE_WIPED);
		}
	}
}

K_THREAD_DEFINE(outbox_tid, 2048, outbox_thread, NULL, NULL, NULL, 7, 0, 0);

static void drive_changed(void)
{
	k_sem_give(&kick);
}

void outbox_init(void)
{
	ramdisk_set_change_cb(drive_changed);
}

void outbox_phone_ready(void)
{
	k_sem_give(&kick);
}

void outbox_ack(uint16_t id)
{
	atomic_set(&acked_id, id);
	k_sem_give(&ack_sem);
}

void outbox_nfc_read(void)
{
	atomic_set(&nfc_was_read, 1);
	k_sem_give(&kick);
}

void outbox_usb_gone(void)
{
	atomic_set(&usb_gone, 1);
	k_sem_give(&kick);
}

void outbox_expect_file(int timeout_ms)
{
	grab_deadline = k_uptime_get() + timeout_ms;
	k_sem_give(&kick);
}
