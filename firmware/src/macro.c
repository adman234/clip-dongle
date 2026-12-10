#include "macro.h"

#include <errno.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>

#include "outbox.h"
#include "typer.h"
#include "usb_kbd.h"

LOG_MODULE_REGISTER(macro, LOG_LEVEL_INF);

#define MOD_LCTRL 0x01
#define MOD_LGUI 0x08
#define KEY_C 0x06
#define KEY_R 0x15
#define KEY_ENTER 0x28
#define KEY_DELETE 0x4C

/* Under the Run dialog's 259-character limit. Single quotes only: the Run
 * dialog and powershell.exe both handle double quotes. */
#define CMD_START "powershell -w h -nop -c \"$d=([IO.DriveInfo]::GetDrives()|?{$_.IsReady " \
	"-and $_.VolumeLabel -eq 'CLIPDONGLE'}).Name;if($d){$f=Get-Clipboard -F FileDropList;" \
	"if($f){copy $f $d}else{Get-Clipboard -Raw|sc ($d+'clip.txt') -NoN -En utf8}}"
#define CMD_CLEAR ";Set-Clipboard ' '"
#define CMD_END "\""

BUILD_ASSERT(sizeof(CMD_START CMD_CLEAR CMD_END) - 1 < 259, "Run dialog command too long");

/* A file normally lands within a second or two of Enter. */
#define FILE_TIMEOUT_MS 8000

static K_SEM_DEFINE(go, 0, 1);
static atomic_t busy;
static uint8_t grab_flags;

static int tap(uint8_t mods, uint8_t key)
{
	int err = usb_kbd_send(mods, key);

	return err ? err : usb_kbd_send(0, 0);
}

static bool typer_busy(void)
{
	struct typer_status st;

	typer_get_status(&st);
	return st.state == TYPER_TYPING || st.state == TYPER_RECEIVING;
}

static int run(uint8_t flags)
{
	static char cmd[sizeof(CMD_START CMD_CLEAR CMD_END)];
	int err;

	if (flags & MACRO_GRAB_COPY_FIRST) {
		err = tap(MOD_LCTRL, KEY_C);
		if (err) {
			return err;
		}
		k_sleep(K_MSEC(300));
	}

	err = tap(MOD_LGUI, KEY_R);
	if (err) {
		return err;
	}
	k_sleep(K_MSEC(800));

	strcpy(cmd, CMD_START);
	if (flags & MACRO_GRAB_CLEAR_AFTER) {
		strcat(cmd, CMD_CLEAR);
	}
	strcat(cmd, CMD_END);

	err = typer_start((const uint8_t *)cmd, strlen(cmd));
	if (err) {
		return err;
	}
	k_sleep(K_MSEC(50));
	for (int i = 0; i < 400 && typer_busy(); i++) {
		k_sleep(K_MSEC(50));
	}
	/* Delete removes any autocomplete suggestion the Run dialog added. */
	err = tap(0, KEY_DELETE);
	return err ? err : tap(0, KEY_ENTER);
}

static void macro_thread(void *a, void *b, void *c)
{
	ARG_UNUSED(a);
	ARG_UNUSED(b);
	ARG_UNUSED(c);

	for (;;) {
		k_sem_take(&go, K_FOREVER);
		int err = run(grab_flags);

		if (err) {
			LOG_WRN("grab macro failed: %d", err);
		}
		outbox_expect_file(err ? 0 : FILE_TIMEOUT_MS);
		atomic_set(&busy, 0);
	}
}

K_THREAD_DEFINE(macro_tid, 1024, macro_thread, NULL, NULL, NULL, 6, 0, 0);

int macro_grab(uint8_t flags)
{
	if (!usb_kbd_ready()) {
		return -ENODEV;
	}
	if (typer_busy() || !atomic_cas(&busy, 0, 1)) {
		return -EBUSY;
	}
	grab_flags = flags;
	k_sem_give(&go);
	return 0;
}
