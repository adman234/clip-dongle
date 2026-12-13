#include "system.h"

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/storage/flash_map.h>
#include <zephyr/sys/reboot.h>
#include <hal/nrf_power.h>

LOG_MODULE_REGISTER(system, LOG_LEVEL_INF);

#if defined(CONFIG_BOARD_CHAMELEON_ULTRA)
/* nRF5 SDK secure bootloader: stay in DFU mode after reset. */
#define DFU_MAGIC 0xB1
#else
/* Adafruit nRF52 bootloader (XIAO): show the UF2 drive after reset. */
#define DFU_MAGIC 0x57
#endif

/* First word of every Nordic FDS page. */
#define FDS_PAGE_MAGIC 0xDEADC0DEu

void system_restart(bool bootloader)
{
	LOG_INF("restarting%s", bootloader ? " into the bootloader" : "");
	if (bootloader) {
		nrf_power_gpregret_set(NRF_POWER, 0, DFU_MAGIC);
	}
	sys_reboot(SYS_REBOOT_WARM);
}

static bool restart_to_bootloader;

static void restart_fn(struct k_work *w)
{
	ARG_UNUSED(w);
	system_restart(restart_to_bootloader);
}

static K_WORK_DELAYABLE_DEFINE(restart_work, restart_fn);

void system_restart_later(bool bootloader)
{
	restart_to_bootloader = bootloader;
	k_work_reschedule(&restart_work, K_MSEC(500));
}

int system_storage_check(void)
{
	const struct flash_area *fa;
	int err = flash_area_open(PARTITION_ID(storage_partition), &fa);

	if (err) {
		LOG_ERR("no storage partition: %d", err);
		return err;
	}
	bool foreign = false;

	for (off_t off = 0; off + 4 <= (off_t)fa->fa_size; off += 4096) {
		uint32_t word;

		if (flash_area_read(fa, off, &word, sizeof(word)) == 0 && word == FDS_PAGE_MAGIC) {
			foreign = true;
			break;
		}
	}
	if (foreign) {
		LOG_WRN("storage holds the stock firmware's records: erasing it");
		err = flash_area_erase(fa, 0, fa->fa_size);
	}
	flash_area_close(fa);
	return err;
}
