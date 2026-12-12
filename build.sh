#!/bin/bash
# Сборка APK и (необязательно) установка на планшет по ADB.
#
#   bash build.sh                    — только собрать, результат: build/bt_rssi.apk
#   bash build.sh 192.168.1.50:5555  — собрать и поставить на устройство
#
# Пути к Android SDK задаются переменной ANDROID_SDK (или правятся ниже).
# Ключ подписи blescan.jks создаётся автоматически при первой сборке.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK:-C:/_Hermes_agent_data/sdk}"
JDK="${JDK_HOME:-$SDK/jdk-17.0.21+9}"
BT="${BUILD_TOOLS:-$SDK/build-tools/34.0.0}"
AJ="${ANDROID_JAR:-$SDK/platforms/android-34/android.jar}"
ADB="${ADB:-adb}"
DEV="${1:-}"
KS="${KS:-blescan.jks}"
KS_PASS="${KS_PASS:-blescan}"
KS_ALIAS="${KS_ALIAS:-b}"

rm -rf build
mkdir -p build/classes build/dex

"$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AJ" -d build/classes \
    src/ru/cardiopower/logger/MainActivity.java src/ru/cardiopower/logger/ChartView.java \
    src/ru/cardiopower/logger/KeepAliveService.java 2>&1 | grep -viE "bootstrap|warning|^Note:" || true

"$BT/d8.bat" --min-api 21 --lib "$AJ" --output build/dex $(find build/classes -name "*.class") 2>&1 | tail -2

"$BT/aapt2.exe" link -o build/base.apk -I "$AJ" --manifest AndroidManifest.xml \
    --min-sdk-version 21 --target-sdk-version 23 2>&1 | head -3

python - << 'PY'
import zipfile, shutil
shutil.copy("build/base.apk", "build/unsigned.apk")
with zipfile.ZipFile("build/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    z.write("build/dex/classes.dex", "classes.dex")
PY

"$BT/zipalign.exe" -f -p 4 build/unsigned.apk build/aligned.apk

if [ ! -f "$KS" ]; then
    echo "создаю ключ подписи $KS"
    "$JDK/bin/keytool" -genkeypair -keystore "$KS" -alias "$KS_ALIAS" \
        -storepass "$KS_PASS" -keypass "$KS_PASS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Treadmill Logger, O=Personal, C=RU" >/dev/null 2>&1
fi

"$BT/apksigner.bat" sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --out build/bt_rssi.apk build/aligned.apk 2>&1 | tail -2

ls -l build/bt_rssi.apk

if [ -n "$DEV" ]; then
    APK_PATH="$PWD/build/bt_rssi.apk"
    command -v cygpath >/dev/null 2>&1 && APK_PATH="$(cygpath -w "$APK_PATH")"
    "$ADB" -s "$DEV" install -r "$APK_PATH" 2>&1 | tail -1
    "$ADB" -s "$DEV" shell "am force-stop ru.cardiopower.logger; am start -n ru.cardiopower.logger/.MainActivity" >/dev/null 2>&1
    echo "установлено и запущено на $DEV"
fi
