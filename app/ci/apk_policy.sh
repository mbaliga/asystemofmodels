#!/usr/bin/env bash
# APK policy gate (invariants 1.1 and 8): no Google Mobile Services, Firebase, Play services,
# crash-reporting or analytics SDK may be on the release runtime classpath or in the merged
# manifests of :app and :wear.
#
#   app/ci/apk_policy.sh             real check (needs the Android SDK; runs Gradle)
#   app/ci/apk_policy.sh --selftest  proves the scanner flags a fabricated play-services listing
#
# Exit 0 = clean (or selftest passed), non-zero = violation (or selftest failed).
set -u

# Forbidden prefixes, as an extended regex. Dependencies are listed as group:artifact:version,
# manifests name packages and meta-data keys.
FORBIDDEN='com\.google\.android\.gms|com\.google\.firebase|com\.google\.android\.play|play-services|firebase-|crashlytics|com\.google\.android\.datatransport|com\.google\.android\.apps\.analytics|com\.google\.analytics|google-analytics|com\.segment|com\.amplitude|com\.mixpanel|io\.sentry|com\.flurry|com\.appsflyer|com\.adjust|com\.bugsnag|com\.microsoft\.appcenter'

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
\--- org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2
EOF
  cat > "$tmp/bad_manifest.xml" <<'EOF'
<manifest><application><meta-data android:name="com.google.firebase.messaging.default_notification_icon"/></application></manifest>
EOF

  if scan "selftest bad dependency listing" "$tmp/bad.txt" >/dev/null; then
    echo "SELFTEST FAILED: play-services-base was not flagged"; rc=1
  else
    echo "selftest ok: play-services-base listing is rejected"
  fi
  if scan "selftest bad manifest" "$tmp/bad_manifest.xml" >/dev/null; then
    echo "SELFTEST FAILED: firebase manifest entry was not flagged"; rc=1
  else
    echo "selftest ok: firebase manifest entry is rejected"
  fi
  if ! scan "selftest clean listing" "$tmp/good.txt" >/dev/null; then
    echo "SELFTEST FAILED: clean listing was flagged"; rc=1
  else
    echo "selftest ok: clean listing is accepted"
  fi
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
./gradlew --no-daemon -q ${ASOM_GRADLE_ARGS:-} :app:dependencies --configuration releaseRuntimeClasspath :wear:dependencies --configuration releaseRuntimeClasspath > "$out/deps.txt" || { echo "gradle dependencies failed"; cat "$out/deps.txt"; exit 2; }
./gradlew --no-daemon -q ${ASOM_GRADLE_ARGS:-} :app:processReleaseManifest :wear:processReleaseManifest || { echo "gradle manifest merge failed"; exit 2; }

scan "release runtime classpath (:app, :wear)" "$out/deps.txt" || status=1

found=0
for module in app wear; do
  for manifest in $(find "$module/build/intermediates" -path "*merged_manifest*/release/*" -name AndroidManifest.xml 2>/dev/null); do
    found=1
    scan "merged manifest $manifest" "$manifest" || status=1
  done
done
if [ "$found" -eq 0 ]; then
  echo "no merged release manifest found under app/ or wear/ build/intermediates"
  status=2
fi

exit $status
