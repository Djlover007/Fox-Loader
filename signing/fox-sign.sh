#!/usr/bin/env bash
# Schlüsselwechsel für die APK (APK Signature Scheme v3 mit Lineage).
#
# Der alte Signierschlüssel liegt offen im Repo (fox-debug.keystore.b64). Deshalb wird die fertige APK
# zusätzlich mit einem neuen, geheimen Schlüssel signiert. Der steht nur im GitHub-Secret FOX_SIGN
# (Aufbau: "<Passwort>:<Schlüsseldatei als Base64>") und nirgends im Repo.
#
# - Android 9 und neuer prüft den neuen Schlüssel. Der alte beglaubigt den neuen (Lineage),
#   darum klappt das Update ohne Neuinstallation und alles in der App bleibt erhalten.
# - Hat ein Handy einmal eine APK mit neuem Schlüssel, nimmt es keine mehr an,
#   die nur mit dem alten (öffentlichen) Schlüssel signiert ist.
# - Ohne Secret bleibt die APK beim alten Schlüssel; dann läuft nur ein Probelauf mit einem Wegwerf-Schlüssel.
#
# Aufruf: fox-sign.sh <apk> <alter-keystore>
set -euo pipefail

APK=$1
OLD_KS=$2
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
SIGNER="$BT/apksigner"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
echo "apksigner: $("$SIGNER" --version) ($BT)"

# $1 = neuer Schlüssel (PKCS12), $2 = Ziel-APK; Passwort in NEW_PASS
sign_rotated() {
  "$SIGNER" rotate --out "$WORK/lineage.bin" \
    --old-signer --ks "$OLD_KS" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
    --new-signer --ks "$1" --ks-type PKCS12 --ks-key-alias fox --ks-pass env:NEW_PASS
  "$SIGNER" sign \
    --ks "$OLD_KS" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
    --next-signer --ks "$1" --ks-type PKCS12 --ks-key-alias fox --ks-pass env:NEW_PASS \
    --lineage "$WORK/lineage.bin" --rotation-min-sdk-version 28 \
    --out "$2" "$APK"
  "$BT/zipalign" -c 4 "$2"
  "$SIGNER" verify --verbose --print-certs "$2"
}

export NEW_PASS
if [ -n "${FOX_SIGN:-}" ]; then
  S=$(printf '%s' "$FOX_SIGN" | tr -d ' \r\n\t')
  NEW_PASS=${S%%:*}
  echo "::add-mask::$NEW_PASS"
  printf '%s' "${S#*:}" | base64 -d > "$WORK/neu.p12"
  sign_rotated "$WORK/neu.p12" "$WORK/signed.apk"
  mv "$WORK/signed.apk" "$APK"
  echo "Neuer Schlüssel aktiv."
else
  echo "::notice::Secret FOX_SIGN fehlt – die APK bleibt beim alten Schlüssel, es läuft nur ein Probelauf."
  NEW_PASS=$(head -c 30 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')
  keytool -genkeypair -keystore "$WORK/probe.p12" -storetype PKCS12 -alias fox -keyalg RSA -keysize 2048 -validity 2 \
    -dname "CN=Probelauf" -storepass "$NEW_PASS" -keypass "$NEW_PASS" >/dev/null 2>&1
  sign_rotated "$WORK/probe.p12" "$WORK/probe.apk"
  echo "Probelauf ok – mit gesetztem Secret wird der echte neue Schlüssel verwendet."
fi
