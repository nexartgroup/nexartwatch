#!/usr/bin/env bash
# Baut die beiden Apps:
#   neXartWatch-Uhr.apk    Uhr-App (enthält das Watchface samt Prüf-Token für Watch Face Push)
#   neXartWatch-Handy.apk  Handy-App (Kalenderauswahl, Termine/Zähler an die Uhr, Installation anstoßen)
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 17 2>/dev/null || true)}"
if [ -z "$JAVA_HOME" ] && [ -d /opt/homebrew/opt/openjdk@17 ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17
fi
if [ -z "${ANDROID_HOME:-}" ] && [ ! -f local.properties ]; then
  echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
fi

# Der Signierschlüssel des Watchfaces gehört nicht ins Repository: Beim ersten Bauen entsteht ein eigener.
if [ ! -f keystore.properties ]; then
  if [ -f keystores/watchface.jks ]; then
    echo "keystores/watchface.jks ist da, aber keystore.properties fehlt (eine Zeile: watchfacePassword=…)." >&2
    exit 1
  fi
  PW="$(openssl rand -hex 16)"
  mkdir -p keystores
  "${JAVA_HOME:+$JAVA_HOME/bin/}keytool" -genkeypair -keystore keystores/watchface.jks -alias watchface \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=neXart Watchface" -storepass "$PW" -keypass "$PW"
  (umask 077; echo "watchfacePassword=$PW" > keystore.properties)
  echo "Neuer Watchface-Schlüssel angelegt. keystores/watchface.jks und keystore.properties sichern."
elif [ ! -f keystores/watchface.jks ]; then
  echo "keystore.properties ist da, aber keystores/watchface.jks fehlt." >&2
  exit 1
fi

./gradlew --console=plain :watch:assembleRelease :phone:assembleRelease
cp watch/build/outputs/apk/release/watch-release.apk neXartWatch-Uhr.apk
cp phone/build/outputs/apk/release/phone-release.apk neXartWatch-Handy.apk
echo "Fertig:"
ls -la neXartWatch-Uhr.apk neXartWatch-Handy.apk
