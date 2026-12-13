#include "ramdisk.h"

#include <errno.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/random/random.h>
#include <zephyr/storage/disk_access.h>
#include <zephyr/drivers/disk.h>
#include <zephyr/usb/class/usbd_msc.h>

#include "fat.h"

LOG_MODULE_REGISTER(ramdisk, LOG_LEVEL_INF);

/* Expose the disk as the USB mass-storage class's one drive (LUN 0). Without
 * this the class has no LUNs and Windows fails the device (Code 10).
 * T10 fields: vendor up to 8 chars, product up to 16, revision up to 4. */
USBD_DEFINE_MSC_LUN(clip, RAMDISK_NAME, "Clip", "Dongle Drive", "0.1");

/* The PC writes data, FAT and directory in separate commands: act once it
 * has been quiet for this long. */
#define QUIET_MS 1200
/* How long the drive reports "no medium" during a wipe. The PC polls
 * removable drives about once a second. */
#define EJECT_MS 3000

static uint8_t disk[RAMDISK_SECTORS * FAT_SECTOR_SIZE] __aligned(4);
static atomic_t ejected;
static void (*change_cb)(void);

static void quiet_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	if (change_cb) {
		change_cb();
	}
}

static K_WORK_DELAYABLE_DEFINE(quiet_work, quiet_fn);

static int rd_init(struct disk_info *d)
{
	ARG_UNUSED(d);
	return 0;
}

static int rd_status(struct disk_info *d)
{
	ARG_UNUSED(d);
	return atomic_get(&ejected) ? DISK_STATUS_NOMEDIA : DISK_STATUS_OK;
}

static int rd_read(struct disk_info *d, uint8_t *buf, uint32_t start, uint32_t count)
{
	ARG_UNUSED(d);
	if (start + count > RAMDISK_SECTORS) {
		return -EIO;
	}
	memcpy(buf, &disk[start * FAT_SECTOR_SIZE], count * FAT_SECTOR_SIZE);
	return 0;
}

static int rd_write(struct disk_info *d, const uint8_t *buf, uint32_t start, uint32_t count)
{
	ARG_UNUSED(d);
	if (start + count > RAMDISK_SECTORS || atomic_get(&ejected)) {
		return -EIO;
	}
	memcpy(&disk[start * FAT_SECTOR_SIZE], buf, count * FAT_SECTOR_SIZE);
	k_work_reschedule(&quiet_work, K_MSEC(QUIET_MS));
	return 0;
}

static int rd_ioctl(struct disk_info *d, uint8_t cmd, void *buf)
{
	ARG_UNUSED(d);
	switch (cmd) {
	case DISK_IOCTL_GET_SECTOR_COUNT:
		*(uint32_t *)buf = RAMDISK_SECTORS;
		return 0;
	case DISK_IOCTL_GET_SECTOR_SIZE:
		*(uint32_t *)buf = FAT_SECTOR_SIZE;
		return 0;
	case DISK_IOCTL_GET_ERASE_BLOCK_SZ:
		*(uint32_t *)buf = 1;
		return 0;
	case DISK_IOCTL_CTRL_SYNC:
	case DISK_IOCTL_CTRL_INIT:
	case DISK_IOCTL_CTRL_DEINIT:
		return 0;
	default:
		return -EINVAL;
	}
}

static const struct disk_operations rd_ops = {
	.init = rd_init,
	.status = rd_status,
	.read = rd_read,
	.write = rd_write,
	.ioctl = rd_ioctl,
};

static struct disk_info rd_info = {
	.name = RAMDISK_NAME,
	.ops = &rd_ops,
};

void ramdisk_wipe_now(void)
{
	k_work_cancel_delayable(&quiet_work);
	memset(disk, 0, sizeof(disk));
	fat_format(disk, RAMDISK_SECTORS, sys_rand32_get());
}

void ramdisk_wipe(void)
{
	atomic_set(&ejected, 1);
	k_sleep(K_MSEC(EJECT_MS));
	ramdisk_wipe_now();
	atomic_set(&ejected, 0);
	LOG_INF("drive wiped");
}

const uint8_t *ramdisk_data(void)
{
	return disk;
}

void ramdisk_set_change_cb(void (*cb)(void))
{
	change_cb = cb;
}

int ramdisk_init(void)
{
	ramdisk_wipe_now();
	return disk_access_register(&rd_info);
}
