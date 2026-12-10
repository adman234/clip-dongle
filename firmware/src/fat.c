#include "fat.h"

#include <errno.h>
#include <string.h>

#define RESERVED 1
#define NUM_FATS 2
#define FAT_SECTORS 1
#define ROOT_ENTRIES 64
#define ROOT_SECTORS (ROOT_ENTRIES * 32 / FAT_SECTOR_SIZE)
#define ROOT_START (RESERVED + NUM_FATS * FAT_SECTORS)
#define DATA_START (ROOT_START + ROOT_SECTORS)

#define ATTR_RO 0x01
#define ATTR_HIDDEN 0x02
#define ATTR_SYSTEM 0x04
#define ATTR_VOLUME 0x08
#define ATTR_DIR 0x10
#define ATTR_LFN 0x0F

static void put16(uint8_t *p, uint16_t v)
{
	p[0] = v & 0xFF;
	p[1] = v >> 8;
}

static void put32(uint8_t *p, uint32_t v)
{
	put16(p, v & 0xFFFF);
	put16(p + 2, v >> 16);
}

static uint16_t get16(const uint8_t *p)
{
	return p[0] | (p[1] << 8);
}

static uint32_t get32(const uint8_t *p)
{
	return get16(p) | ((uint32_t)get16(p + 2) << 16);
}

static uint32_t clusters(uint32_t sectors)
{
	return sectors - DATA_START;
}

static uint16_t fat_get(const uint8_t *fat, uint16_t n)
{
	uint32_t off = n + n / 2;
	uint16_t v = fat[off] | (fat[off + 1] << 8);

	return (n & 1) ? (v >> 4) : (v & 0xFFF);
}

void fat_format(uint8_t *disk, uint32_t sectors, uint32_t serial)
{
	uint8_t *b = disk;

	memset(disk, 0, DATA_START * FAT_SECTOR_SIZE);

	b[0] = 0xEB;
	b[1] = 0x3C;
	b[2] = 0x90;
	memcpy(&b[3], "MSDOS5.0", 8);
	put16(&b[11], FAT_SECTOR_SIZE);
	b[13] = 1;                          /* sectors per cluster */
	put16(&b[14], RESERVED);
	b[16] = NUM_FATS;
	put16(&b[17], ROOT_ENTRIES);
	put16(&b[19], sectors);
	b[21] = 0xF8;                       /* media: fixed disk */
	put16(&b[22], FAT_SECTORS);
	put16(&b[24], 32);                  /* sectors per track (unused) */
	put16(&b[26], 2);                   /* heads (unused) */
	b[36] = 0x80;
	b[38] = 0x29;                       /* extended boot signature */
	put32(&b[39], serial);
	memcpy(&b[43], "CLIPDONGLE ", 11);
	memcpy(&b[54], "FAT12   ", 8);
	b[510] = 0x55;
	b[511] = 0xAA;

	for (int i = 0; i < NUM_FATS; i++) {
		uint8_t *fat = disk + (RESERVED + i * FAT_SECTORS) * FAT_SECTOR_SIZE;

		fat[0] = 0xF8;
		fat[1] = 0xFF;
		fat[2] = 0xFF;
	}

	uint8_t *root = disk + ROOT_START * FAT_SECTOR_SIZE;

	memcpy(root, "CLIPDONGLE ", 11);
	root[11] = ATTR_VOLUME;
}

/* Put one UTF-16 unit into the name as UTF-8. Returns new length. */
static size_t put_utf8(char *out, size_t len, uint16_t c)
{
	if (c < 0x80) {
		if (len + 1 < FAT_MAX_NAME) {
			out[len++] = (char)c;
		}
	} else if (c < 0x800) {
		if (len + 2 < FAT_MAX_NAME) {
			out[len++] = 0xC0 | (c >> 6);
			out[len++] = 0x80 | (c & 0x3F);
		}
	} else if (len + 3 < FAT_MAX_NAME) {
		/* Surrogate halves come out as-is: good enough for a file name. */
		out[len++] = 0xE0 | (c >> 12);
		out[len++] = 0x80 | ((c >> 6) & 0x3F);
		out[len++] = 0x80 | (c & 0x3F);
	}
	return len;
}

static char lower_if(uint8_t c, bool lower)
{
	return (lower && c >= 'A' && c <= 'Z') ? (char)(c + 'a' - 'A') : (char)c;
}

/* 8.3 name. Byte 12 holds Windows' "all lowercase" flags (0x08 name, 0x10
 * extension), used instead of a long name for names like "pw.txt". */
