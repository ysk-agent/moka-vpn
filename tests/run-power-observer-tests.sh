#!/bin/bash
# Plain-JVM tests for the power observer extension's pure logic
# (app/src/main/java/dev/moriya/vpn/extensions/PowerObserverLogic.kt):
# record shaping, interval aggregation, transition detection,
# rotation policy, retrieval cursor math.
#
# Only the pure functions are exercised — they have no Android
# dependencies by construction. The BatteryManager/PowerManager
# reads and file I/O in PowerObserverExtension are a thin shell
# and are verified on device.
set -e
cd "$(dirname "$0")/.."

export JAVA_HOME="$HOME/workspace/toolchains/jdk-21"
export PATH="$JAVA_HOME/bin:$PATH"
KOTLINC="$HOME/workspace/toolchains/kotlinc/bin/kotlinc"
KOTLIN_STDLIB="$HOME/workspace/toolchains/kotlinc/lib/kotlin-stdlib.jar"

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

"$KOTLINC" -jvm-target 17 \
  -classpath "$KOTLIN_STDLIB" \
  -d "$OUT/power-observer-tests.jar" \
  app/src/main/java/dev/moriya/vpn/extensions/PowerObserverLogic.kt \
  tests/power-observer/PowerObserverLogicTest.kt

java -cp "$OUT/power-observer-tests.jar:$KOTLIN_STDLIB" PowerObserverLogicTestKt
