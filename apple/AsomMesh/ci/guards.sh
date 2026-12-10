#!/bin/bash
# Source guards of apple/AsomMesh (run by .github/workflows/apple-mesh.yml and by hand): the invariants that must hold in the SHIPPED sources.
# Comment lines are ignored; a symbol in code is not. Exit status 1 on any failure; every line printed says what was checked.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
src=Sources
fail=0

code_hits() { grep -rnE "$1" "$src" --include='*.swift' | grep -vE ':[0-9]+:[[:space:]]*//' || true; }

check_none() {
  local what="$1" pattern="$2" out
  out=$(code_hits "$pattern")
  if [ -n "$out" ]; then echo "GUARD FAIL: $what"; echo "$out"; fail=1; else echo "guard ok: $what"; fi
}

check_none "SecTrust is never the verifier (no SecTrustEvaluate*, no SecTrust anchors, no sec_trust_copy_ref)" 'SecTrustEvaluate|SecTrustSetAnchor|SecTrustSetPolicies|SecTrustCreateWith|sec_trust_copy_ref'
check_none "no NWListener: this lane never listens" 'NWListener'
check_none "no NWBrowser: no discovery, no locKey (OD-S3-3)" 'NWBrowser|NetService|Bonjour'
check_none "no locSeed or locKey" 'locSeed|locKey'
check_none "no telemetry or analytics SDK" '^[[:space:]]*import[[:space:]]+(Firebase|Sentry|Crashlytics|Amplitude|Mixpanel|AppCenter|PostHog|Segment)'
check_none "no listening socket calls (bind, listen, socket)" '(^|[^A-Za-z_.])(bind|listen|socket)\('

# The loopback-permitting policy: its only source mention is its own definition. Anything else (a call, a copy) is a violation.
n=$(grep -rn 'meshPlusLoopbackForTests' "$src" --include='*.swift' | grep -vE ':[0-9]+:[[:space:]]*//' | grep -v "$src/AsomMeshCore/Net/AddressPolicy.swift" | wc -l | tr -d ' ')
if [ "$n" != "0" ]; then echo "GUARD FAIL: a non-test source mentions the loopback factory ($n)"; fail=1; else echo "guard ok: no non-test source references the loopback initializer"; fi
d=$(grep -n 'meshPlusLoopbackForTests' "$src/AsomMeshCore/Net/AddressPolicy.swift" | grep -vE ':[0-9]+:[[:space:]]*//' | grep -c 'internal static func')
if [ "$d" != "1" ]; then echo "GUARD FAIL: the loopback factory is not exactly one internal static func"; fail=1; else echo "guard ok: the loopback factory is one internal static func"; fi
if grep -nE '^[[:space:]]*(public|open)[^/]*Loopback' "$src/AsomMeshCore/Net/AddressPolicy.swift" | grep -vE ':[0-9]+:[[:space:]]*//' | grep -v 'public let allowsLoopback: Bool' | grep -v 'public static let mesh = AddressPolicy(allowsLoopback: false)' | grep -q .; then
  echo "GUARD FAIL: AddressPolicy exposes a public loopback initializer"; fail=1
else echo "guard ok: AddressPolicy has no public loopback initializer"; fi

# Network is touched only in the Transport target, behind canImport(Network)
out=$(grep -rln 'import Network' "$src" --include='*.swift' | grep -v "$src/AsomMeshTransport/" || true)
if [ -n "$out" ]; then echo "GUARD FAIL: import Network outside AsomMeshTransport"; echo "$out"; fail=1; else echo "guard ok: Network.framework is imported only by AsomMeshTransport"; fi

# swift-certificates and swift-asn1 are the only third-party crypto/parsing dependencies besides swift-crypto (Linux and, through X509, everywhere)
deps=$(grep -c '\.package(url:' Package.swift)
if [ "$deps" != "3" ]; then echo "GUARD FAIL: Package.swift has $deps packages, expected swift-certificates, swift-asn1 and swift-crypto"; fail=1; else echo "guard ok: three packages (swift-certificates, swift-asn1, swift-crypto)"; fi

exit $fail
