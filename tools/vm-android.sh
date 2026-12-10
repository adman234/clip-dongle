# Build and unit-test the Android app inside the Linux test VM, in a container
# that has the Android SDK (nothing installed on the PC):
#   testvm.ps1 push linux -Owner clip-dongle <clip-dongle folder>
#   testvm.ps1 run linux -Owner clip-dongle 'bash ~/work/clip-dongle/tools/vm-android.sh'
# Prints compiler warnings and test totals; the debug APK lands in ~/out.
set -euo pipefail
IMAGE="${ANDROID_IMAGE:-ghcr.io/cirruslabs/android-sdk:36}"
mkdir -p ~/out ~/.gradle-cache
cat > /tmp/android-build.sh <<'EOF'
set -o pipefail
cd /src
chmod +x gradlew
./gradlew --no-daemon --no-build-cache clean testDebugUnitTest assembleDebug > /tmp/gradle.log 2>&1
rc=$?
grep -E '^(w|e): |BUILD |FAILED' /tmp/gradle.log | cut -c1-240
[ $rc -eq 0 ] || tail -40 /tmp/gradle.log
# The container runs as root: let the VM user clean up later.
chmod -R a+rwX /src/app/build /src/build /src/.gradle /src/.kotlin 2>/dev/null
exit $rc
EOF
docker run --rm \
  -v "$HOME/work/clip-dongle/android:/src" \
  -v "$HOME/.gradle-cache:/root/.gradle" \
  -v /tmp/android-build.sh:/build.sh:ro \
  "$IMAGE" bash /build.sh
cd ~/work/clip-dongle/android/app/build/test-results/testDebugUnitTest
echo "tests: $(cat *.xml | grep -o 'tests="[0-9]*"' | grep -o '[0-9]*' | paste -sd+ | bc)," \
  "failures: $(cat *.xml | grep -o 'failures="[0-9]*"' | grep -o '[0-9]*' | paste -sd+ | bc)"
cp ~/work/clip-dongle/android/app/build/outputs/apk/debug/app-debug.apk ~/out/clip-dongle-debug.apk
ls -l ~/out/clip-dongle-debug.apk
