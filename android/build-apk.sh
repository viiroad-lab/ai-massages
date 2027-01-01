#!/usr/bin/env bash
# ساخت APK بدون Gradle: aapt2 + kotlinc + d8 + zipalign + apksigner
# (شبکه این ماشین فقط از پروکسی خروجی می‌گذرد و Java/Gradle به آن وصل نمی‌شود؛
#  همه ابزارها با curl گرفته شده‌اند.)
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(cd .. && pwd)"
TC="$ROOT/toolchain"
export JAVA_HOME="$TC/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TC/android-sdk/build-tools/35.0.0"
ANDROID_JAR="$TC/android-sdk/platforms/android-35/android.jar"
OUT="$ROOT/dist"
BUILD="$ROOT/android/build"
mkdir -p "$OUT" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

# ساخت کتابخانه بومی Rust (sms-native: سیاست صف + لایه انتقال peer)
# برای هر سه معماری با NDK داخل toolchain؛ با SKIP_NATIVE=1 رد می‌شود
# و .so موجود در jniLibs به کار می‌رود.
NDK_BIN="$TC/android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ "${SKIP_NATIVE:-0}" != "1" ] && [ -d "$NDK_BIN" ] && command -v cargo >/dev/null 2>&1; then
  build_native() {
    # $1=target rust  $2=abi  $3=پیشوند clang NDK
    local target="$1" abi="$2" clang="$3"
    local upper
    upper="$(echo "$target" | tr 'a-z-' 'A-Z_')"
    local lower
    lower="$(echo "$target" | tr '-' '_')"
    env \
      "CARGO_TARGET_${upper}_LINKER=$NDK_BIN/${clang}26-clang" \
      "CC_${lower}=$NDK_BIN/${clang}26-clang" \
      "CXX_${lower}=$NDK_BIN/${clang}26-clang++" \
      "AR_${lower}=$NDK_BIN/llvm-ar" \
      "RANLIB_${lower}=$NDK_BIN/llvm-ranlib" \
      cargo build --release --offline -p sms-native --target "$target" \
      --manifest-path "$ROOT/Cargo.toml"
    mkdir -p "$ROOT/android/jniLibs/$abi"
    cp "$ROOT/target/$target/release/libsms_native.so" \
      "$ROOT/android/jniLibs/$abi/libsms_native.so"
    echo "native: $abi ساخته شد"
  }
  build_native aarch64-linux-android arm64-v8a aarch64-linux-android
  build_native armv7-linux-androideabi armeabi-v7a armv7a-linux-androideabi
  build_native x86_64-linux-android x86_64 x86_64-linux-android
else
  echo "native: ساخت رد شد؛ .so موجود در jniLibs استفاده می‌شود" >&2
fi

"$BT/aapt2" compile --dir app/src/main/res -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/app-unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$BUILD/gen" \
  -A app/src/main/assets \
  --min-sdk-version 26 --target-sdk-version 35 \
  "$BUILD/res.zip"

"$TC/kotlinc/bin/kotlinc" \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  $(find app/src/main/java "$BUILD/gen" -name '*.kt' -o -name '*.java')

"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name '*.class') \
  "$TC/kotlinc/lib/kotlin-stdlib.jar"

cd "$BUILD"
cp app-unsigned.apk app-with-dex.apk
zip -q -j app-with-dex.apk dex/classes.dex
# کتابخانه بومی هر معماری: Rust ‏(libsms_native)
for abi in arm64-v8a armeabi-v7a x86_64; do
  for so in "$ROOT/android/jniLibs/$abi"/*.so; do
    [ -f "$so" ] || continue
    mkdir -p "lib/$abi"
    cp "$so" "lib/$abi/"
    zip -q app-with-dex.apk "lib/$abi/$(basename "$so")"
  done
done

"$BT/zipalign" -f 4 app-with-dex.apk app-aligned.apk

KEYSTORE="$ROOT/android/release.keystore"
if [ ! -f "$KEYSTORE" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
    -alias smspeer -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "${KEYSTORE_PASS:-smspeer-dev}" -keypass "${KEYSTORE_PASS:-smspeer-dev}" \
    -dname "CN=Ai Massages, O=Open Source, C=IR" >/dev/null
fi
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "pass:${KEYSTORE_PASS:-smspeer-dev}" \
  --key-pass "pass:${KEYSTORE_PASS:-smspeer-dev}" \
  --out "$OUT/sms-peer.apk" app-aligned.apk
"$BT/apksigner" verify --verbose "$OUT/sms-peer.apk" | head -5
ls -lh "$OUT/sms-peer.apk"
