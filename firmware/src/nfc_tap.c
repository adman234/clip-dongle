#include "nfc_tap.h"

#include <errno.h>
#include <string.h>

#include <nfc_t4t_lib.h>
#include <psa/crypto.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/settings/settings.h>
#include <zephyr/sys/byteorder.h>

#include "outbox.h"
#include "typer.h"

LOG_MODULE_REGISTER(nfc_tap, LOG_LEVEL_INF);

#define NDEF_BUF_SIZE 4096
#define CHALLENGE_LEN 16
#define NONCE_LEN 12
#define TAG_LEN 16
#define AAD_LEN (3 + 1 + CHALLENGE_LEN)

#define DIR_TO_PHONE 0x01
#define DIR_TO_DONGLE 0x02

#define TNF_MIME 0x02
#define TNF_EXTERNAL 0x04
#define HDR_MB 0x80
#define HDR_ME 0x40
#define HDR_SR 0x10
#define HDR_IL 0x08

static const char mime_type[] = "application/vnd.clipdongle";
static const char aar_type[] = "android.com:pkg";
static const char aar_pkg[] = "com.adman234.clipdongle";

/* NLEN (2 bytes, big endian) + NDEF message, served by the T4T library. */
static uint8_t ndef_buf[NDEF_BUF_SIZE];
/* What the phone wrote, copied out of ndef_buf. */
static uint8_t rx_copy[NDEF_BUF_SIZE];
static size_t rx_copy_len;
static uint8_t plain[NDEF_BUF_SIZE];

static uint8_t offer_pt[1 + NFC_TAP_MAX_DATA];
static size_t offer_len;        /* 0 = nothing offered */

static uint8_t challenge[CHALLENGE_LEN];
static uint8_t key_raw[NFC_TAP_KEY_LEN];
static bool key_loaded;
static psa_key_id_t key_id;
static bool running;

static K_MUTEX_DEFINE(tag_lock);
static atomic_t field_on;
static atomic_t need_rebuild;
static atomic_t offer_read;

/* ---- Key storage ---------------------------------------------------------------- */

static int settings_set(const char *name, size_t len, settings_read_cb read_cb, void *cb_arg)
{
	const char *next;

	if (settings_name_steq(name, "nfckey", &next) && !next) {
		if (len != sizeof(key_raw)) {
			return -EINVAL;
		}
		if (read_cb(cb_arg, key_raw, sizeof(key_raw)) == sizeof(key_raw)) {
			key_loaded = true;
		}
		return 0;
	}
	return -ENOENT;
}

SETTINGS_STATIC_HANDLER_DEFINE(clip_nfc, "clip", NULL, settings_set, NULL, NULL);

static int import_key(void)
{
	psa_key_attributes_t attr = PSA_KEY_ATTRIBUTES_INIT;

	if (key_id) {
		psa_destroy_key(key_id);
		key_id = 0;
	}
	psa_set_key_usage_flags(&attr, PSA_KEY_USAGE_ENCRYPT | PSA_KEY_USAGE_DECRYPT);
	psa_set_key_algorithm(&attr, PSA_ALG_GCM);
	psa_set_key_type(&attr, PSA_KEY_TYPE_AES);
	psa_set_key_bits(&attr, 256);
	psa_status_t st = psa_import_key(&attr, key_raw, sizeof(key_raw), &key_id);

	return st == PSA_SUCCESS ? 0 : -EIO;
}

/* ---- NDEF ------------------------------------------------------------------------- */

/* Write a record header with a 4-byte payload length (not "short record"),
 * then the type. Returns the header size. */
static size_t put_header(uint8_t *out, uint8_t flags, uint8_t tnf, const char *type,
			 size_t payload_len)
{
	size_t tlen = strlen(type);

	out[0] = flags | tnf;
	out[1] = tlen;
	sys_put_be32(payload_len, &out[2]);
	memcpy(&out[6], type, tlen);
	return 6 + tlen;
}

static void make_aad(uint8_t aad[AAD_LEN], uint8_t dir)
{
	memcpy(aad, "CD1", 3);
	aad[3] = dir;
	memcpy(&aad[4], challenge, CHALLENGE_LEN);
}

