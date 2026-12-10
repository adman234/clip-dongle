/* The CLIPDONGLE USB drive: a FAT12 volume held only in RAM. Nothing on it
 * survives a power cut, and it is wiped after its files reach the phone. */
#pragma once

#include <stddef.h>
#include <stdint.h>

#define RAMDISK_NAME "RAM"
#define RAMDISK_SECTORS 256          /* 128 KB */

/* Format the volume and register the disk (before the USB stack starts). */
int ramdisk_init(void);

/* Called (from the system work queue) once the PC has stopped writing for a
 * moment after changing the drive. */
void ramdisk_set_change_cb(void (*cb)(void));

const uint8_t *ramdisk_data(void);

/* Show the PC an empty drive: report "no medium" for a few seconds so the PC
 * drops its cached copy, format, then report the medium again. Blocks. */
void ramdisk_wipe(void);

/* Format at once, without the eject (when the PC is gone). */
void ramdisk_wipe_now(void);
