#!/usr/bin/env bash
# build-app-image.sh: the UNSIGNED macOS app bundle (S3 stage C, brief H). Runs on macOS only (jlink and jpackage build for their own platform).
#
#   build-app-image.sh [--version <ver>] [--out <dir>] [--no-gradle] [--helper <asom-mac-helper binary>]
#
# jlink (JDK 21, modules from ../jlink-modules.txt, checked against jdeps first) + `jpackage --type app-image` (launchers `asom-node` and `asom`), then:
#   * the Swift helper (if --helper is given) is copied to Contents/MacOS/asom-mac-helper and the launcher is told its path with -Dasom.mac.helper=$APPDIR/../MacOS/asom-mac-helper,
#   * resources/Info.plist.template is MERGED into Contents/Info.plist (NSLocalNetworkUsageDescription, LSUIElement, minimum system version; NSBonjourServices stays absent),
#   * the bundle is signed AD HOC (codesign -s -), never with an identity: UNSIGNED, not notarised, not for release (D-S3-13: the S-M3 hardened launcher is not built, so a
#     same-user process can inject JVM options through JAVA_TOOL_OPTIONS; the group container does not stop it).
# Output (last line): app bundle: <out>/asom-node.app
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../../.." && pwd)"
# shellcheck source=../../linux/modules.sh
. "$repo/desktop/packaging/linux/modules.sh"
ver=""; out="$here/../build"; run_gradle=1; helper=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --version) ver="${2:-}"; shift 2 ;;
    --out) out="${2:-}"; shift 2 ;;
    --no-gradle) run_gradle=0; shift ;;
    --helper) helper="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "build-app-image: unknown argument: $1" >&2; exit 2 ;;
  esac
done
die() { echo "build-app-image: $1" >&2; exit "${2:-1}"; }
[ "$(uname -s)" = "Darwin" ] || die "this script runs on macOS (jlink and jpackage cannot cross-build)" 2
if [ -z "$ver" ]; then
  ver="$(sed -n 's/^[[:space:]]*const val STRING = "\([^"]*\)".*/\1/p' "$repo/desktop/node-core/src/main/kotlin/xyz/mdhv/asom/desktop/NodeEnv.kt" | head -1)"
  [ -n "$ver" ] || die "could not read NodeVersion.STRING" 2
fi
# jpackage on macOS wants a numeric app version (1 to 3 integers); the scaffold string is not one, and it is shown in BUILD-INFO and by --version
# macOS (jpackage) rejects an app-version whose first number is 0: map <major>.<minor> to 1.<major>.<minor> (0.0.0-scaffold -> 1.0.0). Only the bundle/pkg version; the product version stays as it is.
core="$(printf '%s' "$ver" | sed -n 's/^\([0-9]\{1,\}\(\.[0-9]\{1,\}\)\{0,1\}\).*/\1/p')"
case "$core" in *.*) ;; ?*) core="$core.0" ;; esac
appver="1.${core:-0.0}"
jdk_bin=""
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jlink" ]; then jdk_bin="$JAVA_HOME/bin"; else j="$(command -v jlink || true)"; [ -n "$j" ] && jdk_bin="$(dirname "$j")"; fi
[ -n "$jdk_bin" ] && [ -x "$jdk_bin/jpackage" ] || die "no JDK 21 with jlink and jpackage (set JAVA_HOME)" 2
case "$("$jdk_bin/jlink" --version 2>/dev/null | head -1)" in 21|21.*) ;; *) die "the shipped runtime is JDK 21" 2 ;; esac

lib="$repo/desktop/packaging/macos/macplatform/build/app/lib"
if [ "$run_gradle" = 1 ]; then (cd "$repo" && ./gradlew -p desktop :packaging:macos:macplatform:appLib --console=plain); fi
ls "$lib"/macplatform.jar "$lib"/node-core.jar >/dev/null 2>&1 || die "$lib does not hold the node jars (run :packaging:macos:macplatform:appLib)" 2
JAVA_HOME="$(dirname "$jdk_bin")" bash "$repo/desktop/packaging/linux/check-jlink-modules.sh" --lib "$lib" --list "$here/../jlink-modules.txt" || die "jlink-modules.txt drifted" 1
modules="$( { modules_section "$here/../jlink-modules.txt" derived; modules_section "$here/../jlink-modules.txt" added; } | LC_ALL=C sort -u | modules_join)"

