#!/usr/bin/env bash
# Checks src/fat.c against real FAT tools: the formatted volume must pass
# fsck.fat, and files written by mtools (long names, several clusters, a
# folder, a hidden file) must be listed with the right size and CRC.
# Needs gcc, mtools and dosfstools.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

gcc -std=c11 -Wall -Wextra -Werror -o "$work/fat_test" "$here/fat_test.c" "$here/../src/fat.c"
img="$work/disk.img"
"$work/fat_test" format "$img"

fsck.fat -n "$img"
[ "$(mlabel -i "$img" -s :: | tr -d ' ')" = "VolumelabelisCLIPDONGLE" ]

cd "$work"
printf 'hunter2' > pw.txt
head -c 70000 /dev/urandom > "A rather long file name, with spaces.bin"
printf '# Notes\n\nCafé ✓\n' > "notes – é.md"
printf 'secret' > hidden.txt
export MTOOLS_NO_VFAT=0
mcopy -i "$img" pw.txt "A rather long file name, with spaces.bin" "notes – é.md" ::/
mcopy -i "$img" hidden.txt ::/
mattrib -i "$img" +h ::/hidden.txt
mmd -i "$img" ::/folder
mcopy -i "$img" pw.txt ::/folder/inner.txt
fsck.fat -n "$img"

expected="$work/expected.txt"
for f in pw.txt "A rather long file name, with spaces.bin" "notes – é.md"; do
  printf '%s\t%s\t%s\n' "$f" "$(stat -c %s "$f")" "$(python3 -c 'import sys,zlib;print("%08x"%zlib.crc32(open(sys.argv[1],"rb").read()))' "$f")"
done > "$expected"

"$work/fat_test" list "$img" > "$work/got.txt"
if diff "$expected" "$work/got.txt"; then
  echo "fat test: OK"
else
  echo "fat test: FAILED"; exit 1
fi
