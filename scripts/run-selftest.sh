#!/usr/bin/env bash
# 纯 JVM 逻辑回归自测（需先成功执行 :app:assembleRelease，生成 Kotlin 编译产物）。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CLASSES="$ROOT/app/build/intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes"
if [[ ! -d "$CLASSES" ]]; then
  echo "缺少 $CLASSES，请先运行 ./gradlew :app:assembleRelease" >&2
  exit 1
fi
GRADLE_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
KSTD="$(find "$GRADLE_HOME/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib" -name 'kotlin-stdlib-*.jar' 2>/dev/null | grep -v sources | sort | tail -1)"
if [[ -z "$KSTD" ]]; then
  echo "找不到 kotlin-stdlib jar，请先在 Gradle 缓存中构建一次" >&2
  exit 1
fi
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
OUT="$(mktemp -d /tmp/milaniem-selftest.XXXXXX)"
trap 'rm -rf "$OUT"' EXIT
CP="$CLASSES:$KSTD"
"$JAVAC" -encoding UTF-8 -cp "$CP" -d "$OUT" "$ROOT/scripts/selftest/RankerSelfTest.java"
"$JAVA" -cp "$OUT:$CP" RankerSelfTest
