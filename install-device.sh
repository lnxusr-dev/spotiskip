#!/usr/bin/env bash
# Build (optional) and install Spotiskip on a connected Android phone via USB/ADB.
#
# Usage:
#   ./install-device.sh                    # build release APK, then install on the single connected device
#   ./install-device.sh -s <serial>        # pick a device when several are connected
#   ./install-device.sh --no-build         # install the existing APK without running Gradle
#   ANDROID_SERIAL=<serial> ./install-device.sh
#
# Requirements on the computer: adb (Android platform-tools) and, unless --no-build is used,
# JDK 17+ and Android SDK. On the phone: Android 11+ and USB debugging enabled.

set -euo pipefail
cd "$(dirname "$0")"

APK="app/build/outputs/apk/release/app-release.apk"
PKG="dev.avinas.spotiskip"
COMPONENT="dev.avinas.spotiskip/dev.avinas.spotiskip.AdWatcherService"

BUILD=1
SERIAL="${ANDROID_SERIAL:-}"

usage() {
    cat <<'EOF'
Usage:
  ./install-device.sh                    build release APK, then install on the single connected device
  ./install-device.sh -s <serial>        choose the target when several devices are connected
  ./install-device.sh --no-build         install the existing APK without running Gradle
  ANDROID_SERIAL=<serial> ./install-device.sh

Requirements on the computer: adb (Android platform-tools) and, unless --no-build is used,
JDK 17+ and Android SDK. On the phone: Android 11+ and USB debugging enabled.
EOF
}