mkdir -p "$out"; out="$(cd "$out" && pwd)"
work="$(mktemp -d "$out/.work.XXXXXX")"; trap 'rm -rf "$work"' EXIT
"$jdk_bin/jlink" --add-modules "$modules" --output "$work/runtime" --strip-debug --no-header-files --no-man-pages --compress zip-6
mkdir -p "$work/input"; cp "$lib"/*.jar "$work/input/"
helper_opt=()
[ -z "$helper" ] || helper_opt=(--java-options "-Dasom.mac.helper=\$APPDIR/../MacOS/asom-mac-helper")
cat > "$work/asom-cli.properties" <<EOP
main-jar=node-core.jar
main-class=xyz.mdhv.asom.desktop.cli.AsomCliMainKt
description=asom owner CLI
EOP
"$jdk_bin/jpackage" --type app-image --name asom-node --input "$work/input" --main-jar node-core.jar --main-class xyz.mdhv.asom.desktop.MainKt \
  --runtime-image "$work/runtime" --dest "$work/dest" --app-version "$appver" --vendor "asom (UNSIGNED, not for release)" \
  --mac-package-identifier xyz.mdhv.asom.desktop --mac-package-name asom \
  --description "asom node: sovereign model routing; lends compute only when the owner turns it on" \
  --add-launcher "asom=$work/asom-cli.properties" \
  --java-options "-Dfile.encoding=UTF-8" --java-options "-XX:-CreateCoredumpOnCrash" --java-options "-XX:ErrorFile=/dev/null" --java-options "-Xmx384m" \
  --java-options "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED" ${helper_opt[@]+"${helper_opt[@]}"}
app="$work/dest/asom-node.app"
[ -d "$app/Contents/MacOS" ] || die "jpackage did not produce asom-node.app" 1
if [ -n "$helper" ]; then install -m 0755 "$helper" "$app/Contents/MacOS/asom-mac-helper"; fi
plist="$app/Contents/Info.plist"
# PlistBuddy `Merge` never overwrites a key that exists (jpackage already wrote LSMinimumSystemVersion and CFBundleIdentifier), so Merge adds the missing keys and the keys whose
# values must win are then SET from the template; every key of the template is checked by VALUE afterwards.
tmpl="$here/../resources/Info.plist.template"
/usr/libexec/PlistBuddy -c "Merge $tmpl" "$plist" || die "could not merge Info.plist.template" 1
for k in LSMinimumSystemVersion CFBundleIdentifier; do
  want="$(/usr/libexec/PlistBuddy -c "Print :$k" "$tmpl")"
  /usr/libexec/PlistBuddy -c "Set :$k $want" "$plist" || die "could not set $k" 1
done
for k in NSLocalNetworkUsageDescription LSUIElement LSMinimumSystemVersion CFBundleIdentifier; do
  want="$(/usr/libexec/PlistBuddy -c "Print :$k" "$tmpl")"; got="$(/usr/libexec/PlistBuddy -c "Print :$k" "$plist" 2>/dev/null || true)"
  [ "$got" = "$want" ] || die "Info.plist $k is '$got' after the merge, the template says '$want'" 1
done
if /usr/libexec/PlistBuddy -c "Print :NSBonjourServices" "$plist" >/dev/null 2>&1; then die "NSBonjourServices is present: asom uses no Bonjour" 1; fi
mkdir -p "$app/Contents/Resources/doc"
printf 'asom-desktop %s (macOS, UNSIGNED, ad-hoc signed, not notarised, NOT FOR RELEASE).\nD-S3-13: the S-M3 hardened launcher is not built.\n' "$ver" > "$app/Contents/Resources/doc/NOTICE.txt"
codesign --force --deep --sign - "$app" >/dev/null 2>&1 || die "ad-hoc codesign failed" 1
python3 "$repo/desktop/packaging/check-no-testkit.py" "$app" >/dev/null || die "the bundle failed the package check (test kit or launcher hook)" 1
banner="$("$app/Contents/MacOS/asom-node" --version)"; echo "build-app-image: launcher says: $banner"
rm -rf "$out/asom-node.app"; mv "$app" "$out/asom-node.app"
echo "app bundle: $out/asom-node.app"
