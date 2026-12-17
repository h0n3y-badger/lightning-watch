#!/bin/bash
# Build, test, sign and check a release. One command:
#
#   tools/release.sh            -> dist/lightning-watch-VERSION.apk
#   tools/release.sh --publish  -> the same, then a GitHub release (asks first)
#
# Signing happens on SIGN_HOST (set in ~/.config/lightning-watch/release.env),
# which holds the encrypted key. This machine holds its password.
set -euo pipefail
cd "$(dirname "$0")/.."
CONF=$HOME/.config/lightning-watch
die() { echo "release: $*" >&2; exit 1; }
say() { printf '\n== %s\n' "$*"; }

[ -r "$CONF/release.env" ] || die "missing $CONF/release.env (SIGN_HOST=...)"
[ -r "$CONF/signing-password" ] || die "missing $CONF/signing-password"
. "$CONF/release.env"
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
apksigner=$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)
version=$(sed -n 's/.*versionName "\(.*\)".*/\1/p' app/build.gradle)
code=$(sed -n 's/.*versionCode \([0-9]*\).*/\1/p' app/build.gradle)
[ -n "$version" ] && [ -n "$code" ] || die "can't read the version from app/build.gradle"
[ -z "$(git status --porcelain)" ] || die "commit your changes first, so the release matches the source"

say "Testing and building $version"
./gradlew -q clean testReleaseUnitTest assembleRelease
in=app/build/outputs/apk/release/app-release-unsigned.apk
out=dist/lightning-watch-$version.apk
mkdir -p dist

say "Signing on $SIGN_HOST"
cat "$CONF/signing-password" "$in" | ssh "$SIGN_HOST" apk-sign-remote sign lightning-watch > "$out.part" ||
	die "signing failed"

say "Checking"
certs=$("$apksigner" verify --print-certs "$out.part") || die "the signature does not verify"
got=$(sed -n 's/.*certificate SHA-256 digest: //p' <<<"$certs")
[ "$got" = "$(cat tools/signing-cert.sha256)" ] ||
	die "signed with the wrong key ($got); phones would refuse the update"
mv "$out.part" "$out"
echo "$out"
sha256sum "$out"

[ "${1:-}" = --publish ] || exit 0
say "Publishing v$version"
[ -n "$(git branch -r --contains HEAD)" ] || die "push this commit first; the release has to point at public source"
notes=tools/release-notes/$version.md
[ -r "$notes" ] || die "write $notes first"
read -rp "Publish v$version on GitHub for everyone? [y/N] " yes
[ "$yes" = y ] || die "not published"
gh release create "v$version" "$out" --target "$(git rev-parse HEAD)" --title "Lightning Watch $version" --notes-file "$notes"