while (($#)); do
    case "$1" in
        --no-build) BUILD=0 ;;
        --build) BUILD=1 ;;
        -s|--serial)
            if [[ $# -lt 2 ]]; then
                echo "Missing value for $1" >&2
                exit 2
            fi
            SERIAL="$2"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
    shift
done

# Locate adb: explicit $ADB, then PATH, then the default Android SDK location.
if [[ -n "${ADB:-}" ]]; then
    ADB_BIN="$ADB"
elif command -v adb >/dev/null 2>&1; then
    ADB_BIN="$(command -v adb)"
elif [[ -x "${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb" ]]; then
    ADB_BIN="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb"
elif [[ -x "${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}/platform-tools/adb" ]]; then
    ADB_BIN="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}/platform-tools/adb"
else
    echo "Error: adb not found. Install Android platform-tools or set ADB=/path/to/adb." >&2
    exit 1
fi

if (( BUILD )); then
    if [[ ! -x ./gradlew ]]; then
        echo "Error: ./gradlew not found. Run from the project root or use --no-build." >&2
        exit 1
    fi
    export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
    export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
    echo "Building release APK..."
    ./gradlew :app:assembleRelease --console=plain
fi

if [[ ! -f "$APK" ]]; then
    echo "Error: APK not found at $APK. Build first (omit --no-build)." >&2
    exit 1
fi

# Pick the target device.
ATTACHED=()
while IFS= read -r line; do
    [[ -n "$line" ]] && ATTACHED+=("$line")
done < <("$ADB_BIN" devices | awk 'NR > 1 && NF >= 2 && $2 == "device" { print $1 }')
if [[ -z "$SERIAL" ]]; then
    if ((${#ATTACHED[@]} == 1)); then
        SERIAL="${ATTACHED[0]}"
    elif ((${#ATTACHED[@]} == 0)); then
        echo "No authorized device found. 'adb devices' reports:" >&2
        "$ADB_BIN" devices -l >&2
        echo >&2
        echo "Connect the phone by USB, enable Developer options → USB debugging," >&2
        echo "and accept the RSA fingerprint prompt on the phone." >&2
        exit 1
    else
        echo "Multiple devices connected; choose one with -s <serial>:" >&2
        printf '  %s\n' "${ATTACHED[@]}" >&2
        exit 1
    fi
fi

if ! "$ADB_BIN" -s "$SERIAL" get-state >/dev/null 2>&1; then
    echo "Error: device '$SERIAL' is not connected or not authorized." >&2
    "$ADB_BIN" devices -l >&2
    exit 1
fi

MODEL="$("$ADB_BIN" -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r' || true)"
RELEASE="$("$ADB_BIN" -s "$SERIAL" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r' || true)"
SDK="$("$ADB_BIN" -s "$SERIAL" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
echo "Device: ${MODEL:-unknown} — Android ${RELEASE:-?} (API ${SDK:-?}) [${SERIAL}]"

if [[ "$SDK" =~ ^[0-9]+$ ]] && (( SDK < 30 )); then
    echo "Error: Spotiskip needs Android 11 (API 30) or newer for Wireless debugging pairing." >&2
    exit 1
fi

echo "Installing $APK ..."
set +e
INSTALL_OUT="$("$ADB_BIN" -s "$SERIAL" install -r "$APK" 2>&1)"
INSTALL_RC=$?
set -e
echo "$INSTALL_OUT"
if (( INSTALL_RC != 0 )); then
    if grep -q "INSTALL_FAILED_USER_RESTRICTED" <<<"$INSTALL_OUT"; then
        echo >&2
        echo "MIUI/Xiaomi blocked the install. Enable Developer options → 'Install via USB'" >&2
        echo "(and sign in to a Mi account / insert a SIM if MIUI asks), reconnect USB, then retry." >&2
    elif grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE" <<<"$INSTALL_OUT"; then
        echo >&2
        echo "The installed app was signed with a different key than this release APK." >&2
        echo "Build from the same machine/keystore, or uninstall the old app first (loses pairing)." >&2
    fi
    exit "$INSTALL_RC"
fi

# Launch once so the freshly installed package leaves Android's stopped state.
"$ADB_BIN" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
sleep 1

# Grant notification access (which is also what allows reading Spotify's media session).
NOTIF_OK=0
"$ADB_BIN" -s "$SERIAL" shell cmd notification allow_listener "$COMPONENT" >/dev/null 2>&1 || true
sleep 1
# Android 13+ needs POST_NOTIFICATIONS or the on-screen pairing prompt is invisible.
NOTIF_PERM_OK=1
if [[ "$SDK" =~ ^[0-9]+$ ]] && (( SDK >= 33 )); then
    "$ADB_BIN" -s "$SERIAL" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
    "$ADB_BIN" -s "$SERIAL" shell cmd appops set "$PKG" POST_NOTIFICATION allow >/dev/null 2>&1 || true
    if ! "$ADB_BIN" -s "$SERIAL" shell dumpsys package "$PKG" 2>/dev/null | grep -q "android.permission.POST_NOTIFICATIONS: granted=true"; then
        NOTIF_PERM_OK=0
    fi
fi
LISTENERS="$("$ADB_BIN" -s "$SERIAL" shell settings get secure enabled_notification_listeners 2>/dev/null | tr -d '\r' || true)"
if grep -q "$PKG" <<<"$LISTENERS"; then
    NOTIF_OK=1
fi

# Keep the app out of Doze so the watcher survives with the screen off.
"$ADB_BIN" -s "$SERIAL" shell cmd deviceidle whitelist "+$PKG" >/dev/null 2>&1 || true

echo
echo "Installed on ${MODEL:-$SERIAL}."
if (( NOTIF_OK )); then
    echo "✓ Notification access granted to Spotiskip."
else
    echo "! Could not grant notification access automatically."
    echo "  Open Spotiskip → 'Grant notification access' and enable Spotiskip manually."
fi
if [[ "$SDK" =~ ^[0-9]+$ ]] && (( SDK >= 33 )); then
    if (( NOTIF_PERM_OK )); then
        echo "✓ Notifications allowed (needed for the on-screen pairing prompt)."
    else
        echo "! Notifications are blocked. Open Spotiskip → 'Allow notifications (for pairing prompt)'."
    fi
fi
cat <<EOF

Next steps on the phone:
  1. Keep Wi-Fi on and enable Developer options → Wireless debugging.
  2. In Spotiskip tap "Pair with code (on-screen prompt)",
     then tap "Pair device with pairing code" in Wireless debugging.
     When the on-screen "Enter pairing code" prompt appears, tap ENTER CODE
     and enter the 6-digit code shown in Settings.
  3. Tap "Test ADB connection" — it should say "ADB OK (uid=2000 ...)".
  4. Keep Wireless debugging ON.
     On MIUI also allow Autostart and set battery saver to "No restrictions"
     for Spotiskip and Spotify.
EOF
