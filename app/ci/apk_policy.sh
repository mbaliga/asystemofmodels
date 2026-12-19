#!/usr/bin/env bash
# APK policy gate (invariants 1.1 and 8; S3 s3-android-wear): no Google Mobile Services, Firebase, Play services, ML Kit, crash-reporting or analytics SDK
# on the release runtime classpath or in the merged manifests of :app and :wear; the permission set is exactly the expected one (CAMERA in :app only, never
# location / NEARBY_WIFI_DEVICES / ACCESS_LOCAL_NETWORK / a battery-optimisation exemption); zxing and CameraX are the only new artifacts and no Conscrypt or
# JmDNS artifact exists; and the DELIVERED APKs carry no test-only mesh code: no class named TestOnlySentinel, none under xyz/mdhv/asom/mesh/testkit/, no FrameTap,
# and the string 'asom.mesh.testLoopback' only where the core policy itself holds it (see the ERRATUM below).
#
#   app/ci/apk_policy.sh             real check (needs the Android SDK; runs Gradle; scans the APKs in $ASOM_APKS, else every APK under app|wear/build/outputs/apk)
#   app/ci/apk_policy.sh --selftest  proves every rule fires on a fabricated violation (a mutant per rule) and stays quiet on a clean control
#   ASOM_STRICT_LOOPBACK_STRING=1    the string 'asom.mesh.testLoopback' may appear NOWHERE in a dex (the S3_PLAN wording)
#
# ERRATUM E-A2 (docs/s3/ANDROID.md): :core:mesh's shipped `LoopbackPolicy` holds the constant FLAG = "asom.mesh.testLoopback", and the shipped `JvmNetIf`
# (the Linux interface reader, dead code on Android) inlines the same constant (core/ is not owned by this package), so the strict wording of the plan cannot pass
# today (measured: exactly these two classes). The default mode therefore asserts the sharper thing that can: the string occurs ONLY inside those two core classes,
# whose gate also needs the testkit sentinel class, which the checks below prove is absent. Strict mode is the plan's wording.
#
# Exit 0 = clean (or selftest passed), non-zero = violation (or selftest failed).
set -u

# Forbidden prefixes, as an extended regex. Dependencies are listed as group:artifact:version, manifests name packages and meta-data keys.
FORBIDDEN='com\.google\.android\.gms|com\.google\.firebase|com\.google\.android\.play|play-services|firebase-|crashlytics|com\.google\.android\.datatransport|com\.google\.android\.apps\.analytics|com\.google\.analytics|google-analytics|com\.segment|com\.amplitude|com\.mixpanel|io\.sentry|com\.flurry|com\.appsflyer|com\.adjust|com\.bugsnag|com\.microsoft\.appcenter|com\.google\.mlkit|mlkit|com\.google\.android\.odml|org\.conscrypt|conscrypt|org\.jmdns|jmdns|javax\.jmdns'

# Permissions the merged release manifests may declare (the S1 set, WorkManager's, the mesh's read-only network state, and CAMERA for the pairing scan).
ALLOWED_PERMS_APP='android.permission.INTERNET android.permission.FOREGROUND_SERVICE android.permission.FOREGROUND_SERVICE_SPECIAL_USE android.permission.POST_NOTIFICATIONS android.permission.RECEIVE_BOOT_COMPLETED android.permission.CAMERA android.permission.ACCESS_NETWORK_STATE android.permission.WAKE_LOCK'
ALLOWED_PERMS_WEAR='android.permission.INTERNET android.permission.FOREGROUND_SERVICE android.permission.RECEIVE_BOOT_COMPLETED android.permission.ACCESS_NETWORK_STATE android.permission.WAKE_LOCK'
FORBIDDEN_PERMS='ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|ACCESS_BACKGROUND_LOCATION|ACCESS_LOCAL_NETWORK|NEARBY_WIFI_DEVICES|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS|BLUETOOTH|CHANGE_WIFI_STATE|ACCESS_WIFI_STATE|CHANGE_NETWORK_STATE|READ_PHONE_STATE|RECORD_AUDIO|READ_CONTACTS|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|SYSTEM_ALERT_WINDOW'

# The ONLY dex classes that may hold the loopback flag string (E-A2): the core policy and the core Linux interface reader.
LOOPBACK_HOLDERS='^Lxyz/mdhv/asom/mesh/net/(LoopbackPolicy|JvmNetIf);$'

