/* Host test for src/fat.c. See run_fat_test.sh.
 *   fat_test format IMG   write a freshly formatted volume to IMG
 *   fat_test list IMG     print "name<TAB>size<TAB>crc32" for each complete file
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../src/fat.h"

#define SECTORS 320

static unsigned char disk[SECTORS * FAT_SECTOR_SIZE];

static unsigned long crc_table[256];

static void crc_init(void)
{
	for (unsigned long i = 0; i < 256; i++) {
		unsigned long c = i;

		for (int k = 0; k < 8; k++) {
			c = (c & 1) ? 0xEDB88320UL ^ (c >> 1) : c >> 1;
		}
		crc_table[i] = c;
	}
}

static int crc_chunk(const uint8_t *data, size_t len, void *user)
{
	unsigned long *crc = user;

	for (size_t i = 0; i < len; i++) {
		*crc = crc_table[(*crc ^ data[i]) & 0xFF] ^ (*crc >> 8);
	}
	return 0;
}

int main(int argc, char **argv)
{
	if (argc != 3) {
		fprintf(stderr, "usage: fat_test format|list IMG\n");
		return 2;
	}
	if (strcmp(argv[1], "format") == 0) {
		fat_format(disk, SECTORS, 0x12345678);
		FILE *f = fopen(argv[2], "wb");

		if (!f || fwrite(disk, 1, sizeof(disk), f) != sizeof(disk)) {
			return 1;
		}
		fclose(f);
		return 0;
	}

	FILE *f = fopen(argv[2], "rb");

	if (!f || fread(disk, 1, sizeof(disk), f) != sizeof(disk)) {
		return 1;
	}
	fclose(f);
	crc_init();

	struct fat_file files[16];
	int n = fat_list(disk, SECTORS, files, 16);

	for (int i = 0; i < n; i++) {
		unsigned long crc = 0xFFFFFFFFUL;

		if (fat_walk(disk, SECTORS, &files[i], crc_chunk, &crc) != 0) {
			return 1;
		}
		printf("%s\t%u\t%08lx\n", files[i].name, files[i].size, crc ^ 0xFFFFFFFFUL);
	}
	return 0;
}
