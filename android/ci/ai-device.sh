#!/usr/bin/env bash
# 켜져 있는 x86_64 에뮬레이터에 AI 파일($1)을 앱 폴더에 넣고 PhoneAiOnDeviceTest 를 시험마다 새 프로세스로 돌린다.
# android/ 에서 실행. 먼저 ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Plb.ci.x86=true
set -u
OUT=ci-out
mkdir -p "$OUT"
adb install -r -g app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell settings put global hide_error_dialogs 1
adb shell run-as app.linkbridge mkdir -p no_backup/ai
adb shell run-as app.linkbridge rm -f no_backup/ai/gemma-4-E2B-it.litertlm
# 한 번에 옮기면 가끔 멎는다: 조각으로 나눠 옮기고, 멎은 조각은 다시 옮긴다.
P=$(mktemp -d); split -b 200M -d "$1" "$P/p."
for f in "$P"/p.*; do
  ok=""
  for n in 1 2 3 4 5; do
    if timeout 90 adb push "$f" /data/local/tmp/part && [ "$(adb shell stat -c %s /data/local/tmp/part | tr -d '\r')" = "$(stat -c %s "$f")" ]; then ok=1; break; fi
    echo "조각 $(basename "$f") 다시($n)"; adb reconnect; timeout 60 adb wait-for-device
  done
  [ -n "$ok" ] || { echo "AI 파일을 옮기지 못했다"; exit 1; }
  adb shell chmod 644 /data/local/tmp/part
  adb shell "run-as app.linkbridge sh -c 'cat /data/local/tmp/part >> no_backup/ai/gemma-4-E2B-it.litertlm'" || exit 1
  rm "$f"
done
adb shell rm /data/local/tmp/part
adb shell df -h /data
adb shell cat /proc/meminfo | head -3
failed=""
for t in direct throughApp tryButton; do
  adb logcat -c
  timeout 1200 adb shell am instrument -w -e class "app.linkbridge.PhoneAiOnDeviceTest#$t" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/ai-$t.txt" 2>&1
  adb logcat -d > "$OUT/ai-$t-logcat.txt"
  cat "$OUT/ai-$t.txt"
  grep -E " LbAi " "$OUT/ai-$t-logcat.txt"
  if ! grep -q "OK (1 test)" "$OUT/ai-$t.txt"; then
    failed="$failed $t"
    grep -E -A30 "FATAL EXCEPTION|Fatal signal|NoSuchMethodError|NoClassDefFoundError|UnsatisfiedLinkError|lowmemorykiller|Killing .*app.linkbridge" "$OUT/ai-$t-logcat.txt" | head -120
  fi
done
if [ -n "$failed" ]; then echo "실패:$failed"; exit 1; fi
echo "AI 파일이 켜지고 답했다."
