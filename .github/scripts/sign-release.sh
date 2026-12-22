#!/usr/bin/env bash
# Signs a release APK so that it installs over copies signed with the old key
# and moves them to the new one:
#
#   Android 9 and later   the new key, with the old key's word for it (the
#                         "lineage"). From then on only the new key counts.
#   Android 8 and 8.1     the old key; these versions can't change keys.
#
#   sign-release.sh <unsigned.apk> <signed.apk>
#
# The keys come from the environment: OLD_KEYSTORE and NEW_KEYSTORE are PKCS#12
# files with the alias "kultr", OLD_PASS and NEW_PASS their passwords, OLD_CERT
# and NEW_CERT the SHA-256 of their certificates, which are checked at the end.
set -euo pipefail

IN="$1"
OUT="$2"
export OLD_PASS NEW_PASS
# The newest build tools that aren't a preview ("37.0.0-rc1").
VERSION=$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -name '[0-9]*' ! -name '*-*' -printf '%f\n' | sort -V | tail -1)
TOOLS="$ANDROID_HOME/build-tools/$VERSION"
echo "Build tools ${VERSION:-not found} in $ANDROID_HOME"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

OLD=(--ks "$OLD_KEYSTORE" --ks-type PKCS12 --ks-key-alias kultr --ks-pass env:OLD_PASS)
NEW=(--ks "$NEW_KEYSTORE" --ks-type PKCS12 --ks-key-alias kultr --ks-pass env:NEW_PASS)

"$TOOLS/zipalign" -f -P 16 4 "$IN" "$WORK/aligned.apk"
"$TOOLS/apksigner" rotate --out "$WORK/lineage" --old-signer "${OLD[@]}" --new-signer "${NEW[@]}"
"$TOOLS/apksigner" sign "${OLD[@]}" --next-signer "${NEW[@]}" \
  --lineage "$WORK/lineage" --rotation-min-sdk-version 28 \
  --v4-signing-enabled false --out "$OUT" "$WORK/aligned.apk"

# What each Android sees. An APK signed with any other key would not install
# over existing copies, so nothing else may leave this script.
certificate() {
  "$TOOLS/apksigner" verify --print-certs --min-sdk-version "$1" --max-sdk-version "$2" "$OUT" |
    sed -n 's/.*certificate SHA-256 digest: //p' | sort -u
}
FAILED=
for CHECK in "26 27 $OLD_CERT" "28 32 $NEW_CERT" "33 36 $NEW_CERT"; do
  read -r FROM TO WANTED <<< "$CHECK"
  FOUND=$(certificate "$FROM" "$TO")
  echo "Android API $FROM to $TO: $FOUND"
  if [ "$FOUND" != "$WANTED" ]; then
    echo "::error::For API $FROM to $TO the APK should be signed with $WANTED."
    FAILED=1
  fi
done
"$TOOLS/apksigner" lineage --in "$OUT" --print-certs | sed -n 's/.*certificate SHA-256 digest: /In the lineage: /p'
if ! "$TOOLS/apksigner" lineage --in "$OUT" --print-certs | grep -q "$OLD_CERT"; then
  echo "::error::The old key is not in the lineage, so Android 9 and later would refuse the update."
  FAILED=1
fi
if [ -n "$FAILED" ]; then
  rm -f "$OUT"
  exit 1
fi
