#!/usr/bin/env bash
# 켜져 있는 x86_64 에뮬레이터에 AI 파일($1)을 앱 폴더에 넣고 PhoneAiOnDeviceTest 를 시험마다 새 프로세스로 돌린다.
# android/ 에서 실행. 먼저 ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Plb.ci.x86=true
set -u
OUT=ci-out
mkdir -p "$OUT"
adb install -r -g app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb shell settings put global hide_error_dialogs 1
adb push "$1" /data/local/tmp/m.litertlm || exit 1
adb shell chmod 644 /data/local/tmp/m.litertlm
adb shell run-as app.linkbridge mkdir -p no_backup/ai
adb shell run-as app.linkbridge cp /data/local/tmp/m.litertlm no_backup/ai/gemma-4-E2B-it.litertlm || exit 1
adb shell rm /data/local/tmp/m.litertlm
adb shell df -h /data
adb shell cat /proc/meminfo | head -3
failed=""
for t in direct throughApp tryButton; do
  adb logcat -c
  adb shell am instrument -w -e class "app.linkbridge.PhoneAiOnDeviceTest#$t" app.linkbridge.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/ai-$t.txt" 2>&1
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
