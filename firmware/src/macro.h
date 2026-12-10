/* "Get PC clipboard": the dongle uses its keyboard to save the PC's clipboard
 * onto its own drive, from where it goes to the phone.
 *
 * Keys: [Ctrl+C], Win+R, then a one-line PowerShell command and Enter. The
 * command finds the drive labelled CLIPDONGLE and writes either the copied
 * files (Explorer) or the clipboard text as clip.txt.
 *
 * Needs a US keyboard layout on the PC and a Run dialog that isn't blocked.
 * If nothing arrives, the phone gets OUTBOX_EV_GRAB_NO_FILE.
 */
#pragma once

#include <stdint.h>

#define MACRO_GRAB_COPY_FIRST 0x01   /* press Ctrl+C first (copy the selection) */
#define MACRO_GRAB_CLEAR_AFTER 0x02  /* replace the PC clipboard with a space after */

/* Start the macro. Returns 0, -EBUSY (typing) or -ENODEV (no USB host). */
int macro_grab(uint8_t flags);
