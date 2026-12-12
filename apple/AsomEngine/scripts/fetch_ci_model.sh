#!/usr/bin/env bash
# Fetches one CI test model, EXACTLY the URL pinned in fixtures/catalogue.starter.v1.json, verifies its sha256
# and caches it by sha. Prints the cached file path on stdout (everything else goes to stderr).
#
#   scripts/fetch_ci_model.sh stories260k|stories15m|smollm2-360m-instruct-q8|<any id in the fixture>
#
# This is CI egress (a CI runner downloading a public test file), not app egress. A hash mismatch, a missing id
# or a host other than huggingface.co is a hard failure: there is no skip path.
# Cache dir: $ASOM_MODEL_CACHE, else $RUNNER_TEMP/asom-models, else $TMPDIR/asom-models.
set -euo pipefail

id="${1:?usage: fetch_ci_model.sh <model id from fixtures/catalogue.starter.v1.json>}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
fixture="${ASOM_FIXTURE:-$repo/fixtures/catalogue.starter.v1.json}"

fields="$(python3 -I - "$fixture" "$id" <<'PY'
import json, sys
doc = json.load(open(sys.argv[1]))
for m in doc["models"]:
    if m["id"] == sys.argv[2]:
        f = m["files"][0]
        print(f["url"], f["sha256"], f["bytes"])
        sys.exit(0)
sys.exit("model id not in fixture: " + sys.argv[2])
PY
)"
read -r url sha bytes <<<"$fields"

host="${url#https://}"; host="${host%%/*}"
if [[ "$url" != https://* || "$host" != "huggingface.co" ]]; then
  echo "FAIL: refusing url with unexpected scheme/host: $url" >&2
  exit 1
fi

sha_of() {
  if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | cut -d' ' -f1; else sha256sum "$1" | cut -d' ' -f1; fi
}

cache="${ASOM_MODEL_CACHE:-${RUNNER_TEMP:-${TMPDIR:-/tmp}}/asom-models}"
mkdir -p "$cache"
dest="$cache/$sha.gguf"

if [[ -f "$dest" && "$(sha_of "$dest")" == "$sha" ]]; then
  echo "cache hit: $dest" >&2
  echo "$dest"
  exit 0
fi
rm -f "$dest"

tmp="$(mktemp "$cache/dl.XXXXXX")"
trap 'rm -f "$tmp"' EXIT
echo "downloading $id ($bytes bytes) from $url" >&2
curl -fL --retry 4 --retry-delay 3 --connect-timeout 30 --max-time 1800 -o "$tmp" "$url" >&2
got="$(sha_of "$tmp")"
if [[ "$got" != "$sha" ]]; then
  echo "FAIL: sha256 mismatch for $id: got $got, fixture pins $sha" >&2
  exit 1
fi
size="$(wc -c < "$tmp" | tr -d ' ')"
if [[ "$size" != "$bytes" ]]; then
  echo "FAIL: size mismatch for $id: got $size, fixture pins $bytes" >&2
  exit 1
fi
mv "$tmp" "$dest"
trap - EXIT
echo "verified $id sha256=$sha" >&2
echo "$dest"
