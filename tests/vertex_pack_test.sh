#!/bin/bash
set -eu
export LC_ALL=C.UTF-8
: "${JAVA_HOME:?Set JAVA_HOME to a host JDK}"
# From the project root, after the normal host test has compiled the Android stubs.
out=$(mktemp -d build/host/vertex-jni-XXXXXX)
cp="$out:build/host/classes:build/host/stub-classes:third_party/archives/*"
src=app/src/main/java/com/gibox/tool
"$JAVA_HOME/bin/javac" --release 8 -cp "$cp" -d "$out" "$src/NativeBridge.java" "$src/ModelConverter.java" tests/VertexPackTest.java
g++ -std=c++17 -Wall -Wextra -Werror -O3 -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -x c++ app/src/main/cpp/vertex_pack.hpp -o "$out/libvertex.so"
main=com.gibox.tool.VertexPackTest
"$JAVA_HOME/bin/java" -Djava.library.path="$out" -cp "$cp" "$main" fallback
"$JAVA_HOME/bin/java" -Xcheck:jni -cp "$cp" "$main" "$out/libvertex.so"
if [[ $# -gt 0 ]]; then
    "$JAVA_HOME/bin/java" -Xms512m -Xmx512m -cp "$cp" "$main" "$out/libvertex.so" "$1"
fi
