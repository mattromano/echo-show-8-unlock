#!/bin/sh
# Builds app/kitchen-home into a signed APK on Linux (the 8gigapi), like build-kitchen-home.ps1 does on Windows:
# aapt2 (manifest + icon + assets) -> javac -> d8 -> zip -> zipalign -> apksigner.
# Usage: scripts/build-kitchen-home.sh [--install IP[:5555] ...]
# APP=quake-node scripts/build-kitchen-home.sh ... builds app/quake-node (com.quakenode) the same way.
# Needs: apt install openjdk-21-jdk-headless aapt zipalign apksigner adb, plus in $ANDROID_BUILD (default ~/android-build)
# android.jar (platform 34) and r8.jar (D8). Signs with keystore/kitchen-home.jks: copy the PC's one here, because the
# Echo Shows only take an update signed with the same key.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
name=${APP:-kitchen-home}
app=$root/app/$name
pkg=$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$app/AndroidManifest.xml")
activity=${ACTIVITY:-.MainActivity}
tools=${ANDROID_BUILD:-$HOME/android-build}
jar=$tools/android.jar
out=$root/build/$name
ks=$root/keystore/kitchen-home.jks

rm -rf "$out"; mkdir -p "$out/classes" "$out/dex" "$out/gen"

# 1. Resources + manifest
aapt2 compile --dir "$app/res" -o "$out/res.zip"
aapt2 link -o "$out/unsigned.apk" -I "$jar" --manifest "$app/AndroidManifest.xml" \
    -A "$app/assets" --java "$out/gen" --auto-add-overlay "$out/res.zip"

# 2. Java -> classes -> dex
find "$app/src" "$out/gen" -name '*.java' > "$out/sources.txt"
# java.* from the JDK's Java 8 API, android.* from android.jar (newer JDKs reject -bootclasspath android.jar for lambdas)
javac --release 8 -classpath "$jar" -Xlint:-options -encoding UTF-8 -d "$out/classes" @"$out/sources.txt"
java -cp "$tools/r8.jar" com.android.tools.r8.D8 --release --min-api 25 --lib "$jar" --output "$out/dex" \
    $(find "$out/classes" -name '*.class')

# 3. Add classes.dex, align, sign
(cd "$out/dex" && zip -q "$out/unsigned.apk" classes.dex)
zipalign -f -p 4 "$out/unsigned.apk" "$out/aligned.apk"
if [ ! -f "$ks" ]; then
    echo "No $ks: copy keystore/kitchen-home.jks from the PC (a new key can't update the installed app)." >&2; exit 1
fi
apksigner sign --ks "$ks" --ks-pass pass:kitchenhome --out "$out/$name.apk" "$out/aligned.apk"
echo "Built $out/$name.apk ($(stat -c %s "$out/$name.apk") bytes)"

# 4. Install on each Echo given (adb over the network)
if [ "${1:-}" = "--install" ]; then
    shift
    for dev in "$@"; do
        case $dev in *:*) ;; *) dev=$dev:5555 ;; esac
        adb connect "$dev" >/dev/null
        adb -s "$dev" install -r "$out/$name.apk"
        # Sideloaded apps land as "interpret-only" on this Fire OS build and never get compiled; do it now.
        adb -s "$dev" shell cmd package compile -m speed -f "$pkg"
        # Installing (and compiling) stops the app; bring it back (so an Echo isn't left on another launcher).
        adb -s "$dev" shell am start -n "$pkg/$activity" >/dev/null
    done
fi
