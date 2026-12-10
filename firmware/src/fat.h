/* A tiny FAT12 volume in RAM: formatted empty at start, read after the PC writes.
 *
 * Layout (512-byte sectors, 1 sector per cluster):
 *   0      boot sector (label CLIPDONGLE)
 *   1      FAT 1
 *   2      FAT 2
 *   3-6    root directory (64 entries)
 *   7-     data, cluster 2 onwards
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define FAT_SECTOR_SIZE 512
#define FAT_MAX_NAME 64

struct fat_file {
	char name[FAT_MAX_NAME];   /* long name (UTF-8) if present, else 8.3 */
	uint32_t size;
	uint16_t first_cluster;
	uint8_t dir_index;         /* entry number in the root directory */
};

/* Format the volume (at most 4084 clusters: FAT12; FAT is 1 sector, so at
 * most 340 clusters). */
void fat_format(uint8_t *disk, uint32_t sectors, uint32_t serial);

/* Files in the root directory whose data is all there: skips folders,
 * hidden/system files, dot files, Office lock files (~$) and .tmp files.
 * Returns how many were written to out (up to max). */
int fat_list(const uint8_t *disk, uint32_t sectors, struct fat_file *out, int max);

/* Call cb for each run of the file's bytes, in order. Stops at the first
 * non-zero return from cb and returns it; -EIO if the chain is broken. */
typedef int (*fat_chunk_cb)(const uint8_t *data, size_t len, void *user);
int fat_walk(const uint8_t *disk, uint32_t sectors, const struct fat_file *f,
	     fat_chunk_cb cb, void *user);
