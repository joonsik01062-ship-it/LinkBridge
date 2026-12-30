#!/usr/bin/env bash
# 모든 정규식을 안드로이드와 같은 엔진(ICU)으로 컴파일해 본다. 컴퓨터의 자바는 받는데 폰은 거부하는 것이 있으면
# 그 줄에 닿는 순간 앱이 꺼진다. android/ 에서 실행. 필요한 것: JDK(lib/src.zip), python3, libicu.
# 모으는 법: (1) lbcore 시험을 돌리며 실제로 만들어진 것(끼워 만든 것·함수 안의 것 포함) (2) 소스에 글자 그대로 적힌 것(app 포함).
set -euo pipefail
export LC_ALL=C.UTF-8
W=$(mktemp -d)
JH=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
if [ -n "${LB_PATTERN_JAVA:-}" ]; then  # JDK 에 src.zip 이 없는 컴퓨터: Pattern.java 를 따로 준다
  mkdir -p "$W/src/java.base/java/util/regex"; cp "$LB_PATTERN_JAVA" "$W/src/java.base/java/util/regex/Pattern.java"
else
  unzip -q "$JH/lib/src.zip" java.base/java/util/regex/Pattern.java -d "$W/src"
fi
python3 -I ci/icu_regex.py hook "$W/src/java.base/java/util/regex/Pattern.java"
"$JH/bin/javac" -nowarn --patch-module "java.base=$W/src/java.base" -d "$W/classes" "$W/src/java.base/java/util/regex/Pattern.java"
LB_RX_PATCH="$W/classes" LB_RX_OUT="$W/seen.bin" ./gradlew --no-daemon -q :lbcore:test --rerun || {
  # -q 는 어느 시험인지 말해 주지 않는다: 실패한 시험과 까닭 첫 줄을 적는다.
  grep -h -A3 "<failure" -B1 lbcore/build/test-results/test/*.xml | head -40; exit 1; }
python3 -I ci/icu_regex.py check "$W/seen.bin" app/src/main lbcore/src/main
rm -rf "$W"
