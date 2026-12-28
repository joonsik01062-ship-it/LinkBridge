#!/usr/bin/env bash
# 켜져 있는 에뮬레이터에서 화면 둘러보기 시험(ScreenTourTest)을 시험마다 새 프로세스로 돌리고 스크린샷·로그를 ci-out/ 에 모은다.
# android/ 에서 실행. 먼저 ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Plb.ci.x86=true
set -u
OUT=ci-out
mkdir -p "$OUT"
adb install -r -g app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
# 폭 360dp 화면
adb shell wm size 720x1560
adb shell wm density 320
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0

TESTS="tabs zones rowsSend rowsFind rowsGuard rowsAuto rowsStudy rowsControl ring future holo touchpad viewer voice cmd layout windows web cardsAudio cardsRemote cardsFuture"
DEVSHOTS=/sdcard/Android/data/app.linkbridge/files/shots
failed=""

run() { # run <글자 크기> <시험...>
  local scale=$1; shift
  adb shell settings put system font_scale "$scale"
  adb shell rm -rf "$DEVSHOTS"
  for t in "$@"; do
    adb logcat -c
    log="$OUT/$scale-$t.txt"
    adb shell am instrument -w -e class "app.linkbridge.ScreenTourTest#$t" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$log" 2>&1
    if grep -q "OK (1 test)" "$log"; then
      echo "OK   font=$scale $t"
    else
      echo "FAIL font=$scale $t"; failed="$failed $scale/$t"
      cat "$log"
      adb logcat -d > "$OUT/$scale-$t-logcat.txt"
      grep -A30 "FATAL EXCEPTION" "$OUT/$scale-$t-logcat.txt" | head -60
    fi
  done
  adb pull "$DEVSHOTS" "$OUT/shots-font$scale"
}

# shellcheck disable=SC2086
run 1.0 $TESTS
run 1.3 tabs zones rowsSend rowsGuard rowsControl ring future voice
adb shell settings put system font_scale 1.0

if [ -n "$failed" ]; then echo "실패:$failed"; exit 1; fi
echo "모든 화면이 열렸어요. 잘림은 $OUT 의 스크린샷을 눈으로 확인하세요."