static void short_name(const uint8_t *e, char *out)
{
	bool lower_base = e[12] & 0x08;
	bool lower_ext = e[12] & 0x10;
	size_t n = 0;

	for (int i = 0; i < 8 && e[i] != ' '; i++) {
		out[n++] = lower_if(e[i], lower_base);
	}
	if (e[8] != ' ') {
		out[n++] = '.';
		for (int i = 8; i < 11 && e[i] != ' '; i++) {
			out[n++] = lower_if(e[i], lower_ext);
		}
	}
	out[n] = '\0';
}

static bool ends_with(const char *s, const char *suffix)
{
	size_t a = strlen(s);
	size_t b = strlen(suffix);

	if (a < b) {
		return false;
	}
	for (size_t i = 0; i < b; i++) {
		char c = s[a - b + i];

		if (c >= 'A' && c <= 'Z') {
			c += 'a' - 'A';
		}
		if (c != suffix[i]) {
			return false;
		}
	}
	return true;
}

/* True if the cluster chain holds the whole file. */
static bool chain_complete(const uint8_t *disk, uint32_t sectors, uint16_t first, uint32_t size)
{
	const uint8_t *fat = disk + RESERVED * FAT_SECTOR_SIZE;
	uint32_t need = (size + FAT_SECTOR_SIZE - 1) / FAT_SECTOR_SIZE;
	uint32_t max = clusters(sectors) + 1;
	uint16_t c = first;

	for (uint32_t i = 0; i < need; i++) {
		if (c < 2 || c > max) {
			return false;
		}
		uint16_t next = fat_get(fat, c);

		if (i + 1 == need) {
			return next >= 0xFF8;
		}
		c = next;
	}
	return false;
}

int fat_list(const uint8_t *disk, uint32_t sectors, struct fat_file *out, int max)
{
	const uint8_t *root = disk + ROOT_START * FAT_SECTOR_SIZE;
	uint16_t lfn[FAT_MAX_NAME];
	bool have_lfn = false;
	int count = 0;

	memset(lfn, 0, sizeof(lfn));

	for (int i = 0; i < ROOT_ENTRIES && count < max; i++) {
		const uint8_t *e = root + i * 32;

		if (e[0] == 0x00) {
			break;
		}
		if (e[0] == 0xE5) {
			have_lfn = false;
			continue;
		}
		if (e[11] == ATTR_LFN) {
			static const uint8_t pos[13] = {1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30};
			int seq = (e[0] & 0x1F) - 1;

			if (e[0] & 0x40) {
				memset(lfn, 0, sizeof(lfn));
			}
			for (int k = 0; k < 13; k++) {
				int at = seq * 13 + k;

				if (at >= 0 && at < FAT_MAX_NAME) {
					lfn[at] = get16(&e[pos[k]]);
				}
			}
			have_lfn = true;
			continue;
		}
		if (e[11] & (ATTR_VOLUME | ATTR_DIR | ATTR_HIDDEN | ATTR_SYSTEM)) {
			have_lfn = false;
			continue;
		}

		struct fat_file *f = &out[count];

		if (have_lfn) {
			size_t n = 0;

			for (int k = 0; k < FAT_MAX_NAME && lfn[k] != 0 && lfn[k] != 0xFFFF; k++) {
				n = put_utf8(f->name, n, lfn[k]);
			}
			f->name[n] = '\0';
		} else {
			short_name(e, f->name);
		}
		have_lfn = false;

		f->size = get32(&e[28]);
		f->first_cluster = get16(&e[26]);
		f->dir_index = i;

		if (f->name[0] == '.' || (f->name[0] == '~' && f->name[1] == '$') ||
		    ends_with(f->name, ".tmp") || f->size == 0 ||
		    !chain_complete(disk, sectors, f->first_cluster, f->size)) {
			continue;
		}
		count++;
	}
	return count;
}

int fat_walk(const uint8_t *disk, uint32_t sectors, const struct fat_file *f,
	     fat_chunk_cb cb, void *user)
{
	const uint8_t *fat = disk + RESERVED * FAT_SECTOR_SIZE;
	uint32_t max = clusters(sectors) + 1;
	uint32_t left = f->size;
	uint16_t c = f->first_cluster;

	while (left > 0) {
		if (c < 2 || c > max) {
			return -EIO;
		}
		size_t n = left < FAT_SECTOR_SIZE ? left : FAT_SECTOR_SIZE;
		int err = cb(disk + (DATA_START + c - 2) * FAT_SECTOR_SIZE, n, user);

		if (err) {
			return err;
		}
		left -= n;
		c = fat_get(fat, c);
	}
	return 0;
}
