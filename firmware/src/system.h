#pragma once

#include <stdbool.h>

/* Restart now; with bootloader=true, into the board's update (DFU) mode. */
void system_restart(bool bootloader);

/* Same, half a second from now, so a Bluetooth reply can go out first. */
void system_restart_later(bool bootloader);

/* Make the settings partition usable before Bluetooth loads its bonds from it.
 * The Chameleon Ultra's stock firmware keeps its own records (Nordic FDS) in
 * the flash pages under the bootloader, which is where our partition is.
 * Zephyr's NVS can't store anything on top of those, so pairings were lost at
 * every restart. Erase the partition once when FDS data is found. */
int system_storage_check(void);
