# Build the firmware inside the disposable Linux test VM:
#   testvm.ps1 push linux -Owner clip-dongle <clip-dongle folder>
#   testvm.ps1 run linux -Owner clip-dongle 'NCS_VER=v3.4.3 bash ~/work/clip-dongle/tools/vm-build.sh'
# Outputs land in ~/out:
#   clip-dongle-xiao_ble.uf2               drag onto the XIAO's bootloader drive
#   clip-dongle-chameleon_ultra-dfu.zip    signed DFU package for the Chameleon Ultra's stock bootloader
set -euo pipefail
NCS_VER="${NCS_VER:-}"
BOARDS="${BOARDS:-xiao_ble chameleon_ultra}"
# Chameleon Ultra's published DFU signing key, pinned to a known commit.
CU_COMMIT=6009a5fb8adbb92d3efb548eaac9e501bd179801
CU_SD_ID=0x0100      # SoftDevice S140 7.2.0, kept in flash by the stock bootloader
CU_HW_VERSION=0      # 0 = Ultra, 1 = Lite

cd ~
if [ ! -x ./nrfutil ]; then
  curl -fsSL -o nrfutil https://files.nordicsemi.com/artifactory/swtools/external/nrfutil/executables/x86_64-unknown-linux-gnu/nrfutil
  chmod +x nrfutil
fi
./nrfutil install sdk-manager nrf5sdk-tools >/dev/null
if [ -z "$NCS_VER" ]; then
  echo "Set NCS_VER. Available:"; ./nrfutil sdk-manager search | head -8; exit 2
fi
if [ ! -d "$HOME/ncs/$NCS_VER" ]; then
  ./nrfutil sdk-manager install "$NCS_VER" >/tmp/ncs-install.log 2>&1 || { tail -40 /tmp/ncs-install.log; exit 1; }
fi

mkdir -p ~/out
if [ -z "${SKIP_FAT_TEST:-}" ]; then
  command -v mcopy >/dev/null && command -v fsck.fat >/dev/null && command -v gcc >/dev/null || \
    sudo apt-get -o Acquire::Retries=5 install -y -qq mtools dosfstools gcc >/dev/null
  bash ~/work/clip-dongle/firmware/tests/run_fat_test.sh
fi
cd "$HOME/ncs/$NCS_VER"
for b in $BOARDS; do
  echo "=== $b"
  ~/nrfutil sdk-manager toolchain launch --ncs-version "$NCS_VER" -- \
    west build -p always -b "$b" -d ~/build-"$b" ~/work/clip-dongle/firmware \
    -- -DBOARD_ROOT="$HOME/work/clip-dongle/firmware" > /tmp/build-"$b".log 2>&1 \
    || { tail -60 /tmp/build-"$b".log; exit 1; }
  grep -E "warning:|FLASH:|RAM:" /tmp/build-"$b".log || true
  # Sysbuild puts the app's output under build/<app folder name>/
  z=~/build-"$b"/firmware/zephyr
  case "$b" in
    xiao_ble)
      cp "$z"/zephyr.uf2 ~/out/clip-dongle-xiao_ble.uf2 ;;
    chameleon_ultra)
      [ -f ~/chameleon.pem ] || curl -fsSL -o ~/chameleon.pem \
        "https://raw.githubusercontent.com/RfidResearchGroup/ChameleonUltra/$CU_COMMIT/resource/dfu_key/chameleon.pem"
      ~/nrfutil nrf5sdk-tools pkg generate \
        --hw-version "$CU_HW_VERSION" --key-file ~/chameleon.pem \
        --application "$z"/zephyr.hex --application-version 1 \
        --sd-req "$CU_SD_ID" \
        ~/out/clip-dongle-chameleon_ultra-dfu.zip >/dev/null ;;
  esac
done
ls -l ~/out
