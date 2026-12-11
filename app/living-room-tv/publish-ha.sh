#!/bin/sh
# Copy the screensaver pages into Home Assistant's www/tv/ so the "Screens" dashboard can show them
# (/local/tv/ha.html, /local/tv/rain.html). native-web.js stands in for the TV app's Native bridge there.
set -e
cd "$(dirname "$0")/assets"
OUT="${HA_WWW:-/mnt/usb1/homeassistant/config/www}/tv"
mkdir -p "$OUT"
cp ha.html rain.html sky.js native-web.js "$OUT/"
echo "published to $OUT"