/* Build the tag contents. Call with tag_lock held. */
static void rebuild(void)
{
	uint8_t *msg = &ndef_buf[2];
	uint8_t *rec = msg;
	size_t hdr_len = 6 + strlen(mime_type);
	uint8_t *payload = rec + hdr_len;
	size_t plen;

	psa_generate_random(challenge, sizeof(challenge));

	if (!key_id) {
		payload[0] = 0x00;
		plen = 1;
	} else {
		payload[0] = 0x01;
		memcpy(&payload[1], challenge, CHALLENGE_LEN);
		payload[1 + CHALLENGE_LEN] = 0;
		plen = 2 + CHALLENGE_LEN;

		if (offer_len > 0) {
			uint8_t aad[AAD_LEN];
			uint8_t *nonce = &payload[plen];
			size_t out_len = 0;

			make_aad(aad, DIR_TO_PHONE);
			psa_generate_random(nonce, NONCE_LEN);
			psa_status_t st = psa_aead_encrypt(
				key_id, PSA_ALG_GCM, nonce, NONCE_LEN, aad, sizeof(aad), offer_pt,
				offer_len, nonce + NONCE_LEN,
				sizeof(ndef_buf) - (nonce + NONCE_LEN - ndef_buf) - 64, &out_len);

			if (st == PSA_SUCCESS) {
				payload[1 + CHALLENGE_LEN] = 1;
				plen += NONCE_LEN + out_len;
			} else {
				LOG_ERR("encrypt failed: %d", st);
			}
		}
	}
	put_header(rec, HDR_MB, TNF_MIME, mime_type, plen);
	rec = payload + plen;

	size_t aar_len = strlen(aar_pkg);

	rec += put_header(rec, HDR_ME, TNF_EXTERNAL, aar_type, aar_len);
	memcpy(rec, aar_pkg, aar_len);
	rec += aar_len;

	sys_put_be16(rec - msg, ndef_buf);
	atomic_set(&offer_read, 0);
}

static void rebuild_now_or_later(void)
{
	if (atomic_get(&field_on)) {
		atomic_set(&need_rebuild, 1);
		return;
	}
	k_mutex_lock(&tag_lock, K_FOREVER);
	rebuild();
	k_mutex_unlock(&tag_lock);
}

/* Find our MIME record in an NDEF message. */
static const uint8_t *find_record(const uint8_t *msg, size_t len, size_t *plen)
{
	size_t i = 0;

	while (i + 3 <= len) {
		uint8_t hdr = msg[i];
		uint8_t tlen = msg[i + 1];
		size_t at = i + 2;
		uint32_t pl;

		if (hdr & HDR_SR) {
			pl = msg[at];
			at += 1;
		} else {
			if (at + 4 > len) {
				return NULL;
			}
			pl = sys_get_be32(&msg[at]);
			at += 4;
		}
		uint8_t idlen = 0;

		if (hdr & HDR_IL) {
			if (at >= len) {
				return NULL;
			}
			idlen = msg[at++];
		}
		if (at + tlen + idlen + pl > len) {
			return NULL;
		}
		const uint8_t *type = &msg[at];
		const uint8_t *payload = type + tlen + idlen;

		if ((hdr & 0x07) == TNF_MIME && tlen == strlen(mime_type) &&
		    memcmp(type, mime_type, tlen) == 0) {
			*plen = pl;
			return payload;
		}
		if (hdr & HDR_ME) {
			return NULL;
		}
		i = at + tlen + idlen + pl;
	}
	return NULL;
}

/* ---- Events ------------------------------------------------------------------------ */

