#!/usr/bin/env bash
# The body of the emulator-phone job (run inside reactivecircus/android-emulator-runner, API 34 x86_64 pixel_7). EMULATOR EVIDENCE (E3); CI only.
# Environment: KIT (unzipped test kit), OUT (results directory), PCAP (the emulator's -tcpdump file).
set -u
OUT="${OUT:-e3-out}"; mkdir -p "$OUT"
NATIVE="-Pasom.engine.native=true"
rc=0

# 1. install the NORMAL debug app (native engine) and its test APKs
./gradlew --no-daemon --console=plain $NATIVE :app:installDebug :app:installDebugAndroidTest :mesh-android:installDebugAndroidTest || exit 1

# 2. the S2 one-click test installs and verifies stories15m with the product downloader (the SELF half of cases 3 and 4)
E3_SELF=0
if adb shell am instrument -w -e asom.ci.allowCiOnly true -e class xyz.mdhv.asom.ui.OneClickE2ETest xyz.mdhv.asom.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/oneclick.txt" 2>&1 && grep -q '^OK (' "$OUT/oneclick.txt"; then
  E3_SELF=1
  echo "stories15m installed and verified (OneClickE2ETest passed): SELF cases enabled"
else
  echo "OneClickE2ETest did not pass: the SELF halves of cases 3 and 4 are BLOCKED(no stories15m on the emulator)"; tail -20 "$OUT/oneclick.txt"
fi
export E3_SELF

# 3. the identity and platform-TLS tests (Keystore NIK and leaf, W08 on the platform Conscrypt in both roles, in the guest)
if adb shell am instrument -w xyz.mdhv.asom.mesh.android.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/identity-tls.txt" 2>&1 && grep -q '^OK (' "$OUT/identity-tls.txt"; then
  echo "identity-tls PASS" >> "$OUT/summary-pre.txt"
else
  echo "identity-tls FAIL" >> "$OUT/summary-pre.txt"; tail -30 "$OUT/identity-tls.txt"; rc=1
fi
adb logcat -d -s ASOM_E3:I > "$OUT/identity-tls-logcat.txt" 2>/dev/null

# 4. the host-driven cases 2 to 7
bash mesh-android/ci/emulator_mesh.sh || rc=1
cat "$OUT/summary-pre.txt" "$OUT/summary.txt" 2>/dev/null
exit $rc