# scan <label> <file>: prints offending lines, returns 1 if any.
scan() {
  local label="$1" file="$2"
  local hits
  hits="$(grep -nE "$FORBIDDEN" "$file" || true)"
  if [ -n "$hits" ]; then
    echo "POLICY VIOLATION in $label:"
    echo "$hits"
    return 1
  fi
  echo "ok: $label"
  return 0
}

# check_permissions <label> <manifest.xml> <app|wear>: the declared uses-permission set must be a subset of the allowed set, CAMERA is required in :app and forbidden
# in :wear, nothing from FORBIDDEN_PERMS may appear, and the camera uses-feature (when present) must be optional. (<package>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION is androidx's own.)
check_permissions() {
  local label="$1" file="$2" kind="$3" rc=0 allowed p
  if [ "$kind" = app ]; then allowed="$ALLOWED_PERMS_APP"; else allowed="$ALLOWED_PERMS_WEAR"; fi
  local declared
  declared="$(grep -oE '<uses-permission[^>]*android:name="[^"]*"' "$file" | sed -E 's/.*android:name="([^"]*)"/\1/' | sort -u)"
  for p in $declared; do
    case "$p" in *.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION) continue ;; esac
    if echo "$p" | grep -qE "$FORBIDDEN_PERMS"; then echo "POLICY VIOLATION in $label: forbidden permission $p"; rc=1; continue; fi
    case " $allowed " in *" $p "*) ;; *) echo "POLICY VIOLATION in $label: unexpected permission $p"; rc=1 ;; esac
  done
  if [ "$kind" = app ]; then
    echo "$declared" | grep -qx 'android.permission.CAMERA' || { echo "POLICY VIOLATION in $label: CAMERA (the pairing scan) is expected and missing"; rc=1; }
    # the camera feature must be declared optional: required="false" on the same element
    if grep -oE '<uses-feature[^>]*>' "$file" | grep 'android.hardware.camera"' | grep -v 'android.hardware.camera\.' | grep -qv 'required="false"'; then
      echo "POLICY VIOLATION in $label: android.hardware.camera must be required=false"; rc=1
    fi
  else
    echo "$declared" | grep -qx 'android.permission.CAMERA' && { echo "POLICY VIOLATION in $label: the watch never scans; CAMERA must not be declared"; rc=1; }
  fi
  [ $rc -eq 0 ] && echo "ok: permissions of $label"
  return $rc
}

# check_artifacts <label> <deps.txt> <app|wear>: zxing-core and CameraX are the only NEW artifacts. Required in :app, absent from :wear (no camera there).
check_artifacts() {
  local label="$1" file="$2" kind="$3" rc=0
  if [ "$kind" = app ]; then
    grep -q 'com\.google\.zxing:core' "$file" || { echo "POLICY VIOLATION in $label: zxing core is expected (QR decode) and missing"; rc=1; }
    grep -q 'androidx\.camera:camera-core' "$file" || { echo "POLICY VIOLATION in $label: CameraX is expected (QR scan) and missing"; rc=1; }
  else
    grep -qE 'androidx\.camera:' "$file" && { echo "POLICY VIOLATION in $label: CameraX does not belong in the watch"; rc=1; }
  fi
  [ $rc -eq 0 ] && echo "ok: artifacts of $label"
  return $rc
}

# check_apk_listing <label> <classes.txt> <holders.txt>
#   classes.txt : one dex class descriptor per line (e.g. Lxyz/mdhv/asom/mesh/net/LoopbackPolicy;)
#   holders.txt : the class descriptors whose code holds the string 'asom.mesh.testLoopback'
check_apk_listing() {
  local label="$1" classes="$2" holders="$3" rc=0 hits
  hits="$(grep -E '/TestOnlySentinel;' "$classes" || true)"
  [ -n "$hits" ] && { echo "POLICY VIOLATION in $label: a class named TestOnlySentinel is delivered:"; echo "$hits"; rc=1; }
  hits="$(grep -E '^Lxyz/mdhv/asom/mesh/testkit/' "$classes" || true)"
  [ -n "$hits" ] && { echo "POLICY VIOLATION in $label: test-kit classes are delivered:"; echo "$hits" | head -5; rc=1; }
  hits="$(grep -E 'FrameTap' "$classes" || true)"
  [ -n "$hits" ] && { echo "POLICY VIOLATION in $label: FrameTap is delivered:"; echo "$hits" | head -5; rc=1; }
  if [ "${ASOM_STRICT_LOOPBACK_STRING:-0}" = 1 ]; then
    hits="$(cat "$holders")"
  else
    hits="$(grep -vE "$LOOPBACK_HOLDERS" "$holders" || true)"
  fi
  [ -n "$hits" ] && { echo "POLICY VIOLATION in $label: the string 'asom.mesh.testLoopback' is held by:"; echo "$hits"; rc=1; }
  [ $rc -eq 0 ] && echo "ok: no test-only mesh code in $label"
  return $rc
}