static void rx_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	size_t plen = 0;
	const uint8_t *p = find_record(rx_copy, rx_copy_len, &plen);

	if (!p || plen < 1 + NONCE_LEN + TAG_LEN || p[0] != DIR_TO_DONGLE || !key_id) {
		LOG_WRN("tag written with something else");
		return;
	}

	uint8_t aad[AAD_LEN];
	size_t out_len = 0;

	make_aad(aad, DIR_TO_DONGLE);
	psa_status_t st = psa_aead_decrypt(key_id, PSA_ALG_GCM, &p[1], NONCE_LEN, aad,
					   sizeof(aad), &p[1 + NONCE_LEN],
					   plen - 1 - NONCE_LEN, plain, sizeof(plain), &out_len);

	/* A new challenge either way: this write can't be used again. */
	rebuild_now_or_later();

	if (st != PSA_SUCCESS) {
		LOG_WRN("tag write rejected (wrong key or old challenge)");
		return;
	}
	int err = typer_start(plain, out_len);

	memset(plain, 0, out_len);
	if (err) {
		LOG_WRN("can't type text from NFC: %d", err);
	}
}

static K_WORK_DEFINE(rx_work, rx_fn);

static void field_off_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	if (atomic_cas(&offer_read, 1, 0)) {
		outbox_nfc_read();
	}
	if (atomic_cas(&need_rebuild, 1, 0)) {
		rebuild_now_or_later();
	}
}

static K_WORK_DEFINE(field_off_work, field_off_fn);

static void nfc_cb(void *context, nfc_t4t_event_t event, const uint8_t *data, size_t data_length,
		   uint32_t flags)
{
	ARG_UNUSED(context);
	ARG_UNUSED(data);
	ARG_UNUSED(flags);

	switch (event) {
	case NFC_T4T_EVENT_FIELD_ON:
		atomic_set(&field_on, 1);
		break;
	case NFC_T4T_EVENT_FIELD_OFF:
		atomic_set(&field_on, 0);
		k_work_submit(&field_off_work);
		break;
	case NFC_T4T_EVENT_NDEF_READ:
		if (offer_len > 0) {
			atomic_set(&offer_read, 1);
		}
		break;
	case NFC_T4T_EVENT_NDEF_UPDATED:
		if (data_length > 0 && data_length <= sizeof(rx_copy)) {
			memcpy(rx_copy, &ndef_buf[2], data_length);
			rx_copy_len = data_length;
			k_work_submit(&rx_work);
		}
		break;
	default:
		break;
	}
}

/* ---- API ------------------------------------------------------------------------------ */

int nfc_tap_init(void)
{
	if (psa_crypto_init() != PSA_SUCCESS) {
		return -EIO;
	}
	if (key_loaded && import_key() != 0) {
		LOG_ERR("can't load the NFC key");
	}
	rebuild();

	int err = nfc_t4t_setup(nfc_cb, NULL);

	err = err ? err : nfc_t4t_ndef_rwpayload_set(ndef_buf, sizeof(ndef_buf));
	err = err ? err : nfc_t4t_emulation_start();
	if (err) {
		LOG_ERR("NFC setup failed: %d", err);
		return err;
	}
	running = true;
	return 0;
}

bool nfc_tap_ready(void)
{
	return running && key_id != 0;
}

int nfc_tap_set_key(const uint8_t key[NFC_TAP_KEY_LEN])
{
	int err;

	k_mutex_lock(&tag_lock, K_FOREVER);
	memcpy(key_raw, key, sizeof(key_raw));
	err = import_key();
	k_mutex_unlock(&tag_lock);
	if (err) {
		return err;
	}
	err = settings_save_one("clip/nfckey", key_raw, sizeof(key_raw));
	if (err) {
		LOG_ERR("can't save the NFC key: %d", err);
	}
	LOG_INF("NFC key set");
	rebuild_now_or_later();
	return 0;
}

void nfc_tap_offer(const char *name, const uint8_t *data, size_t len)
{
	k_mutex_lock(&tag_lock, K_FOREVER);
	memset(offer_pt, 0, sizeof(offer_pt));
	offer_len = 0;
	if (name) {
		size_t nlen = MIN(strlen(name), 255);

		if (1 + nlen + len <= sizeof(offer_pt)) {
			offer_pt[0] = nlen;
			memcpy(&offer_pt[1], name, nlen);
			memcpy(&offer_pt[1 + nlen], data, len);
			offer_len = 1 + nlen + len;
		}
	}
	k_mutex_unlock(&tag_lock);
	rebuild_now_or_later();
}
