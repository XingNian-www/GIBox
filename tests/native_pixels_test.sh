#!/bin/bash
set -eu
export LC_ALL=C.UTF-8
: "${JAVA_HOME:?Set JAVA_HOME to a host JDK}"
out=$(mktemp -d build/host/pixel-jni-XXXXXX)
cp="$out:build/host/classes:build/host/stub-classes:third_party/archives/*"
"$JAVA_HOME/bin/javac" --release 8 -cp "$cp" -d "$out" app/src/main/java/com/gibox/tool/NativeBridge.java tests/NativePixelsTest.java
g++ -std=c++17 -O3 -Wall -Wextra -Werror -shared -fPIC -pthread -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -Iapp/src/main/cpp -Ithird_party/bcdec tests/native_pixels_test.cpp app/src/main/cpp/dds.cpp -o "$out/libpixels.so"
"$JAVA_HOME/bin/java" -Xcheck:jni -Xmx512m -cp "$cp" com.gibox.tool.NativePixelsTest "$PWD/$out/libpixels.so" "$@"
echo "$PWD/$out/libpixels.so"
