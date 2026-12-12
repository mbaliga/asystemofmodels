#!/bin/bash
# Install the XcodeGen release pinned in xcodegen.lock. No brew. Fails closed if the sha256 is PENDING or wrong.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
lock="$here/xcodegen.lock"
version="$(sed -n 's/^version=//p' "$lock")"
url="$(sed -n 's/^url=//p' "$lock")"
want="$(sed -n 's/^sha256=//p' "$lock")"

dest="${RUNNER_TEMP:-/tmp}/xcodegen-install"
rm -rf "$dest"
mkdir -p "$dest"
curl --fail --location --silent --show-error --output "$dest/xcodegen.zip" "$url"

got="$(shasum -a 256 "$dest/xcodegen.zip" | cut -d' ' -f1)"
echo "xcodegen $version zip sha256: $got"
if [ "$want" = "PENDING" ]; then
  echo "ERROR: apple/App/ci/xcodegen.lock has sha256=PENDING. Confirm the version and this hash against the release page, then commit them." >&2
  exit 1
fi
if [ "$got" != "$want" ]; then
  echo "ERROR: sha256 mismatch (lock says $want)" >&2
  exit 1
fi

unzip -q "$dest/xcodegen.zip" -d "$dest"
bin="$dest/xcodegen/bin"
test -x "$bin/xcodegen"
if [ -n "${GITHUB_PATH:-}" ]; then
  echo "$bin" >> "$GITHUB_PATH"
fi
"$bin/xcodegen" --version
