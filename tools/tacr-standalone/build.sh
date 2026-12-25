#!/bin/sh
# build.sh TACR_JAR OUT_DIR : compiles the harness to OUT_DIR/harness.jar (JVM) and OUT_DIR/dex.jar (Android).
set -eu
jar=$1; out=$2; here=$(dirname "$0"); mkdir -p "$out"
J=${JAVA_HOME:-$HOME/.local/share/arqs-chat/jdk-21}
lib=$(ls -d "$HOME"/.gradle/wrapper/dists/gradle-9.3.1-bin/*/gradle-9.3.1/lib)
stdlib=$(ls "$lib"/kotlin-stdlib-2.*.jar | head -1)
"$J/bin/java" -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 1.8 \
    -cp "$stdlib:$jar" "$here/Harness.kt" -d "$out/harness.jar"
JAVA_HOME=$J "$HOME/Android/Sdk/build-tools/36.1.0/d8" --min-api 26 --output "$out/dex.jar" "$out/harness.jar" "$jar" "$stdlib"
echo "$stdlib" > "$out/stdlib.path"
