/* US keyboard layout: ASCII printable characters, tab and newline. */
#include "keymap.h"

#define S KEYMAP_MOD_LSHIFT

/* Index = ASCII code - 0x20. {mods, usage} */
static const uint8_t us_printable[95][2] = {
	{0, 0x2C}, /* ' ' */  {S, 0x1E}, /* ! */   {S, 0x34}, /* " */   {S, 0x20}, /* # */
	{S, 0x21}, /* $ */    {S, 0x22}, /* % */   {S, 0x24}, /* & */   {0, 0x34}, /* ' */
	{S, 0x26}, /* ( */    {S, 0x27}, /* ) */   {S, 0x25}, /* * */   {S, 0x2E}, /* + */
	{0, 0x36}, /* , */    {0, 0x2D}, /* - */   {0, 0x37}, /* . */   {0, 0x38}, /* / */
	{0, 0x27}, /* 0 */    {0, 0x1E}, /* 1 */   {0, 0x1F}, /* 2 */   {0, 0x20}, /* 3 */
	{0, 0x21}, /* 4 */    {0, 0x22}, /* 5 */   {0, 0x23}, /* 6 */   {0, 0x24}, /* 7 */
	{0, 0x25}, /* 8 */    {0, 0x26}, /* 9 */   {S, 0x33}, /* : */   {0, 0x33}, /* ; */
	{S, 0x36}, /* < */    {0, 0x2E}, /* = */   {S, 0x37}, /* > */   {S, 0x38}, /* ? */
	{S, 0x1F}, /* @ */
	/* A-Z filled in code */
	{S, 0x04}, {S, 0x05}, {S, 0x06}, {S, 0x07}, {S, 0x08}, {S, 0x09}, {S, 0x0A},
	{S, 0x0B}, {S, 0x0C}, {S, 0x0D}, {S, 0x0E}, {S, 0x0F}, {S, 0x10}, {S, 0x11},
	{S, 0x12}, {S, 0x13}, {S, 0x14}, {S, 0x15}, {S, 0x16}, {S, 0x17}, {S, 0x18},
	{S, 0x19}, {S, 0x1A}, {S, 0x1B}, {S, 0x1C}, {S, 0x1D},
	{0, 0x2F}, /* [ */    {0, 0x31}, /* \ */   {0, 0x30}, /* ] */   {S, 0x23}, /* ^ */
	{S, 0x2D}, /* _ */    {0, 0x35}, /* ` */
	/* a-z */
	{0, 0x04}, {0, 0x05}, {0, 0x06}, {0, 0x07}, {0, 0x08}, {0, 0x09}, {0, 0x0A},
	{0, 0x0B}, {0, 0x0C}, {0, 0x0D}, {0, 0x0E}, {0, 0x0F}, {0, 0x10}, {0, 0x11},
	{0, 0x12}, {0, 0x13}, {0, 0x14}, {0, 0x15}, {0, 0x16}, {0, 0x17}, {0, 0x18},
	{0, 0x19}, {0, 0x1A}, {0, 0x1B}, {0, 0x1C}, {0, 0x1D},
	{S, 0x2F}, /* { */    {S, 0x31}, /* | */   {S, 0x30}, /* } */   {S, 0x35}, /* ~ */
};

bool keymap_lookup(uint32_t cp, struct key_stroke *out)
{
	if (cp == '\n') {
		*out = (struct key_stroke){ .mods = 0, .usage = 0x28, .is_letter = false };
		return true;
	}
	if (cp == '\t') {
		*out = (struct key_stroke){ .mods = 0, .usage = 0x2B, .is_letter = false };
		return true;
	}
	if (cp < 0x20 || cp > 0x7E) {
		return false;
	}
	const uint8_t *k = us_printable[cp - 0x20];

	out->mods = k[0];
	out->usage = k[1];
	out->is_letter = (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z');
	return true;
}