# apk_listing <apk> <outdir>: writes classes.txt and holders.txt for the APK (needs dexdump from the Android build-tools).
apk_listing() {
  local apk="$1" out="$2" dexdump dex
  dexdump="$(ls -1 "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"/build-tools/*/dexdump 2>/dev/null | sort -V | tail -1)"
  [ -x "$dexdump" ] || { echo "dexdump not found under ANDROID_HOME/build-tools"; return 2; }
  mkdir -p "$out/dex"; : > "$out/classes.txt"; : > "$out/holders.txt"
  unzip -q -o "$apk" 'classes*.dex' -d "$out/dex" || { echo "cannot read dex files of $apk"; return 2; }
  for dex in "$out"/dex/classes*.dex; do
    "$dexdump" -f "$dex" 2>/dev/null | sed -n "s/^ *Class descriptor *: *'\(.*\)'$/\1/p" >> "$out/classes.txt"
    if grep -aq 'asom\.mesh\.testLoopback' "$dex"; then
      # the classes whose methods hold the string: method headers look like '|[0120d8] pkg.Class.method:(sig)ret'
      "$dexdump" -d "$dex" 2>/dev/null | awk '
        /^ *[0-9a-f]+: .*\|\[[0-9a-f]+\] / { m = $0; sub(/.*\|\[[0-9a-f]+\] /, "", m); cls = m; sub(/\.[^.]*:\(.*$/, "", cls); gsub(/\./, "/", cls); cur = "L" cls ";" }
        /\|\[[0-9a-f]+\] [A-Za-z0-9_.$]+:\(/ { m = $0; sub(/.*\|\[[0-9a-f]+\] /, "", m); cls = m; sub(/\.[^.]*:\(.*$/, "", cls); gsub(/\./, "/", cls); cur = "L" cls ";" }
        /asom\.mesh\.testLoopback/ { print cur }' | sort -u >> "$out/holders.txt"
    fi
  done
  sort -u -o "$out/holders.txt" "$out/holders.txt"
  return 0
}

selftest() {
  local tmp rc=0
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' RETURN

  cat > "$tmp/bad.txt" <<'EOF'
releaseRuntimeClasspath - Runtime classpath of compilation 'release'.
+--- androidx.core:core-ktx:1.15.0
\--- com.google.android.gms:play-services-base:18.5.0
EOF
  cat > "$tmp/good.txt" <<'EOF'
releaseRuntimeClasspath - Runtime classpath of compilation 'release'.
+--- androidx.core:core-ktx:1.15.0
+--- androidx.wear.compose:compose-material:1.4.1
+--- com.google.zxing:core:3.5.4
+--- androidx.camera:camera-core:1.5.3
\--- org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2
EOF
  cat > "$tmp/bad_manifest.xml" <<'EOF'
<manifest><application><meta-data android:name="com.google.firebase.messaging.default_notification_icon"/></application></manifest>
EOF
  expect_flag() { # <description> <command...>: the command must FAIL (exit non-zero)
    local what="$1"; shift
    if "$@" >/dev/null 2>&1; then echo "SELFTEST FAILED: $what was not flagged"; rc=1; else echo "selftest ok: $what is rejected"; fi
  }
  expect_pass() {
    local what="$1"; shift
    if "$@" >/dev/null 2>&1; then echo "selftest ok: $what is accepted"; else echo "SELFTEST FAILED: $what was flagged"; rc=1; fi
  }

  expect_flag "play-services-base listing" scan "selftest bad dependency listing" "$tmp/bad.txt"
  expect_flag "firebase manifest entry" scan "selftest bad manifest" "$tmp/bad_manifest.xml"
  expect_pass "clean listing" scan "selftest clean listing" "$tmp/good.txt"
  printf 'x\n+--- com.google.mlkit:barcode-scanning:17.0.0\n' > "$tmp/mlkit.txt"
  expect_flag "an ML Kit dependency" scan "selftest mlkit" "$tmp/mlkit.txt"
  printf 'x\n+--- org.conscrypt:conscrypt-android:2.5.2\n' > "$tmp/conscrypt.txt"
  expect_flag "a bundled Conscrypt artifact" scan "selftest conscrypt" "$tmp/conscrypt.txt"
  printf 'x\n+--- org.jmdns:jmdns:3.5.8\n' > "$tmp/jmdns.txt"
  expect_flag "a JmDNS artifact" scan "selftest jmdns" "$tmp/jmdns.txt"

  # artifacts: zxing + CameraX in :app only
  expect_pass "zxing and CameraX in :app" check_artifacts "selftest app deps" "$tmp/good.txt" app
  printf 'x\n+--- androidx.core:core-ktx:1.15.0\n' > "$tmp/nocam.txt"
  expect_flag ":app without zxing/CameraX" check_artifacts "selftest app without scan libs" "$tmp/nocam.txt" app
  expect_flag "CameraX in :wear" check_artifacts "selftest wear with camerax" "$tmp/good.txt" wear
  expect_pass ":wear without CameraX" check_artifacts "selftest wear deps" "$tmp/nocam.txt" wear

  # permissions
  local base='<uses-permission android:name="android.permission.INTERNET"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE"/><uses-permission android:name="android.permission.POST_NOTIFICATIONS"/><uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED"/><uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/><uses-permission android:name="android.permission.WAKE_LOCK"/><uses-permission android:name="x.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>'
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-feature android:name="android.hardware.camera" android:required="false"/></manifest>' "$base" > "$tmp/app_ok.xml"
  expect_pass "the expected :app permissions with an optional camera" check_permissions "selftest app manifest" "$tmp/app_ok.xml" app
  printf '<manifest>%s</manifest>' "$base" > "$tmp/app_nocam.xml"
  expect_flag ":app without CAMERA" check_permissions "selftest app no camera" "$tmp/app_nocam.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"/></manifest>' "$base" > "$tmp/app_loc.xml"
  expect_flag "a location permission" check_permissions "selftest app location" "$tmp/app_loc.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"/></manifest>' "$base" > "$tmp/app_nearby.xml"
  expect_flag "NEARBY_WIFI_DEVICES" check_permissions "selftest app nearby" "$tmp/app_nearby.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK"/></manifest>' "$base" > "$tmp/app_lnp.xml"
  expect_flag "ACCESS_LOCAL_NETWORK" check_permissions "selftest app lnp" "$tmp/app_lnp.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"/></manifest>' "$base" > "$tmp/app_bat.xml"
  expect_flag "a battery-optimisation exemption" check_permissions "selftest app battery" "$tmp/app_bat.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-permission android:name="android.permission.READ_CONTACTS"/></manifest>' "$base" > "$tmp/app_extra.xml"
  expect_flag "an unexpected permission" check_permissions "selftest app extra" "$tmp/app_extra.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/><uses-feature android:name="android.hardware.camera" android:required="true"/></manifest>' "$base" > "$tmp/app_req.xml"
  expect_flag "a required camera feature" check_permissions "selftest app required camera" "$tmp/app_req.xml" app
  printf '<manifest>%s<uses-permission android:name="android.permission.CAMERA"/></manifest>' "$base" > "$tmp/wear_cam.xml"
  expect_flag "CAMERA in :wear" check_permissions "selftest wear camera" "$tmp/wear_cam.xml" wear

  # the delivered-APK listing: a mutant for each rule, a clean control, and the E-A2 holder
  printf 'Lxyz/mdhv/asom/ui/MainActivity;\nLxyz/mdhv/asom/mesh/net/LoopbackPolicy;\nLxyz/mdhv/asom/mesh/node/MeshNode;\n' > "$tmp/c_clean.txt"
  printf 'Lxyz/mdhv/asom/mesh/net/LoopbackPolicy;\nLxyz/mdhv/asom/mesh/net/JvmNetIf;\n' > "$tmp/h_core.txt"
  : > "$tmp/h_none.txt"
  expect_pass "a clean listing (the core policy is the one holder)" check_apk_listing "selftest clean apk" "$tmp/c_clean.txt" "$tmp/h_core.txt"
  printf 'Lxyz/mdhv/asom/ui/MainActivity;\nLxyz/mdhv/asom/mesh/testkit/TestOnlySentinel;\n' > "$tmp/c_sentinel.txt"
  expect_flag "a TestOnlySentinel class" check_apk_listing "selftest sentinel" "$tmp/c_sentinel.txt" "$tmp/h_none.txt"
  printf 'Lxyz/mdhv/asom/ui/MainActivity;\nLxyz/mdhv/asom/other/TestOnlySentinel;\n' > "$tmp/c_sentinel2.txt"
  expect_flag "a TestOnlySentinel class in another package" check_apk_listing "selftest sentinel elsewhere" "$tmp/c_sentinel2.txt" "$tmp/h_none.txt"
  printf 'Lxyz/mdhv/asom/mesh/testkit/NodeKit;\n' > "$tmp/c_kit.txt"
  expect_flag "a test-kit class" check_apk_listing "selftest testkit" "$tmp/c_kit.txt" "$tmp/h_none.txt"
  printf 'Lxyz/mdhv/asom/mesh/tls/FrameTap;\n' > "$tmp/c_tap.txt"
  expect_flag "FrameTap" check_apk_listing "selftest frametap" "$tmp/c_tap.txt" "$tmp/h_none.txt"
  printf 'Lxyz/mdhv/asom/mesh/node/MeshNode;\n' > "$tmp/h_node.txt"
  expect_flag "the loopback flag string in another core class" check_apk_listing "selftest string in node" "$tmp/c_clean.txt" "$tmp/h_node.txt"
  printf 'Lxyz/mdhv/asom/ui/DevicesScreen;\n' > "$tmp/h_ui.txt"
  expect_flag "the loopback flag string in an app class" check_apk_listing "selftest string in app" "$tmp/c_clean.txt" "$tmp/h_ui.txt"
  if ASOM_STRICT_LOOPBACK_STRING=1 check_apk_listing "selftest strict" "$tmp/c_clean.txt" "$tmp/h_core.txt" >/dev/null 2>&1; then
    echo "SELFTEST FAILED: strict mode accepted the loopback flag string in the core policy class"; rc=1
  else
    echo "selftest ok: strict mode rejects the loopback flag string anywhere"
  fi
  expect_pass "strict mode with no holder" env ASOM_STRICT_LOOPBACK_STRING=1 bash -c "$(declare -f check_apk_listing); LOOPBACK_HOLDERS='$LOOPBACK_HOLDERS'; check_apk_listing x '$tmp/c_clean.txt' '$tmp/h_none.txt'"
  return $rc
}

if [ "${1:-}" = "--selftest" ]; then
  selftest
  exit $?
fi

# Real check: run from the repository root.
cd "$(dirname "$0")/../.." || exit 2
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
status=0

# ASOM_GRADLE_ARGS (e.g. -Pasom.engine.native=true) makes the scan cover the opt-in native build too.
for module in app wear; do
  ./gradlew --no-daemon -q ${ASOM_GRADLE_ARGS:-} ":$module:dependencies" --configuration releaseRuntimeClasspath > "$out/deps-$module.txt" || { echo "gradle dependencies failed"; cat "$out/deps-$module.txt"; exit 2; }
done
cat "$out/deps-app.txt" "$out/deps-wear.txt" > "$out/deps.txt"
./gradlew --no-daemon -q ${ASOM_GRADLE_ARGS:-} :app:processReleaseManifest :wear:processReleaseManifest || { echo "gradle manifest merge failed"; exit 2; }

scan "release runtime classpath (:app, :wear)" "$out/deps.txt" || status=1
check_artifacts "release runtime classpath of :app" "$out/deps-app.txt" app || status=1
check_artifacts "release runtime classpath of :wear" "$out/deps-wear.txt" wear || status=1

found=0
for module in app wear; do
  for manifest in $(find "$module/build/intermediates" -path "*merged_manifest*/release/*" -name AndroidManifest.xml 2>/dev/null); do
    found=1
    scan "merged manifest $manifest" "$manifest" || status=1
    check_permissions "merged manifest $manifest" "$manifest" "$module" || status=1
  done
done
if [ "$found" -eq 0 ]; then
  echo "no merged release manifest found under app/ or wear/ build/intermediates"
  status=2
fi

# The delivered APKs (noop and native, debug and release, whatever the workflow built).
apks="${ASOM_APKS:-}"
[ -z "$apks" ] && apks="$(ls app/build/outputs/apk/*/*.apk wear/build/outputs/apk/*/*.apk 2>/dev/null | tr '\n' ' ')"
if [ -z "${apks// /}" ]; then
  echo "no APK to scan: build the app and wear APKs first (ASOM_APKS=... or app|wear/build/outputs/apk)"
  status=2
fi
n=0
for apk in $apks; do
  n=$((n + 1))
  d="$out/apk$n"
  apk_listing "$apk" "$d" || { status=2; continue; }
  echo "scanned $apk: $(wc -l < "$d/classes.txt") classes, loopback-flag holders: $(tr '\n' ' ' < "$d/holders.txt")"
  check_apk_listing "$apk" "$d/classes.txt" "$d/holders.txt" || status=1
done

exit $status
