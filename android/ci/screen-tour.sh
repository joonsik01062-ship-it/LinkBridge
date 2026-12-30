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

TESTS="tabs zones rowsSend rowsFind rowsGuard rowsAuto rowsStudy rowsControl ring future holo touchpad viewer voice talk phoneAiGet alarm cmd layout windows web cardsAudio cardsRemote cardsFuture"
DEVSHOTS=/sdcard/Android/data/app.linkbridge/files/shots
failed=""

# 가상 폰의 홈 화면 앱이 멈췄다는 창이 우리 화면을 가리지 않게 한다. 우리 앱이 멈춘 것은 아래에서 기록으로 잡는다.
adb shell settings put global hide_error_dialogs 1
adb shell am force-stop com.google.android.apps.nexuslauncher

run() { # run <글자 크기> <시험...>
  local scale=$1; shift
  adb shell settings put system font_scale "$scale"
  adb shell rm -rf "$DEVSHOTS"
  for t in "$@"; do
    adb logcat -c
    log="$OUT/$scale-$t.txt"
    adb shell am instrument -w -e class "app.linkbridge.ScreenTourTest#$t" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$log" 2>&1
    adb logcat -d > "$OUT/last-logcat.txt"
    if grep -qE "ANR in app\.linkbridge|FATAL EXCEPTION" "$OUT/last-logcat.txt" && grep -qE "ANR in app\.linkbridge|Process: app\.linkbridge" "$OUT/last-logcat.txt"; then
      echo "우리 앱이 멈추거나 꺼졌어요: $t"; echo "APP_BROKEN" >> "$log"
    fi
    if grep -q "OK (1 test)" "$log" && ! grep -q APP_BROKEN "$log"; then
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

adb logcat -c
adb shell am instrument -w -e class "app.linkbridge.SayOnDeviceTest#heardOnScreen" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d | grep -E "DIAG|AndroidRuntime" | head -80
exit 1
# shellcheck disable=SC2086
run 1.0 $TESTS
run 1.3 tabs zones rowsSend rowsGuard rowsControl ring future voice talk
adb shell settings put system font_scale 1.0

# 폰에서만 터지는 것: 말 수만 개를 폰의 정규식으로 읽어 컴퓨터의 답과 견주고, 귀에서 대답까지 돌린다(SayOnDeviceTest).
for t in everyCoreClass iconSheet everySaying heardThroughBrain heardOnScreen; do
  adb logcat -c
  log="$OUT/say-$t.txt"
  adb shell am instrument -w -e class "app.linkbridge.SayOnDeviceTest#$t" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$log" 2>&1
  adb logcat -d > "$OUT/say-$t-logcat.txt"
  grep -E " LbSay " "$OUT/say-$t-logcat.txt"
  if grep -q "OK (1 test)" "$log" && ! grep -qE "ANR in app\.linkbridge|Process: app\.linkbridge" "$OUT/say-$t-logcat.txt"; then
    echo "OK   $t"
  else
    echo "FAIL $t"; failed="$failed $t"
    cat "$log"
    grep -E -A30 "FATAL EXCEPTION|Fatal signal|lowmemorykiller|Killing .*app\.linkbridge|Process app\.linkbridge.*died" "$OUT/say-$t-logcat.txt" | head -80
  fi
done

# 인식기가 소리를 안 받아 가도 마이크가 붙잡히지 않는다(OwnMicPipeTest).
adb shell am instrument -w -e class app.linkbridge.ui.voice.OwnMicPipeTest app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/ownmic.txt" 2>&1
if grep -qE "OK \([0-9]+ tests\)" "$OUT/ownmic.txt"; then echo "OK   ownmic"; else echo "FAIL ownmic"; failed="$failed ownmic"; cat "$OUT/ownmic.txt"; fi

# [듣기 검사]가 끝까지 돈다(EarCheckTest). 결과 글은 LbEar 로 남긴다.
adb logcat -c
adb shell am instrument -w -e class app.linkbridge.ui.voice.EarCheckTest app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/earcheck.txt" 2>&1
adb logcat -d | grep -E " LbEar " | tee "$OUT/earcheck-report.txt"
if grep -qE "OK \([0-9]+ tests?\)" "$OUT/earcheck.txt"; then echo "OK   earcheck"; else echo "FAIL earcheck"; failed="$failed earcheck"; cat "$OUT/earcheck.txt"; fi

if [ -n "$failed" ]; then echo "실패:$failed"; exit 1; fi
echo "모든 화면이 열렸어요. 잘림은 $OUT 의 스크린샷을 눈으로 확인하세요."
